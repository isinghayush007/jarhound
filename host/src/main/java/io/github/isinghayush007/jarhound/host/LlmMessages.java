package io.github.isinghayush007.jarhound.host;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/** Builds the OpenAI-format messages for one question, with attachments fenced by a per-question marker. */
final class LlmMessages {

    record Attachment(String server, String uri, String text) {
    }

    record Turn(String role, String text, List<Attachment> attachments) {
    }

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final Supplier<String> markers;

    LlmMessages() {
        this(() -> UUID.randomUUID().toString().replace("-", ""));
    }

    LlmMessages(Supplier<String> markers) {
        this.markers = markers;
    }

    Turn userTurn(String text, List<Attachment> attachments) {
        return new Turn("user", text, attachments);
    }

    List<JsonNode> messages(List<Turn> turns) {
        String marker = markers.get();
        List<JsonNode> built = new ArrayList<>(turns.size());
        for (Turn turn : turns) {
            built.add(message(turn, marker));
        }
        return built;
    }

    private static JsonNode message(Turn turn, String marker) {
        StringBuilder content = new StringBuilder();
        if (turn.text() != null) {
            content.append(turn.text());
        }
        for (Attachment attachment : turn.attachments()) {
            if (content.length() > 0) {
                content.append("\n\n");
            }
            content.append(block(attachment, marker));
        }
        ObjectNode node = JSON.createObjectNode();
        node.put("role", turn.role());
        node.put("content", content.toString());
        return node;
    }

    private static String block(Attachment attachment, String marker) {
        return "[jarhound data " + marker
                + " server=" + quote(attachment.server())
                + " uri=" + quote(attachment.uri()) + "]\n"
                + attachment.text()
                + "\n[jarhound end " + marker + "]";
    }

    private static String quote(String value) {
        return JSON.writeValueAsString(value == null ? "" : value);
    }
}
