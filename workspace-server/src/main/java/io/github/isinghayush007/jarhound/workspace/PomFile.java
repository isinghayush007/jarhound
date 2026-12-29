package io.github.isinghayush007.jarhound.workspace;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.NotDirectoryException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.concurrent.locks.ReentrantLock;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** The text of a pom.xml inside the workspace, with what is needed to write it back in the same encoding. */
record PomFile(Path path, String text, Charset charset, boolean byteOrderMark, String fingerprint) {

    private static final Pattern XML_ENCODING = Pattern.compile("^\\s*<\\?xml[^>]*encoding\\s*=\\s*[\"']([^\"']+)");
    private static final String BYTE_ORDER_MARK = "\uFEFF";
    // The file lock throws OverlappingFileLockException for a second thread of this process, so this lock is needed first.
    static final ReentrantLock EDITING = new ReentrantLock();
    private static final Path LOCK_FILE =
            Path.of(System.getProperty("java.io.tmpdir"), "jarhound-" + System.getProperty("user.name") + ".lock");

    /** Reads the pom.xml of a folder of the workspace; one outside it or behind a symbolic link is refused. */
    static PomFile read(Path workspace, String folder) throws IOException {
        Path root = workspace.toRealPath();
        Path path = root.resolve(folder).resolve("pom.xml").normalize();
        byte[] bytes;
        try {
            if (!path.startsWith(root) || !path.toRealPath().equals(path)) {
                throw new EditException("The pom.xml of " + folder
                        + " is outside the workspace or behind a symbolic link.");
            }
            bytes = Files.readAllBytes(path);
        } catch (NoSuchFileException | NotDirectoryException e) {
            throw new EditException("The pom.xml of " + folder + " is no longer there; start again.");
        }
        Matcher declared = XML_ENCODING.matcher(new String(bytes, StandardCharsets.ISO_8859_1));
        String encoding = declared.find() ? declared.group(1) : "UTF-8";
        try {
            Charset charset = Charset.forName(encoding);
            String text = charset.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
            boolean byteOrderMark = text.startsWith(BYTE_ORDER_MARK);
            return new PomFile(path, byteOrderMark ? text.substring(1) : text, charset, byteOrderMark, sha256(bytes));
        } catch (CharacterCodingException | IllegalArgumentException e) {
            throw new EditException("The pom.xml of " + folder + " is not valid " + encoding + " text.");
        }
    }

    /** Replaces the file in one step, so that nobody ever sees half of it, and keeps its permissions. */
    void write(String newText, String expectedFingerprint) throws IOException {
        ByteBuffer encoded;
        try {
            encoded = charset.newEncoder().encode(CharBuffer.wrap((byteOrderMark ? BYTE_ORDER_MARK : "") + newText));
        } catch (CharacterCodingException e) {
            throw new EditException("The new pom.xml cannot be written as " + charset + ".");
        }
        byte[] bytes = new byte[encoded.remaining()];
        encoded.get(bytes);
        Path temporary = Files.createTempFile(path.getParent(), ".jarhound-pom-", ".tmp");
        try {
            Files.write(temporary, bytes);
            try {
                Files.setPosixFilePermissions(temporary, Files.getPosixFilePermissions(path));
            } catch (UnsupportedOperationException ignored) {
                // Non-POSIX filesystem: keep the temporary file's permissions.
            }
            EDITING.lock();
            try (FileChannel channel = FileChannel.open(LOCK_FILE, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
                    FileLock ignored = channel.lock()) {
                // The lock is for other JarHound servers; the comparison is for editors.
                if (!expectedFingerprint.equals(sha256(Files.readAllBytes(path)))) {
                    throw new EditException("The pom.xml changed while the upgrade was being made; start again.");
                }
                Files.move(temporary, path, StandardCopyOption.ATOMIC_MOVE);
            } finally {
                EDITING.unlock();
            }
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    private static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
