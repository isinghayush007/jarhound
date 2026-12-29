package io.github.isinghayush007.jarhound.workspace;

import io.modelcontextprotocol.modern.McpException;
import io.modelcontextprotocol.modern.McpSchema.CacheScope;
import io.modelcontextprotocol.modern.McpSchema.CallToolOutcome;
import io.modelcontextprotocol.modern.McpSchema.CallToolRequest;
import io.modelcontextprotocol.modern.McpSchema.CallToolResult;
import io.modelcontextprotocol.modern.McpSchema.TextContent;
import io.modelcontextprotocol.modern.McpSchema.Tool;
import io.modelcontextprotocol.modern.McpSchema.ToolAnnotations;
import io.modelcontextprotocol.modern.server.McpRequestContext;
import io.modelcontextprotocol.modern.server.McpSyncResponse;
import io.modelcontextprotocol.modern.server.feature.McpSyncTool;
import io.modelcontextprotocol.modern.server.feature.McpSyncToolRepository;
import io.modelcontextprotocol.modern.server.feature.ToolsPage;
import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

final class ListServicesToolRepository implements McpSyncToolRepository {

    static final String TOOL_NAME = "list_services";
    static final long TOOL_LIST_TTL_MS = 300_000;

    // The tool takes no arguments. Keep the schema open so the SDK's pre-handler validation lets the
    // call reach the handler, where a diagnostic line is recorded for every tools/call.
    private static final Map<String, Object> INPUT_SCHEMA = Map.of("type", "object");

    private static final Map<String, Object> OUTPUT_SCHEMA = Map.of(
            "type", "object",
            "properties", Map.of(
                    "services", Map.of(
                            "type", "array",
                            "items", Map.of(
                                    "type", "object",
                                    "properties", Map.of(
                                            "name", Map.of("type", "string"),
                                            "path", Map.of("type", "string"),
                                            "groupId", Map.of("type", "string"),
                                            "artifactId", Map.of("type", "string"),
                                            "version", Map.of("type", "string")),
                                    "required", List.of("name", "path", "groupId", "artifactId", "version"))),
                    "problems", Map.of(
                            "type", "array",
                            "items", Map.of(
                                    "type", "object",
                                    "properties", Map.of(
                                            "path", Map.of("type", "string"),
                                            "message", Map.of("type", "string")),
                                    "required", List.of("path", "message")))),
            "required", List.of("services", "problems"));

    private static final String DESCRIPTION =
            "List the Maven projects (services) under the workspace folder. A service is the top-most "
                    + "folder that contains a pom.xml; nested modules are not listed separately. Returns "
                    + "the services sorted by path, plus any problems such as a pom.xml that cannot be "
                    + "parsed. Takes no arguments.";

    private final WorkspaceScanner scanner;
    private final McpSyncTool tool;

    ListServicesToolRepository(Path folder) {
        this.scanner = new WorkspaceScanner(folder);
        this.tool = McpSyncTool.of(
                Tool.builder(TOOL_NAME, INPUT_SCHEMA)
                        .description(DESCRIPTION)
                        .outputSchema(OUTPUT_SCHEMA)
                        .annotations(ToolAnnotations.builder()
                                .readOnlyHint(true)
                                .destructiveHint(false)
                                .idempotentHint(true)
                                .openWorldHint(false)
                                .build())
                        .build(),
                this::call);
    }

    @Override
    public ToolsPage list(McpRequestContext context, String cursor) {
        if (cursor != null) {
            throw McpException.invalidParams("Unknown cursor: " + cursor);
        }
        return new ToolsPage(List.of(tool.definition()), null, TOOL_LIST_TTL_MS, CacheScope.PRIVATE);
    }

    @Override
    public McpSyncTool find(McpRequestContext context, String name) {
        return TOOL_NAME.equals(name) ? tool : null;
    }

    private McpSyncResponse<CallToolOutcome> call(McpRequestContext context, CallToolRequest request) {
        if (request.arguments() != null && !request.arguments().isEmpty()) {
            return error("list_services takes no arguments");
        }
        try {
            Map<String, Object> result = scanner.scan().toMap();
            return McpSyncResponse.result(CallToolResult.builder().structuredContent(result).build());
        } catch (IOException e) {
            return error("Could not read the workspace folder: " + e.getMessage());
        }
    }

    private static McpSyncResponse<CallToolOutcome> error(String message) {
        return McpSyncResponse.result(CallToolResult.builder()
                .addContent(TextContent.builder(message).build())
                .isError(true)
                .build());
    }
}
