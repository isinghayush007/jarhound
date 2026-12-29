package io.github.isinghayush007.jarhound.host;

import java.net.URI;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.springframework.boot.context.properties.ConfigurationProperties;

/** The host configuration from application.yaml, environment variables and system properties. */
@ConfigurationProperties(prefix = "jarhound")
public record HostConfig(
        Llm llm,
        Map<String, Server> servers,
        long toolTimeout,
        int maxRounds,
        long maxTokensPerQuestion,
        String runCode,
        String toolSearch,
        int contextBudget,
        Boolean cache,
        Boolean notices) {

    public record Llm(String baseUrl, String apiKey, String model, long timeout) {

        private static final Set<String> LOCAL_HOSTS = Set.of("localhost", "127.0.0.1", "::1", "[::1]");

        public boolean hasApiKey() {
            return apiKey != null && !apiKey.isBlank();
        }

        // A local Ollama server needs no key; any other address does.
        public boolean isLocalhost() {
            if (baseUrl == null) {
                return false;
            }
            try {
                String host = URI.create(baseUrl).getHost();
                return host != null && LOCAL_HOSTS.contains(host.toLowerCase(Locale.ROOT));
            } catch (IllegalArgumentException e) {
                return false;
            }
        }
    }

    public record Server(
            List<String> command,
            String url,
            List<String> readOnlyTools,
            List<String> approvalTools,
            Map<String, Long> toolTimeouts,
            List<String> env,
            Boolean alwaysLoaded) {
    }

    public enum ToolSearchMode {
        AUTO, ON, OFF;

        static ToolSearchMode parse(String value) {
            String normalized = value == null || value.isBlank() ? "auto" : value.trim().toLowerCase(Locale.ROOT);
            return switch (normalized) {
                case "auto" -> AUTO;
                case "on" -> ON;
                case "off" -> OFF;
                default -> throw new IllegalArgumentException(
                        "Unknown tool-search value \"" + value + "\": use auto, on or off.");
            };
        }
    }

    public ToolSearchMode toolSearchMode() {
        return ToolSearchMode.parse(toolSearch);
    }

    public boolean cacheEnabled() {
        return cache == null || cache;
    }

    public boolean noticesEnabled() {
        return notices == null || notices;
    }
}
