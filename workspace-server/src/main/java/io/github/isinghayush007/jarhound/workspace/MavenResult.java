package io.github.isinghayush007.jarhound.workspace;

import java.util.List;

/** Outcome of one Maven run: a short failure message, and the dependency warnings Maven printed. */
record MavenResult(String error, List<String> warnings) {

    boolean failed() {
        return error != null;
    }
}
