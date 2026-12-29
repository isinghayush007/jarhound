package io.github.isinghayush007.jarhound.workspace;

import io.modelcontextprotocol.modern.McpSchema.Prompt;
import io.modelcontextprotocol.modern.McpSchema.PromptArgument;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Loads the prompts folder from the config folder: each valid {@code *.md} file is one prompt, with the
 * name from the file name, the first line as {@code # title or description} and the rest as the user
 * message. A bad file is left out and logged once for its content.
 */
final class PromptFolder {

    static final String DIRECTORY = "prompts";

    private static final Logger logger = LoggerFactory.getLogger(PromptFolder.class);
    private static final Pattern FILE_NAME = Pattern.compile("[a-z0-9_-]+");
    private static final Pattern PLACEHOLDER = Pattern.compile("\\{\\{([A-Za-z0-9_-]+)\\}\\}");
    private static final String EXTENSION = ".md";

    private final Path folder;
    private final Map<String, Entry> entries = new HashMap<>();
    private volatile Snapshot snapshot = new Snapshot(List.of());
    private volatile long lastTemplateChangeMillis = -1;

    PromptFolder(Path configFolder) {
        this.folder = configFolder == null ? null : configFolder.resolve(DIRECTORY);
    }

    /** Reloads the folder, keeping the last parsed result for unchanged files and logging each bad file once. */
    synchronized void refresh() {
        if (folder == null) {
            return;
        }
        List<Path> files = listFiles();
        Map<String, Entry> next = new HashMap<>();
        List<Template> templates = new ArrayList<>();
        long changedAt = Long.MAX_VALUE;
        for (Path file : files) {
            String fileName = file.getFileName().toString();
            byte[] bytes;
            try {
                bytes = Files.readAllBytes(file);
            } catch (IOException e) {
                String reason = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
                Entry previous = entries.get(fileName);
                if (previous == null || !previous.hash.equals("unreadable:" + reason)) {
                    logger.warn("Ignoring prompt file {}: cannot read it: {}", file, reason);
                }
                next.put(fileName, new Entry("unreadable:" + reason, null));
                continue;
            }
            String hash = sha256(bytes);
            Entry previous = entries.get(fileName);
            Entry entry = previous != null && previous.hash.equals(hash) ? previous : parse(fileName, bytes);
            if (entry.template != null || (previous != null && previous.template != null)) {
                if (!hash.equals(previous == null ? null : previous.hash)) {
                    try {
                        changedAt = Math.min(changedAt, Files.getLastModifiedTime(file).toMillis());
                    } catch (IOException ignored) {
                        // Fall back to the watch event time.
                    }
                }
            }
            next.put(fileName, entry);
            if (entry.template != null) {
                templates.add(entry.template);
            }
        }
        entries.clear();
        entries.putAll(next);
        templates.sort(Comparator.comparing(template -> template.definition().name()));
        snapshot = new Snapshot(List.copyOf(templates));
        lastTemplateChangeMillis = changedAt == Long.MAX_VALUE ? -1 : changedAt;
    }

    // Lists the *.md files directly in the prompts folder, sorted by file name; a missing folder has none.
    private List<Path> listFiles() {
        if (!Files.isDirectory(folder)) {
            return List.of();
        }
        try (Stream<Path> stream = Files.list(folder)) {
            return stream.filter(Files::isRegularFile)
                    .filter(path -> path.getFileName().toString().endsWith(EXTENSION))
                    .sorted(Comparator.comparing(path -> path.getFileName().toString()))
                    .toList();
        } catch (IOException e) {
            logger.warn("Could not read the prompts folder {}: {}", folder, e.getMessage());
            return List.of();
        }
    }

    // Turns one file into a prompt or logs why it is left out; never logs the file's text.
    private Entry parse(String fileName, byte[] bytes) {
        String hash = sha256(bytes);
        Path file = folder.resolve(fileName);
        String name = fileName.substring(0, fileName.length() - EXTENSION.length());
        if (!FILE_NAME.matcher(name).matches()) {
            return bad(fileName, hash, file, "the file name must use only a-z, 0-9, _ and - before .md");
        }
        if (name.equals(WorkspacePromptRepository.PROMPT_NAME)) {
            return bad(fileName, hash, file, "plan_upgrades is built in and cannot be replaced");
        }
        String text = new String(bytes, StandardCharsets.UTF_8);
        if (text.startsWith("\uFEFF")) {
            text = text.substring(1);
        }
        int firstBreak = firstBreak(text);
        String firstLine = (firstBreak < 0 ? text : text.substring(0, firstBreak)).strip();
        String body = (firstBreak < 0 ? "" : text.substring(firstBreak + 1)).strip();
        if (!firstLine.startsWith("#") || firstLine.substring(1).isBlank()) {
            return bad(fileName, hash, file, "the first line must be `# title or description`");
        }
        if (body.isEmpty()) {
            return bad(fileName, hash, file, "there is no text after the first line");
        }
        String description = firstLine.substring(1).strip();
        Matcher matcher = PLACEHOLDER.matcher(body);
        LinkedHashSet<String> names = new LinkedHashSet<>();
        while (matcher.find()) {
            names.add(matcher.group(1));
        }
        List<PromptArgument> arguments = names.stream()
                .map(argument -> PromptArgument.builder(argument)
                        .description("Value for " + argument)
                        .required(true)
                        .build())
                .toList();
        Prompt definition = Prompt.builder(name)
                .description(description)
                .arguments(arguments)
                .build();
        return new Entry(hash, new Template(definition, body));
    }

    private Entry bad(String fileName, String hash, Path file, String reason) {
        logger.warn("Ignoring prompt file {}: {}", file, reason);
        return new Entry(hash, null);
    }

    private static int firstBreak(String text) {
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '\n' || c == '\r') {
                return i;
            }
        }
        return -1;
    }

    Snapshot snapshot() {
        return snapshot;
    }

    /** The earliest modification time of a valid prompt file whose content changed in the last refresh, or -1. */
    long lastTemplateChangeMillis() {
        return lastTemplateChangeMillis;
    }

    Optional<Template> find(String name) {
        return snapshot.templates().stream()
                .filter(template -> template.definition().name().equals(name))
                .findFirst();
    }

    private static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is not available", e);
        }
    }

    record Snapshot(List<Template> templates) {
    }

    record Template(Prompt definition, String text) {

        /** Replaces every {@code {{name}}} placeholder with the argument value given by the client. */
        String render(Map<String, String> arguments) {
            Matcher matcher = PLACEHOLDER.matcher(text);
            StringBuilder result = new StringBuilder();
            while (matcher.find()) {
                String name = matcher.group(1);
                String value = arguments == null ? null : arguments.get(name);
                matcher.appendReplacement(result, Matcher.quoteReplacement(value == null ? matcher.group() : value));
            }
            matcher.appendTail(result);
            return result.toString();
        }
    }

    private record Entry(String hash, Template template) {
    }
}
