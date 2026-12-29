package io.github.isinghayush007.jarhound.host;

import io.modelcontextprotocol.json.McpJsonDefaults;
import io.modelcontextprotocol.modern.McpException;
import io.modelcontextprotocol.modern.McpSchema.CacheScope;
import io.modelcontextprotocol.modern.McpSchema.CallToolOutcome;
import io.modelcontextprotocol.modern.McpSchema.CallToolRequest;
import io.modelcontextprotocol.modern.McpSchema.CallToolResult;
import io.modelcontextprotocol.modern.McpSchema.EmbeddedResource;
import io.modelcontextprotocol.modern.McpSchema.GetPromptOutcome;
import io.modelcontextprotocol.modern.McpSchema.GetPromptResult;
import io.modelcontextprotocol.modern.McpSchema.ImageContent;
import io.modelcontextprotocol.modern.McpSchema.AudioContent;
import io.modelcontextprotocol.modern.McpSchema.Implementation;
import io.modelcontextprotocol.modern.McpSchema.Prompt;
import io.modelcontextprotocol.modern.McpSchema.PromptArgument;
import io.modelcontextprotocol.modern.McpSchema.PromptMessage;
import io.modelcontextprotocol.modern.McpSchema.ReadResourceOutcome;
import io.modelcontextprotocol.modern.McpSchema.ReadResourceRequest;
import io.modelcontextprotocol.modern.McpSchema.ReadResourceResult;
import io.modelcontextprotocol.modern.McpSchema.Resource;
import io.modelcontextprotocol.modern.McpSchema.ResourceContents;
import io.modelcontextprotocol.modern.McpSchema.ResourceLink;
import io.modelcontextprotocol.modern.McpSchema.ResourceTemplate;
import io.modelcontextprotocol.modern.McpSchema.Role;
import io.modelcontextprotocol.modern.McpSchema.TextContent;
import io.modelcontextprotocol.modern.McpSchema.TextResourceContents;
import io.modelcontextprotocol.modern.McpSchema.BlobResourceContents;
import io.modelcontextprotocol.modern.McpSchema.Tool;
import io.modelcontextprotocol.modern.McpSchema.ToolAnnotations;
import io.modelcontextprotocol.modern.server.McpRequestContext;
import io.modelcontextprotocol.modern.server.McpServer;
import io.modelcontextprotocol.modern.server.McpSyncResponse;
import io.modelcontextprotocol.modern.server.feature.McpSyncPrompt;
import io.modelcontextprotocol.modern.server.feature.McpSyncPromptRepository;
import io.modelcontextprotocol.modern.server.feature.McpSyncResource;
import io.modelcontextprotocol.modern.server.feature.McpSyncResourceRepository;
import io.modelcontextprotocol.modern.server.feature.McpSyncResourceTemplate;
import io.modelcontextprotocol.modern.server.feature.McpSyncTool;
import io.modelcontextprotocol.modern.server.feature.McpSyncToolRepository;
import io.modelcontextprotocol.modern.server.feature.PromptsFeature;
import io.modelcontextprotocol.modern.server.feature.PromptsPage;
import io.modelcontextprotocol.modern.server.feature.ResourceTemplatesPage;
import io.modelcontextprotocol.modern.server.feature.ResourcesFeature;
import io.modelcontextprotocol.modern.server.feature.ResourcesPage;
import io.modelcontextprotocol.modern.server.feature.ToolsFeature;
import io.modelcontextprotocol.modern.server.feature.ToolsPage;
import io.modelcontextprotocol.modern.server.transport.StdioMcpTransport;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Fake MCP server with paged prompts, resources and templates for the host tests. */
public final class FakeContentServer {

    private static final int PROMPT_PAGE_SIZE = 3;
    private static final int RESOURCE_PAGE_SIZE = 4;
    private static final int TEMPLATE_PAGE_SIZE = 1;

    private FakeContentServer() {
    }

    public static void main(String[] args) {
        String label = args.length > 0 ? args[0] : "workspace";
        McpServer server = McpServer.builder()
                .serverInfo(Implementation.builder("fake-content-server", "1.0.0").build())
                .instructions("Fake content server " + label + ".")
                .feature(ToolsFeature.ofSync(new EchoTool()))
                .feature(PromptsFeature.ofSync(
                        new Prompts(label), McpJsonDefaults.getMapper(), 0L, CacheScope.PRIVATE))
                .feature(ResourcesFeature.ofSync(
                        new Resources(label), McpJsonDefaults.getMapper(), 0L, CacheScope.PRIVATE))
                .build();
        new StdioMcpTransport(server, McpJsonDefaults.getMapper()).start().block();
    }

    private static String offset(String cursor, String kind) {
        return cursor == null ? "0" : cursor.substring(kind.length());
    }

    private static String nextCursor(String kind, int offset, int total, int pageSize) {
        return offset + pageSize < total ? kind + (offset + pageSize) : null;
    }

    private static <T> List<T> subList(List<T> items, int pageSize, String cursor, String kind) {
        String offsetText = offset(cursor, kind);
        int offset;
        try {
            offset = Integer.parseInt(offsetText);
        } catch (NumberFormatException e) {
            throw McpException.invalidParams("Unknown cursor: " + cursor);
        }
        if (offset < 0 || offset > items.size()) {
            throw McpException.invalidParams("Unknown cursor: " + cursor);
        }
        return items.subList(offset, Math.min(items.size(), offset + pageSize));
    }

    private static final class EchoTool implements McpSyncToolRepository {

        private final Map<String, McpSyncTool> tools = new LinkedHashMap<>();

        EchoTool() {
            Map<String, Object> schema = Map.of(
                    "type", "object",
                    "properties", Map.of("value", Map.of("type", "string")),
                    "required", List.of("value"),
                    "additionalProperties", false);
            Tool tool = Tool.builder("echo", schema)
                    .description("Echo one value.")
                    .annotations(ToolAnnotations.builder().readOnlyHint(true).build())
                    .build();
            tools.put(
                    "echo",
                    McpSyncTool.of(
                            tool,
                            (context, request) -> McpSyncResponse.<CallToolOutcome>result(CallToolResult.builder()
                                    .addContent(TextContent.builder(
                                                    "echo: " + request.arguments().get("value"))
                                            .build())
                                    .build())));
            Map<String, Object> noArgs = Map.of("type", "object", "additionalProperties", false);
            add("embedded_text", noArgs, "Returns an embedded text resource.", CallToolResult.builder()
                    .addContent(EmbeddedResource.builder(TextResourceContents.builder(
                                    "repo://octocat/hello-world/contents/sandbox/Dockerfile",
                                    "FROM python:3.14-slim\n")
                            .mimeType("text/plain")
                            .build())
                            .build())
                    .build());
            add("embedded_binary", noArgs, "Returns an embedded binary resource.", CallToolResult.builder()
                    .addContent(EmbeddedResource.builder(BlobResourceContents.builder(
                                    "repo://octocat/hello-world/contents/logo.png", "AAECAw==")
                            .mimeType("image/png")
                            .build())
                            .build())
                    .build());
            add("resource_link", noArgs, "Returns a resource link.", CallToolResult.builder()
                    .addContent(ResourceLink.builder(
                                    "repo://octocat/hello-world/contents/README.md", "README.md")
                            .build())
                    .build());
            add("file_contents", noArgs, "Returns the shape of GitHub get_file_contents.", CallToolResult.builder()
                    .addContent(TextContent.builder("successfully downloaded text file (SHA: abc123)").build())
                    .addContent(EmbeddedResource.builder(TextResourceContents.builder(
                                    "repo://octocat/hello-world/contents/sandbox/Dockerfile",
                                    "FROM python:3.14-slim\n")
                            .mimeType("text/plain")
                            .build())
                            .build())
                    .build());
        }

        private void add(
                String name, Map<String, Object> schema, String description, CallToolResult result) {
            Tool tool = Tool.builder(name, schema)
                    .description(description)
                    .annotations(ToolAnnotations.builder().readOnlyHint(true).build())
                    .build();
            tools.put(
                    name,
                    McpSyncTool.of(
                            tool,
                            (context, request) -> McpSyncResponse.<CallToolOutcome>result(result)));
        }

        @Override
        public ToolsPage list(McpRequestContext context, String cursor) {
            return ToolsPage.of(tools.values().stream().map(McpSyncTool::definition).toList());
        }

        @Override
        public McpSyncTool find(McpRequestContext context, String name) {
            return tools.get(name);
        }
    }

    private static final class Prompts implements McpSyncPromptRepository {

        private final String label;
        private final List<Prompt> definitions = new ArrayList<>();
        private final Map<String, McpSyncPrompt> prompts = new LinkedHashMap<>();

        Prompts(String label) {
            this.label = label;
            add(Prompt.builder("two")
                    .description("Two required arguments.")
                    .arguments(List.of(required("first"), required("second")))
                    .build(),
                    request -> text("first=" + request.arguments().get("first")
                            + ";second=" + request.arguments().get("second")));
            add(Prompt.builder("opt")
                    .description("One required and one optional argument.")
                    .arguments(List.of(required("first"), optional("second")))
                    .build(),
                    request -> text("first=" + request.arguments().get("first")
                            + ";second=" + request.arguments().getOrDefault("second", "(none)")));
            add(Prompt.builder("zero")
                    .description("No arguments.")
                    .build(),
                    request -> text("zero args"));
            add(Prompt.builder("rich")
                    .description("A prompt with every kind of content.")
                    .build(),
                    request -> McpSyncResponse.<GetPromptOutcome>result(GetPromptResult.builder(List.of(
                                    PromptMessage.builder(
                                                    Role.USER,
                                                    TextContent.builder("Please review the attached.").build())
                                            .build(),
                                    PromptMessage.builder(
                                                    Role.USER,
                                                    ResourceLink.builder("fake://item/1", "item 1")
                                                            .description("One fake item.")
                                                            .build())
                                            .build(),
                                    PromptMessage.builder(
                                                    Role.USER,
                                                    EmbeddedResource.builder(TextResourceContents.builder(
                                                                    "fake://embedded", "EMBEDDED-CONTENT")
                                                            .mimeType("text/plain")
                                                            .build())
                                            .build())
                                            .build(),
                                    PromptMessage.builder(
                                                    Role.USER,
                                                    ImageContent.builder("aW1hZ2U=", "image/png").build())
                                            .build(),
                                    PromptMessage.builder(
                                                    Role.ASSISTANT,
                                                    TextContent.builder("Assistant note.").build())
                                            .build(),
                                    PromptMessage.builder(
                                                    Role.USER,
                                                    AudioContent.builder("YXVkaW8=", "audio/wav").build())
                                            .build()))
                                    .description("Rich prompt.")
                                    .build()));
            add(Prompt.builder("many")
                    .description("A prompt with 100 resource links.")
                    .build(),
                    request -> manyLinks());
            add(Prompt.builder("broken")
                    .description("Fails when fetched.")
                    .build(),
                    request -> {
                        throw McpException.invalidParams("server broke while getting prompt");
                    });
            add(Prompt.builder("stale")
                    .description("Changed since the list was read.")
                    .arguments(List.of(required("service")))
                    .build(),
                    request -> {
                        throw McpException.invalidParams("prompt changed since the list was read");
                    });
            add(Prompt.builder("shared")
                    .description("Same name on both servers.")
                    .build(),
                    request -> text("shared prompt from " + label));
            add(Prompt.builder("slow")
                    .description("Never answers.")
                    .build(),
                    request -> {
                        sleep(60_000);
                        return text("late");
                    });
        }

        private static PromptArgument required(String name) {
            return PromptArgument.builder(name).required(true).build();
        }

        private static PromptArgument optional(String name) {
            return PromptArgument.builder(name).required(false).build();
        }

        private void add(Prompt definition, PromptHandler handler) {
            definitions.add(definition);
            McpSyncPrompt prompt = McpSyncPrompt.of(
                    definition,
                    (context, request) -> handler.handle(request));
            prompts.put(definition.name(), prompt);
        }

        private static McpSyncResponse<GetPromptOutcome> text(String text) {
            return McpSyncResponse.<GetPromptOutcome>result(GetPromptResult.builder(List.of(
                            PromptMessage.builder(Role.USER, TextContent.builder(text).build())
                                    .build()))
                    .build());
        }

        private static McpSyncResponse<GetPromptOutcome> manyLinks() {
            List<PromptMessage> messages = new ArrayList<>();
            for (int i = 0; i < 100; i++) {
                messages.add(PromptMessage.builder(
                                Role.USER, ResourceLink.builder("fake://item/" + i, "item " + i).build())
                        .build());
            }
            return McpSyncResponse.<GetPromptOutcome>result(
                    GetPromptResult.builder(messages).description("Many links.").build());
        }

        @Override
        public PromptsPage list(McpRequestContext context, String cursor) {
            List<Prompt> page = subList(definitions, PROMPT_PAGE_SIZE, cursor, "p");
            String offsetText = offset(cursor, "p");
            int offset = Integer.parseInt(offsetText);
            return new PromptsPage(
                    List.copyOf(page),
                    nextCursor("p", offset, definitions.size(), PROMPT_PAGE_SIZE),
                    0L,
                    CacheScope.PRIVATE);
        }

        @Override
        public McpSyncPrompt find(McpRequestContext context, String name) {
            return prompts.get(name);
        }

        @FunctionalInterface
        private interface PromptHandler {
            McpSyncResponse<GetPromptOutcome> handle(io.modelcontextprotocol.modern.McpSchema.GetPromptRequest request);
        }
    }

    private static final class Resources implements McpSyncResourceRepository {

        private final String label;
        private final List<Resource> definitions = List.of(
                Resource.builder("fake://hello", "hello")
                        .description("A greeting.")
                        .mimeType("text/plain")
                        .build(),
                Resource.builder("fake://control", "control")
                        .description("Text with terminal control codes.")
                        .mimeType("text/plain")
                        .build(),
                Resource.builder("fake://huge", "huge")
                        .description("A very large resource.")
                        .mimeType("text/plain")
                        .build(),
                Resource.builder("fake://binary", "binary")
                        .description("Binary content.")
                        .mimeType("application/octet-stream")
                        .build(),
                Resource.builder("fake://error", "error")
                        .description("Fails when read.")
                        .mimeType("text/plain")
                        .build(),
                Resource.builder("fake://slow", "slow")
                        .description("Never answers.")
                        .mimeType("text/plain")
                        .build(),
                Resource.builder("fake://shared", "shared")
                        .description("Same name on both servers.")
                        .mimeType("text/plain")
                        .build());
        private final List<ResourceTemplate> templates = List.of(
                ResourceTemplate.builder("fake://item/{id}", "item")
                        .description("One item.")
                        .mimeType("text/plain")
                        .build(),
                ResourceTemplate.builder("fake://pair/{a}/{b}", "pair")
                        .description("Two values.")
                        .mimeType("text/plain")
                        .build());

        Resources(String label) {
            this.label = label;
        }

        @Override
        public ResourcesPage list(McpRequestContext context, String cursor) {
            List<Resource> page = subList(definitions, RESOURCE_PAGE_SIZE, cursor, "r");
            int offset = Integer.parseInt(offset(cursor, "r"));
            return new ResourcesPage(
                    List.copyOf(page),
                    nextCursor("r", offset, definitions.size(), RESOURCE_PAGE_SIZE),
                    0L,
                    CacheScope.PRIVATE);
        }

        @Override
        public ResourceTemplatesPage listTemplates(McpRequestContext context, String cursor) {
            List<ResourceTemplate> page = subList(templates, TEMPLATE_PAGE_SIZE, cursor, "t");
            int offset = Integer.parseInt(offset(cursor, "t"));
            return new ResourceTemplatesPage(
                    List.copyOf(page),
                    nextCursor("t", offset, templates.size(), TEMPLATE_PAGE_SIZE),
                    0L,
                    CacheScope.PRIVATE);
        }

        @Override
        public McpSyncResource find(McpRequestContext context, String uri) {
            return McpSyncResource.of((requestContext, request) ->
                    McpSyncResponse.<ReadResourceOutcome>result(read(request)));
        }

        @Override
        public McpSyncResourceTemplate findTemplate(McpRequestContext context, String uriTemplate) {
            return templates.stream()
                    .filter(template -> template.uriTemplate().equals(uriTemplate))
                    .findFirst()
                    .map(McpSyncResourceTemplate::of)
                    .orElse(null);
        }

        private ReadResourceResult read(ReadResourceRequest request) {
            String uri = request.uri();
            List<ResourceContents> contents;
            if (uri.equals("fake://hello")) {
                contents = List.of(text(uri, "Hello from fake resource"));
            } else if (uri.equals("fake://control")) {
                contents = List.of(text(uri, "before \u001b[31mred\u001b[0m\u0007 after\nsecond line"));
            } else if (uri.equals("fake://huge")) {
                contents = List.of(text(uri, "z".repeat(3_000_000)));
            } else if (uri.equals("fake://binary")) {
                contents = List.of(BlobResourceContents.builder(uri, "AAECAw==")
                        .mimeType("application/octet-stream")
                        .build());
            } else if (uri.equals("fake://error")) {
                throw McpException.invalidParams("resource failed to load");
            } else if (uri.equals("fake://slow")) {
                sleep(60_000);
                contents = List.of(text(uri, "late"));
            } else if (uri.equals("fake://shared")) {
                contents = List.of(text(uri, "shared from " + label));
            } else if (uri.startsWith("fake://item/")) {
                String id = uri.substring("fake://item/".length());
                if (id.equals("eleven")) {
                    contents = new ArrayList<>();
                    for (int i = 0; i < 11; i++) {
                        contents.add(text(uri, "part " + i));
                    }
                } else if (id.equals("double")) {
                    contents = List.of(text(uri, "first part"), text(uri, "second part"));
                } else {
                    contents = List.of(text(uri, "item " + id));
                }
            } else if (uri.startsWith("fake://pair/")) {
                contents = List.of(text(uri, "pair " + uri.substring("fake://pair/".length())));
            } else {
                throw McpException.invalidParams("Unknown resource URI \"" + uri + "\"");
            }
            return ReadResourceResult.builder(contents)
                    .ttlMs(0)
                    .cacheScope(CacheScope.PRIVATE)
                    .build();
        }

        private static TextResourceContents text(String uri, String text) {
            return TextResourceContents.builder(uri, text).mimeType("text/plain").build();
        }
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
