package io.github.isinghayush007.jarhound.host;

import io.github.isinghayush007.jarhound.common.diagnostics.DiagnosticContext;
import java.util.ArrayList;
import java.util.List;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/** Keeps the chat messages and rolls back a question that gets no usable answer. */
final class Conversation {

    static final String SYSTEM_PROMPT = "You are JarHound, an assistant that helps find and fix "
            + "vulnerable Maven dependencies. Be concise and accurate.";
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final LlmClient client;
    private final String model;
    private final int maxTokensPerQuestion;
    private final List<JsonNode> history = new ArrayList<>();

    Conversation(LlmClient client, String model, int maxTokensPerQuestion) {
        this.client = client;
        this.model = model;
        this.maxTokensPerQuestion = maxTokensPerQuestion;
        history.add(JSON.createObjectNode().put("role", "system").put("content", SYSTEM_PROMPT));
    }

    /**
     * Asks one question and adds the question and raw assistant message to the history only when
     * the answer is usable. Records message counts and token totals in the question's diagnostics.
     */
    String ask(String question, DiagnosticContext diagnostics) {
        diagnostics.add("model", model);
        diagnostics.add("llm-requests", 0);
        diagnostics.add("input-tokens", 0);
        diagnostics.add("output-tokens", 0);
        ObjectNode userMessage = JSON.createObjectNode().put("role", "user").put("content", question);
        List<JsonNode> requestMessages = new ArrayList<>(history);
        requestMessages.add(userMessage);
        diagnostics.add("llm-requests", 1);
        LlmClient.Completion completion = client.complete(requestMessages, diagnostics);
        diagnostics.add("input-tokens", completion.inputTokens());
        diagnostics.add("output-tokens", completion.outputTokens());
        if ("length".equals(completion.finishReason())) {
            throw new LlmException("The answer was cut off by the token limit (max-tokens-per-question: "
                    + maxTokensPerQuestion + ").");
        }
        if (completion.text() == null) {
            throw new LlmException("The LLM returned no answer text.");
        }
        history.add(userMessage);
        history.add(completion.message());
        return completion.text();
    }
}
