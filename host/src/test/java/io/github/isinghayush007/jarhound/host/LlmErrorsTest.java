package io.github.isinghayush007.jarhound.host;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.EOFException;
import java.io.IOException;
import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpTimeoutException;
import java.nio.channels.ClosedChannelException;
import org.junit.jupiter.api.Test;

class LlmErrorsTest {

    @Test
    void readsTheProviderMessageFromBothErrorShapes() {
        assertThat(LlmErrors.providerMessage("{\"error\":{\"message\":\"Invalid model\"}}"))
                .isEqualTo("Invalid model");
        assertThat(LlmErrors.providerMessage("""
                [{"error":{"code":400,"message":"Please pass a valid API key","status":"INVALID_ARGUMENT"}}]
                """)).isEqualTo("Please pass a valid API key");
    }

    @Test
    void returnsNoProviderMessageForUnknownShapes() {
        assertThat(LlmErrors.providerMessage(null)).isNull();
        assertThat(LlmErrors.providerMessage("")).isNull();
        assertThat(LlmErrors.providerMessage("not json")).isNull();
        assertThat(LlmErrors.providerMessage("[]")).isNull();
        assertThat(LlmErrors.providerMessage("[{\"status\":\"INVALID_ARGUMENT\"}]")).isNull();
        assertThat(LlmErrors.providerMessage("{\"error\":\"not an object\"}")).isNull();
        assertThat(LlmErrors.providerMessage("{\"error\":{\"code\":400}}")).isNull();
        assertThat(LlmErrors.providerMessage("{\"message\":\"outside error\"}")).isNull();
    }

    @Test
    void recognisesReadTimeoutsButNotConnectTimeoutsOrCuts() {
        assertThat(LlmErrors.isReadTimeout(
                        new RuntimeException(new HttpTimeoutException("Request cancelled"))))
                .isTrue();
        assertThat(LlmErrors.isReadTimeout(
                        new RuntimeException(new SocketTimeoutException("read timed out"))))
                .isTrue();
        assertThat(LlmErrors.isReadTimeout(new RuntimeException(new IOException(
                        "closed", new IOException("fixed content-length: 100, bytes received: 5",
                                new IOException("subscription cancelled"))))))
                .isTrue();
        assertThat(LlmErrors.isReadTimeout(new RuntimeException(new HttpConnectTimeoutException("connect timed out"))))
                .isFalse();
        assertThat(LlmErrors.isReadTimeout(new RuntimeException(new ConnectException())))
                .isFalse();
        assertThat(LlmErrors.isReadTimeout(new RuntimeException(new IOException(
                        "closed", new IOException("fixed content-length: 100, bytes received: 5",
                                new EOFException("EOF reached while reading"))))))
                .isFalse();
    }

    @Test
    void describesTransportFailuresInPlainWords() {
        assertThat(LlmErrors.describeTransportFailure(new RuntimeException(new ConnectException())))
                .isEqualTo("connection refused");
        assertThat(LlmErrors.describeTransportFailure(
                        new RuntimeException(new HttpTimeoutException("Request cancelled"))))
                .isEqualTo("connection timed out");
        assertThat(LlmErrors.describeTransportFailure(
                        new RuntimeException(new HttpConnectTimeoutException("connect timed out"))))
                .isEqualTo("connection timed out");
        assertThat(LlmErrors.describeTransportFailure(new RuntimeException(new ClosedChannelException())))
                .isEqualTo("connection closed");
        assertThat(LlmErrors.describeTransportFailure(
                        new RuntimeException(new EOFException("EOF reached while reading"))))
                .isEqualTo("connection closed");
        assertThat(LlmErrors.describeTransportFailure(new RuntimeException(new IllegalStateException())))
                .isEqualTo("connection failed");
    }

    @Test
    void redactsSecretsAndUnwrapsTheRootCause() {
        assertThat(LlmErrors.redact("bad key secret-123", "secret-123")).isEqualTo("bad key [redacted]");
        assertThat(LlmErrors.redact("unchanged", "")).isEqualTo("unchanged");
        assertThat(LlmErrors.redact(null, "secret")).isEmpty();
        assertThat(LlmErrors.redactedRootCause(
                        new RuntimeException("outer", new IOException("token secret-123")), "secret-123"))
                .isEqualTo("token [redacted]");
        assertThat(LlmErrors.redactedRootCause(new RuntimeException(), "secret"))
                .isEqualTo("java.lang.RuntimeException");
    }

    @Test
    void collapsesAndTruncatesToAShortLine() {
        String longLine = "word ".repeat(100);
        assertThat(LlmErrors.oneLine("line one\n line two\r\n")).isEqualTo("line one line two");
        assertThat(LlmErrors.oneLine(longLine)).hasSize(203).endsWith("...");
        assertThat(LlmErrors.oneLine(null)).isEmpty();
    }
}
