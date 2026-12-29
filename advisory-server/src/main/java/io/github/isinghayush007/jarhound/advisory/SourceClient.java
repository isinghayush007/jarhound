package io.github.isinghayush007.jarhound.advisory;

import io.github.isinghayush007.jarhound.common.diagnostics.DownstreamCall;
import io.github.isinghayush007.jarhound.common.diagnostics.RestClientInterceptor;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.Set;
import java.util.concurrent.TimeoutException;
import java.util.function.Function;
import org.springframework.http.MediaType;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

/** Sends one request to an external source and turns failures into a clean SourceException. */
final class SourceClient {

    private final RestClient client;
    private final JsonMapper jsonMapper;
    private final String sourceName;
    private final long timeoutMs;

    SourceClient(RestClient client, JsonMapper jsonMapper, String sourceName, long timeoutMs) {
        this.client = client;
        this.jsonMapper = jsonMapper;
        this.sourceName = sourceName;
        this.timeoutMs = timeoutMs;
    }

    record Response(int status, String body) {
    }

    /** Sends a JSON POST and returns its status and body; accepted statuses are answers, not failures. */
    Response post(String url, Object request, DownstreamCall call, Set<Integer> acceptedStatuses) {
        String body = jsonMapper.writeValueAsString(request);
        return send(
                call,
                acceptedStatuses,
                restClient -> restClient.post()
                        .uri(url)
                        .contentType(MediaType.APPLICATION_JSON)
                        .accept(MediaType.APPLICATION_JSON)
                        .body(body));
    }

    /** Sends a GET and returns its status and body; accepted statuses are answers, not failures. */
    Response get(URI uri, DownstreamCall call, Set<Integer> acceptedStatuses) {
        return send(
                call,
                acceptedStatuses,
                restClient -> restClient.get().uri(uri).accept(MediaType.APPLICATION_JSON));
    }

    /** Parses the response body as JSON into the given type, or fails the call with a SourceException. */
    <T> T parse(Response response, DownstreamCall call, Class<T> type) {
        String body = response.body();
        if (body == null || body.isBlank()) {
            call.fail("Empty response");
            throw new SourceException(sourceName, "the response was empty.");
        }
        try {
            T parsed = jsonMapper.readValue(body, type);
            if (parsed == null) {
                call.fail("Invalid JSON");
                throw new SourceException(sourceName, "the response was not valid JSON.");
            }
            return parsed;
        } catch (JacksonException | IllegalArgumentException e) {
            call.fail("Invalid JSON");
            throw new SourceException(sourceName, "the response was not valid JSON.");
        }
    }

    /** Returns a failure with this source's name and a safe one-line sentence. */
    SourceException failure(String detail) {
        return new SourceException(sourceName, detail);
    }

    private Response send(
            DownstreamCall call,
            Set<Integer> acceptedStatuses,
            Function<RestClient, RestClient.RequestHeadersSpec<?>> request) {
        try {
            Response response = request.apply(client)
                    .attribute(RestClientInterceptor.DOWNSTREAM_CALL_ATTRIBUTE, call)
                    .attribute(RestClientInterceptor.ACCEPTED_STATUSES_ATTRIBUTE, acceptedStatuses)
                    .exchange((req, raw) -> {
                        try (var stream = raw.getBody()) {
                            return new Response(
                                    raw.getStatusCode().value(),
                                    new String(stream.readAllBytes(), StandardCharsets.UTF_8));
                        }
                    });
            if (response.status() >= 300 && !acceptedStatuses.contains(response.status())) {
                throw new SourceException(sourceName, "the server answered with HTTP " + response.status() + ".");
            }
            return response;
        } catch (RestClientException e) {
            throw transportFailure(e);
        }
    }

    private SourceException transportFailure(RestClientException failure) {
        if (failure instanceof ResourceAccessException) {
            if (hasCause(failure, SocketTimeoutException.class)
                    || hasCause(failure, HttpTimeoutException.class)
                    || hasCause(failure, TimeoutException.class)) {
                return new SourceException(sourceName,
                        "the request timed out after " + timeoutMs + " ms. Try again later.");
            }
            return new SourceException(sourceName, "the service could not be reached. Try again later.");
        }
        return new SourceException(sourceName, "the response could not be read.");
    }

    private static boolean hasCause(Throwable failure, Class<? extends Throwable> type) {
        Throwable current = failure;
        while (current != null) {
            if (type.isInstance(current)) {
                return true;
            }
            if (current.getCause() == current) {
                break;
            }
            current = current.getCause();
        }
        return false;
    }
}
