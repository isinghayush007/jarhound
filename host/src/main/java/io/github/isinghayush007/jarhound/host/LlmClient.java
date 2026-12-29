package io.github.isinghayush007.jarhound.host;

import io.github.isinghayush007.jarhound.common.diagnostics.DiagnosticContext;
import io.github.isinghayush007.jarhound.common.diagnostics.DownstreamCall;
import io.github.isinghayush007.jarhound.common.diagnostics.RestClientInterceptor;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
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
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final RestClient restClient;
    private final String endpoint;
    private final String model;
    private final long timeoutMs;
    private final String apiKey;
    private final Terminal terminal;

    LlmClient(HostConfig config, Terminal terminal) {
        HostConfig.Llm llm = config.llm();
        this.apiKey = llm.apiKey() == null ? "" : llm.apiKey();
        this.model = llm.model();
        this.timeoutMs = llm.timeout();
        this.terminal = terminal;
        this.endpoint = stripTrailingSlashes(llm.baseUrl()) + "/chat/completions";

        HttpClient httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofMillis(timeoutMs))
                .build();
        JdkClientHttpRequestFactory requestFactory = new JdkClientHttpRequestFactory(httpClient);
        requestFactory.setReadTimeout(Duration.ofMillis(timeoutMs));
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
     * connection failures up to {@link #MAX_ATTEMPTS} attempts. A read timeout is not retried.
     * Returns the raw assistant message unchanged and marks the downstream call failed when the
     * body is unusable.
     */
    Completion complete(List<JsonNode> messages, JsonNode tools, DiagnosticContext diagnostics) {
        String requestBody = requestBody(messages, tools);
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
                    if (Thread.currentThread().isInterrupted()) {
                        throw new LlmException("Stopped.");
                    }
                    if (LlmErrors.isReadTimeout(e)) {
                        throw new LlmException(
                                "LLM request timed out after " + RetryWait.formatWait(timeoutMs) + ".");
                    }
                    transportError = LlmErrors.describeTransportFailure(e);
                } catch (RestClientException e) {
                    if (Thread.currentThread().isInterrupted()) {
                        throw new LlmException("Stopped.");
                    }
                    throw new LlmException(
                            "LLM request failed: " + LlmErrors.redactedRootCause(e, apiKey),
                            "LLM request failed");
                }
                if (Thread.currentThread().isInterrupted()) {
                    throw new LlmException("Stopped.");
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
                waitBeforeRetry(RetryWait.defaultWaitMillis(attempt), transportError);
                continue;
            }

            int status = response.status();
            String providerLine = providerErrorLine(status, response.body());
            if (!isRetryableStatus(status)) {
                throw new LlmException(
                        "LLM request failed: " + providerLine,
                        "LLM request failed: HTTP " + status);
            }
            long waitMs = RetryWait.waitMillis(response.headers(), response.body(), attempt, Instant.now());
            if (waitMs > RetryWait.MAX_WAIT_MS) {
                throw new LlmException(
                        "LLM request failed: " + providerLine
                                + " (provider asked to wait " + RetryWait.formatWait(waitMs) + ", giving up)",
                        "LLM request failed: HTTP " + status + " (provider asked to wait "
                                + RetryWait.formatWait(waitMs) + ", giving up)");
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
        JsonNode totalTokens = usage.path("total_tokens");
        // Gemini's completion_tokens leaves out thinking tokens, but total_tokens includes them.
        long outputTokens = totalTokens.isNumber()
                ? Math.max(0, totalTokens.longValue(0) - inputTokens)
                : usage.path("completion_tokens").longValue(0);
        JsonNode content = message.path("content");
        String text = content.isString() && !content.stringValue().isBlank() ? content.stringValue() : null;
        JsonNode toolCalls = message.path("tool_calls");
        boolean hasToolCalls = toolCalls.isArray() && !toolCalls.isEmpty();
        if ("length".equals(finishReason)) {
            call.fail("Answer cut off by token limit");
        } else if (text == null && !hasToolCalls) {
            call.fail("No answer text");
        }
        return new Completion(message, text, finishReason, inputTokens, outputTokens);
    }

    private String requestBody(List<JsonNode> messages, JsonNode tools) {
        ObjectNode request = JSON.createObjectNode();
        request.put("model", model);
        ArrayNode array = request.putArray("messages");
        messages.forEach(array::add);
        if (tools != null && tools.isArray() && !tools.isEmpty()) {
            request.set("tools", tools);
        }
        return JSON.writeValueAsString(request);
    }

    // Waits before the next attempt, telling the user on stderr when there is a real wait.
    private void waitBeforeRetry(long waitMs, String reason) {
        if (waitMs <= 0) {
            return;
        }
        if (Thread.interrupted()) {
            throw new LlmException("Interrupted while waiting to retry.");
        }
        terminal.status("Waiting " + RetryWait.formatWait(waitMs) + " before retrying: " + reason);
        try {
            Thread.sleep(waitMs);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new LlmException("Interrupted while waiting to retry.");
        }
    }

    // Keeps provider text whole and redacted for the key; HostApplication redacts the question and
    // only then shortens it to one line. Unknown error shapes show only the status.
    private String providerErrorLine(int status, String body) {
        String message = LlmErrors.providerMessage(body);
        if (message == null || message.isBlank()) {
            return "HTTP " + status;
        }
        return "HTTP " + status + ": " + LlmErrors.redact(message, apiKey);
    }

    private static boolean isRetryableStatus(int status) {
        return status == 429 || status == 500 || status == 502 || status == 503 || status == 504;
    }

    private static String stripTrailingSlashes(String url) {
        String result = url;
        while (result.endsWith("/")) {
            result = result.substring(0, result.length() - 1);
        }
        return result;
    }
}
