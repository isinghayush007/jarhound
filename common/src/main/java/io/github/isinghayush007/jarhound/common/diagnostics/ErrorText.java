package io.github.isinghayush007.jarhound.common.diagnostics;

import java.util.regex.Pattern;

/** Turns an exception into one log-safe line. */
final class ErrorText {

    private static final int MAX_LENGTH = 200;
    private static final Pattern URL_QUERY = Pattern.compile("(?<=\\S)\\?[^\\s\"'<>]+");
    private static final Pattern BEARER =
            Pattern.compile("(?i)\\bBearer\\s+[A-Za-z0-9._~+/=-]+");
    private static final Pattern API_KEY = Pattern.compile(
            "(?i)(\\bapi[_-]?key\\b[\"']?\\s*[=:]\\s*[\"']?)[^\\s,;&\"']+");

    private ErrorText() {
    }

    // Unwraps to the root cause and sanitizes its message, falling back to the class name when
    // the message is null.
    static String sanitize(Throwable failure) {
        if (failure == null) {
            return "Unknown error";
        }
        Throwable root = failure;
        while (root.getCause() != null && root.getCause() != root) {
            root = root.getCause();
        }
        return sanitize(root.getMessage() == null ? root.getClass().getName() : root.getMessage());
    }

    // Turns arbitrary error text into one log-safe line of at most 200 characters, with query
    // strings stripped and bearer tokens and API keys redacted.
    static String sanitize(String message) {
        if (message == null || message.isBlank()) {
            return "Unknown error";
        }
        String text = message.replaceAll("\\R+", " ");
        text = URL_QUERY.matcher(text).replaceAll("");
        text = BEARER.matcher(text).replaceAll("Bearer [redacted]");
        text = API_KEY.matcher(text).replaceAll("$1[redacted]");
        text = text.trim();
        return text.length() <= MAX_LENGTH ? text : text.substring(0, MAX_LENGTH);
    }
}