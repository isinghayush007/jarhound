package io.github.isinghayush007.jarhound.workspace;

import io.github.isinghayush007.jarhound.common.diagnostics.RequestDiagnostics;
import io.github.isinghayush007.jarhound.workspace.WorkspaceScanner.ScanResult;
import io.github.isinghayush007.jarhound.workspace.WorkspaceScanner.ServiceInfo;
import io.modelcontextprotocol.modern.McpException;
import io.modelcontextprotocol.modern.McpSchema;
import io.modelcontextprotocol.modern.McpSchema.CacheScope;
import io.modelcontextprotocol.modern.McpSchema.ErrorCodes;
import io.modelcontextprotocol.modern.McpSchema.GetPromptRequest;
import io.modelcontextprotocol.modern.McpSchema.GetPromptResult;
import io.modelcontextprotocol.modern.McpSchema.Prompt;
import io.modelcontextprotocol.modern.McpSchema.PromptArgument;
import io.modelcontextprotocol.modern.McpSchema.PromptMessage;
import io.modelcontextprotocol.modern.McpSchema.ResourceLink;
import io.modelcontextprotocol.modern.McpSchema.Role;
import io.modelcontextprotocol.modern.McpSchema.TextContent;
import io.modelcontextprotocol.modern.server.McpRequestContext;
import io.modelcontextprotocol.modern.server.McpSyncResponse;
import io.modelcontextprotocol.modern.server.feature.McpSyncPrompt;
import io.modelcontextprotocol.modern.server.feature.McpSyncPromptRepository;
import io.modelcontextprotocol.modern.server.feature.PromptsPage;
import java.io.IOException;
import java.util.ArrayList;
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
    private final PromptFolder promptFolder;
    private final RequestDiagnostics requests = new RequestDiagnostics();

    WorkspacePromptRepository(WorkspaceScanner scanner, PromptFolder promptFolder) {
        this.scanner = scanner;
        this.promptFolder = promptFolder;
    }

    @Override
    public PromptsPage list(McpRequestContext context, String cursor) {
        if (cursor != null) {
            throw McpException.invalidParams("Unknown cursor: " + cursor);
        }
        List<Prompt> prompts = new ArrayList<>();
        prompts.add(DEFINITION);
        promptFolder.snapshot().templates().stream()
                .map(PromptFolder.Template::definition)
                .forEach(prompts::add);
        return new PromptsPage(List.copyOf(prompts), null, LIST_TTL_MS, CacheScope.PRIVATE);
    }

    @Override
    public McpSyncPrompt find(McpRequestContext context, String name) {
        if (PROMPT_NAME.equals(name)) {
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
        PromptFolder.Template template = promptFolder.find(name).orElse(null);
        if (template == null) {
            requests.recordFailure(
                    context.method(),
                    "name",
                    name,
                    McpException.invalidParams("Unknown prompt: " + name));
            return null;
        }
        return McpSyncPrompt.of(template.definition(), (requestContext, request) -> requests.record(
                McpSchema.METHOD_PROMPTS_GET,
                "name",
                request.name(),
                diagnostics -> McpSyncResponse.result(get(template, request))));
    }

    private static GetPromptResult get(PromptFolder.Template template, GetPromptRequest request) {
        String text = template.render(request.arguments());
        return GetPromptResult.builder(List.of(PromptMessage.builder(
                                Role.USER, TextContent.builder(text).build())
                        .build()))
                .description(template.definition().description())
                .build();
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
        ServiceInfo service;
        try {
            service = scan.resolve(requested == null ? "" : requested);
        } catch (ScanResult.UnknownService e) {
            throw McpException.invalidParams(e.getMessage());
        }
        List<PromptMessage> messages = List.of(
                PromptMessage.builder(
                                Role.USER, TextContent.builder(promptText(service.path())).build())
                        .build(),
                PromptMessage.builder(
                                Role.USER,
                                ResourceLink.builder(WorkspaceResourceRepository.pomUri(service.path()), "pom.xml")
                                        .description("The raw pom.xml of service " + service.name() + ".")
                                        .mimeType("application/xml")
                                        .build())
                        .build(),
                PromptMessage.builder(
                                Role.USER,
                                ResourceLink.builder(
                                                WorkspaceResourceRepository.dependenciesUri(service.path()),
                                                "dependencies")
                                        .description("The dependency list of service " + service.name() + " as JSON.")
                                        .mimeType("application/json")
                                        .build())
                        .build());
        return GetPromptResult.builder(messages)
                .description("Plan Maven dependency upgrades for one service without changing any file.")
                .build();
    }

    private static String promptText(String service) {
        return """
                Plan the Maven dependency upgrades for the service `%s`.

                The pom.xml and the dependency list of this service are attached. Use the available tools to find known vulnerabilities and the closest safe version for each dependency that needs an upgrade.

                Write an ordered upgrade plan. For each step, give:
                - the dependency's groupId, artifactId and current version,
                - the new version,
                - the reason for the change.

                Do not change any file. Return only the plan.
                """
                .formatted(service);
    }
}
