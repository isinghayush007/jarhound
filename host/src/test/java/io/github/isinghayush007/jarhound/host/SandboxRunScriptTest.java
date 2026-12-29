package io.github.isinghayush007.jarhound.host;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Checks that a jar started in another folder finds sandbox/run.sh up from the jar. */
class SandboxRunScriptTest {

    @TempDir
    private Path workDir;

    @Test
    void findsRunScriptUpFromAJarWhenStartedInAnEmptyFolder() throws Exception {
        Path repo = Files.createDirectories(workDir.resolve("repo"));
        Path script = repo.resolve("sandbox/run.sh");
        Files.createDirectories(script.getParent());
        Files.writeString(script, "#!/bin/sh\n");
        Path jar = repo.resolve("host/target/sandbox-test.jar");
        Files.createDirectories(jar.getParent());
        writeJar(jar, SandboxSession.class, RunScriptProbe.class);

        String output = runProbe(jar);

        assertThat(Path.of(output)).isEqualTo(script.toRealPath());
    }

    @Test
    void missingRunScriptGivesAClearError() throws Exception {
        Path repo = Files.createDirectories(workDir.resolve("repo"));
        Path jar = repo.resolve("host/target/sandbox-test.jar");
        Files.createDirectories(jar.getParent());
        writeJar(jar, SandboxSession.class, RunScriptProbe.class);

        String output = runProbe(jar);

        assertThat(output)
                .isEqualTo("ERROR Could not find sandbox/run.sh; run JarHound from its repository");
    }

    // Runs the probe from an empty working folder with the test jar first on the classpath.
    private String runProbe(Path jar) throws Exception {
        Path empty = Files.createDirectories(workDir.resolve("empty"));
        ProcessBuilder builder = new ProcessBuilder(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp",
                jar + java.io.File.pathSeparator + System.getProperty("java.class.path"),
                RunScriptProbe.class.getName());
        builder.directory(empty.toFile());
        builder.redirectErrorStream(true);
        Process process = builder.start();
        try {
            assertThat(process.waitFor(15, TimeUnit.SECONDS)).isTrue();
        } finally {
            if (process.isAlive()) {
                process.destroyForcibly();
            }
        }
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8).strip();
        assertThat(process.exitValue()).as(output).isZero();
        return output;
    }

    private static void writeJar(Path jar, Class<?>... classes) throws IOException {
        try (JarOutputStream out = new JarOutputStream(Files.newOutputStream(jar))) {
            for (Class<?> type : classes) {
                String path = type.getName().replace('.', '/') + ".class";
                out.putNextEntry(new JarEntry(path));
                try (InputStream in = type.getClassLoader().getResourceAsStream(path)) {
                    assertThat(in).as(path).isNotNull();
                    in.transferTo(out);
                }
                out.closeEntry();
            }
        }
    }

    public static class RunScriptProbe {
        public static void main(String[] args) {
            try {
                System.out.println(SandboxSession.findRunScript());
            } catch (RuntimeException e) {
                System.out.println("ERROR " + e.getMessage());
            }
        }
    }
}
