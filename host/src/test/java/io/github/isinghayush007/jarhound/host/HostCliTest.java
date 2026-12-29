package io.github.isinghayush007.jarhound.host;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockserver.model.HttpRequest.request;
import static org.mockserver.model.HttpResponse.response;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.IntFunction;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockserver.integration.ClientAndServer;
import org.mockserver.mock.action.ExpectationResponseCallback;
import org.mockserver.model.ConnectionOptions;
import org.mockserver.model.HttpRequest;
import org.mockserver.model.HttpResponse;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Runs the real host application as a child process against MockServer standing in for the LLM.
 * No Gemini key exists yet, so every sample answer here is written by hand from the OpenAI
 * chat-completions format.
 */
class HostCliTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String API_KEY = "test-api-key-123";

    private static ClientAndServer llm;
    private static int llmPort;

    @TempDir
    private Path workDir;

    @BeforeAll
    static void startMockLlm() {
        llm = ClientAndServer.startClientAndServer(0);
        llmPort = llm.getPort();
    }

    @AfterAll
    static void stopMockLlm() {
        llm.stop();
    }

    @BeforeEach
    void resetMockLlm() {
        llm.reset();
    }

    private record Seen(String method, String path, List<String> authorization, String body) {
    }

    private record Result(int exitCode, String stdout, String stderr, String log, long elapsedMs) {
    }

    private static Seen see(HttpRequest request) {
        return new Seen(
                request.getMethod().getValue(),
                request.getPath().getValue(),
                List.copyOf(request.getHeader("Authorization")),
                request.getBodyAsString());
    }

    private static HttpResponse jsonResponse(int status, String body) {
        return response()
                .withStatusCode(status)
                .withHeader("Content-Type", "application/json")
                .withBody(body);
    }

    private static String chatAnswer(String content, long promptTokens, long completionTokens,
            String extraMessageFields) {
        return """
                {"id":"chatcmpl-test","object":"chat.completion","model":"test-model",
                 "choices":[{"index":0,"message":{"role":"assistant","content":"%s"%s},"finish_reason":"stop"}],
                 "usage":{"prompt_tokens":%d,"completion_tokens":%d,"total_tokens":%d}}
                """.formatted(
                content,
                extraMessageFields == null ? "" : "," + extraMessageFields,
                promptTokens,
                completionTokens,
                promptTokens + completionTokens);
    }

    private List<Seen> replyWith(IntFunction<HttpResponse> responses) {
        List<Seen> seen = Collections.synchronizedList(new ArrayList<>());
        AtomicInteger count = new AtomicInteger();
        llm.when(request().withPath("/chat/completions"))
                .respond((ExpectationResponseCallback) request -> {
                    seen.add(see(request));
                    return responses.apply(count.getAndIncrement());
                });
        return seen;
    }

    private Map<String, String> mockProps() {
        return Map.of(
                "jarhound.llm.base-url", "http://localhost:" + llmPort,
                "jarhound.llm.api-key", API_KEY,
                "jarhound.llm.model", "test-model",
                "jarhound.llm.timeout", "5000");
    }

    // Runs the real application in a child JVM from the working folder, so stdout, stderr and
    // jarhound.log are observed exactly as a user sees them.
    private Result run(List<String> args, String stdin, Map<String, String> jvmProperties, Map<String, String> env)
            throws Exception {
        List<String> command = new ArrayList<>();
        command.add(Path.of(System.getProperty("java.home"), "bin", "java").toString());
        jvmProperties.forEach((key, value) -> command.add("-D" + key + "=" + value));
        command.add("-cp");
        command.add(System.getProperty("java.class.path"));
        command.add(HostApplication.class.getName());
        command.addAll(args);

        Path in = workDir.resolve("stdin.txt");
        Path out = workDir.resolve("stdout.txt");
        Path err = workDir.resolve("stderr.txt");
        Files.writeString(in, stdin);

        ProcessBuilder builder = new ProcessBuilder(command);
        builder.directory(workDir.toFile());
        builder.environment().remove("GEMINI_API_KEY");
        for (String key : List.copyOf(builder.environment().keySet())) {
            if (key.startsWith("JARHOUND_")) {
                builder.environment().remove(key);
            }
        }
        builder.environment().putAll(env);
        builder.redirectInput(in.toFile());
        builder.redirectOutput(out.toFile());
        builder.redirectError(err.toFile());

        long start = System.nanoTime();
        Process process = builder.start();
        try {
            if (!process.waitFor(30, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                throw new AssertionError("Host did not finish in 30 seconds");
            }
        } finally {
            if (process.isAlive()) {
                process.destroyForcibly();
            }
        }
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
        Path log = workDir.resolve("jarhound.log");
        return new Result(
                process.exitValue(),
                Files.readString(out),
                Files.readString(err),
                Files.exists(log) ? Files.readString(log) : "",
                elapsedMs);
    }

    private static List<String> diagnosticLines(String log) {
        return log.lines().filter(line -> line.contains(" - diagnostics ")).toList();
    }

    @Test
    void answersOneQuestionAndExitsZero() throws Exception {
        List<Seen> seen = replyWith(n -> jsonResponse(200, chatAnswer("Maven is a build tool.", 10, 4, null)));

        Result result = run(List.of("What is Maven?"), "", mockProps(), Map.of());

        assertThat(result.exitCode()).isZero();
        assertThat(result.stdout()).isEqualTo("Maven is a build tool.\n");
        assertThat(result.stderr()).isEmpty();
        assertThat(seen).hasSize(1);
        Seen request = seen.get(0);
        assertThat(request.method()).isEqualTo("POST");
        assertThat(request.path()).isEqualTo("/chat/completions");
        assertThat(request.authorization()).containsExactly("Bearer " + API_KEY);
        JsonNode body = JSON.readTree(request.body());
        assertThat(body.path("model").stringValue()).isEqualTo("test-model");
        assertThat(body.path("max_tokens").intValue()).isEqualTo(4096);
        JsonNode messages = body.path("messages");
        assertThat(messages.size()).isEqualTo(2);
        assertThat(messages.get(0).path("role").stringValue()).isEqualTo("system");
        assertThat(messages.get(0).path("content").stringValue()).isNotBlank();
        assertThat(messages.get(1).path("role").stringValue()).isEqualTo("user");
        assertThat(messages.get(1).path("content").stringValue()).isEqualTo("What is Maven?");

        List<String> lines = diagnosticLines(result.log());
        assertThat(lines).hasSize(1);
        assertThat(lines.get(0))
                .contains("status=\"Success\"")
                .contains("model=\"test-model\"")
                .contains("llm-requests=\"1\"")
                .contains("input-tokens=\"10\"")
                .contains("output-tokens=\"4\"")
                .contains("downstream-llm-calls=\"1\"")
                .contains("downstream-llm-failures=\"0\"");
        assertThat(lines.get(0)).doesNotContain("What is Maven?").doesNotContain("Maven is a build tool.");
        assertThat(result.log()).doesNotContain(API_KEY);
        assertThat(result.stdout() + result.stderr()).doesNotContain(API_KEY);
    }

    @Test
    void secondQuestionSendsHistoryIncludingRawAssistantMessage() throws Exception {
        String firstAnswer = chatAnswer("First answer.", 11, 3,
                "\"thought_signature\":{\"value\":\"sig-abc\",\"nested\":true}");
        String secondAnswer = chatAnswer("Second answer.", 20, 5, null);
        List<Seen> seen = replyWith(n -> jsonResponse(200, n == 0 ? firstAnswer : secondAnswer));

        Result result = run(List.of(), "First question?\nSecond question?\nexit\n", mockProps(), Map.of());

        assertThat(result.exitCode()).isZero();
        assertThat(result.stdout()).isEqualTo("First answer.\nSecond answer.\n");
        assertThat(result.stderr()).isEmpty();
        assertThat(seen).hasSize(2);
        JsonNode secondRequest = JSON.readTree(seen.get(1).body());
        JsonNode messages = secondRequest.path("messages");
        assertThat(messages.size()).isEqualTo(4);
        assertThat(messages.get(0).path("role").stringValue()).isEqualTo("system");
        assertThat(messages.get(1).path("role").stringValue()).isEqualTo("user");
        assertThat(messages.get(1).path("content").stringValue()).isEqualTo("First question?");
        JsonNode firstAssistant = JSON.readTree(firstAnswer).path("choices").get(0).path("message");
        assertThat(messages.get(2)).isEqualTo(firstAssistant);
        assertThat(messages.get(2).path("thought_signature").path("value").stringValue()).isEqualTo("sig-abc");
        assertThat(messages.get(3).path("role").stringValue()).isEqualTo("user");
        assertThat(messages.get(3).path("content").stringValue()).isEqualTo("Second question?");

        List<String> lines = diagnosticLines(result.log());
        assertThat(lines).hasSize(2);
        assertThat(lines.get(0))
                .contains("status=\"Success\"")
                .contains("input-tokens=\"11\"")
                .contains("output-tokens=\"3\"");
        assertThat(lines.get(1))
                .contains("status=\"Success\"")
                .contains("input-tokens=\"20\"")
                .contains("output-tokens=\"5\"")
                .contains("llm-requests=\"1\"");
    }

    @Test
    void retriesAfter429WithRetryAfterHeaderAndRecordsBothAttempts() throws Exception {
        List<Seen> seen = replyWith(n -> n == 0
                ? jsonResponse(429, "{\"error\":{\"message\":\"Too many requests\"}}").withHeader("Retry-After", "1")
                : jsonResponse(200, chatAnswer("After waiting.", 8, 2, null)));

        Result result = run(List.of("Ask once"), "", mockProps(), Map.of());

        assertThat(result.exitCode()).isZero();
        assertThat(result.stdout()).isEqualTo("After waiting.\n");
        assertThat(result.stderr()).contains("Waiting 1s").contains("HTTP 429");
        assertThat(seen).hasSize(2);
        List<String> lines = diagnosticLines(result.log());
        assertThat(lines).hasSize(1);
        assertThat(lines.get(0))
                .contains("status=\"Success\"")
                .contains("downstream-llm-calls=\"2\"")
                .contains("downstream-llm-failures=\"1\"")
                .contains("downstream-llm-errors=\"HTTP 429\"")
                .contains("llm-requests=\"1\"")
                .contains("input-tokens=\"8\"")
                .contains("output-tokens=\"2\"");
    }

    @Test
    void givesUpAtOnceWhenRetryAfterIsMoreThanAMinute() throws Exception {
        List<Seen> seen = replyWith(n -> jsonResponse(429, "{\"error\":{\"message\":\"Quota used up\"}}")
                .withHeader("Retry-After", "3600"));

        Result result = run(List.of("Ask once"), "", mockProps(), Map.of());

        assertThat(result.exitCode()).isEqualTo(1);
        assertThat(result.stdout()).isEmpty();
        assertThat(result.stderr())
                .contains("Quota used up")
                .contains("3600s")
                .contains("giving up");
        assertThat(seen).hasSize(1);
        assertThat(result.elapsedMs()).isLessThan(10_000);
        List<String> lines = diagnosticLines(result.log());
        assertThat(lines).hasSize(1);
        assertThat(lines.get(0))
                .contains("status=\"Failure\"")
                .contains("downstream-llm-calls=\"1\"")
                .contains("downstream-llm-failures=\"1\"")
                .contains("error=\"LLM request failed: HTTP 429 (provider asked to wait 3600s, giving up)\"");
    }

    @Test
    void doesNotRetry400AndShowsProviderMessageInOneLine() throws Exception {
        List<Seen> seen = replyWith(n -> jsonResponse(400, "{\"error\":{\"message\":\"Invalid model: nope\"}}"));

        Result result = run(List.of("Ask once"), "", mockProps(), Map.of());

        assertThat(result.exitCode()).isEqualTo(1);
        assertThat(result.stdout()).isEmpty();
        assertThat(result.stderr().lines().toList()).hasSize(1);
        assertThat(result.stderr()).contains("HTTP 400").contains("Invalid model: nope");
        assertThat(seen).hasSize(1);
        assertThat(diagnosticLines(result.log()).get(0))
                .contains("status=\"Failure\"")
                .contains("downstream-llm-calls=\"1\"")
                .contains("downstream-llm-failures=\"1\"")
                .contains("llm-requests=\"1\"")
                .contains("input-tokens=\"0\"")
                .contains("output-tokens=\"0\"");
    }

    @Test
    void failsAfterThree503AndExitsOne() throws Exception {
        List<Seen> seen = replyWith(n -> jsonResponse(503, "{\"error\":{\"message\":\"Service unavailable\"}}"));

        Result result = run(List.of("Ask once"), "", mockProps(), Map.of());

        assertThat(result.exitCode()).isEqualTo(1);
        assertThat(result.stdout()).isEmpty();
        assertThat(result.stderr())
                .contains("Waiting 1s")
                .contains("Waiting 2s")
                .contains("failed after 3 attempts")
                .contains("Service unavailable");
        assertThat(seen).hasSize(3);
        assertThat(diagnosticLines(result.log()).get(0))
                .contains("status=\"Failure\"")
                .contains("downstream-llm-calls=\"3\"")
                .contains("downstream-llm-failures=\"3\"")
                .contains("downstream-llm-errors=\"HTTP 503\"")
                .contains("llm-requests=\"1\"");
    }

    @Test
    void nextQuestionWorksAfterThree503InARunningSession() throws Exception {
        List<Seen> seen = replyWith(n -> n < 3
                ? jsonResponse(503, "{\"error\":{\"message\":\"Service unavailable\"}}").withHeader("Retry-After", "0")
                : jsonResponse(200, chatAnswer("Second answer.", 9, 3, null)));

        Result result = run(List.of(), "First question?\nSecond question?\nexit\n", mockProps(), Map.of());

        assertThat(result.exitCode()).isZero();
        assertThat(result.stdout()).isEqualTo("Second answer.\n");
        assertThat(result.stderr()).contains("failed after 3 attempts");
        assertThat(seen).hasSize(4);
        JsonNode retryRequest = JSON.readTree(seen.get(3).body());
        JsonNode messages = retryRequest.path("messages");
        assertThat(messages.size()).isEqualTo(2);
        assertThat(messages.get(1).path("content").stringValue()).isEqualTo("Second question?");
        List<String> lines = diagnosticLines(result.log());
        assertThat(lines).hasSize(2);
        assertThat(lines.get(0))
                .contains("status=\"Failure\"")
                .contains("downstream-llm-calls=\"3\"")
                .contains("downstream-llm-failures=\"3\"");
        assertThat(lines.get(1))
                .contains("status=\"Success\"")
                .contains("downstream-llm-calls=\"1\"")
                .contains("downstream-llm-failures=\"0\"");
    }

    @Test
    void retriesWhenConnectionIsCutInTheMiddleOfTheAnswer() throws Exception {
        HttpResponse cut = response()
                .withStatusCode(200)
                .withHeader("Content-Type", "application/json")
                .withBody("{\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":\"partial ans")
                .withConnectionOptions(ConnectionOptions.connectionOptions()
                        .withContentLengthHeaderOverride(500)
                        .withCloseSocket(true));
        List<Seen> seen = replyWith(n -> n == 0
                ? cut
                : jsonResponse(200, chatAnswer("Full answer.", 5, 2, null)));

        Result result = run(List.of("Ask once"), "", mockProps(), Map.of());

        assertThat(result.exitCode()).isZero();
        assertThat(result.stdout()).isEqualTo("Full answer.\n");
        assertThat(result.stdout()).doesNotContain("partial ans");
        assertThat(result.stderr()).contains("Waiting 1s").contains("connection closed");
        assertThat(seen).hasSize(2);
        assertThat(diagnosticLines(result.log()).get(0))
                .contains("status=\"Success\"")
                .contains("downstream-llm-calls=\"2\"")
                .contains("downstream-llm-failures=\"1\"")
                .contains("input-tokens=\"5\"")
                .contains("output-tokens=\"2\"");
    }

    @Test
    void reports200WithTextThatIsNotJson() throws Exception {
        List<Seen> seen = replyWith(n -> jsonResponse(200, "this is not json"));

        Result result = run(List.of("Ask once"), "", mockProps(), Map.of());

        assertThat(result.exitCode()).isEqualTo(1);
        assertThat(result.stdout()).isEmpty();
        assertThat(result.stderr()).contains("not valid JSON");
        assertThat(seen).hasSize(1);
        assertThat(diagnosticLines(result.log()).get(0))
                .contains("status=\"Failure\"")
                .contains("downstream-llm-calls=\"1\"")
                .contains("downstream-llm-failures=\"1\"")
                .contains("downstream-llm-errors=\"Invalid JSON response\"");
    }

    @Test
    void reportsAnswerWithoutChoices() throws Exception {
        List<Seen> seen = replyWith(n -> jsonResponse(200, "{\"id\":\"chatcmpl-test\",\"usage\":{}}"));

        Result result = run(List.of("Ask once"), "", mockProps(), Map.of());

        assertThat(result.exitCode()).isEqualTo(1);
        assertThat(result.stdout()).isEmpty();
        assertThat(result.stderr()).contains("no choices");
        assertThat(seen).hasSize(1);
        assertThat(diagnosticLines(result.log()).get(0))
                .contains("status=\"Failure\"")
                .contains("downstream-llm-calls=\"1\"")
                .contains("downstream-llm-failures=\"1\"")
                .contains("downstream-llm-errors=\"No choices in response\"");
    }

    @Test
    void reportsAnswerWithoutTextInsteadOfBlankLine() throws Exception {
        List<Seen> seen = replyWith(n -> jsonResponse(200, """
                {"id":"chatcmpl-test","choices":[{"index":0,"message":{"role":"assistant","content":""},"finish_reason":"stop"}],
                 "usage":{"prompt_tokens":3,"completion_tokens":0}}
                """));

        Result result = run(List.of("Ask once"), "", mockProps(), Map.of());

        assertThat(result.exitCode()).isEqualTo(1);
        assertThat(result.stdout()).isEmpty();
        assertThat(result.stderr()).contains("no answer text");
        assertThat(seen).hasSize(1);
        assertThat(diagnosticLines(result.log()).get(0))
                .contains("status=\"Failure\"")
                .contains("downstream-llm-failures=\"1\"")
                .contains("downstream-llm-errors=\"No answer text\"")
                .contains("input-tokens=\"3\"")
                .contains("output-tokens=\"0\"");
    }

    @Test
    void lengthCutOffRollsBackAndNextQuestionWorks() throws Exception {
        String cutOff = """
                {"id":"chatcmpl-test","choices":[{"index":0,"message":{"role":"assistant","content":"Partial answer."},"finish_reason":"length"}],
                 "usage":{"prompt_tokens":10,"completion_tokens":5}}
                """;
        String good = chatAnswer("Good answer.", 20, 2, null);
        List<Seen> seen = replyWith(n -> jsonResponse(200, n == 0 ? cutOff : good));

        Result result = run(List.of(), "First question?\nSecond question?\nexit\n", mockProps(), Map.of());

        assertThat(result.exitCode()).isZero();
        assertThat(result.stdout()).isEqualTo("Good answer.\n");
        assertThat(result.stderr()).contains("cut off by the token limit");
        assertThat(seen).hasSize(2);
        JsonNode secondRequest = JSON.readTree(seen.get(1).body());
        assertThat(secondRequest.path("messages").size()).isEqualTo(2);
        assertThat(secondRequest.path("messages").get(1).path("content").stringValue()).isEqualTo("Second question?");
        List<String> lines = diagnosticLines(result.log());
        assertThat(lines).hasSize(2);
        assertThat(lines.get(0))
                .contains("status=\"Failure\"")
                .contains("downstream-llm-failures=\"1\"")
                .contains("downstream-llm-errors=\"Answer cut off by token limit\"")
                .contains("input-tokens=\"10\"")
                .contains("output-tokens=\"5\"");
        assertThat(lines.get(1))
                .contains("status=\"Success\"")
                .contains("input-tokens=\"20\"")
                .contains("output-tokens=\"2\"");
    }

    @Test
    void neverShowsTheKeyOrQuestionWhenProviderRepeatsThem() throws Exception {
        String key = "very-secret-key-abc123";
        String question = "Explain secret project details";
        Map<String, String> props = Map.of(
                "jarhound.llm.base-url", "http://localhost:" + llmPort,
                "jarhound.llm.model", "test-model",
                "jarhound.llm.timeout", "5000");
        replyWith(n -> jsonResponse(400,
                "{\"error\":{\"message\":\"Invalid API key " + key + " for request "
                        + question + "; request rejected\"}}"));

        Result result = run(List.of(question), "", props, Map.of("GEMINI_API_KEY", key));

        assertThat(result.exitCode()).isEqualTo(1);
        assertThat(result.stdout()).doesNotContain(key).doesNotContain(question);
        assertThat(result.stderr())
                .doesNotContain(key)
                .doesNotContain(question)
                .contains("[redacted]")
                .contains("[question]")
                .contains("request rejected");
        assertThat(result.log()).doesNotContain(key).doesNotContain(question);
        assertThat(diagnosticLines(result.log())).hasSize(1);
    }

    @Test
    void redactsALongEchoedQuestionBeforeTruncation() throws Exception {
        String question = "SECRET-PROJECT-" + "x".repeat(240);
        replyWith(n -> jsonResponse(400,
                "{\"error\":{\"message\":\"Bad request for " + question + " was rejected\"}}"));

        Result result = run(List.of(question), "", mockProps(), Map.of());

        assertThat(result.exitCode()).isEqualTo(1);
        assertThat(result.stdout()).isEmpty();
        assertThat(result.stderr())
                .doesNotContain("SECRET-PROJECT-")
                .contains("[question]")
                .contains("was rejected");
        assertThat(result.log()).doesNotContain("SECRET-PROJECT-");
        assertThat(diagnosticLines(result.log())).hasSize(1);
    }

    @Test
    void interactiveSessionWithNoAnswerExitsOneAndKeepsShortQuestionTextIntact() throws Exception {
        replyWith(n -> jsonResponse(400,
                "{\"error\":{\"message\":\"Invalid request: question q is not supported\"}}"));

        Result result = run(List.of(), "q\nexit\n", mockProps(), Map.of());

        assertThat(result.exitCode()).isEqualTo(1);
        assertThat(result.stdout()).isEmpty();
        assertThat(result.stderr())
                .contains("Invalid request: question q is not supported")
                .doesNotContain("[question]");
        List<String> lines = diagnosticLines(result.log());
        assertThat(lines).hasSize(1);
        assertThat(lines.get(0))
                .contains("status=\"Failure\"")
                .contains("error=\"LLM request failed: HTTP 400\"");
    }

    @Test
    void exitsOneWithoutARequestWhenThereIsNoKeyForANonLocalAddress() throws Exception {
        Result result = run(List.of("Ask once"), "", Map.of(), Map.of());

        assertThat(result.exitCode()).isEqualTo(1);
        assertThat(result.stdout()).isEmpty();
        assertThat(result.stderr().lines().toList()).hasSize(1);
        assertThat(result.stderr()).contains("GEMINI_API_KEY");
        assertThat(result.elapsedMs()).isLessThan(10_000);
        assertThat(diagnosticLines(result.log())).isEmpty();
    }

    @Test
    void localhostNeedsNoKeyAndCanBeConfiguredWithEnvironmentVariables() throws Exception {
        List<Seen> seen = replyWith(n -> jsonResponse(200, chatAnswer("Local answer.", 6, 2, null)));
        Map<String, String> env = Map.of(
                "JARHOUND_LLM_BASE_URL", "http://localhost:" + llmPort,
                "JARHOUND_LLM_MODEL", "ollama-model",
                "JARHOUND_LLM_TIMEOUT", "5000");

        Result result = run(List.of("Ask the local model"), "", Map.of(), env);

        assertThat(result.exitCode()).isZero();
        assertThat(result.stdout()).isEqualTo("Local answer.\n");
        assertThat(seen).hasSize(1);
        assertThat(seen.get(0).authorization()).isEmpty();
        JsonNode body = JSON.readTree(seen.get(0).body());
        assertThat(body.path("model").stringValue()).isEqualTo("ollama-model");
        assertThat(body.path("messages").get(1).path("content").stringValue()).isEqualTo("Ask the local model");
    }
}
