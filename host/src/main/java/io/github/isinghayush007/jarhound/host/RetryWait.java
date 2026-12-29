package io.github.isinghayush007.jarhound.host;

import java.time.Duration;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.http.HttpHeaders;
import tools.jackson.databind.JsonNode;

/** Decides how long to wait before retrying, from the headers, the provider body and the attempt. */
final class RetryWait {

    static final long MAX_WAIT_MS = 60000;
    private static final long[] DEFAULT_WAITS_MS = {1000, 2000};
    private static final Pattern RETRY_DELAY_SECONDS = Pattern.compile("^(\\d+(?:\\.\\d+)?)s$");

    private RetryWait() {
    }

    // Reads the wait the provider asked for: Retry-After seconds or date, then retryDelay, then defaults.
    static long waitMillis(HttpHeaders headers, String body, int attempt, Instant now) {
        Long fromHeader = retryAfterMillis(headers, now);
        if (fromHeader != null) {
            return fromHeader;
        }
        Long fromBody = retryDelayMillis(body);
        if (fromBody != null) {
            return fromBody;
        }
        return defaultWaitMillis(attempt);
    }

    static Long retryAfterMillis(HttpHeaders headers, Instant now) {
        if (headers == null) {
            return null;
        }
        String value = headers.getFirst(HttpHeaders.RETRY_AFTER);
        if (value == null || value.isBlank()) {
            return null;
        }
        String text = value.trim();
        try {
            long seconds = Long.parseLong(text);
            if (seconds < 0) {
                return null;
            }
            return seconds > Long.MAX_VALUE / 1000 ? Long.MAX_VALUE : seconds * 1000;
        } catch (NumberFormatException ignored) {
            // Not a number of seconds; try an HTTP date below.
        }
        try {
            Instant at = ZonedDateTime.parse(text, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant();
            return Math.max(0, Duration.between(now, at).toMillis());
        } catch (DateTimeParseException e) {
            return null;
        }
    }

    static Long retryDelayMillis(String body) {
        JsonNode error = LlmErrors.errorNode(body);
        if (error == null) {
            return null;
        }
        Long direct = parseRetryDelay(error.path("retryDelay"));
        if (direct != null) {
            return direct;
        }
        JsonNode details = error.path("details");
        if (details.isArray()) {
            for (JsonNode detail : details) {
                Long delay = parseRetryDelay(detail.path("retryDelay"));
                if (delay != null) {
                    return delay;
                }
            }
        }
        return null;
    }

    private static Long parseRetryDelay(JsonNode node) {
        if (!node.isString()) {
            return null;
        }
        Matcher matcher = RETRY_DELAY_SECONDS.matcher(node.stringValue());
        if (!matcher.matches()) {
            return null;
        }
        return Math.round(Double.parseDouble(matcher.group(1)) * 1000);
    }

    static long defaultWaitMillis(int attempt) {
        return DEFAULT_WAITS_MS[Math.min(attempt, DEFAULT_WAITS_MS.length) - 1];
    }

    static String formatWait(long millis) {
        if (millis >= 1000 && millis % 1000 == 0) {
            return (millis / 1000) + "s";
        }
        return millis + "ms";
    }
}
