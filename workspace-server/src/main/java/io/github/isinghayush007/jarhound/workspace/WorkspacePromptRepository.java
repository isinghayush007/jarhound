package io.github.isinghayush007.jarhound.workspace;

import io.github.isinghayush007.jarhound.common.diagnostics.RequestDiagnostics;
import io.github.isinghayush007.jarhound.workspace.WorkspaceScanner.ScanResult;
import io.modelcontextprotocol.modern.McpException;
import io.modelcontextprotocol.modern.McpSchema;
import io.modelcontextprotocol.modern.McpSchema.CacheScope;
import io.modelcontextprotocol.modern.McpSchema.ErrorCodes;
import io.modelcontextprotocol.modern.McpSchema.GetPromptRequest;
import io.modelcontextprotocol.modern.McpSchema.GetPromptResult;
import io.modelcontextprotocol.modern.McpSchema.Prompt;
import io.modelcontextprotocol.modern.McpSchema.PromptArgument;
import io.modelcontextprotocol.modern.McpSchema.PromptMessage;
import io.modelcontextprotocol.modern.McpSchema.Role;
import io.modelcontextprotocol.modern.McpSchema.TextContent;
import io.modelcontextprotocol.modern.server.McpRequestContext;
import io.modelcontextprotocol.modern.server.McpSyncResponse;
import io.modelcontextprotocol.modern.server.feature.McpSyncPrompt;
import io.modelcontextprotocol.modern.server.feature.McpSyncPromptRepository;
import io.modelcontextprotocol.modern.server.feature.PromptsPage;
import java.io.IOException;
import java.util.List;

/** Serves the plan_upgrades prompt and completes its service argument. */
final class WorkspacePromptRepository implements McpSyncPromptRepository {

    static final String PROMPT_NAME = "plan_upgrades";
    static final long LIST_TTL_MS = 300_000;

    private static final Prompt DEFINITION = Prompt.builder(PROMPT_NAME)
            .description("Plan the Maven dependency upgrades for one service without changing any file.")
            .arguments(List.of(PromptArgument.builder("service")
                    .description("A service name or path from list_services.")
                    .required(true)
                    .build()))
            .build();

    private final WorkspaceScanner scanner;
    private final RequestDiagnostics requests = new RequestDiagnostics();

    WorkspacePromptRepository(WorkspaceScanner scanner) {
        this.scanner = scanner;
    }

    @Override
    public PromptsPage list(McpRequestContext context, String cursor) {
        if (cursor != null) {
            throw McpException.invalidParams("Unknown cursor: " + cursor);
        }
        return new PromptsPage(List.of(DEFINITION), null, LIST_TTL_MS, CacheScope.PRIVATE);
    }

    @Override
    public McpSyncPrompt find(McpRequestContext context, String name) {
        if (!PROMPT_NAME.equals(name)) {
            requests.recordFailure(
                    context.method(),
                    "name",
                    name,
                    McpException.invalidParams("Unknown prompt: " + name));
            return null;
        }
        return McpSyncPrompt.of(DEFINITION, (requestContext, request) -> requests.record(
                        McpSchema.METHOD_PROMPTS_GET,
                        "name",
                        request.name(),
                        diagnostics -> McpSyncResponse.result(get(request))))
                .withCompletionHandler((requestContext, request) -> requests.record(
                        McpSchema.METHOD_COMPLETION_COMPLETE,
                        "name",
                        PROMPT_NAME,
                        diagnostics -> ServiceCompletion.complete(scanner, request)));
    }

    @Override
    public boolean supportsCompletion() {
        return true;
    }

    /** Checks that the requested service exists and returns the prompt text that starts its upgrade plan. */
    private GetPromptResult get(GetPromptRequest request) {
        String requested = request.arguments() == null ? null : request.arguments().get("service");
        ScanResult scan;
        try {
            scan = scanner.scan();
        } catch (IOException e) {
            throw new McpException(
                    ErrorCodes.INTERNAL_ERROR, "Could not read the workspace folder: " + e.getMessage());
        }
        try {
            scan.resolve(requested == null ? "" : requested);
        } catch (ScanResult.UnknownService e) {
            throw McpException.invalidParams(e.getMessage());
        }
        String text = promptText(requested);
        return GetPromptResult.builder(List.of(PromptMessage.builder(
                                Role.USER, TextContent.builder(text).build())
                        .build()))
                .description("Plan Maven dependency upgrades for one service without changing any file.")
                .build();
    }

    private static String promptText(String service) {
        return """
                Plan the Maven dependency upgrades for the service `%s`.

                Use the tools in this order:
                1. `list_services` to confirm the service exists and read its groupId, artifactId and version.
                2. `list_dependencies` with service "%s" to list its direct and transitive dependencies.

                Write an upgrade plan for the dependencies that need one. For each upgrade, give:
                - the pom.xml line to change (the dependency's groupId, artifactId and current version),
                - the new version,
                - the reason for the change.

                Do not change any file. Return only the plan.
                """
                .formatted(service, service);
    }
}
