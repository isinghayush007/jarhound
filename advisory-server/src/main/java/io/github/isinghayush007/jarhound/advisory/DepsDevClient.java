package io.github.isinghayush007.jarhound.advisory;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import io.github.isinghayush007.jarhound.common.diagnostics.DiagnosticContext;
import io.github.isinghayush007.jarhound.common.diagnostics.DownstreamCall;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Reads Maven package version information from deps.dev; a 404 is an answer, not a failure. */
final class DepsDevClient {

    static final String DOWNSTREAM_NAME = "deps-dev";
    private static final Set<Integer> ACCEPTED_STATUSES = Set.of(404);

    private final SourceClient source;
    private final String baseUrl;

    DepsDevClient(RestClient client, JsonMapper jsonMapper, String baseUrl, long timeoutMs) {
        this.source = new SourceClient(client, jsonMapper, "deps.dev", timeoutMs);
        this.baseUrl = baseUrl;
    }

    /** Returns true when deps.dev has this version, false on 404, and throws SourceException on any other problem. */
    boolean knows(String packageName, String version, DiagnosticContext diagnostics) {
        try (DownstreamCall call = diagnostics.downstreamCall(DOWNSTREAM_NAME)) {
            SourceClient.Response response = source.get(versionUri(packageName, version), call, ACCEPTED_STATUSES);
            if (response.status() == 404) {
                return false;
            }
            JsonNode node = source.parse(response, call, JsonNode.class);
            if (!node.isObject()) {
                call.fail("Unexpected response");
                throw source.failure("the response was not a JSON object.");
            }
            return true;
        }
    }

    /** Returns the versions deps.dev lists for a package, or empty when deps.dev does not know it (404). */
    Optional<List<VersionInfo>> packageVersions(String packageName, DiagnosticContext diagnostics) {
        try (DownstreamCall call = diagnostics.downstreamCall(DOWNSTREAM_NAME)) {
            SourceClient.Response response = source.get(packageUri(packageName), call, ACCEPTED_STATUSES);
            if (response.status() == 404) {
                return Optional.empty();
            }
            PackageResponse parsed = source.parse(response, call, PackageResponse.class);
            List<VersionInfo> versions = parsed.versions() == null
                    ? List.of()
                    : parsed.versions().stream()
                            .filter(Objects::nonNull)
                            .filter(version -> version.versionKey() != null && version.versionKey().version() != null)
                            .map(version -> new VersionInfo(version.versionKey().version(), version.publishedAt()))
                            .toList();
            return Optional.of(versions);
        }
    }

    private URI versionUri(String packageName, String version) {
        return URI.create(packagesUrl() + "/" + encode(packageName) + "/versions/" + encode(version));
    }

    private URI packageUri(String packageName) {
        return URI.create(packagesUrl() + "/" + encode(packageName));
    }

    private String packagesUrl() {
        return baseUrl + "/v3/systems/maven/packages";
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
    }

    record VersionInfo(String version, String publishedAt) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    record PackageResponse(List<PackageVersion> versions) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    record PackageVersion(@JsonProperty("versionKey") VersionKey versionKey, String publishedAt) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    record VersionKey(String version) {
    }
}
