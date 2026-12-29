package io.github.isinghayush007.jarhound.workspace;

import java.nio.file.Path;
import java.util.List;

/** Runs Maven with the given arguments in a directory and returns its failure message or warnings. */
@FunctionalInterface
interface MavenCommand {

    MavenResult run(List<String> arguments, Path directory);

    /** Outcome of one Maven run: a short failure message, and the dependency warnings Maven printed. */
    record MavenResult(String error, List<String> warnings) {

        boolean failed() {
            return error != null;
        }
    }
}
