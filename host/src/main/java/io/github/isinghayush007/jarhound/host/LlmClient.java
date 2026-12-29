package io.github.isinghayush007.jarhound.host;

import io.github.isinghayush007.jarhound.common.diagnostics.DiagnosticContext;
import io.github.isinghayush007.jarhound.common.diagnostics.DownstreamCall;
import io.github.isinghayush007.jarhound.common.diagnostics.RestClientInterceptor;
import java.io.EOFException;
import java.io.IOException;
import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.net.http.HttpClient;
import java.net.http.HttpTimeoutException;
import java.nio.channels.ClosedChannelException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeoutException;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/** Sends one chat-completion request in the OpenAI format and retries transient failures. */
final class LlmClient {

    static final String DOWNSTREAM_NAME = "llm";
    static final int MAX_ATTEMPTS = 3;
    static final long MAX_RETRY_WAIT_MS = 60000;
    private static final long[] DEFAULT_WAITS_MS = {1000, 2000};
    private static final Pattern RETRY_DELAY_SECONDS = Pattern.compile("^(\\d+(?:\\.\\d+)?)s$");
    private static final int ERROR_LINE_LIMIT = 200;
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final RestClient restClient;
    private final String endpoint;
    private final String model;
    private final int maxTokens;
    private final String apiKey;
    private final Terminal terminal;

    LlmClient(HostConfig config, Terminal terminal) {
        HostConfig.Llm llm = config.llm();
        this.apiKey = llm.apiKey() == null ? "" : llm.apiKey();
        this.model = llm.model();
        this.maxTokens = config.maxTokensPerQuestion();
        this.terminal = terminal;
        this.endpoint = stripTrailingSlashes(llm.baseUrl()) + "/chat/completions";

        HttpClient httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofMillis(llm.timeout()))
                .build();
        JdkClientHttpRequestFactory requestFactory = new JdkClientHttpRequestFactory(httpClient);
        requestFactory.setReadTimeout(Duration.ofMillis(llm.timeout()));
        RestClient.Builder builder = RestClient.builder()
                .requestFactory(requestFactory)
                .requestInterceptor(new RestClientInterceptor())
                .defaultHeader(HttpHeaders.ACCEPT, MediaType.APPLICATION_JSON_VALUE);
        if (!apiKey.isBlank()) {
            builder.defaultHeader(HttpHeaders.AUTHORIZATION, "Bearer " + apiKey);
        }
        this.restClient = builder.build();
    }

    record Completion(JsonNode message, String text, String finishReason, long inputTokens, long outputTokens) {
    }

    private record RawResponse(int status, HttpHeaders headers, String body) {
    }

    /**
     * Sends the messages to the chat-completions endpoint, retrying 429, 500, 502, 503, 504 and
     * connection failures up to {@link #MAX_ATTEMPTS} attempts. Returns the raw assistant message
     * unchanged and marks the downstream call failed when the body is unusable.
     */
    Completion complete(List<JsonNode> messages, DiagnosticContext diagnostics) {
        String requestBody = requestBody(messages);
        for (int attempt = 1; ; attempt++) {
            RawResponse response = null;
            String transportError = null;
            try (DownstreamCall call = diagnostics.downstreamCall(DOWNSTREAM_NAME)) {
                try {
                    response = restClient.post()
                            .uri(endpoint)
                            .contentType(MediaType.APPLICATION_JSON)
                            .attribute(RestClientInterceptor.DOWNSTREAM_CALL_ATTRIBUTE, call)
                            .body(requestBody)
                            .exchange((request, raw) -> {
                                try (var stream = raw.getBody()) {
                                    return new RawResponse(
                                            raw.getStatusCode().value(),
                                            raw.getHeaders(),
                                            new String(stream.readAllBytes(), StandardCharsets.UTF_8));
                                }
                            });
                } catch (ResourceAccessException e) {
                    transportError = describeTransportFailure(e);
                } catch (RestClientException e) {
                    throw new LlmException(
                            "LLM request failed: " + redactedRootCause(e, apiKey),
                            "LLM request failed");
                }
                if (transportError == null && response.status() >= 200 && response.status() < 300) {
                    return parseCompletion(response, call);
                }
            }

            if (transportError != null) {
                if (attempt >= MAX_ATTEMPTS) {
                    throw new LlmException("Could not reach the LLM after " + MAX_ATTEMPTS
                            + " attempts: " + transportError);
                }
                waitBeforeRetry(defaultWaitMillis(attempt), transportError);
                continue;
            }

            int status = response.status();
            String providerLine = providerErrorLine(status, response.body());
            if (!isRetryableStatus(status)) {
                throw new LlmException(
                        "LLM request failed: " + providerLine,
                        "LLM request failed: HTTP " + status);
            }
            long waitMs = waitMillis(response.headers(), response.body(), attempt, Instant.now());
            if (waitMs > MAX_RETRY_WAIT_MS) {
                throw new LlmException(
                        "LLM request failed: " + providerLine
                                + " (provider asked to wait " + formatWait(waitMs) + ", giving up)",
                        "LLM request failed: HTTP " + status + " (provider asked to wait "
                                + formatWait(waitMs) + ", giving up)");
            }
            if (attempt >= MAX_ATTEMPTS) {
                throw new LlmException(
                        "LLM request failed after " + MAX_ATTEMPTS + " attempts: " + providerLine,
                        "LLM request failed after " + MAX_ATTEMPTS + " attempts: HTTP " + status);
            }
            waitBeforeRetry(waitMs, "HTTP " + status);
        }
    }

    // Parses the OpenAI response, keeping the assistant message node untouched so unknown fields
    // survive being sent back. Body-level problems fail the attempt's downstream call.
    private Completion parseCompletion(RawResponse response, DownstreamCall call) {
        JsonNode root;
        try {
            root = JSON.readTree(response.body());
        } catch (RuntimeException e) {
            root = null;
        }
        if (root == null || !root.isObject()) {
            call.fail("Invalid JSON response");
            throw new LlmException("The LLM returned a response that is not valid JSON.");
        }
        JsonNode choices = root.path("choices");
        if (!choices.isArray() || choices.isEmpty()) {
            call.fail("No choices in response");
            throw new LlmException("The LLM returned no choices.");
        }
        JsonNode first = choices.get(0);
        JsonNode message = first.path("message");
        if (!message.isObject()) {
            call.fail("No message in response");
            throw new LlmException("The LLM returned no message.");
        }
        String finishReason =
                first.path("finish_reason").isString() ? first.path("finish_reason").stringValue() : null;
        JsonNode usage = root.path("usage");
        long inputTokens = usage.path("prompt_tokens").longValue(0);
        long outputTokens = usage.path("completion_tokens").longValue(0);
        JsonNode content = message.path("content");
        String text = content.isString() && !content.stringValue().isBlank() ? content.stringValue() : null;
        if ("length".equals(finishReason)) {
            call.fail("Answer cut off by token limit");
        } else if (text == null) {
            call.fail("No answer text");
        }
        return new Completion(message, text, finishReason, inputTokens, outputTokens);
    }

    private String requestBody(List<JsonNode> messages) {
        ObjectNode request = JSON.createObjectNode();
        request.put("model", model);
        request.put("max_tokens", maxTokens);
        ArrayNode array = request.putArray("messages");
        messages.forEach(array::add);
        return JSON.writeValueAsString(request);
    }

    // Waits before the next attempt, telling the user on stderr when there is a real wait.
    private void waitBeforeRetry(long waitMs, String reason) {
        if (waitMs <= 0) {
            return;
        }
        terminal.status("Waiting " + formatWait(waitMs) + " before retrying: " + reason);
        try {
            Thread.sleep(waitMs);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new LlmException("Interrupted while waiting to retry.");
        }
    }

    // Reads the wait the provider asked for: Retry-After seconds or date, then retryDelay, then defaults.
    static long waitMillis(HttpHeaders headers, String body, int attempt, Instant now) {
        Long fromHeader = retryAfterMillis(headers, now);
        if (fromHeader != null) {
            return fromHeader;
        }
        Long fromBody = retryDelayMillis(body);
        if (fromBody != null) {
            return fromBody;
        }
        return defaultWaitMillis(attempt);
    }

    static Long retryAfterMillis(HttpHeaders headers, Instant now) {
        if (headers == null) {
            return null;
        }
        String value = headers.getFirst(HttpHeaders.RETRY_AFTER);
        if (value == null || value.isBlank()) {
            return null;
        }
        String text = value.trim();
        try {
            long seconds = Long.parseLong(text);
            if (seconds < 0) {
                return null;
            }
            return seconds > Long.MAX_VALUE / 1000 ? Long.MAX_VALUE : seconds * 1000;
        } catch (NumberFormatException ignored) {
            // Not a number of seconds; try an HTTP date below.
        }
        try {
            Instant at = ZonedDateTime.parse(text, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant();
            return Math.max(0, Duration.between(now, at).toMillis());
        } catch (DateTimeParseException e) {
            return null;
        }
    }

    static Long retryDelayMillis(String body) {
        if (body == null || body.isBlank()) {
            return null;
        }
        JsonNode root;
        try {
            root = JSON.readTree(body);
        } catch (RuntimeException e) {
            return null;
        }
        if (root == null) {
            return null;
        }
        JsonNode error = root.path("error");
        Long direct = parseRetryDelay(error.path("retryDelay"));
        if (direct != null) {
            return direct;
        }
        JsonNode details = error.path("details");
        if (details.isArray()) {
            for (JsonNode detail : details) {
                Long delay = parseRetryDelay(detail.path("retryDelay"));
                if (delay != null) {
                    return delay;
                }
            }
        }
        return null;
    }

    private static Long parseRetryDelay(JsonNode node) {
        if (!node.isString()) {
            return null;
        }
        Matcher matcher = RETRY_DELAY_SECONDS.matcher(node.stringValue());
        if (!matcher.matches()) {
            return null;
        }
        return Math.round(Double.parseDouble(matcher.group(1)) * 1000);
    }

    static long defaultWaitMillis(int attempt) {
        return DEFAULT_WAITS_MS[Math.min(attempt, DEFAULT_WAITS_MS.length) - 1];
    }

    private static boolean isRetryableStatus(int status) {
        return status == 429 || status == 500 || status == 502 || status == 503 || status == 504;
    }

    // Keeps the provider text whole and redacted for the key; HostApplication redacts the question
    // and only then shortens it to one line.
    private String providerErrorLine(int status, String body) {
        String message = providerErrorMessage(body);
        if (message != null && !message.isBlank()) {
            return "HTTP " + status + ": " + redact(message, apiKey);
        }
        String fallback = redact(body == null ? "" : body, apiKey);
        return fallback.isBlank() ? "HTTP " + status : "HTTP " + status + ": " + fallback;
    }

    private static String providerErrorMessage(String body) {
        if (body == null || body.isBlank()) {
            return null;
        }
        try {
            JsonNode root = JSON.readTree(body);
            if (root == null) {
                return null;
            }
            JsonNode message = root.path("error").path("message");
            if (message.isString()) {
                return message.stringValue();
            }
            JsonNode alternate = root.path("message");
            return alternate.isString() ? alternate.stringValue() : null;
        } catch (RuntimeException e) {
            return null;
        }
    }

    static String formatWait(long millis) {
        if (millis >= 1000 && millis % 1000 == 0) {
            return (millis / 1000) + "s";
        }
        return millis + "ms";
    }

    static String redact(String text, String secret) {
        if (text == null) {
            return "";
        }
        if (secret == null || secret.isBlank()) {
            return text;
        }
        return text.replace(secret, "[redacted]");
    }

    // Turns JDK HttpClient and network exception chains into a short reason a user can act on.
    static String describeTransportFailure(Throwable failure) {
        boolean timeout = false;
        boolean refused = false;
        boolean closed = false;
        for (Throwable current = failure; current != null;
                current = current.getCause() == current ? null : current.getCause()) {
            if (current instanceof HttpTimeoutException
                    || current instanceof SocketTimeoutException
                    || current instanceof TimeoutException) {
                timeout = true;
            }
            if (current instanceof ConnectException) {
                refused = true;
            }
            if (current instanceof ClosedChannelException
                    || current instanceof EOFException
                    || (current instanceof IOException && isClosedMessage(current.getMessage()))) {
                closed = true;
            }
        }
        if (timeout) {
            return "connection timed out";
        }
        if (refused) {
            return "connection refused";
        }
        if (closed) {
            return "connection closed";
        }
        return "connection failed";
    }

    private static boolean isClosedMessage(String message) {
        if (message == null) {
            return false;
        }
        String lower = message.toLowerCase(Locale.ROOT);
        return lower.contains("closed")
                || lower.contains("premature eof")
                || lower.contains("eof reached")
                || lower.contains("fixed content-length")
                || lower.contains("subscription cancelled");
    }

    static String redactedRootCause(Throwable failure, String secret) {
        Throwable root = failure;
        while (root.getCause() != null && root.getCause() != root) {
            root = root.getCause();
        }
        String message = root.getMessage() == null ? root.getClass().getName() : root.getMessage();
        return redact(message, secret);
    }

    static String oneLine(String text) {
        if (text == null) {
            return "";
        }
        String collapsed = text.replaceAll("\\s+", " ").trim();
        return collapsed.length() <= ERROR_LINE_LIMIT
                ? collapsed
                : collapsed.substring(0, ERROR_LINE_LIMIT) + "...";
    }

    private static String stripTrailingSlashes(String url) {
        String result = url;
        while (result.endsWith("/")) {
            result = result.substring(0, result.length() - 1);
        }
        return result;
    }
}
