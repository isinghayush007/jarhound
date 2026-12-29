package io.github.isinghayush007.jarhound.host;

import io.github.isinghayush007.jarhound.common.diagnostics.DiagnosticContext;
import io.modelcontextprotocol.modern.McpSchema.Tool;
import java.io.IOException;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

/** The host tool that runs one Python program in the sandbox and answers its MCP tool calls. */
final class RunCode {

    static final String NAME = "run_code";
    static final long DOCKER_CHECK_MS = 2000;
    private static final String IMAGE = "jarhound-sandbox";
    private static final int MAX_FAILED_PROGRAMS = 3;

    private final ToolCalls tools;
    private final Terminal terminal;
    private final SandboxSession session = new SandboxSession();
    private final ReentrantLock lock = new ReentrantLock();
    private DiagnosticContext current;
    private String unavailable;
    private int runs;
    private int errors;
    private int calls;

    RunCode(ToolCalls tools, Terminal terminal) {
        this.tools = tools;
        this.terminal = terminal;
    }

    HostTool hostTool() {
        return new HostTool(definition(), this::call);
    }

    // Builds the definition from the always-loaded tools, including their signatures and an example.
    Tool definition() {
        String signatures = Signatures.of(tools.signatureFunctions()).text();
        String description = "Run a Python program in a sandbox. The program can call the MCP tools listed below "
                + "as Python functions. The servers are ready to use as objects; no import is needed. "
                + "Use run_code instead of direct tool calls when a question needs many "
                + "similar calls, filtering, counting or combining results. Each call returns the tool's "
                + "structured result as Python data, or its text when there is no structured result. A failed "
                + "tool call raises ToolError. Only what the program prints is returned.\n"
                + "Tools found with search_tools can be called in a program the same way, as server.tool(...), "
                + "for example github.get_commit(...).\n\nTools:\n"
                + (signatures.isEmpty() ? "(no tools available)" : signatures)
                + "\n\nExample:\n"
                + "for service in workspace.list_services()[\"services\"]:\n"
                + "    deps = workspace.list_dependencies(service=service[\"name\"])[\"dependencies\"]\n"
                + "    print(service[\"name\"], len(deps))";
        Map<String, Object> schema = Map.of(
                "type", "object",
                "properties", Map.of("code", Map.of("type", "string", "description", "The Python program to run.")),
                "required", List.of("code"),
                "additionalProperties", false);
        return Tool.builder(NAME, schema).description(description).build();
    }

    // Runs one program at a time; a ReentrantLock keeps waiting virtual threads from pinning carriers.
    private HostTool.Result call(Map<String, Object> arguments, DiagnosticContext diagnostics) {
        lock.lock();
        try {
            return callLocked(arguments, diagnostics);
        } finally {
            lock.unlock();
        }
    }

    // Runs the program, counting failed programs once per question and stopping after three.
    private HostTool.Result callLocked(Map<String, Object> arguments, DiagnosticContext diagnostics) {
        String code = String.valueOf(arguments.get("code"));
        if (diagnostics != current) {
            current = diagnostics;
            unavailable = null;
            runs = 0;
            errors = 0;
            calls = 0;
            publish(diagnostics);
        }
        if (unavailable != null) {
            return HostTool.Result.error(unavailableMessage());
        }
        if (errors >= MAX_FAILED_PROGRAMS) {
            return HostTool.Result.error("Error: run_code failed " + MAX_FAILED_PROGRAMS
                    + " times in this question. Use the direct tool calls instead.");
        }
        showProgram(code);
        SandboxSession.Result result;
        try {
            result = session.run(code, tools.readOnlyFunctions(), (server, tool, callArguments) -> {
                ToolCalls.Outcome outcome = tools.invoke(server + "__" + tool, callArguments, diagnostics);
                if (outcome.failed()) {
                    throw new IllegalStateException(outcome.error());
                }
                return outcome.value();
            });
        } catch (RuntimeException e) {
            unavailable = shortReason(message(e));
            runs++;
            errors++;
            publish(diagnostics);
            terminal.status(failureSummary(0, unavailable));
            return HostTool.Result.error(unavailableMessage());
        }
        boolean failed = result.status() != SandboxSession.Status.FINISHED;
        runs++;
        if (failed) {
            errors++;
        }
        calls += result.calls();
        publish(diagnostics);
        if (failed) {
            terminal.status(failureSummary(result.calls(), shortReason(result.reason())));
        } else {
            terminal.status(summary(result.calls(), result.elapsedMs()));
        }
        String content = resultText(result);
        return failed ? HostTool.Result.error(content) : HostTool.Result.ok(content);
    }

    private String unavailableMessage() {
        return "Error: run_code cannot run programs in this question: " + unavailable
                + ". Use the direct tool calls instead.";
    }

    private void showProgram(String code) {
        terminal.status("run_code:");
        String shown = code == null ? "" : code.stripTrailing();
        if (!shown.isEmpty()) {
            terminal.status(shown);
        }
    }

    private String summary(int callCount, long elapsedMs) {
        return String.format(
                Locale.ROOT,
                "run_code: %d %s in %.1f s",
                callCount,
                callCount == 1 ? "call" : "calls",
                elapsedMs / 1000.0);
    }

    private static String failureSummary(int callCount, String reason) {
        return String.format(
                Locale.ROOT,
                "run_code failed after %d %s: %s",
                callCount,
                callCount == 1 ? "call" : "calls",
                reason);
    }

    private static String shortReason(String text) {
        String line = text == null ? "" : text.replaceAll("\\s+", " ").strip();
        if (line.length() <= 120) {
            return line;
        }
        int end = 117;
        if (Character.isHighSurrogate(line.charAt(end - 1))) {
            end--;
        }
        return line.substring(0, end) + "...";
    }

    private void publish(DiagnosticContext diagnostics) {
        diagnostics.add("code-runs", runs);
        diagnostics.add("code-errors", errors);
        diagnostics.add("code-calls", calls);
    }

    private static String resultText(SandboxSession.Result result) {
        String output = result.output();
        if (result.status() == SandboxSession.Status.FINISHED) {
            return output.isEmpty() ? "(no output)" : output;
        }
        String reason = result.status() == SandboxSession.Status.FAILED
                ? "Error: " + result.reason()
                : "Stopped: " + result.reason();
        if (output.isEmpty()) {
            return reason;
        }
        return output + (output.endsWith("\n") ? "" : "\n") + reason;
    }

    private static String message(Throwable failure) {
        String message = failure.getMessage();
        return message == null || message.isBlank() ? failure.getClass().getSimpleName() : message;
    }

    // True when Docker answers and the jarhound-sandbox image exists, within the time limit.
    static boolean dockerAvailable(long timeoutMs) {
        Process process = null;
        try {
            process = new ProcessBuilder("docker", "image", "inspect", IMAGE)
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                    .redirectError(ProcessBuilder.Redirect.DISCARD)
                    .start();
            process.getOutputStream().close();
            if (!process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)) {
                process.destroyForcibly();
                return false;
            }
            return process.exitValue() == 0;
        } catch (IOException e) {
            return false;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            if (process != null) {
                process.destroyForcibly();
            }
            return false;
        }
    }
}
