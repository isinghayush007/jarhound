package io.github.isinghayush007.jarhound.common.diagnostics;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

import java.lang.reflect.Proxy;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.spi.LoggingEventBuilder;

class DiagnosticLoggerTest {

    @Test
    void writesOneInfoEventWithEverySnapshotEntryAsAKeyValue() {
        Map<String, String> keyValues = new ConcurrentHashMap<>();
        AtomicReference<String> message = new AtomicReference<>();
        LoggingEventBuilder builder = (LoggingEventBuilder) Proxy.newProxyInstance(
                getClass().getClassLoader(),
                new Class<?>[] {LoggingEventBuilder.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "addKeyValue" -> {
                        keyValues.put((String) args[0], String.valueOf(args[1]));
                        yield proxy;
                    }
                    case "log" -> {
                        message.set((String) args[0]);
                        yield null;
                    }
                    default -> defaultValue(method.getReturnType());
                });
        Logger logger = loggerReturning(builder);
        var context = new DiagnosticContext();
        context.add("task", "list-services");

        new DiagnosticLogger(logger).log(context);

        assertThat(message).hasValue("diagnostics");
        assertThat(keyValues)
                .containsEntry("task", "list-services")
                .containsEntry("status", "Success");
    }

    @Test
    void loggingNeverThrows() {
        Logger throwing = (Logger) Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class<?>[] {Logger.class}, (proxy, method, args) -> {
                    throw new IllegalStateException("logging failed");
                });

        assertThatCode(() -> new DiagnosticLogger(throwing).log(new DiagnosticContext()))
                .doesNotThrowAnyException();
    }

    private static Logger loggerReturning(LoggingEventBuilder builder) {
        return (Logger) Proxy.newProxyInstance(
                DiagnosticLoggerTest.class.getClassLoader(),
                new Class<?>[] {Logger.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "atInfo" -> builder;
                    case "isInfoEnabled" -> true;
                    default -> defaultValue(method.getReturnType());
                });
    }

    private static Object defaultValue(Class<?> type) {
        if (!type.isPrimitive()) {
            return null;
        }
        if (type == boolean.class) {
            return false;
        }
        if (type == long.class) {
            return 0L;
        }
        if (type == double.class) {
            return 0.0;
        }
        if (type == float.class) {
            return 0.0F;
        }
        return 0;
    }
}