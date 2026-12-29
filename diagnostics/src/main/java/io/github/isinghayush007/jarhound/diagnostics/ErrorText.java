package io.github.isinghayush007.jarhound.diagnostics;

import java.util.regex.Pattern;

/** Turns an exception into one log-safe line. */
final class ErrorText {

    private static final int MAX_LENGTH = 200;
    private static final Pattern URL_QUERY = Pattern.compile(
            "(?i)((?:[a-z][a-z0-9+.-]*://|www\\.)[^\\s?]*|[^\\s?]*[./][^\\s?]*)\\?[^\\s]*");
    private static final Pattern BEARER =
            Pattern.compile("(?i)\\bBearer\\s+[A-Za-z0-9._~+/=-]+");
    private static final Pattern API_KEY = Pattern.compile(
            "(?i)([\"']?\\bapi[_-]?key\\b[\"']?)(\\s*[=:]\\s*)([\"']?)[^\\s,;&\"']+\\3");

    private ErrorText() {
    }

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

    static String sanitize(String message) {
        if (message == null || message.isBlank()) {
            return "Unknown error";
        }
        String text = message.replaceAll("\\R+", " ");
        text = URL_QUERY.matcher(text).replaceAll("$1");
        text = BEARER.matcher(text).replaceAll("Bearer [redacted]");
        text = API_KEY.matcher(text).replaceAll("$1$2$3[redacted]$3");
        text = text.trim();
        return text.length() <= MAX_LENGTH ? text : text.substring(0, MAX_LENGTH);
    }
}