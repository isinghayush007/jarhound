package io.github.isinghayush007.jarhound.workspace;

import java.nio.file.Path;
import java.util.List;
import java.util.function.Consumer;

/** Runs Maven with the given arguments in a directory and returns its failure message or warnings. */
interface MavenCommand {

    MavenResult run(List<String> arguments, Path directory);

    /** Runs Maven as a build with its own timeout and a listener that sees every line as it arrives. */
    BuildResult build(List<String> arguments, Path directory, long timeoutMs, Consumer<String> lineListener);

    /** Outcome of one Maven run: a short failure message, and the dependency warnings Maven printed. */
    record MavenResult(String error, List<String> warnings) {

        boolean failed() {
            return error != null;
        }
    }

    /** Outcome of one Maven build. A build that fails is an outcome, not an error. */
    record BuildResult(Status status, String error, long durationMs, List<String> warnings) {

        enum Status {
            PASSED,
            FAILED,
            TIMED_OUT,
            START_FAILED
        }

        boolean failed() {
            return status != Status.PASSED;
        }
    }
}
