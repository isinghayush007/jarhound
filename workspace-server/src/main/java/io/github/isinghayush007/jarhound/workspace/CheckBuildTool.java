package io.github.isinghayush007.jarhound.workspace;

import io.github.isinghayush007.jarhound.common.diagnostics.DiagnosticContext;
import io.github.isinghayush007.jarhound.workspace.MavenCommand.BuildResult;
import io.github.isinghayush007.jarhound.workspace.WorkspaceScanner.ScanResult;
import io.github.isinghayush007.jarhound.workspace.WorkspaceScanner.ServiceInfo;
import io.modelcontextprotocol.modern.McpSchema.CallToolOutcome;
import io.modelcontextprotocol.modern.McpSchema.CallToolRequest;
import io.modelcontextprotocol.modern.McpSchema.CallToolResult;
import io.modelcontextprotocol.modern.McpSchema.TextContent;
import io.modelcontextprotocol.modern.McpSchema.Tool;
import io.modelcontextprotocol.modern.McpSchema.ToolAnnotations;
import io.modelcontextprotocol.modern.server.McpRequestContext;
import io.modelcontextprotocol.modern.server.McpSyncNotifier;
import io.modelcontextprotocol.modern.server.McpSyncResponse;
import java.io.IOException;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

final class CheckBuildTool {

    static final String TOOL_NAME = "check_build";
    private static final List<String> COMMAND = List.of("mvn", "--batch-mode", "--no-transfer-progress", "verify");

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
                    "status", Map.of(
                            "type", "string",
                            "enum", List.of("passed", "failed", "timed_out")),
                    "durationMs", Map.of("type", "integer"),
                    "failedStep", Map.of("type", List.of("string", "null")),
                    "errors", Map.of("type", "array", "items", Map.of("type", "string")),
                    "warnings", Map.of("type", "array", "items", Map.of("type", "string"))),
            "required", List.of("service", "status", "durationMs", "failedStep", "errors", "warnings"));

    private static final String DESCRIPTION = """
            Build one Maven service by running `mvn --batch-mode --no-transfer-progress verify` in its folder. \
            This runs the project's own code, including its tests and build plugins, so only build folders the user \
            trusts. `service` is a name or path from `list_services`. Returns `status` (`passed`, `failed` or \
            `timed_out`), `durationMs`, the `failedStep` goal such as `compiler:compile`, and short `errors` that \
            help to fix the build, with paths relative to the workspace; a failed build is a normal result, not a \
            tool error. `warnings` names any dependency POM Maven could not read. The build and its child processes \
            are stopped after `build-timeout` milliseconds from workspace.properties (600000 by default). While it \
            runs, progress is sent when the client asks for it. edits must be switched on with edits=on in \
            workspace.properties.""";

    private final WorkspaceScanner scanner;
    private final MavenCommand maven;
    private final WorkspaceSettings settings;
    private final Set<Path> running = ConcurrentHashMap.newKeySet();

    private CheckBuildTool(WorkspaceScanner scanner, MavenCommand maven, WorkspaceSettings settings) {
        this.scanner = scanner;
        this.maven = maven;
        this.settings = settings;
    }

    static WorkspaceTool create(WorkspaceScanner scanner, MavenCommand maven, WorkspaceSettings settings) {
        Tool definition = Tool.builder(TOOL_NAME, INPUT_SCHEMA)
                .description(DESCRIPTION)
                .outputSchema(OUTPUT_SCHEMA)
                .annotations(ToolAnnotations.builder()
                        .readOnlyHint(false)
                        .destructiveHint(false)
                        .idempotentHint(false)
                        .openWorldHint(true)
                        .build())
                .build();
        CheckBuildTool tool = new CheckBuildTool(scanner, maven, settings);
        return new WorkspaceTool(definition, tool::call, settings::editsEnabled);
    }

    private McpSyncResponse<CallToolOutcome> call(
            McpRequestContext context, CallToolRequest request, DiagnosticContext diagnostics) {
        Map<String, Object> arguments = request.arguments() == null ? Map.of() : request.arguments();
        ServiceInfo service;
        try {
            service = scanner.scan().resolve(String.valueOf(arguments.get("service")));
        } catch (IOException e) {
            return McpSyncResponse.<CallToolOutcome>result(
                    error("Could not read the workspace folder: " + e.getMessage()));
        } catch (ScanResult.UnknownService e) {
            return McpSyncResponse.<CallToolOutcome>result(error(e.getMessage()));
        }
        Path directory = scanner.directory(service);
        if (running.contains(directory)) {
            return McpSyncResponse.<CallToolOutcome>result(error(runningError(service)));
        }
        long timeoutMs = settings.buildTimeoutMs();
        if (context.progressToken() == null) {
            return McpSyncResponse.<CallToolOutcome>result(build(service, directory, timeoutMs, diagnostics, null));
        }
        // A cancelled streaming call interrupts this body and stops Maven; a non-streaming sync
        // handler runs on after the client gives up, which is acceptable because the build timeout
        // limits it.
        return McpSyncResponse.streaming(notifier -> {
            BuildProgress progress = new BuildProgress(notifier);
            try {
                return build(service, directory, timeoutMs, diagnostics, progress);
            } finally {
                progress.finish();
            }
        });
    }

    private static String runningError(ServiceInfo service) {
        return "A build is already running for service " + service.name() + ". Wait for it to finish.";
    }

    private CallToolOutcome build(
            ServiceInfo service,
            Path directory,
            long timeoutMs,
            DiagnosticContext diagnostics,
            BuildProgress progress) {
        if (!running.add(directory)) {
            return error(runningError(service));
        }
        try {
            BuildOutput output =
                    new BuildOutput(scanner.root(), service.name(), progress == null ? null : progress::goalStarted);
            BuildResult result = MavenInterceptor.wrap(maven, diagnostics)
                    .build(COMMAND, directory, timeoutMs, output::accept);
            if (result.status() == BuildResult.Status.START_FAILED) {
                return error(output.clean(result.error()));
            }
            boolean passed = result.status() == BuildResult.Status.PASSED;
            String status = switch (result.status()) {
                case PASSED -> "passed";
                case FAILED -> "failed";
                case TIMED_OUT -> "timed_out";
                case START_FAILED -> throw new IllegalStateException("Start failure was already handled");
            };
            diagnostics.add("outcome", status);
            List<String> errors = passed ? List.of() : output.errors();
            if (result.status() == BuildResult.Status.FAILED && errors.isEmpty()) {
                errors = output.fallbackErrors(result.error());
            }
            Map<String, Object> content = new LinkedHashMap<>();
            content.put("service", service.name());
            content.put("status", status);
            content.put("durationMs", result.durationMs());
            content.put("failedStep", passed ? null : output.failedStep());
            content.put("errors", errors);
            content.put("warnings", result.warnings().stream().map(output::clean).toList());
            return CallToolResult.builder().structuredContent(content).build();
        } finally {
            running.remove(directory);
        }
    }

    private static CallToolResult error(String message) {
        return CallToolResult.builder()
                .addContent(TextContent.builder(message).build())
                .isError(true)
                .build();
    }

    /** Sends progress for started goals, at most twice a second, without losing the last one. */
    private static final class BuildProgress {

        private static final long MIN_INTERVAL_NANOS = TimeUnit.MILLISECONDS.toNanos(500);

        private final McpSyncNotifier notifier;
        private final Object lock = new Object();
        private final Thread sender;
        private int counter;
        private int sentCounter;
        private String latestMessage;
        private boolean finished;
        private long lastSentNanos;

        BuildProgress(McpSyncNotifier notifier) {
            this.notifier = notifier;
            this.sender = Thread.ofVirtual().name("build-progress").start(this::sendLoop);
        }

        void goalStarted(String message) {
            synchronized (lock) {
                counter++;
                latestMessage = message;
                lock.notifyAll();
            }
        }

        void finish() {
            synchronized (lock) {
                finished = true;
                lock.notifyAll();
            }
            try {
                sender.join();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }

        private void sendLoop() {
            while (true) {
                double progress;
                String message;
                synchronized (lock) {
                    while (counter == sentCounter && !finished) {
                        try {
                            lock.wait();
                        } catch (InterruptedException e) {
                            return;
                        }
                    }
                    if (counter == sentCounter) {
                        return;
                    }
                    if (sentCounter > 0) {
                        long remaining = MIN_INTERVAL_NANOS - (System.nanoTime() - lastSentNanos);
                        if (remaining > 0) {
                            try {
                                lock.wait(remaining / 1_000_000, (int) (remaining % 1_000_000));
                            } catch (InterruptedException e) {
                                return;
                            }
                            continue;
                        }
                    }
                    progress = counter;
                    message = latestMessage;
                    sentCounter = counter;
                    lastSentNanos = System.nanoTime();
                }
                try {
                    notifier.progress(progress, null, message);
                } catch (RuntimeException e) {
                    // Progress is best effort; a closed stream must not fail the build.
                }
            }
        }
    }
}
