package io.github.isinghayush007.jarhound.host;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.ConnectException;
import java.net.http.HttpTimeoutException;
import java.nio.channels.ClosedChannelException;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;

class LlmClientTest {

    private static final Instant NOW = Instant.parse("2026-01-01T00:00:00Z");

    @Test
    void readsRetryAfterInSeconds() {
        HttpHeaders headers = new HttpHeaders();
        headers.set(HttpHeaders.RETRY_AFTER, "34");

        assertThat(LlmClient.retryAfterMillis(headers, NOW)).isEqualTo(34_000L);
    }

    @Test
    void readsRetryAfterAsAnHttpDate() {
        HttpHeaders headers = new HttpHeaders();
        String date = DateTimeFormatter.RFC_1123_DATE_TIME
                .format(ZonedDateTime.ofInstant(NOW.plusSeconds(45), ZoneOffset.UTC));
        headers.set(HttpHeaders.RETRY_AFTER, date);

        assertThat(LlmClient.retryAfterMillis(headers, NOW)).isEqualTo(45_000L);
    }

    @Test
    void pastRetryAfterDateMeansNoWait() {
        HttpHeaders headers = new HttpHeaders();
        String date = DateTimeFormatter.RFC_1123_DATE_TIME
                .format(ZonedDateTime.ofInstant(NOW.minusSeconds(10), ZoneOffset.UTC));
        headers.set(HttpHeaders.RETRY_AFTER, date);

        assertThat(LlmClient.retryAfterMillis(headers, NOW)).isZero();
    }

    @Test
    void readsGoogleRetryDelayFromErrorDetails() {
        String body = """
                {"error":{"code":429,"message":"Quota exceeded","status":"RESOURCE_EXHAUSTED",
                 "details":[{"@type":"type.googleapis.com/google.rpc.RetryInfo","retryDelay":"34s"}]}}
                """;

        assertThat(LlmClient.retryDelayMillis(body)).isEqualTo(34_000L);
    }

    @Test
    void readsFractionalRetryDelay() {
        String body = "{\"error\":{\"details\":[{\"retryDelay\":\"0.5s\"}]}}";

        assertThat(LlmClient.retryDelayMillis(body)).isEqualTo(500L);
    }

    @Test
    void headerWinsOverRetryDelayAndMissingValuesUseDefaultWaits() {
        HttpHeaders headers = new HttpHeaders();
        headers.set(HttpHeaders.RETRY_AFTER, "1");
        String body = "{\"error\":{\"details\":[{\"retryDelay\":\"34s\"}]}}";
        assertThat(LlmClient.waitMillis(headers, body, 1, NOW)).isEqualTo(1_000L);

        HttpHeaders empty = new HttpHeaders();
        assertThat(LlmClient.waitMillis(empty, body, 1, NOW)).isEqualTo(34_000L);
        assertThat(LlmClient.waitMillis(empty, "not json", 1, NOW)).isEqualTo(1_000L);
        assertThat(LlmClient.waitMillis(empty, "", 2, NOW)).isEqualTo(2_000L);
        assertThat(LlmClient.defaultWaitMillis(1)).isEqualTo(1_000L);
        assertThat(LlmClient.defaultWaitMillis(2)).isEqualTo(2_000L);
    }

    @Test
    void formatsWaitsInSecondsOrMilliseconds() {
        assertThat(LlmClient.formatWait(1_000)).isEqualTo("1s");
        assertThat(LlmClient.formatWait(3_600_000)).isEqualTo("3600s");
        assertThat(LlmClient.formatWait(500)).isEqualTo("500ms");
        assertThat(LlmClient.formatWait(0)).isEqualTo("0ms");
    }

    @Test
    void describesTransportFailuresInPlainWords() {
        assertThat(LlmClient.describeTransportFailure(new RuntimeException(new ConnectException())))
                .isEqualTo("connection refused");
        assertThat(LlmClient.describeTransportFailure(
                        new RuntimeException(new HttpTimeoutException("Request cancelled"))))
                .isEqualTo("connection timed out");
        assertThat(LlmClient.describeTransportFailure(new RuntimeException(new ClosedChannelException())))
                .isEqualTo("connection closed");
        assertThat(LlmClient.describeTransportFailure(new RuntimeException(new IllegalStateException())))
                .isEqualTo("connection failed");
    }
}
