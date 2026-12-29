package io.github.isinghayush007.jarhound.workspace;

import io.github.isinghayush007.jarhound.common.diagnostics.DiagnosticContext;
import io.github.isinghayush007.jarhound.workspace.WorkspaceScanner.ScanResult;
import io.github.isinghayush007.jarhound.workspace.WorkspaceScanner.ServiceInfo;
import io.modelcontextprotocol.modern.McpSchema.CallToolResult;
import io.modelcontextprotocol.modern.McpSchema.TextContent;
import io.modelcontextprotocol.modern.McpSchema.Tool;
import io.modelcontextprotocol.modern.McpSchema.ToolAnnotations;
import io.modelcontextprotocol.modern.server.McpSyncResponse;
import java.io.IOException;
import java.util.List;
import java.util.Map;

final class ListDependenciesTool {

    static final String TOOL_NAME = "list_dependencies";

    private static final Map<String, Object> INPUT_SCHEMA = Map.of(
            "type", "object",
            "properties", Map.of(
                    "service", Map.of(
                            "type", "string",
                            "description", "A service name or path from list_services.")),
            "required", List.of("service"),
            "additionalProperties", false);

    private static final Map<String, Object> OUTPUT_SCHEMA = Map.of(
            "type", "object",
            "properties", Map.of(
                    "service", Map.of("type", "string"),
                    "path", Map.of("type", "string"),
                    "dependencies", Map.of(
                            "type", "array",
                            "items", Map.of(
                                    "type", "object",
                                    "properties", Map.of(
                                            "package", Map.of("type", "string"),
                                            "version", Map.of("type", "string"),
                                            "scope", Map.of("type", "string"),
                                            "direct", Map.of("type", "boolean"),
                                            "via", Map.of("type", "string")),
                                    "required", List.of("package", "version", "scope", "direct"))),
                    "warnings", Map.of(
                            "type", "array",
                            "items", Map.of("type", "string"))),
            "required", List.of("service", "path", "dependencies", "warnings"));

    private static final String DESCRIPTION =
            "List the resolved Maven dependencies of one service: direct dependencies declared in the "
                    + "service's own pom.xml and the transitive ones they bring in, with version and scope. "
                    + "`service` is a name or path from `list_services`. Direct dependencies have `direct` "
                    + "true and no `via`; transitive ones have `direct` false and `via` set to the direct "
                    + "dependency that brings them in, which is the pom.xml line to change. Each package and "
                    + "version pair is listed once. `warnings` names any dependency POM Maven could not read; "
                    + "when it is not empty, the list may be incomplete. Runs Maven in the service folder, so "
                    + "it may download files. Example arguments: {\"service\": \"orders-service\"}.";

    private ListDependenciesTool() {
    }

    static WorkspaceTool create(WorkspaceScanner scanner, ServiceDependencies dependencies) {
        Tool definition = Tool.builder(TOOL_NAME, INPUT_SCHEMA)
                .description(DESCRIPTION)
                .outputSchema(OUTPUT_SCHEMA)
                .annotations(ToolAnnotations.builder()
                        .readOnlyHint(true)
                        .destructiveHint(false)
                        .idempotentHint(true)
                        .openWorldHint(true)
                        .build())
                .build();
        return new WorkspaceTool(
                definition,
                (context, request, diagnostics) -> McpSyncResponse.result(call(
                        scanner,
                        dependencies,
                        request.arguments() == null ? Map.of() : request.arguments(),
                        diagnostics)));
    }

    /** Finds the requested service, asks Maven for its dependency trees and returns the merged list. */
    private static CallToolResult call(
            WorkspaceScanner scanner,
            ServiceDependencies dependencies,
            Map<String, Object> arguments,
            DiagnosticContext diagnostics) {
        String requested = String.valueOf(arguments.get("service"));
        ScanResult scan;
        try {
            scan = scanner.scan();
        } catch (IOException e) {
            return error("Could not read the workspace folder: " + e.getMessage());
        }
        try {
            ServiceInfo service = scan.resolve(requested);
            return CallToolResult.builder()
                    .structuredContent(dependencies.list(service, diagnostics))
                    .build();
        } catch (ScanResult.UnknownService | ServiceDependencies.Failed e) {
            return error(e.getMessage());
        }
    }

    private static CallToolResult error(String message) {
        return CallToolResult.builder()
                .addContent(TextContent.builder(message).build())
                .isError(true)
                .build();
    }
}
