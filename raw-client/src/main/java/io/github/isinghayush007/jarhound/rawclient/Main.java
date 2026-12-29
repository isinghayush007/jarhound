package io.github.isinghayush007.jarhound.rawclient;

import io.github.isinghayush007.jarhound.common.diagnostics.DiagnosticContext;
import io.github.isinghayush007.jarhound.common.diagnostics.DiagnosticLogger;
import java.io.IOException;
import java.io.PrintStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Runs server/discover and tools/list against a server command, optionally calls one tool. */
public final class Main {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String USAGE = "Usage: java -jar raw-client.jar [--trace] "
            + "[--listen [uri ...]] [--call <tool> [json arguments]] -- <server command...>";

    private Main() {
    }

    public static void main(String[] args) {
        System.exit(run(args, System.out, System.err));
    }

    // Runs one client session and maps the outcome to an exit code, logging diagnostics even when
    // it fails. Command-line usage errors return 2 before any diagnostics context exists.
    static int run(String[] args, PrintStream out, PrintStream err) {
        Options options;
        try {
            options = Options.parse(args);
        } catch (IllegalArgumentException e) {
            err.println(e.getMessage());
            err.println(USAGE);
            return 2;
        }

        DiagnosticContext diagnostics = new DiagnosticContext();
        diagnostics.add("client", McpClient.CLIENT_NAME);
        if (options.tool() != null) {
            diagnostics.add("tool", options.tool());
        }
        try {
            return execute(options, diagnostics, out, err);
        } catch (McpException e) {
            diagnostics.fail(e);
            err.println("Protocol error: " + e.getMessage());
            return 1;
        } catch (IOException e) {
            diagnostics.fail(e);
            err.println("Error: could not start server: " + e.getMessage());
            return 1;
        } catch (RuntimeException e) {
            diagnostics.fail(e);
            err.println("Error: " + e.getMessage());
            return 1;
        } finally {
            new DiagnosticLogger().log(diagnostics);
        }
    }

    // Connects, runs discover and tools/list, then the optional tool call. A tool result with
    // isError fails the run and is reported on stderr, unlike a thrown protocol error.
    private static int execute(Options options, DiagnosticContext diagnostics, PrintStream out, PrintStream err)
            throws IOException {
        try (StdioConnection connection = StdioConnection.start(
                options.command(), StdioConnection.DEFAULT_TIMEOUT, options.trace() ? err : null)) {
            if (options.listen()) {
                return listen(options, connection, out);
            }
            McpClient client = new McpClient(DownstreamInterceptor.wrap(connection, diagnostics));
            Renderer.renderDiscover(out, client.discover());
            Renderer.renderTools(out, client.listTools());
            if (options.tool() != null) {
                McpClient.ToolResult result = client.callTool(options.tool(), options.arguments());
                if (result.isError()) {
                    Renderer.renderToolError(err, result);
                    diagnostics.fail(new McpException("Tool " + options.tool() + " returned isError=true"));
                    return 1;
                }
                Renderer.renderToolResult(out, options.tool(), result);
            }
            return 0;
        }
    }

    private static int listen(Options options, StdioConnection connection, PrintStream out) {
        connection.onNotification(message -> Renderer.renderNotification(out, message));
        McpClient client = new McpClient(connection);
        Renderer.renderListenStart(out, options.uris());
        CompletableFuture<JsonNode> ended = client.listen(options.uris());
        try {
            ended.get();
            return 0;
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof McpException mcp) {
                throw mcp;
            }
            throw new McpException("Listening failed: " + cause.getMessage(), cause);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new McpException("Interrupted while listening");
        }
    }

    record Options(boolean trace, boolean listen, List<String> uris, String tool, JsonNode arguments, List<String> command) {

        // Splits the command line at "--": options before it, the server command after it. The tokens
        // after --listen are the resource URIs it subscribes to. The token after a --call tool name is
        // JSON arguments only when it does not look like another option.
        static Options parse(String[] args) {
            boolean trace = false;
            boolean listen = false;
            List<String> uris = new ArrayList<>();
            String tool = null;
            JsonNode arguments = null;
            int i = 0;
            while (i < args.length && !args[i].equals("--")) {
                String option = args[i++];
                switch (option) {
                    case "--trace" -> trace = true;
                    case "--listen" -> {
                        if (listen) {
                            throw new IllegalArgumentException("--listen may be given only once");
                        }
                        listen = true;
                        while (i < args.length && !args[i].equals("--") && !args[i].startsWith("--")) {
                            uris.add(args[i++]);
                        }
                    }
                    case "--call" -> {
                        if (tool != null) {
                            throw new IllegalArgumentException("--call may be given only once");
                        }
                        if (i >= args.length || args[i].equals("--") || args[i].startsWith("--")) {
                            throw new IllegalArgumentException("--call needs a tool name");
                        }
                        tool = args[i++];
                        if (i < args.length && !args[i].equals("--") && !args[i].startsWith("--")) {
                            arguments = parseArguments(args[i++]);
                        }
                    }
                    default -> throw new IllegalArgumentException("Unknown option: " + option);
                }
            }
            if (i >= args.length) {
                throw new IllegalArgumentException("Missing '--' before the server command");
            }
            List<String> command = List.of(Arrays.copyOfRange(args, i + 1, args.length));
            if (command.isEmpty()) {
                throw new IllegalArgumentException("Missing server command after '--'");
            }
            if (listen && tool != null) {
                throw new IllegalArgumentException("--listen cannot be combined with --call");
            }
            if (tool != null && arguments == null) {
                arguments = JSON.createObjectNode();
            }
            return new Options(trace, listen, List.copyOf(uris), tool, arguments, command);
        }

        private static JsonNode parseArguments(String json) {
            JsonNode node;
            try {
                node = JSON.readTree(json);
            } catch (RuntimeException e) {
                throw new IllegalArgumentException("Invalid JSON arguments: " + e.getMessage());
            }
            if (node == null || !node.isObject()) {
                throw new IllegalArgumentException("Tool arguments must be a JSON object");
            }
            return node;
        }
    }
}
