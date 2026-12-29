package io.github.isinghayush007.jarhound.host;

import io.github.isinghayush007.jarhound.common.diagnostics.DownstreamCall;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpRequest;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.client.ClientHttpRequestExecution;
import org.springframework.http.client.ClientHttpRequestInterceptor;
import org.springframework.http.client.ClientHttpResponse;

/** Records each LLM HTTP attempt on the DownstreamCall the call site put on the request. */
final class LlmInterceptor implements ClientHttpRequestInterceptor {

    static final String DOWNSTREAM_CALL_ATTRIBUTE = "jarhound.downstreamCall";

    private final String apiKey;

    LlmInterceptor(String apiKey) {
        this.apiKey = apiKey;
    }

    @Override
    public ClientHttpResponse intercept(HttpRequest request, byte[] body, ClientHttpRequestExecution execution)
            throws IOException {
        Object attribute = request.getAttributes().get(DOWNSTREAM_CALL_ATTRIBUTE);
        if (!(attribute instanceof DownstreamCall call)) {
            return execution.execute(request, body);
        }
        ClientHttpResponse response;
        try {
            response = execution.execute(request, body);
        } catch (IOException | RuntimeException e) {
            call.fail(LlmClient.redactedRootCause(e, apiKey));
            throw e;
        }
        try {
            if (response.getStatusCode().value() >= 300) {
                call.fail("HTTP " + response.getStatusCode().value());
            }
            byte[] responseBody;
            try (InputStream stream = response.getBody()) {
                responseBody = stream.readAllBytes();
            }
            return new BufferedResponse(response, responseBody);
        } catch (IOException e) {
            call.fail(LlmClient.redactedRootCause(e, apiKey));
            throw e;
        }
    }

    // Keeps the original status, headers and close behaviour, but reads from buffered bytes so a
    // failure while reading the body is seen by the interceptor and fails the downstream call.
    private static final class BufferedResponse implements ClientHttpResponse {

        private final ClientHttpResponse delegate;
        private final byte[] body;

        BufferedResponse(ClientHttpResponse delegate, byte[] body) {
            this.delegate = delegate;
            this.body = body;
        }

        @Override
        public HttpStatusCode getStatusCode() throws IOException {
            return delegate.getStatusCode();
        }

        @Override
        public String getStatusText() throws IOException {
            return delegate.getStatusText();
        }

        @Override
        public HttpHeaders getHeaders() {
            return delegate.getHeaders();
        }

        @Override
        public InputStream getBody() {
            return new ByteArrayInputStream(body);
        }

        @Override
        public void close() {
            delegate.close();
        }
    }
}
