package io.github.isinghayush007.jarhound.host;

/**
 * A failure with a short message for the user and a safe message for diagnostics. The diagnostic
 * message never contains provider text, the question, the answer or the key.
 */
final class LlmException extends RuntimeException {

    private final String diagnosticMessage;

    LlmException(String message) {
        this(message, message);
    }

    LlmException(String message, String diagnosticMessage) {
        super(message);
        this.diagnosticMessage = diagnosticMessage;
    }

    String diagnosticMessage() {
        return diagnosticMessage;
    }
}
