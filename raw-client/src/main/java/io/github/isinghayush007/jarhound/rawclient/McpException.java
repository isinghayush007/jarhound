package io.github.isinghayush007.jarhound.rawclient;

/** A protocol error, a timeout, or a server that ended before answering. */
public final class McpException extends RuntimeException {

    public McpException(String message) {
        super(message);
    }

    public McpException(String message, Throwable cause) {
        super(message, cause);
    }
}
