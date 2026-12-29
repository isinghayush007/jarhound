package io.github.isinghayush007.jarhound.common.diagnostics;

import java.util.Objects;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.spi.LoggingEventBuilder;

/** Writes one {@code diagnostics} INFO event with every snapshot entry as a key-value pair. */
public final class DiagnosticLogger {

    private final Logger logger;

    public DiagnosticLogger() {
        this(LoggerFactory.getLogger(DiagnosticLogger.class));
    }

    public DiagnosticLogger(Logger logger) {
        this.logger = Objects.requireNonNull(logger, "logger");
    }

    /**
     * Logs the snapshot as one INFO event with each entry as a key-value pair. A logging failure
     * is warned and swallowed so it never replaces the result or exception already on its way.
     */
    public void log(DiagnosticContext context) {
        try {
            LoggingEventBuilder builder = logger.atInfo();
            context.snapshot().forEach(builder::addKeyValue);
            builder.log("diagnostics");
        } catch (RuntimeException e) {
            try {
                logger.warn("Failed to log diagnostics", e);
            } catch (RuntimeException ignored) {
                // Logging must never replace the result or exception already on its way.
            }
        }
    }
}