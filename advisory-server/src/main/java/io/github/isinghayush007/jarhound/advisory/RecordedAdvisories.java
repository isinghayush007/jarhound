package io.github.isinghayush007.jarhound.advisory;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

/**
 * Loads recorded advisories from JARHOUND_ADVISORY_RECORDED_FILE, adds them to answers with a
 * recorded marker, and watches the file for changes.
 */
@Component
final class RecordedAdvisories {

    private static final Logger logger = LoggerFactory.getLogger(RecordedAdvisories.class);
    private static final long POLL_INTERVAL_MS = 200;

    private final JsonMapper jsonMapper;
    private final Path file;
    private final CopyOnWriteArrayList<Runnable> listeners = new CopyOnWriteArrayList<>();

    private volatile List<Recorded> entries = List.of();
    private volatile byte[] lastSeen;
    private volatile String lastReadError;
    private volatile boolean running = true;
    private Thread watcher;

    RecordedAdvisories(JsonMapper jsonMapper, @Value("${jarhound.advisory.recorded-file:}") String path) {
        this.jsonMapper = jsonMapper;
        this.file = path == null || path.isBlank() ? null : Paths.get(path);
    }

    @PostConstruct
    void start() {
        if (file == null) {
            return;
        }
        logger.info("Recorded advisory mode is on: reading advisories from {}.", file.toAbsolutePath());
        loadInitial();
        watcher = Thread.ofVirtual().name("advisory-recorded-watch").start(this::watch);
    }

    @PreDestroy
    void stop() {
        running = false;
        if (watcher != null) {
            watcher.interrupt();
        }
    }

    void onChange(Runnable listener) {
        listeners.add(listener);
    }

    Optional<OsvClient.Advisory> byId(String id) {
        for (Recorded recorded : entries) {
            if (id != null && id.equals(recorded.advisory().id())) {
                return Optional.of(recorded.advisory().withRecorded(true));
            }
        }
        return Optional.empty();
    }

    /** Returns the recorded advisories, marked as recorded, that list this package version. */
    List<OsvClient.Advisory> affecting(String packageName, String version) {
        return entries.stream()
                .filter(recorded -> VersionRanges.affects(recorded.advisory().affected(), packageName, version))
                .map(recorded -> recorded.advisory().withRecorded(true))
                .toList();
    }

    /** Returns one fingerprint entry per recorded advisory that lists this package version. */
    List<OsvClient.AdvisoryRef> refsFor(String packageName, String version) {
        return entries.stream()
                .filter(recorded -> VersionRanges.affects(recorded.advisory().affected(), packageName, version))
                .map(recorded -> new OsvClient.AdvisoryRef(
                        recorded.advisory().id(), "recorded:" + recorded.fingerprint()))
                .toList();
    }

    private void loadInitial() {
        if (!Files.exists(file)) {
            logger.info("Recorded advisory file {} does not exist yet; waiting for it.", file);
            return;
        }
        byte[] bytes;
        try {
            bytes = Files.readAllBytes(file);
            lastSeen = bytes;
        } catch (IOException e) {
            lastReadError = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            logger.warn("Could not read the recorded advisory file {}: {}", file, lastReadError);
            return;
        }
        try {
            entries = parse(bytes);
            logger.info("Loaded {} recorded advisories from {}.", entries.size(), file);
        } catch (RuntimeException e) {
            logger.warn("Recorded advisory file {} is not valid JSON yet; starting with none.", file);
        }
    }

    private void watch() {
        while (running) {
            try {
                Thread.sleep(POLL_INTERVAL_MS);
            } catch (InterruptedException e) {
                return;
            }
            if (!running) {
                return;
            }
            try {
                poll();
            } catch (RuntimeException e) {
                logger.warn("Could not check the recorded advisory file {}: {}", file, e.getMessage());
            }
        }
    }

    // Reads the file when it has changed: missing clears the recorded advisories, valid JSON
    // replaces them and wakes the check, invalid or empty JSON keeps the last good set.
    private void poll() {
        if (!Files.exists(file)) {
            if (lastSeen != null) {
                lastSeen = null;
                boolean hadEntries = !entries.isEmpty();
                entries = List.of();
                logger.info("Recorded advisory file {} was removed; cleared the recorded advisories.", file);
                if (hadEntries) {
                    notifyListeners();
                }
            }
            return;
        }
        byte[] bytes;
        try {
            bytes = Files.readAllBytes(file);
            lastReadError = null;
        } catch (IOException e) {
            String message = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            if (!message.equals(lastReadError)) {
                lastReadError = message;
                logger.warn("Could not read the recorded advisory file {}: {}", file, message);
            }
            return;
        }
        if (lastSeen != null && Arrays.equals(bytes, lastSeen)) {
            return;
        }
        lastSeen = bytes;
        try {
            entries = parse(bytes);
            logger.info("Loaded {} recorded advisories from {}.", entries.size(), file);
            notifyListeners();
        } catch (RuntimeException e) {
            logger.warn("Recorded advisory file {} is not valid JSON; keeping the last good advisories.", file);
        }
    }

    private List<Recorded> parse(byte[] bytes) {
        if (bytes.length == 0) {
            throw new IllegalArgumentException("the file is empty");
        }
        AdvisoryFile parsed = jsonMapper.readValue(bytes, AdvisoryFile.class);
        if (parsed == null || parsed.vulns() == null) {
            throw new IllegalArgumentException("missing vulns");
        }
        List<Recorded> result = new ArrayList<>();
        for (OsvClient.Advisory advisory : parsed.vulns()) {
            if (advisory == null || advisory.id() == null || advisory.id().isBlank()) {
                throw new IllegalArgumentException("advisory without id");
            }
            String serialized = jsonMapper.writeValueAsString(advisory.withRecorded(false));
            result.add(new Recorded(advisory, sha256(serialized)));
        }
        return List.copyOf(result);
    }

    private void notifyListeners() {
        listeners.forEach(Runnable::run);
    }

    private static String sha256(String value) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(value.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is not available", e);
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    record AdvisoryFile(List<OsvClient.Advisory> vulns) {
    }

    private record Recorded(OsvClient.Advisory advisory, String fingerprint) {
    }
}
