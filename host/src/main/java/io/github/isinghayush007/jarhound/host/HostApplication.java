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
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import org.springframework.boot.Banner;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.ConfigurableApplicationContext;

/** Starts the host and runs one question from the arguments or an interactive session. */
@SpringBootConfiguration
@EnableConfigurationProperties(HostConfig.class)
public class HostApplication {

    private static final DiagnosticLogger DIAGNOSTICS = new DiagnosticLogger();

    public static void main(String[] args) {
        System.exit(run(args, System.in, System.out, System.err));
    }

    static int run(String[] args, InputStream in, PrintStream out, PrintStream err) {
        Terminal terminal = new Terminal(in, out, err);
        HostConfig config;
        try {
            config = loadConfig();
        } catch (RuntimeException e) {
            terminal.status("Could not load configuration: "
                    + LlmErrors.oneLine(LlmErrors.redactedRootCause(e, null)));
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
        try {
            servers.connect(config, terminal, startupDiagnostics);
        } finally {
            logStartup.run();
        }
        if (servers.isClosed()) {
            return 1;
        }
        String apiKey = config.llm().apiKey();

        try {
            ToolCalls tools = new ToolCalls(servers, terminal);
            Conversation conversation = new Conversation(
                    client,
                    config.llm().model(),
                    tools,
                    Conversation.systemPrompt(servers.instructions(), servers.serverCount()),
                    config.maxRounds(),
                    config.maxTokensPerQuestion());
            ServerCatalog catalog = new ServerCatalog(servers);
            LlmMessages messages = new LlmMessages();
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
                return ask(input, conversation, catalog, messages, terminal, apiKey) ? 0 : 1;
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
            }
        } finally {
            servers.close();
            try {
                SpringApplication.getShutdownHandlers().remove(shutdown);
            } catch (IllegalStateException ignored) {
                // The JVM is already shutting down; the handler is running or will run close().
            }
        }
    }

    private record Sensitive(String text, String replacement) {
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
        List<Sensitive> sensitive = new ArrayList<>();
        try {
            diagnostics.add("attachments", 0);
            List<LlmMessages.Turn> turns = prepare(input, catalog, messages, diagnostics, sensitive);
            String answer = conversation.ask(messages.messages(turns), diagnostics);
            terminal.answer(answer);
            return true;
        } catch (RuntimeException e) {
            String raw = failureText(e);
            String diagnosticSource = e instanceof LlmException llm ? llm.diagnosticMessage() : raw;
            diagnostics.fail(new LlmException(LlmErrors.oneLine(redactAll(diagnosticSource, apiKey, sensitive))));
            terminal.status(LlmErrors.oneLine(redactAll(raw, apiKey, sensitive)));
            return false;
        } finally {
            DIAGNOSTICS.log(diagnostics);
        }
    }

    // Resolves a prompt or @resources and prepares the LLM turns, recording prompt and attachment counts.
    private static List<LlmMessages.Turn> prepare(
            TypedLine.Input input,
            ServerCatalog catalog,
            LlmMessages messages,
            DiagnosticContext diagnostics,
            List<Sensitive> sensitive) {
        if (input instanceof TypedLine.Question question) {
            addSensitive(sensitive, question.text(), "[question]");
            List<LlmMessages.Attachment> attachments = catalog.questionAttachments(
                    question,
                    diagnostics,
                    attachment -> addSensitive(sensitive, attachment.text(), "[content]"));
            return List.of(messages.userTurn(question.text(), attachments));
        }
        TypedLine.PromptCommand command = (TypedLine.PromptCommand) input;
        ServerCatalog.ResolvedPrompt resolved =
                catalog.resolvePrompt(command.server(), command.name(), diagnostics);
        diagnostics.add("prompt", resolved.server() + ":" + resolved.prompt().name());
        TypedLine.ArgumentParse parsed =
                TypedLine.parseArguments(command.argumentText(), resolved.prompt().arguments());
        if (!parsed.ok()) {
            String commandName = "/" + (command.server() == null ? "" : command.server() + ":")
                    + resolved.prompt().name();
            String usage = TypedLine.usage(resolved.prompt(), commandName);
            throw new IllegalStateException(capitalize(parsed.error()) + ". Usage: " + usage);
        }
        for (String value : parsed.values().values()) {
            addSensitive(sensitive, value, "[argument]");
        }
        List<LlmMessages.Turn> turns = catalog.promptTurns(
                resolved,
                parsed.values(),
                diagnostics,
                attachment -> addSensitive(sensitive, attachment.text(), "[content]"));
        if (turns.isEmpty()) {
            throw new IllegalStateException(
                    "Prompt \"" + resolved.prompt().name() + "\" returned no messages.");
        }
        for (LlmMessages.Turn turn : turns) {
            addSensitive(sensitive, turn.text(), "[content]");
        }
        return turns;
    }

    private static boolean printHelp(ServerCatalog catalog, Terminal terminal, String apiKey) {
        try {
            terminal.answer(catalog.help(new DiagnosticContext()));
            return true;
        } catch (RuntimeException e) {
            terminal.status(LlmErrors.oneLine(redactAll(failureText(e), apiKey, List.of())));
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

    // Provider error text can echo anything it received; never let it appear in output or logs.
    // Skip very short values because replacing them would mangle ordinary words in the message.
    private static void addSensitive(List<Sensitive> sensitive, String text, String replacement) {
        if (text != null && text.length() >= 4) {
            sensitive.add(new Sensitive(text, replacement));
        }
    }

    private static String redactAll(String message, String apiKey, List<Sensitive> sensitive) {
        String redacted = LlmErrors.redact(message, apiKey);
        List<Sensitive> longestFirst = sensitive.stream()
                .sorted(Comparator.comparingInt((Sensitive item) -> item.text().length()).reversed())
                .toList();
        for (Sensitive item : longestFirst) {
            redacted = redacted.replace(item.text(), item.replacement());
        }
        return redacted;
    }

    private static String capitalize(String text) {
        if (text == null || text.isEmpty()) {
            return text;
        }
        return Character.toUpperCase(text.charAt(0)) + text.substring(1);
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
