package io.github.isinghayush007.jarhound.workspace;

/** An upgrade was refused and no file was changed; the message says why and is safe to show. */
final class EditException extends RuntimeException {

    EditException(String message) {
        super(message);
    }
}
