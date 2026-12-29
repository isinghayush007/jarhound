package io.github.isinghayush007.jarhound.advisory;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import io.github.isinghayush007.jarhound.common.diagnostics.DiagnosticContext;
import io.github.isinghayush007.jarhound.common.diagnostics.DownstreamCall;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.json.JsonMapper;

/** Queries OSV.dev for a Maven package version, following result pages up to a fixed limit. */
final class OsvClient {

    static final String DOWNSTREAM_NAME = "osv";
    static final int MAX_PAGES = 10;
    private static final Set<Integer> ACCEPTED_STATUSES = Set.of();

    private final SourceClient source;
    private final String url;

    OsvClient(RestClient client, JsonMapper jsonMapper, String url, long timeoutMs) {
        this.source = new SourceClient(client, jsonMapper, "OSV.dev", timeoutMs);
        this.url = url;
    }

    /** Returns every advisory OSV.dev reports across all result pages, or throws SourceException with a clean message. */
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
        throw source.failure("the answer needed more than " + MAX_PAGES + " pages of results.");
    }

    private OsvResponse queryPage(
            String packageName, String version, String pageToken, DiagnosticContext diagnostics) {
        Map<String, Object> request = new LinkedHashMap<>();
        request.put("package", Map.of("ecosystem", "Maven", "name", packageName));
        request.put("version", version);
        if (pageToken != null) {
            request.put("page_token", pageToken);
        }
        try (DownstreamCall call = diagnostics.downstreamCall(DOWNSTREAM_NAME)) {
            SourceClient.Response response = source.post(url, request, call, ACCEPTED_STATUSES);
            return source.parse(response, call, OsvResponse.class);
        }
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
