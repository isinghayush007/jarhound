package io.github.isinghayush007.jarhound.host;

import io.github.isinghayush007.jarhound.common.diagnostics.DiagnosticContext;
import io.modelcontextprotocol.modern.McpException;
import io.modelcontextprotocol.modern.McpSchema.AudioContent;
import io.modelcontextprotocol.modern.McpSchema.BlobResourceContents;
import io.modelcontextprotocol.modern.McpSchema.Content;
import io.modelcontextprotocol.modern.McpSchema.EmbeddedResource;
import io.modelcontextprotocol.modern.McpSchema.GetPromptResult;
import io.modelcontextprotocol.modern.McpSchema.ImageContent;
import io.modelcontextprotocol.modern.McpSchema.ListPromptsResult;
import io.modelcontextprotocol.modern.McpSchema.ListResourceTemplatesResult;
import io.modelcontextprotocol.modern.McpSchema.ListResourcesResult;
import io.modelcontextprotocol.modern.McpSchema.Prompt;
import io.modelcontextprotocol.modern.McpSchema.PromptMessage;
import io.modelcontextprotocol.modern.McpSchema.ReadResourceResult;
import io.modelcontextprotocol.modern.McpSchema.Resource;
import io.modelcontextprotocol.modern.McpSchema.ResourceContents;
import io.modelcontextprotocol.modern.McpSchema.ResourceLink;
import io.modelcontextprotocol.modern.McpSchema.ResourceTemplate;
import io.modelcontextprotocol.modern.McpSchema.Role;
import io.modelcontextprotocol.modern.McpSchema.TextContent;
import io.modelcontextprotocol.modern.McpSchema.TextResourceContents;
import io.modelcontextprotocol.modern.client.McpTimeoutException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/** Reads prompts, resources and templates from the connected servers, lazily and page by page. */
final class ServerCatalog {

    static final int MAX_ATTACHMENTS = 10;

    record PromptChoice(String server, Prompt prompt) {
    }

    record ResourceChoice(String server, Resource resource) {
    }

    record TemplateChoice(String server, ResourceTemplate template) {
    }

    record ResolvedResource(String server, String uri) {
    }

    private record CursorPage<T>(List<T> items, String nextCursor) {
    }

    private static final int HELP_DESCRIPTION_LIMIT = 100;

    private final ServerConnections connections;
    private List<PromptChoice> prompts;
    private List<ResourceChoice> resources;
    private List<TemplateChoice> templates;

    ServerCatalog(ServerConnections connections) {
        this.connections = connections;
    }

    List<PromptChoice> prompts(DiagnosticContext diagnostics) {
        if (prompts == null) {
            List<PromptChoice> loaded = new ArrayList<>();
            for (ServerConnections.ServerInfo server : connections.servers()) {
                if (server.prompts()) {
                    loaded.addAll(listAll(server, cursor -> {
                                ListPromptsResult page = connections.listPrompts(server.name(), cursor, diagnostics);
                                return new CursorPage<>(
                                        page.prompts() == null ? List.of() : page.prompts(), page.nextCursor());
                            }).stream()
                            .map(prompt -> new PromptChoice(server.name(), prompt))
                            .toList());
                }
            }
            prompts = List.copyOf(loaded);
        }
        return prompts;
    }

    List<ResourceChoice> resources(DiagnosticContext diagnostics) {
        if (resources == null) {
            List<ResourceChoice> loaded = new ArrayList<>();
            for (ServerConnections.ServerInfo server : connections.servers()) {
                if (server.resources()) {
                    loaded.addAll(listAll(server, cursor -> {
                                ListResourcesResult page = connections.listResources(server.name(), cursor, diagnostics);
                                return new CursorPage<>(
                                        page.resources() == null ? List.of() : page.resources(), page.nextCursor());
                            }).stream()
                            .map(resource -> new ResourceChoice(server.name(), resource))
                            .toList());
                }
            }
            resources = List.copyOf(loaded);
        }
        return resources;
    }

    List<TemplateChoice> templates(DiagnosticContext diagnostics) {
        if (templates == null) {
            List<TemplateChoice> loaded = new ArrayList<>();
            for (ServerConnections.ServerInfo server : connections.servers()) {
                if (server.resources()) {
                    loaded.addAll(listAll(server, cursor -> {
                                ListResourceTemplatesResult page =
                                        connections.listResourceTemplates(server.name(), cursor, diagnostics);
                                return new CursorPage<>(
                                        page.resourceTemplates() == null ? List.of() : page.resourceTemplates(),
                                        page.nextCursor());
                            }).stream()
                            .map(template -> new TemplateChoice(server.name(), template))
                            .toList());
                }
            }
            templates = List.copyOf(loaded);
        }
        return templates;
    }

    private <T> List<T> listAll(
            ServerConnections.ServerInfo server, Function<String, CursorPage<T>> fetch) {
        List<T> loaded = new ArrayList<>();
        String cursor = null;
        Set<String> seenCursors = new HashSet<>();
        do {
            CursorPage<T> page = fetch.apply(cursor);
            if (page.items() != null) {
                loaded.addAll(page.items());
            }
            cursor = nextCursor(cursor, page.nextCursor(), seenCursors, server.name());
        } while (cursor != null);
        return loaded;
    }

    private static String nextCursor(String current, String next, Set<String> seen, String server) {
        if (next == null || next.isBlank()) {
            return null;
        }
        if (next.equals(current) || !seen.add(next)) {
            throw new IllegalStateException("Server \"" + server + "\" repeated listing cursor \"" + next + "\".");
        }
        return next;
    }

    /** Finds the prompt a /name or /server:name command names, or explains the choices. */
    PromptChoice resolvePrompt(String serverHint, String name, DiagnosticContext diagnostics) {
        List<PromptChoice> all = prompts(diagnostics);
        if (serverHint != null) {
            ServerConnections.ServerInfo info = connections.servers().stream()
                    .filter(server -> server.name().equals(serverHint))
                    .findFirst()
                    .orElse(null);
            if (info == null) {
                throw new IllegalStateException(unknownServerMessage(serverHint));
            }
            if (!info.prompts()) {
                throw new IllegalStateException("Server \"" + serverHint + "\" offers no prompts. "
                        + availablePrompts(all));
            }
            return all.stream()
                    .filter(choice -> choice.server().equals(serverHint) && choice.prompt().name().equals(name))
                    .findFirst()
                    .orElseThrow(() -> new IllegalStateException(
                            "Unknown prompt \"" + name + "\" on server \"" + serverHint + "\". "
                                    + availablePrompts(all)));
        }
        List<PromptChoice> matches = all.stream()
                .filter(choice -> choice.prompt().name().equals(name))
                .toList();
        if (matches.isEmpty()) {
            throw new IllegalStateException(
                    "Unknown prompt \"" + name + "\". " + availablePrompts(all));
        }
        if (matches.size() > 1) {
            String choices = matches.stream()
                    .map(choice -> "/" + choice.server() + ":" + choice.prompt().name())
                    .collect(Collectors.joining(", "));
            throw new IllegalStateException("Prompt \"" + name + "\" exists on more than one server: " + choices
                    + ". Use /server:" + name + ".");
        }
        return matches.get(0);
    }

    private static String availablePrompts(List<PromptChoice> choices) {
        if (choices.isEmpty()) {
            return "No prompts are available.";
        }
        return "Available prompts: "
                + choices.stream()
                        .map(choice -> "/" + choice.prompt().name() + " (" + choice.server() + ")")
                        .collect(Collectors.joining(", "));
    }

    String unknownServerMessage(String server) {
        List<String> names = connections.servers().stream()
                .map(ServerConnections.ServerInfo::name)
                .toList();
        return "Unknown server \"" + server + "\". Known servers: " + (names.isEmpty() ? "(none)" : String.join(", ", names));
    }

    /**
     * Gets the prompt and turns its messages into LLM messages with their roles. Resource links are read
     * from the same server and embedded resources are used as they are; both count as attachments.
     */
    List<LlmMessages.Turn> promptTurns(
            PromptChoice resolved, Map<String, String> arguments, DiagnosticContext diagnostics) {
        GetPromptResult result =
                connections.getPrompt(resolved.server(), resolved.prompt().name(), arguments, diagnostics);
        List<PromptMessage> messages = result.messages() == null ? List.of() : result.messages();
        long attachmentMessages = messages.stream()
                .filter(message -> message.content() instanceof ResourceLink
                        || message.content() instanceof EmbeddedResource)
                .count();
        checkAttachmentCount("a prompt", (int) attachmentMessages);
        List<LlmMessages.Turn> turns = new ArrayList<>();
        int attachments = 0;
        for (PromptMessage message : messages) {
            String role = message.role() == Role.ASSISTANT ? "assistant" : "user";
            Content content = message.content();
            if (content instanceof TextContent text) {
                turns.add(new LlmMessages.Turn(role, text.text() == null ? "" : text.text(), List.of()));
            } else if (content instanceof ImageContent) {
                turns.add(new LlmMessages.Turn(role, "[image left out]", List.of()));
            } else if (content instanceof AudioContent) {
                turns.add(new LlmMessages.Turn(role, "[audio left out]", List.of()));
            } else if (content instanceof EmbeddedResource embedded) {
                List<LlmMessages.Attachment> links = attachmentsFrom(resolved.server(), embedded.resource());
                checkAttachmentCount("a prompt", attachments + links.size());
                attachments += links.size();
                diagnostics.add("attachments", attachments);
                turns.add(new LlmMessages.Turn(role, null, links));
            } else if (content instanceof ResourceLink link) {
                ReadResourceResult read = readResource(resolved.server(), link.uri(), diagnostics);
                List<LlmMessages.Attachment> links =
                        attachmentsFrom(resolved.server(), read.contents(), link.uri());
                checkAttachmentCount("a prompt", attachments + links.size());
                attachments += links.size();
                diagnostics.add("attachments", attachments);
                turns.add(new LlmMessages.Turn(role, null, links));
            } else {
                turns.add(new LlmMessages.Turn(role, "[content left out]", List.of()));
            }
        }
        return turns;
    }

    /** Resolves the @resource references of a question and reads each unique resource once. */
    List<LlmMessages.Attachment> questionAttachments(
            TypedLine.Question question, DiagnosticContext diagnostics) {
        Map<String, ResolvedResource> unique = new LinkedHashMap<>();
        for (TypedLine.ResourceRef reference : question.resources()) {
            ResolvedResource resolved = resolveResource(reference, diagnostics);
            unique.putIfAbsent(resolved.server() + "\u0000" + resolved.uri(), resolved);
        }
        checkAttachmentCount("a question", unique.size());
        List<LlmMessages.Attachment> attachments = new ArrayList<>();
        for (ResolvedResource resolved : unique.values()) {
            ReadResourceResult read = readResource(resolved.server(), resolved.uri(), diagnostics);
            List<LlmMessages.Attachment> readAttachments =
                    attachmentsFrom(resolved.server(), read.contents(), resolved.uri());
            checkAttachmentCount("a question", attachments.size() + readAttachments.size());
            attachments.addAll(readAttachments);
            diagnostics.add("attachments", attachments.size());
        }
        return attachments;
    }

    private static void checkAttachmentCount(String subject, int count) {
        if (count > MAX_ATTACHMENTS) {
            throw new IllegalStateException("Too many attachments: " + subject + " can have at most "
                    + MAX_ATTACHMENTS + ", but this one has " + count + ".");
        }
    }

    // Names the resource and server when a read fails so one line says which attachment went wrong.
    private ReadResourceResult readResource(String server, String uri, DiagnosticContext diagnostics) {
        try {
            return connections.readResource(server, uri, diagnostics);
        } catch (RuntimeException e) {
            throw new IllegalStateException(
                    "Could not read " + uri + " from server " + server + ": " + readFailureReason(e), e);
        }
    }

    private static String readFailureReason(RuntimeException e) {
        if (e instanceof McpTimeoutException timeout) {
            return "timed out after " + RetryWait.formatWait(timeout.timeout().toMillis());
        }
        if (e instanceof McpException mcp && mcp.getMessage() != null && !mcp.getMessage().isBlank()) {
            return LlmErrors.oneLine(mcp.getMessage());
        }
        return LlmErrors.oneLine(LlmErrors.redactedRootCause(e, null));
    }

    // Finds the server through its listed resources and templates unless the @server:uri form gives it.
    private ResolvedResource resolveResource(TypedLine.ResourceRef reference, DiagnosticContext diagnostics) {
        List<ServerConnections.ServerInfo> servers = connections.servers();
        String uri = reference.uri();
        if (reference.server() != null) {
            ServerConnections.ServerInfo info = servers.stream()
                    .filter(server -> server.name().equals(reference.server()))
                    .findFirst()
                    .orElse(null);
            if (info != null) {
                if (!info.resources()) {
                    throw new IllegalStateException("Server \"" + reference.server() + "\" offers no resources.");
                }
                return new ResolvedResource(info.name(), uri);
            }
            if (uri.contains("://")) {
                throw new IllegalStateException(unknownServerMessage(reference.server()));
            }
            uri = reference.raw();
        }
        Set<String> matches = new LinkedHashSet<>();
        for (ResourceChoice choice : resources(diagnostics)) {
            if (choice.resource().uri().equals(uri)) {
                matches.add(choice.server());
            }
        }
        for (TemplateChoice choice : templates(diagnostics)) {
            if (matchesTemplate(choice.template().uriTemplate(), uri)) {
                matches.add(choice.server());
            }
        }
        if (matches.isEmpty()) {
            throw new IllegalStateException("No server offers resource \"" + uri + "\".");
        }
        if (matches.size() > 1) {
            throw new IllegalStateException("Resource \"" + uri + "\" is on more than one server: "
                    + String.join(", ", matches) + ". Use @server:" + uri + " or a more specific @server:uri.");
        }
        return new ResolvedResource(matches.iterator().next(), uri);
    }

    // Matches an RFC 6570 template in its simple {name} form, with each variable covering one path segment.
    static boolean matchesTemplate(String template, String uri) {
        String regex = Arrays.stream(template.split("\\{\\w+}", -1))
                .map(Pattern::quote)
                .collect(Collectors.joining("[^/?#]+"));
        return Pattern.compile("^" + regex + "$").matcher(uri).matches();
    }

    private static List<LlmMessages.Attachment> attachmentsFrom(String server, ResourceContents contents) {
        return attachmentsFrom(server, List.of(contents), contents.uri());
    }

    private static List<LlmMessages.Attachment> attachmentsFrom(
            String server, List<ResourceContents> contents, String fallbackUri) {
        if (contents == null || contents.isEmpty()) {
            return List.of(new LlmMessages.Attachment(server, fallbackUri == null ? "" : fallbackUri, ""));
        }
        return contents.stream()
                .map(item -> attachmentFrom(server, item, fallbackUri))
                .toList();
    }

    private static LlmMessages.Attachment attachmentFrom(String server, ResourceContents item, String fallbackUri) {
        String uri = item.uri() == null || item.uri().isBlank() ? fallbackUri : item.uri();
        if (uri == null || uri.isBlank()) {
            uri = "(embedded)";
        }
        String body;
        if (item instanceof TextResourceContents text) {
            body = ToolCalls.limitText(text.text() == null ? "" : text.text());
        } else if (item instanceof BlobResourceContents blob) {
            String mimeType = blob.mimeType() == null || blob.mimeType().isBlank()
                    ? "application/octet-stream"
                    : blob.mimeType();
            String data = blob.blob() == null ? "" : blob.blob();
            body = "[binary content left out: " + mimeType + ", "
                    + String.format(Locale.ROOT, "%,d", decodedBytes(data)) + " bytes]";
        } else {
            body = "[resource content left out]";
        }
        return new LlmMessages.Attachment(server, uri, body);
    }

    private static long decodedBytes(String base64) {
        int length = base64.length();
        int padding = 0;
        if (length > 0 && base64.charAt(length - 1) == '=') {
            padding++;
        }
        if (length > 1 && base64.charAt(length - 2) == '=') {
            padding++;
        }
        return Math.max(0, (long) length * 3 / 4 - padding);
    }

    /** Builds the short /help text listing every server's prompts, resources and templates. */
    String help(DiagnosticContext diagnostics) {
        List<PromptChoice> promptChoices = prompts(diagnostics);
        List<ResourceChoice> resourceChoices = resources(diagnostics);
        List<TemplateChoice> templateChoices = templates(diagnostics);
        Map<String, Long> promptNameCounts = promptChoices.stream()
                .collect(Collectors.groupingBy(choice -> choice.prompt().name(), Collectors.counting()));

        StringBuilder help = new StringBuilder();
        help.append("Prompts:\n");
        if (promptChoices.isEmpty()) {
            help.append("  (none)\n");
        }
        for (PromptChoice choice : promptChoices) {
            String command = "/" + (promptNameCounts.get(choice.prompt().name()) > 1
                    ? choice.server() + ":"
                    : "")
                    + choice.prompt().name();
            help.append("  ").append(TypedLine.usage(choice.prompt(), command))
                    .append(" (").append(choice.server()).append(")");
            appendDescription(help, choice.prompt().description());
            help.append('\n');
        }
        help.append("Resources:\n");
        if (resourceChoices.isEmpty()) {
            help.append("  (none)\n");
        }
        for (ResourceChoice choice : resourceChoices) {
            help.append("  ").append(choice.server()).append(" ").append(choice.resource().uri());
            appendDescription(help, choice.resource().description());
            help.append('\n');
        }
        help.append("Templates:\n");
        if (templateChoices.isEmpty()) {
            help.append("  (none)\n");
        }
        for (TemplateChoice choice : templateChoices) {
            help.append("  ").append(choice.server()).append(" ")
                    .append(choice.template().uriTemplate());
            appendDescription(help, choice.template().description());
            help.append('\n');
        }
        return help.toString().stripTrailing();
    }

    private static void appendDescription(StringBuilder help, String description) {
        if (description == null || description.isBlank()) {
            return;
        }
        String shortText = LlmErrors.oneLine(description);
        if (shortText.length() > HELP_DESCRIPTION_LIMIT) {
            shortText = shortText.substring(0, HELP_DESCRIPTION_LIMIT - 3) + "...";
        }
        help.append(" - ").append(shortText);
    }
}
