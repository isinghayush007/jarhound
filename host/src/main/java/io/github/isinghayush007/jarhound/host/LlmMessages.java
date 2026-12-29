package io.github.isinghayush007.jarhound.host;

import io.github.isinghayush007.jarhound.common.diagnostics.DiagnosticContext;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/** Prepares one typed question and builds the OpenAI-format messages, fencing attachments with a per-question marker. */
final class LlmMessages {

    record Attachment(String server, String uri, String text, boolean replacesEarlier) {
        Attachment(String server, String uri, String text) {
            this(server, uri, text, false);
        }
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

    /**
     * Resolves the prompt or @resources of a typed line, records the prompt and attachment counts in
     * the diagnostics, and builds the LLM messages. Prompt argument values are added to the given list
     * so the caller can keep them out of logs and errors.
     */
    List<JsonNode> prepare(
            TypedLine.Input input,
            ServerCatalog catalog,
            DiagnosticContext diagnostics,
            List<String> arguments) {
        catalog.beginQuestion();
        try {
            if (input instanceof TypedLine.Question question) {
                List<Attachment> attachments = new ArrayList<>(catalog.questionAttachments(question, diagnostics));
                attachments.addAll(catalog.refreshStaleAttachments(diagnostics));
                return messages(List.of(userTurn(question.text(), attachments)));
            }
            TypedLine.PromptCommand command = (TypedLine.PromptCommand) input;
            ServerCatalog.PromptChoice resolved =
                    catalog.resolvePrompt(command.server(), command.name(), diagnostics);
            diagnostics.add("prompt", resolved.server() + ":" + resolved.prompt().name());
            TypedLine.ArgumentParse parsed =
                    TypedLine.parseArguments(command.argumentText(), resolved.prompt().arguments());
            if (!parsed.ok()) {
                String commandName = "/" + (command.server() == null ? "" : command.server() + ":")
                        + resolved.prompt().name();
                String usage = TypedLine.usage(resolved.prompt(), commandName);
                throw new IllegalStateException(capitalize(parsed.error()) + ". Usage: " + usage);
            }
            arguments.addAll(parsed.values().values());
            List<Turn> turns = new ArrayList<>(catalog.promptTurns(resolved, parsed.values(), diagnostics));
            if (turns.isEmpty()) {
                throw new IllegalStateException(
                        "Prompt \"" + resolved.prompt().name() + "\" returned no messages.");
            }
            List<Attachment> refreshed = catalog.refreshStaleAttachments(diagnostics);
            if (!refreshed.isEmpty()) {
                turns.add(new Turn("user", null, refreshed));
            }
            return messages(turns);
        } catch (RuntimeException e) {
            catalog.discardQuestion();
            throw e;
        }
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
            if (attachment.replacesEarlier()) {
                content.append("The resource \"")
                        .append(attachment.uri())
                        .append("\" changed since it was last attached; this replaces the earlier content.\n");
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

    private static String capitalize(String text) {
        if (text == null || text.isEmpty()) {
            return text;
        }
        return Character.toUpperCase(text.charAt(0)) + text.substring(1);
    }
}
