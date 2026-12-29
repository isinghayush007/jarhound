package io.github.isinghayush007.jarhound.common.diagnostics;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.Set;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpRequest;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.client.ClientHttpRequestExecution;
import org.springframework.http.client.ClientHttpRequestInterceptor;
import org.springframework.http.client.ClientHttpResponse;

/** Records each HTTP attempt on the DownstreamCall the call site put on the request as an attribute. */
public final class RestClientInterceptor implements ClientHttpRequestInterceptor {

    public static final String DOWNSTREAM_CALL_ATTRIBUTE = "jarhound.downstreamCall";
    public static final String ACCEPTED_STATUSES_ATTRIBUTE = "jarhound.acceptedStatuses";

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
            call.fail(e);
            throw e;
        }
        try {
            int status = response.getStatusCode().value();
            if (status >= 300 && !isAccepted(request, status)) {
                call.fail("HTTP " + status);
            }
            byte[] responseBody;
            try (InputStream stream = response.getBody()) {
                responseBody = stream.readAllBytes();
            }
            return new BufferedResponse(response, responseBody);
        } catch (IOException e) {
            call.fail(e);
            throw e;
        }
    }

    private static boolean isAccepted(HttpRequest request, int status) {
        return request.getAttributes().get(ACCEPTED_STATUSES_ATTRIBUTE) instanceof Set<?> accepted
                && accepted.contains(status);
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
