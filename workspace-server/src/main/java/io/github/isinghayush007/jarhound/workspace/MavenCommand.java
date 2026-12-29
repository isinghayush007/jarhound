package io.github.isinghayush007.jarhound.workspace;

import java.nio.file.Path;
import java.util.List;

/** Runs Maven with the given arguments in a directory. Returns a short failure message, or null on success. */
@FunctionalInterface
interface MavenCommand {

    String run(List<String> arguments, Path directory);
}
