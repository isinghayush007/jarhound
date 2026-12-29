package io.github.isinghayush007.jarhound.common.diagnostics;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpRequest;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.client.ClientHttpRequestExecution;
import org.springframework.http.client.ClientHttpResponse;

class RestClientInterceptorTest {

    private static HttpRequest request(Map<String, Object> attributes) {
        HttpHeaders headers = new HttpHeaders();
        return new HttpRequest() {
            @Override
            public HttpMethod getMethod() {
                return HttpMethod.POST;
            }

            @Override
            public URI getURI() {
                return URI.create("http://localhost/chat/completions");
            }

            @Override
            public Map<String, Object> getAttributes() {
                return attributes;
            }

            @Override
            public HttpHeaders getHeaders() {
                return headers;
            }
        };
    }

    private static FakeResponse response(int status, String body, boolean failBody) {
        return new FakeResponse(status, body, failBody);
    }

    @Test
    void passesARequestWithoutADownstreamCallThroughUntouched() throws Exception {
        FakeResponse response = response(200, "ok", false);
        ClientHttpRequestExecution execution = (request, body) -> response;

        ClientHttpResponse result = new RestClientInterceptor()
                .intercept(request(Map.of()), new byte[0], execution);

        assertThat(result).isSameAs(response);
    }

    @Test
    void recordsASuccessfulAttemptAndBuffersItsBody() throws Exception {
        DiagnosticContext diagnostics = new DiagnosticContext();
        try (DownstreamCall call = diagnostics.downstreamCall("llm")) {
            FakeResponse response = response(200, "hello", false);
            ClientHttpResponse result = new RestClientInterceptor()
                    .intercept(
                            request(Map.of(RestClientInterceptor.DOWNSTREAM_CALL_ATTRIBUTE, call)),
                            new byte[0],
                            (req, body) -> response);

            assertThat(result.getStatusCode().value()).isEqualTo(200);
            assertThat(new String(result.getBody().readAllBytes(), StandardCharsets.UTF_8)).isEqualTo("hello");
        }

        assertThat(diagnostics.snapshot())
                .containsEntry("downstream-llm-calls", "1")
                .containsEntry("downstream-llm-failures", "0")
                .doesNotContainKey("downstream-llm-errors");
    }

    @Test
    void failsTheAttemptOnHttp300AndAbove() throws Exception {
        DiagnosticContext diagnostics = new DiagnosticContext();
        try (DownstreamCall call = diagnostics.downstreamCall("llm")) {
            new RestClientInterceptor()
                    .intercept(
                            request(Map.of(RestClientInterceptor.DOWNSTREAM_CALL_ATTRIBUTE, call)),
                            new byte[0],
                            (req, body) -> response(429, "slow down", false));
        }

        assertThat(diagnostics.snapshot())
                .containsEntry("downstream-llm-failures", "1")
                .containsEntry("downstream-llm-errors", "HTTP 429");
    }

    @Test
    void treatsAnAcceptedStatusAsAnAnswer() throws Exception {
        DiagnosticContext diagnostics = new DiagnosticContext();
        try (DownstreamCall call = diagnostics.downstreamCall("deps-dev")) {
            ClientHttpResponse result = new RestClientInterceptor()
                    .intercept(
                            request(Map.of(
                                    RestClientInterceptor.DOWNSTREAM_CALL_ATTRIBUTE,
                                    call,
                                    RestClientInterceptor.ACCEPTED_STATUSES_ATTRIBUTE,
                                    Set.of(404))),
                            new byte[0],
                            (req, body) -> response(404, "not found", false));

            assertThat(result.getStatusCode().value()).isEqualTo(404);
        }

        assertThat(diagnostics.snapshot())
                .containsEntry("downstream-deps-dev-calls", "1")
                .containsEntry("downstream-deps-dev-failures", "0")
                .doesNotContainKey("downstream-deps-dev-errors");
    }

    @Test
    void failsTheAttemptOnA3xxStatus() throws Exception {
        DiagnosticContext diagnostics = new DiagnosticContext();
        try (DownstreamCall call = diagnostics.downstreamCall("llm")) {
            new RestClientInterceptor()
                    .intercept(
                            request(Map.of(RestClientInterceptor.DOWNSTREAM_CALL_ATTRIBUTE, call)),
                            new byte[0],
                            (req, body) -> response(302, "", false));
        }

        assertThat(diagnostics.snapshot())
                .containsEntry("downstream-llm-failures", "1")
                .containsEntry("downstream-llm-errors", "HTTP 302");
    }

    @Test
    void failsTheAttemptOnATransportExceptionAndLetsErrorTextRedactSecrets() {
        DiagnosticContext diagnostics = new DiagnosticContext();
        try (DownstreamCall call = diagnostics.downstreamCall("llm")) {
            assertThatThrownBy(() -> new RestClientInterceptor()
                    .intercept(
                            request(Map.of(RestClientInterceptor.DOWNSTREAM_CALL_ATTRIBUTE, call)),
                            new byte[0],
                            (req, body) -> {
                                throw new IOException("bad key Bearer secret-key");
                            }))
                    .isInstanceOf(IOException.class);
        }

        assertThat(diagnostics.snapshot())
                .containsEntry("downstream-llm-failures", "1")
                .containsEntry("downstream-llm-errors", "bad key Bearer [redacted]");
    }

    @Test
    void failsTheAttemptWhenReadingTheBodyFails() {
        DiagnosticContext diagnostics = new DiagnosticContext();
        try (DownstreamCall call = diagnostics.downstreamCall("llm")) {
            assertThatThrownBy(() -> new RestClientInterceptor()
                    .intercept(
                            request(Map.of(RestClientInterceptor.DOWNSTREAM_CALL_ATTRIBUTE, call)),
                            new byte[0],
                            (req, body) -> response(200, null, true)))
                    .isInstanceOf(IOException.class);
        }

        assertThat(diagnostics.snapshot())
                .containsEntry("downstream-llm-failures", "1")
                .containsEntry("downstream-llm-errors", "premature EOF");
    }

    private static final class FakeResponse implements ClientHttpResponse {

        private final int status;
        private final byte[] body;
        private final boolean failBody;

        FakeResponse(int status, String body, boolean failBody) {
            this.status = status;
            this.body = body == null ? new byte[0] : body.getBytes(StandardCharsets.UTF_8);
            this.failBody = failBody;
        }

        @Override
        public HttpStatusCode getStatusCode() {
            return HttpStatusCode.valueOf(status);
        }

        @Override
        public String getStatusText() {
            return "";
        }

        @Override
        public HttpHeaders getHeaders() {
            return new HttpHeaders();
        }

        @Override
        public InputStream getBody() throws IOException {
            if (failBody) {
                throw new IOException("premature EOF");
            }
            return new ByteArrayInputStream(body);
        }

        @Override
        public void close() {
        }
    }
}
