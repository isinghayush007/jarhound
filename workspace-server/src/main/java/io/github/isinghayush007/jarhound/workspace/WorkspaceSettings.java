package io.github.isinghayush007.jarhound.workspace;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/** Reads workspace.properties from the config folder each time it is asked; anything missing or unreadable means edits are off. */
final class WorkspaceSettings {

    static final String FILE_NAME = "workspace.properties";
    static final long DEFAULT_BUILD_TIMEOUT_MS = 600_000;

    private final Path configFolder;

    WorkspaceSettings(Path configFolder) {
        this.configFolder = configFolder;
    }

    /** Returns true only when workspace.properties exists in the config folder and says edits=on. */
    boolean editsEnabled() {
        return "on".equals(value("edits"));
    }

    /** Returns the build timeout in milliseconds, or the default when it is missing or not a positive number. */
    long buildTimeoutMs() {
        String value = value("build-timeout");
        if (value == null) {
            return DEFAULT_BUILD_TIMEOUT_MS;
        }
        try {
            long timeout = Long.parseLong(value);
            return timeout > 0 ? timeout : DEFAULT_BUILD_TIMEOUT_MS;
        } catch (NumberFormatException e) {
            return DEFAULT_BUILD_TIMEOUT_MS;
        }
    }

    private String value(String key) {
        if (configFolder == null) {
            return null;
        }
        Path file = configFolder.resolve(FILE_NAME);
        List<String> lines;
        try {
            lines = Files.readAllLines(file, StandardCharsets.UTF_8);
        } catch (IOException e) {
            return null;
        }
        String value = null;
        for (int i = 0; i < lines.size(); i++) {
            String raw = lines.get(i);
            if (i == 0 && raw.startsWith("\uFEFF")) {
                raw = raw.substring(1);
            }
            String line = raw.strip();
            if (line.isEmpty() || line.startsWith("#")) {
                continue;
            }
            int equals = line.indexOf('=');
            if (equals < 0) {
                continue;
            }
            if (key.equals(line.substring(0, equals).strip())) {
                value = line.substring(equals + 1).strip();
            }
        }
        return value;
    }
}
