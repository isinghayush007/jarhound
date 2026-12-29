package io.github.isinghayush007.jarhound.advisory;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import io.github.isinghayush007.jarhound.common.diagnostics.DiagnosticContext;
import io.github.isinghayush007.jarhound.common.diagnostics.DownstreamCall;
import io.github.isinghayush007.jarhound.common.diagnostics.RestClientInterceptor;
import java.net.SocketTimeoutException;
import java.net.http.HttpTimeoutException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeoutException;
import org.springframework.http.MediaType;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

/** Queries OSV.dev for a Maven package version, following result pages up to a fixed limit. */
final class OsvClient {

    static final String DOWNSTREAM_NAME = "osv";
    static final int MAX_PAGES = 10;

    private final RestClient client;
    private final JsonMapper jsonMapper;
    private final String url;
    private final long timeoutMs;

    OsvClient(RestClient client, JsonMapper jsonMapper, String url, long timeoutMs) {
        this.client = client;
        this.jsonMapper = jsonMapper;
        this.url = url;
        this.timeoutMs = timeoutMs;
    }

    /** Returns every advisory OSV.dev reports across all result pages, or throws Failure with a clean message. */
    List<Advisory> query(String packageName, String version, DiagnosticContext diagnostics) {
        List<Advisory> advisories = new ArrayList<>();
        String pageToken = null;
        for (int page = 1; page <= MAX_PAGES; page++) {
            OsvResponse response = queryPage(packageName, version, pageToken, diagnostics);
            if (response.vulns() != null) {
                advisories.addAll(response.vulns());
            }
            pageToken = response.nextPageToken();
            if (pageToken == null || pageToken.isBlank()) {
                return advisories;
            }
        }
        throw new AdvisoryTool.Failure(
                "Could not query OSV.dev: the answer needed more than " + MAX_PAGES + " pages of results.");
    }

    private OsvResponse queryPage(
            String packageName, String version, String pageToken, DiagnosticContext diagnostics) {
        Map<String, Object> request = new LinkedHashMap<>();
        request.put("package", Map.of("ecosystem", "Maven", "name", packageName));
        request.put("version", version);
        if (pageToken != null) {
            request.put("page_token", pageToken);
        }
        String body = jsonMapper.writeValueAsString(request);
        DownstreamCall call = diagnostics.downstreamCall(DOWNSTREAM_NAME);
        String responseBody;
        try {
            responseBody = client.post()
                    .uri(url)
                    .contentType(MediaType.APPLICATION_JSON)
                    .accept(MediaType.APPLICATION_JSON)
                    .attribute(RestClientInterceptor.DOWNSTREAM_CALL_ATTRIBUTE, call)
                    .body(body)
                    .retrieve()
                    .body(String.class);
        } catch (RestClientResponseException e) {
            throw new AdvisoryTool.Failure("Could not query OSV.dev: the server answered with HTTP "
                    + e.getStatusCode().value() + ".");
        } catch (RestClientException e) {
            String detail = failureDetail(e);
            call.fail(detail);
            throw new AdvisoryTool.Failure("Could not query OSV.dev: " + detail + ".");
        }
        if (responseBody == null || responseBody.isBlank()) {
            call.fail("Empty response");
            throw new AdvisoryTool.Failure("Could not query OSV.dev: the response was empty.");
        }
        try {
            OsvResponse response = jsonMapper.readValue(responseBody, OsvResponse.class);
            if (response == null) {
                call.fail("Invalid JSON");
                throw new AdvisoryTool.Failure("Could not query OSV.dev: the response was not valid JSON.");
            }
            return response;
        } catch (JacksonException | IllegalArgumentException e) {
            call.fail("Invalid JSON");
            throw new AdvisoryTool.Failure("Could not query OSV.dev: the response was not valid JSON.");
        }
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

    @JsonIgnoreProperties(ignoreUnknown = true)
    record OsvResponse(
            List<Advisory> vulns,
            @JsonProperty("next_page_token") String nextPageToken) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    record Advisory(
            String id,
            List<String> aliases,
            String summary,
            String withdrawn,
            @JsonProperty("database_specific") DatabaseSpecific databaseSpecific,
            List<Affected> affected) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    record DatabaseSpecific(String severity) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    record Affected(@JsonProperty("package") PackageInfo packageInfo, List<Range> ranges) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    record PackageInfo(String ecosystem, String name) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    record Range(String type, List<Event> events) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    record Event(
            String introduced,
            String fixed,
            @JsonProperty("last_affected") String lastAffected,
            String limit) {
    }
}
