package io.github.isinghayush007.jarhound.workspace;

import io.modelcontextprotocol.modern.McpSchema.CallToolResult;
import io.modelcontextprotocol.modern.McpSchema.TextContent;
import io.modelcontextprotocol.modern.McpSchema.Tool;
import io.modelcontextprotocol.modern.McpSchema.ToolAnnotations;
import io.modelcontextprotocol.modern.server.McpSyncResponse;
import java.io.IOException;
import java.util.List;
import java.util.Map;

final class ListServicesTool {

    static final String TOOL_NAME = "list_services";

    private static final Map<String, Object> INPUT_SCHEMA =
            Map.of("type", "object", "additionalProperties", false);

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
                    + "parsed. Takes no arguments. Example arguments: {}.";

    private ListServicesTool() {
    }

    static WorkspaceTool create(WorkspaceScanner scanner) {
        Tool definition = Tool.builder(TOOL_NAME, INPUT_SCHEMA)
                .description(DESCRIPTION)
                .outputSchema(OUTPUT_SCHEMA)
                .annotations(ToolAnnotations.builder()
                        .readOnlyHint(true)
                        .destructiveHint(false)
                        .idempotentHint(true)
                        .openWorldHint(false)
                        .build())
                .build();
        return new WorkspaceTool(
                definition, (context, request, diagnostics) -> McpSyncResponse.result(call(scanner)));
    }

    private static CallToolResult call(WorkspaceScanner scanner) {
        try {
            return CallToolResult.builder().structuredContent(scanner.scan()).build();
        } catch (IOException e) {
            return CallToolResult.builder()
                    .addContent(TextContent.builder("Could not read the workspace folder: " + e.getMessage()).build())
                    .isError(true)
                    .build();
        }
    }
}
