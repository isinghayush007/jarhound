package io.github.isinghayush007.jarhound.advisory;

import io.github.isinghayush007.jarhound.common.diagnostics.DiagnosticContext;
import io.github.isinghayush007.jarhound.common.diagnostics.DownstreamCall;
import io.github.isinghayush007.jarhound.common.diagnostics.RestClientInterceptor;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.Set;
import java.util.concurrent.TimeoutException;
import org.springframework.http.MediaType;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Checks whether deps.dev knows a Maven package version; a 404 is an answer, not a failure. */
final class DepsDevClient {

    static final String DOWNSTREAM_NAME = "deps-dev";
    private static final Set<Integer> ACCEPTED_STATUSES = Set.of(404);

    private final RestClient client;
    private final JsonMapper jsonMapper;
    private final String baseUrl;
    private final long timeoutMs;

    DepsDevClient(RestClient client, JsonMapper jsonMapper, String baseUrl, long timeoutMs) {
        this.client = client;
        this.jsonMapper = jsonMapper;
        this.baseUrl = baseUrl;
        this.timeoutMs = timeoutMs;
    }

    /** Returns true when deps.dev has this version, false on 404, and throws Failure on any other problem. */
    boolean knows(String packageName, String version, DiagnosticContext diagnostics) {
        DownstreamCall call = diagnostics.downstreamCall(DOWNSTREAM_NAME);
        String responseBody;
        try {
            responseBody = client.get()
                    .uri(versionUri(packageName, version))
                    .accept(MediaType.APPLICATION_JSON)
                    .attribute(RestClientInterceptor.DOWNSTREAM_CALL_ATTRIBUTE, call)
                    .attribute(RestClientInterceptor.ACCEPTED_STATUSES_ATTRIBUTE, ACCEPTED_STATUSES)
                    .retrieve()
                    .body(String.class);
        } catch (RestClientResponseException e) {
            if (e.getStatusCode().value() == 404) {
                return false;
            }
            throw new AdvisoryTool.Failure("Could not query deps.dev: the server answered with HTTP "
                    + e.getStatusCode().value() + ".");
        } catch (RestClientException e) {
            String detail = failureDetail(e);
            call.fail(detail);
            throw new AdvisoryTool.Failure("Could not query deps.dev: " + detail + ".");
        }
        if (responseBody == null || responseBody.isBlank()) {
            call.fail("Empty response");
            throw new AdvisoryTool.Failure("Could not query deps.dev: the response was empty.");
        }
        try {
            JsonNode node = jsonMapper.readTree(responseBody);
            if (node == null || !node.isObject()) {
                call.fail("Invalid response");
                throw new AdvisoryTool.Failure("Could not query deps.dev: the response was not a JSON object.");
            }
            return true;
        } catch (JacksonException | IllegalArgumentException e) {
            call.fail("Invalid JSON");
            throw new AdvisoryTool.Failure("Could not query deps.dev: the response was not valid JSON.");
        }
    }

    private URI versionUri(String packageName, String version) {
        return URI.create(baseUrl + "/" + encode(packageName) + "/versions/" + encode(version));
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
    }

    private String failureDetail(RestClientException failure) {
        if (failure instanceof ResourceAccessException) {
            if (hasCause(failure, SocketTimeoutException.class)
                    || hasCause(failure, HttpTimeoutException.class)
                    || hasCause(failure, TimeoutException.class)) {
                return "the request timed out after " + timeoutMs + " ms. Try again later";
            }
            return "the service could not be reached. Try again later";
        }
        return "the response could not be read";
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
