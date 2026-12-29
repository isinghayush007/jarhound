package io.github.isinghayush007.jarhound.host;

import io.github.isinghayush007.jarhound.common.diagnostics.DiagnosticContext;
import io.github.isinghayush007.jarhound.common.diagnostics.DiagnosticLogger;
import io.modelcontextprotocol.modern.McpException;
import io.modelcontextprotocol.modern.client.McpTimeoutException;
import java.io.InputStream;
import java.io.PrintStream;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import org.springframework.boot.Banner;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.ConfigurableApplicationContext;
import tools.jackson.databind.JsonNode;

/** Starts the host and runs one question from the arguments or an interactive session. */
@SpringBootConfiguration
@EnableConfigurationProperties(HostConfig.class)
public class HostApplication {

    private static final DiagnosticLogger DIAGNOSTICS = new DiagnosticLogger();

    public static void main(String[] args) {
        System.exit(run(args, System.in, System.out, System.err));
    }

    static int run(String[] args, InputStream in, PrintStream out, PrintStream err) {
        return run(args, new Terminal(in, out, err));
    }

    static int run(String[] args, Terminal terminal) {
        HostConfig config;
        try {
            config = loadConfig();
        } catch (RuntimeException e) {
            terminal.status("Could not load configuration: "
                    + LlmErrors.oneLine(LlmErrors.redactedRootCause(e, null)));
            return 1;
        }
        HostConfig.ToolSearchMode toolSearchMode;
        try {
            toolSearchMode = config.toolSearchMode();
        } catch (IllegalArgumentException e) {
            terminal.status(e.getMessage());
            return 1;
        }
        if (!config.llm().hasApiKey() && !config.llm().isLocalhost()) {
            terminal.status("GEMINI_API_KEY is not set. Set it, or point jarhound.llm.base-url at localhost for Ollama.");
            return 1;
        }
        LlmClient client;
        try {
            client = new LlmClient(config, terminal);
        } catch (RuntimeException e) {
            terminal.status("Could not start the LLM client: "
                    + LlmErrors.oneLine(LlmErrors.redactedRootCause(e, config.llm().apiKey())));
            return 1;
        }
        DiagnosticContext startupDiagnostics = new DiagnosticContext();
        startupDiagnostics.add("phase", "startup");
        ServerConnections servers = new ServerConnections();
        Object startupLogLock = new Object();
        AtomicBoolean startupLogged = new AtomicBoolean();
        AtomicBoolean shuttingDown = new AtomicBoolean();
        Runnable logStartup = () -> {
            synchronized (startupLogLock) {
                if (!shuttingDown.get() && startupLogged.compareAndSet(false, true)) {
                    DIAGNOSTICS.log(startupDiagnostics);
                }
            }
        };
        // Spring's shutdown handlers run in reverse order, so this runs before Spring stops logging.
        Runnable shutdown = () -> {
            synchronized (startupLogLock) {
                shuttingDown.set(true);
            }
            servers.close();
            synchronized (startupLogLock) {
                if (startupLogged.compareAndSet(false, true)) {
                    DIAGNOSTICS.log(startupDiagnostics);
                }
            }
        };
        SpringApplication.getShutdownHandlers().add(shutdown);
        String runCodeSetting = config.runCode() == null ? "auto" : config.runCode().trim().toLowerCase(Locale.ROOT);
        long probeStarted = System.nanoTime();
        AtomicBoolean dockerReady = new AtomicBoolean();
        Thread probe = "auto".equals(runCodeSetting)
                ? Thread.ofVirtual().start(() -> dockerReady.set(RunCode.dockerAvailable(RunCode.DOCKER_CHECK_MS)))
                : null;
        try {
            servers.connect(config, terminal, startupDiagnostics);
        } finally {
            logStartup.run();
        }
        if (servers.isClosed()) {
            return 1;
        }
        boolean runCodeEnabled = runCodeEnabled(runCodeSetting, probe, probeStarted, dockerReady);
        String apiKey = config.llm().apiKey();

        try {
            ToolCalls tools = new ToolCalls(servers, terminal, toolSearchMode, config.contextBudget());
            if (runCodeEnabled) {
                tools.addHostTool(new RunCode(tools, terminal).hostTool());
            }
            Conversation conversation = new Conversation(
                    client,
                    config.llm().model(),
                    tools,
                    Conversation.systemPrompt(
                            servers.instructions(),
                            servers.serverCount(),
                            tools.searchPrompt(),
                            servers.tools().stream()
                                    .map(ServerConnections.ExposedTool::qualifiedName)
                                    .toList()),
                    config.maxRounds(),
                    config.maxTokensPerQuestion());
            ServerCatalog catalog = new ServerCatalog(servers);
            LlmMessages messages = new LlmMessages();
            if (args.length == 0) {
                terminal.enableJLine(new LineCompleter(servers, catalog, DIAGNOSTICS));
            }
            if (args.length > 0) {
                String line = String.join(" ", args);
                if (line.isBlank()) {
                    terminal.status("No question given.");
                    return 1;
                }
                TypedLine.Input input = TypedLine.parse(line);
                if (input instanceof TypedLine.Exit) {
                    return 0;
                }
                if (input instanceof TypedLine.Help) {
                    return printHelp(catalog, terminal, apiKey) ? 0 : 1;
                }
                boolean answered = ask(input, conversation, catalog, messages, terminal, apiKey);
                servers.flushNotices(terminal);
                return answered ? 0 : 1;
            }

            boolean asked = false;
            boolean answered = false;
            while (true) {
                Optional<String> line;
                try {
                    line = terminal.nextQuestion();
                } catch (RuntimeException e) {
                    terminal.status("Could not read input: "
                            + LlmErrors.oneLine(LlmErrors.redactedRootCause(e, apiKey)));
                    return 1;
                }
                if (line.isEmpty()) {
                    return asked && !answered ? 1 : 0;
                }
                TypedLine.Input input = TypedLine.parse(line.get());
                if (input instanceof TypedLine.Exit) {
                    return asked && !answered ? 1 : 0;
                }
                if (input instanceof TypedLine.Help) {
                    printHelp(catalog, terminal, apiKey);
                    continue;
                }
                asked = true;
                if (ask(input, conversation, catalog, messages, terminal, apiKey)) {
                    answered = true;
                }
                servers.flushNotices(terminal);
            }
        } finally {
            servers.close();
            terminal.close();
            try {
                SpringApplication.getShutdownHandlers().remove(shutdown);
            } catch (IllegalStateException ignored) {
                // The JVM is already shutting down; the handler is running or will run close().
            }
        }
    }

    // on and off are fixed; auto uses the Docker check started with the servers, waiting at most the check's limit.
    private static boolean runCodeEnabled(
            String setting, Thread probe, long probeStarted, AtomicBoolean dockerReady) {
        if ("on".equals(setting)) {
            return true;
        }
        if ("off".equals(setting)) {
            return false;
        }
        if (probe != null) {
            long remaining = RunCode.DOCKER_CHECK_MS - (System.nanoTime() - probeStarted) / 1_000_000L;
            if (remaining > 0) {
                try {
                    probe.join(remaining);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            if (probe.isAlive()) {
                probe.interrupt();
            }
        }
        return dockerReady.get();
    }

    // One typed question gets one DiagnosticContext and one diagnostic line, whatever happens.
    private static boolean ask(
            TypedLine.Input input,
            Conversation conversation,
            ServerCatalog catalog,
            LlmMessages messages,
            Terminal terminal,
            String apiKey) {
        DiagnosticContext diagnostics = new DiagnosticContext();
        String question = input instanceof TypedLine.Question typed ? typed.text() : null;
        List<String> arguments = new ArrayList<>();
        boolean hideProviderText = hidesProviderText(input);
        try {
            diagnostics.add("attachments", 0);
            diagnostics.add("approvals", 0);
            diagnostics.add("approvals-denied", 0);
            diagnostics.add("elicitations", 0);
            diagnostics.add("cache-hits", 0);
            diagnostics.add("cache-misses", 0);
            diagnostics.add("stale-ms", 0);
            String answer;
            terminal.beginWork();
            try {
                List<JsonNode> prepared = messages.prepare(input, catalog, diagnostics, arguments);
                answer = conversation.ask(prepared, diagnostics);
            } finally {
                terminal.endWork();
            }
            catalog.commitQuestion();
            terminal.answer(answer);
            return true;
        } catch (RuntimeException e) {
            catalog.discardQuestion();
            if (terminal.wasStopped()) {
                diagnostics.stop();
                return false;
            }
            String raw = failureText(e);
            String diagnosticSource = e instanceof LlmException llm
                    ? llm.diagnosticMessage()
                    : (hideProviderText ? safeDiagnostic(e) : raw);
            diagnostics.fail(new LlmException(
                    LlmErrors.oneLine(redactTyped(diagnosticSource, apiKey, question, arguments))));
            terminal.status(LlmErrors.oneLine(LlmErrors.redact(raw, apiKey)));
            return false;
        } finally {
            DIAGNOSTICS.log(diagnostics);
        }
    }

    private static boolean hidesProviderText(TypedLine.Input input) {
        return input instanceof TypedLine.PromptCommand
                || (input instanceof TypedLine.Question question && !question.resources().isEmpty());
    }

    private static String safeDiagnostic(RuntimeException e) {
        if (e instanceof McpTimeoutException) {
            return "Server timed out";
        }
        if (e instanceof McpException) {
            return "Server returned an error";
        }
        return "Request failed";
    }

    private static boolean printHelp(ServerCatalog catalog, Terminal terminal, String apiKey) {
        try {
            terminal.answer(catalog.help(new DiagnosticContext()));
            return true;
        } catch (RuntimeException e) {
            terminal.status(LlmErrors.oneLine(LlmErrors.redact(failureText(e), apiKey)));
            return false;
        }
    }

    private static String failureText(RuntimeException e) {
        if (e instanceof McpTimeoutException timeout) {
            return "The server did not answer in time after "
                    + RetryWait.formatWait(timeout.timeout().toMillis()) + ".";
        }
        if (e instanceof McpException mcp && mcp.getMessage() != null && !mcp.getMessage().isBlank()) {
            return mcp.getMessage();
        }
        return e.getMessage() == null ? e.getClass().getName() : e.getMessage();
    }

    // Logs and diagnostics must never hold what the user typed; the terminal shows it back to the user.
    // Skip very short values because replacing them would mangle ordinary words in the message.
    private static String redactTyped(String message, String apiKey, String question, List<String> arguments) {
        String redacted = LlmErrors.redact(message, apiKey);
        if (question != null && question.length() >= 4) {
            redacted = redacted.replace(question, "[question]");
        }
        List<String> longestFirst = arguments.stream()
                .filter(argument -> argument != null && argument.length() >= 4)
                .sorted(Comparator.comparingInt(String::length).reversed())
                .toList();
        for (String argument : longestFirst) {
            redacted = redacted.replace(argument, "[argument]");
        }
        return redacted;
    }

    private static HostConfig loadConfig() {
        try (ConfigurableApplicationContext context = new SpringApplicationBuilder(HostApplication.class)
                .web(WebApplicationType.NONE)
                .bannerMode(Banner.Mode.OFF)
                .run()) {
            return context.getBean(HostConfig.class);
        }
    }
}
