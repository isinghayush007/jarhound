package io.github.isinghayush007.jarhound.workspace;

import java.nio.file.Path;
import java.util.List;

/** Runs Maven with the given arguments in a directory and returns its failure message or warnings. */
@FunctionalInterface
interface MavenCommand {

    MavenResult run(List<String> arguments, Path directory);
}
