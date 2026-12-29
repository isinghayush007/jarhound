package io.github.isinghayush007.jarhound.host;

import io.modelcontextprotocol.modern.McpException;
import java.io.EOFException;
import java.io.IOException;
import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpTimeoutException;
import java.nio.channels.ClosedChannelException;
import java.util.Locale;
import java.util.concurrent.TimeoutException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Reads provider error bodies and turns transport failures into short, safe text. */
final class LlmErrors {

    private static final int ERROR_LINE_LIMIT = 200;
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private LlmErrors() {
    }

    // Returns the error object from both provider shapes: {"error": ...} and [{"error": ...}].
    static JsonNode errorNode(String body) {
        if (body == null || body.isBlank()) {
            return null;
        }
        JsonNode root;
        try {
            root = JSON.readTree(body);
        } catch (RuntimeException e) {
            return null;
        }
        if (root == null) {
            return null;
        }
        JsonNode candidate = root;
        if (root.isArray()) {
            if (root.isEmpty()) {
                return null;
            }
            candidate = root.get(0);
        }
        if (!candidate.isObject()) {
            return null;
        }
        JsonNode error = candidate.path("error");
        return error.isObject() ? error : null;
    }

    // Returns the provider's message, or null when the body is not in a known error shape.
    static String providerMessage(String body) {
        JsonNode error = errorNode(body);
        if (error == null) {
            return null;
        }
        JsonNode message = error.path("message");
        return message.isString() ? message.stringValue() : null;
    }

    // A read timeout may still be running at the provider, so the caller must not retry it.
    static boolean isReadTimeout(Throwable failure) {
        boolean subscriptionCancelled = false;
        for (Throwable current = failure; current != null;
                current = current.getCause() == current ? null : current.getCause()) {
            if (current instanceof HttpTimeoutException
                    && !(current instanceof HttpConnectTimeoutException)) {
                return true;
            }
            if (current instanceof SocketTimeoutException || current instanceof TimeoutException) {
                return true;
            }
            if (current instanceof IOException
                    && current.getMessage() != null
                    && current.getMessage().toLowerCase(Locale.ROOT).contains("subscription cancelled")) {
                subscriptionCancelled = true;
            }
        }
        return subscriptionCancelled;
    }

    // Turns JDK HttpClient and network exception chains into a short reason a user can act on.
    static String describeTransportFailure(Throwable failure) {
        boolean timeout = false;
        boolean refused = false;
        boolean closed = false;
        for (Throwable current = failure; current != null;
                current = current.getCause() == current ? null : current.getCause()) {
            if (current instanceof HttpTimeoutException
                    || current instanceof SocketTimeoutException
                    || current instanceof TimeoutException) {
                timeout = true;
            }
            if (current instanceof ConnectException) {
                refused = true;
            }
            if (current instanceof ClosedChannelException
                    || current instanceof EOFException
                    || (current instanceof IOException && isClosedMessage(current.getMessage()))) {
                closed = true;
            }
        }
        if (timeout) {
            return "connection timed out";
        }
        if (refused) {
            return "connection refused";
        }
        if (closed) {
            return "connection closed";
        }
        return "connection failed";
    }

    // Short reason for a failed MCP connection or tool call: the server's own message, a
    // transport reason, or the root cause's message when the answer itself was not usable.
    static String describeMcpFailure(Throwable failure) {
        if (failure instanceof McpException mcp && mcp.getMessage() != null && !mcp.getMessage().isBlank()) {
            return oneLine(mcp.getMessage());
        }
        String transport = describeTransportFailure(failure);
        if (!"connection failed".equals(transport)) {
            return transport;
        }
        return oneLine(redactedRootCause(failure, null));
    }

    private static boolean isClosedMessage(String message) {
        if (message == null) {
            return false;
        }
        String lower = message.toLowerCase(Locale.ROOT);
        return lower.contains("closed")
                || lower.contains("premature eof")
                || lower.contains("eof reached")
                || lower.contains("fixed content-length")
                || lower.contains("subscription cancelled");
    }

    static String redact(String text, String secret) {
        if (text == null) {
            return "";
        }
        if (secret == null || secret.isBlank()) {
            return text;
        }
        return text.replace(secret, "[redacted]");
    }

    static String redactedRootCause(Throwable failure, String secret) {
        Throwable root = failure;
        while (root.getCause() != null && root.getCause() != root) {
            root = root.getCause();
        }
        String message = root.getMessage() == null ? root.getClass().getName() : root.getMessage();
        return redact(message, secret);
    }

    static String oneLine(String text) {
        if (text == null) {
            return "";
        }
        String collapsed = text.replaceAll("\\s+", " ").trim();
        return collapsed.length() <= ERROR_LINE_LIMIT
                ? collapsed
                : collapsed.substring(0, ERROR_LINE_LIMIT) + "...";
    }
}
