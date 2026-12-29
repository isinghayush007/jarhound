package io.github.isinghayush007.jarhound.advisory;

/** A source failed; its message is one clean sentence with the source name, safe to show to the caller. */
final class SourceException extends RuntimeException {

    SourceException(String source, String detail) {
        super("Could not query " + source + ": " + detail);
    }
}
