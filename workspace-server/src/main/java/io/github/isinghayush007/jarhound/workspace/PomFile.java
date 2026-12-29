package io.github.isinghayush007.jarhound.workspace;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CharsetEncoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermission;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Reads, encodes, fingerprints and atomically replaces a pom.xml inside the workspace. */
final class PomFile {
    private static final Pattern XML_ENCODING = Pattern.compile("encoding\\s*=\\s*[\"']([^\"']+)[\"']");
    record Content(byte[] bytes, String text, Charset charset, byte[] bom) {}
    /** The pom.xml cannot be read or safely replaced; the message is safe to show. */
    static final class Failure extends RuntimeException {
        Failure(String message) {
            super(message);
        }
    }
    private final Path root;
    private final ConcurrentHashMap<String, ReentrantLock> locks = new ConcurrentHashMap<>();
    PomFile(Path root) {
        this.root = root;
    }
    /** Returns the pom path for a service, refusing symlinks and anything outside the workspace. */
    Path path(String servicePath, String serviceName) throws IOException {
        Path rootReal = root.toRealPath(); Path dir = rootReal.resolve(servicePath).normalize();
        if (!dir.startsWith(rootReal)) { throw new Failure("pom.xml for service " + serviceName + " is not inside the workspace."); }
        if (!Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) {
            throw new Failure("Service " + serviceName + " is no longer in the workspace; start again.");
        }
        Path dirReal = dir.toRealPath();
        if (!dirReal.equals(dir) || !dirReal.startsWith(rootReal)) { throw new Failure("pom.xml for service " + serviceName + " is not inside the workspace."); }
        Path pom = dir.resolve("pom.xml"); if (Files.isSymbolicLink(pom)) {
            throw new Failure("pom.xml for service " + serviceName + " is a symbolic link; refusing to edit it.");
        }
        if (!Files.isRegularFile(pom, LinkOption.NOFOLLOW_LINKS)) {
            throw new Failure("pom.xml for service " + serviceName + " is no longer readable; start again.");
        }
        if (!pom.toRealPath().equals(dirReal.resolve("pom.xml"))) {
            throw new Failure("pom.xml for service " + serviceName + " is a symbolic link; refusing to edit it.");
        }
        return pom;
    }
    Content read(String servicePath, String serviceName) throws IOException {
        return decode(readBytes(path(servicePath, serviceName)));
    }
    ReentrantLock lock(String servicePath) throws IOException {
        String key = path(servicePath, servicePath).toRealPath().toString();
        return locks.computeIfAbsent(key, path -> new ReentrantLock());
    }
    static byte[] readBytes(Path pom) throws IOException {
        try (InputStream in = Files.newInputStream(pom, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
            return in.readAllBytes();
        }
    }
    static Content decode(byte[] bytes) {
        byte[] bom; Charset charset; int offset; if (startsWith(bytes, 0xEF, 0xBB, 0xBF)) {
            bom = Arrays.copyOfRange(bytes, 0, 3); charset = StandardCharsets.UTF_8; offset = 3;
        } else if (startsWith(bytes, 0xFE, 0xFF)) {
            bom = Arrays.copyOfRange(bytes, 0, 2); charset = StandardCharsets.UTF_16BE; offset = 2;
        } else if (startsWith(bytes, 0xFF, 0xFE)) {
            bom = Arrays.copyOfRange(bytes, 0, 2); charset = StandardCharsets.UTF_16LE; offset = 2;
        } else {
            bom = new byte[0];
            offset = 0;
            String head = new String(bytes, 0, Math.min(bytes.length, 300), StandardCharsets.ISO_8859_1);
            Matcher matcher = XML_ENCODING.matcher(head);
            String name = matcher.find() ? matcher.group(1) : "UTF-8";
            try {
                charset = Charset.forName(name);
            } catch (RuntimeException e) {
                throw new Failure("pom.xml declares an unsupported encoding: " + name + ".");
            }
        }
        CharsetDecoder decoder = charset.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT);
        String text; try {
            text = decoder.decode(ByteBuffer.wrap(bytes, offset, bytes.length - offset)).toString();
        } catch (CharacterCodingException e) {
            throw new Failure("pom.xml is not valid " + charset.name() + " text.");
        }
        return new Content(bytes, text, charset, bom);
    }
    static byte[] encode(Content pom, String text) {
        CharsetEncoder encoder = pom.charset().newEncoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT);
        ByteBuffer buffer; try {
            buffer = encoder.encode(CharBuffer.wrap(text));
        } catch (CharacterCodingException e) {
            throw new Failure("The edited pom.xml cannot be written in its encoding " + pom.charset().name() + ".");
        }
        byte[] body = new byte[buffer.remaining()];
        buffer.get(body);
        byte[] result = new byte[pom.bom().length + body.length];
        System.arraycopy(pom.bom(), 0, result, 0, pom.bom().length);
        System.arraycopy(body, 0, result, pom.bom().length, body.length);
        return result;
    }
    static String fingerprint(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is not available", e);
        }
    }
    /** Writes through a temporary file in the same folder and moves it over the old pom, keeping its permissions. */
    void write(Path pom, byte[] newBytes) throws IOException {
        Path temp = null; try {
            temp = Files.createTempFile(pom.getParent(), ".jarhound-pom-", ".tmp");
            Files.write(temp, newBytes, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING);
            copyPermissions(pom, temp);
            if (Files.isSymbolicLink(pom)) {
                throw new Failure("pom.xml became a symbolic link; nothing was written.");
            }
            try {
                Files.move(temp, pom, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(temp, pom, StandardCopyOption.REPLACE_EXISTING);
            }
            temp = null;
        } finally {
            if (temp != null) {
                try {
                    Files.deleteIfExists(temp);
                } catch (IOException ignored) {
                    // A leftover temporary file must not replace the tool's error.
                }
            }
        }
    }
    private static void copyPermissions(Path source, Path target) throws IOException {
        Set<PosixFilePermission> permissions; try {
            permissions = Files.getPosixFilePermissions(source, LinkOption.NOFOLLOW_LINKS);
        } catch (UnsupportedOperationException e) {
            return;
        }
        try {
            Files.setPosixFilePermissions(target, permissions);
        } catch (UnsupportedOperationException ignored) {
            // The filesystem does not support POSIX permissions.
        }
    }
    private static boolean startsWith(byte[] bytes, int... prefix) {
        if (bytes.length < prefix.length) { return false; }
        for (int i = 0; i < prefix.length; i++) {
            if ((bytes[i] & 0xFF) != prefix[i]) { return false; }
        }
        return true;
    }
}
