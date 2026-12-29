package io.github.isinghayush007.jarhound.host;

import io.github.isinghayush007.jarhound.common.diagnostics.DiagnosticContext;
import io.github.isinghayush007.jarhound.common.diagnostics.DiagnosticLogger;
import java.io.InputStream;
import java.io.PrintStream;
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
            if (args.length > 0) {
                String question = String.join(" ", args);
                if (question.isBlank()) {
                    terminal.status("No question given.");
                    return 1;
                }
                return ask(question, conversation, terminal, apiKey) ? 0 : 1;
            }

            boolean asked = false;
            boolean answered = false;
            while (true) {
                Optional<String> question;
                try {
                    question = terminal.nextQuestion();
                } catch (RuntimeException e) {
                    terminal.status("Could not read input: "
                            + LlmErrors.oneLine(LlmErrors.redactedRootCause(e, apiKey)));
                    return 1;
                }
                if (question.isEmpty()) {
                    return asked && !answered ? 1 : 0;
                }
                asked = true;
                if (ask(question.get(), conversation, terminal, apiKey)) {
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

    // One question gets one DiagnosticContext and one diagnostic line, whatever happens.
    private static boolean ask(String question, Conversation conversation, Terminal terminal, String apiKey) {
        DiagnosticContext diagnostics = new DiagnosticContext();
        try {
            String answer = conversation.ask(question, diagnostics);
            terminal.answer(answer);
            return true;
        } catch (RuntimeException e) {
            String raw = e.getMessage() == null ? e.getClass().getName() : e.getMessage();
            String message = LlmErrors.oneLine(redactQuestion(LlmErrors.redact(raw, apiKey), question));
            String diagnosticSource = e instanceof LlmException llm ? llm.diagnosticMessage() : raw;
            String diagnostic = LlmErrors.oneLine(
                    redactQuestion(LlmErrors.redact(diagnosticSource, apiKey), question));
            diagnostics.fail(new LlmException(diagnostic));
            terminal.status(message);
            return false;
        } finally {
            DIAGNOSTICS.log(diagnostics);
        }
    }

    // Provider error text can echo anything it received; never let the question appear in output or logs.
    // Skip very short questions because replacing them would mangle ordinary words in the message.
    private static String redactQuestion(String message, String question) {
        if (question == null || question.length() < 4) {
            return message;
        }
        return message.replace(question, "[question]");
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
