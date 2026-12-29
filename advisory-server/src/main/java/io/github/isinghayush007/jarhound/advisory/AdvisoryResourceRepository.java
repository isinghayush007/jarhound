package io.github.isinghayush007.jarhound.advisory;

import io.github.isinghayush007.jarhound.common.diagnostics.DiagnosticContext;
import io.github.isinghayush007.jarhound.common.diagnostics.RequestDiagnostics;
import io.modelcontextprotocol.modern.McpException;
import io.modelcontextprotocol.modern.McpSchema;
import io.modelcontextprotocol.modern.McpSchema.CacheScope;
import io.modelcontextprotocol.modern.McpSchema.CompleteRequest;
import io.modelcontextprotocol.modern.McpSchema.CompleteResult;
import io.modelcontextprotocol.modern.McpSchema.CompleteResult.Completion;
import io.modelcontextprotocol.modern.McpSchema.ErrorCodes;
import io.modelcontextprotocol.modern.McpSchema.ReadResourceResult;
import io.modelcontextprotocol.modern.McpSchema.ResourceContents;
import io.modelcontextprotocol.modern.McpSchema.ResourceTemplate;
import io.modelcontextprotocol.modern.McpSchema.TextResourceContents;
import io.modelcontextprotocol.modern.server.McpRequestContext;
import io.modelcontextprotocol.modern.server.McpSyncResponse;
import io.modelcontextprotocol.modern.server.feature.McpSyncResource;
import io.modelcontextprotocol.modern.server.feature.McpSyncResourceRepository;
import io.modelcontextprotocol.modern.server.feature.McpSyncResourceTemplate;
import io.modelcontextprotocol.modern.server.feature.ResourceTemplatesPage;
import io.modelcontextprotocol.modern.server.feature.ResourcesPage;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

/** Serves advisory://{id} as Markdown and vulns://{group}/{artifact}/{version} as the tool's JSON, and completes their variables. */
@Component
final class AdvisoryResourceRepository implements McpSyncResourceRepository {

    static final long LIST_TTL_MS = 300_000L;
    static final long READ_TTL_MS = 3_600_000L;

    private static final Logger logger = LoggerFactory.getLogger(AdvisoryResourceRepository.class);
    private static final String ADVISORY_PREFIX = "advisory://";
    private static final String ADVISORY_TEMPLATE = "advisory://{id}";
    private static final String VULNS_PREFIX = "vulns://";
    private static final String VULNS_TEMPLATE = "vulns://{group}/{artifact}/{version}";
    private static final String MARKDOWN_MIME = "text/markdown";
    private static final String JSON_MIME = "application/json";
    private static final int MAX_LISTED_VERSIONS = 100;

    private static final ResourceTemplate ADVISORY_TEMPLATE_DEFINITION = ResourceTemplate.builder(
                    ADVISORY_TEMPLATE, "Advisory")
            .description("One OSV.dev advisory as Markdown text: title, id and aliases, severity, dates, affected "
                    + "Maven packages with fixed versions, details and up to ten references.")
            .mimeType(MARKDOWN_MIME)
            .build();
    private static final ResourceTemplate VULNS_TEMPLATE_DEFINITION = ResourceTemplate.builder(
                    VULNS_TEMPLATE, "Package version vulnerabilities")
            .description("The known vulnerabilities of one Maven package version as JSON, the same content as "
                    + "query_vulnerabilities.")
            .mimeType(JSON_MIME)
            .build();

    private final OsvClient osv;
    private final DepsDevClient depsDev;
    private final VulnerabilityLookup lookup;
    private final RecentQueries recent;
    private final JsonMapper jsonMapper;
    private final RequestDiagnostics requests = new RequestDiagnostics();

    AdvisoryResourceRepository(
            OsvClient osv,
            DepsDevClient depsDev,
            VulnerabilityLookup lookup,
            RecentQueries recent,
            JsonMapper jsonMapper) {
        this.osv = osv;
        this.depsDev = depsDev;
        this.lookup = lookup;
        this.recent = recent;
        this.jsonMapper = jsonMapper;
    }

    @Override
    public ResourcesPage list(McpRequestContext context, String cursor) {
        if (cursor != null) {
            throw McpException.invalidParams("Unknown cursor: " + cursor);
        }
        return new ResourcesPage(List.of(), null, LIST_TTL_MS, CacheScope.PUBLIC);
    }

    @Override
    public ResourceTemplatesPage listTemplates(McpRequestContext context, String cursor) {
        if (cursor != null) {
            throw McpException.invalidParams("Unknown cursor: " + cursor);
        }
        return new ResourceTemplatesPage(
                List.of(ADVISORY_TEMPLATE_DEFINITION, VULNS_TEMPLATE_DEFINITION), null, LIST_TTL_MS, CacheScope.PUBLIC);
    }

    @Override
    public McpSyncResource find(McpRequestContext context, String uri) {
        return McpSyncResource.of((requestContext, request) -> requests.record(
                McpSchema.METHOD_RESOURCES_READ,
                "uri",
                request.uri(),
                diagnostics -> McpSyncResponse.result(read(request.uri(), diagnostics))));
    }

    @Override
    public McpSyncResourceTemplate findTemplate(McpRequestContext context, String uriTemplate) {
        ResourceTemplate definition = switch (uriTemplate) {
            case ADVISORY_TEMPLATE -> ADVISORY_TEMPLATE_DEFINITION;
            case VULNS_TEMPLATE -> VULNS_TEMPLATE_DEFINITION;
            default -> null;
        };
        if (definition == null) {
            requests.recordFailure(
                    McpSchema.METHOD_COMPLETION_COMPLETE,
                    "uri",
                    uriTemplate,
                    McpException.invalidParams("Unknown resource template: " + uriTemplate, Map.of("uri", uriTemplate)));
            return null;
        }
        return McpSyncResourceTemplate.of(definition).withCompletionHandler((requestContext, request) ->
                requests.record(
                        McpSchema.METHOD_COMPLETION_COMPLETE,
                        "uri",
                        uriTemplate,
                        diagnostics -> complete(uriTemplate, request, diagnostics)));
    }

    @Override
    public boolean supportsCompletion() {
        return true;
    }

    /** Reads either template, rejecting malformed URIs and unknown ids with invalid params. */
    private ReadResourceResult read(String uri, DiagnosticContext diagnostics) {
        if (uri.startsWith(ADVISORY_PREFIX)) {
            String id = uri.substring(ADVISORY_PREFIX.length());
            requireAdvisoryId(id, uri);
            OsvClient.Advisory advisory = fetchAdvisory(id, uri, diagnostics);
            recent.recordAdvisoryId(id);
            return textResult(uri, AdvisoryMarkdown.render(advisory), MARKDOWN_MIME);
        }
        if (uri.startsWith(VULNS_PREFIX)) {
            Coordinates coordinates = parseCoordinates(uri.substring(VULNS_PREFIX.length()), uri);
            String packageName = coordinates.group() + ":" + coordinates.artifact();
            VulnerabilityLookup.VulnerabilityReport report;
            try {
                report = lookup.query(packageName, coordinates.version(), diagnostics);
            } catch (SourceException e) {
                throw new McpException(ErrorCodes.INTERNAL_ERROR, e.getMessage());
            } catch (RuntimeException e) {
                logger.warn("Unexpected failure reading vulnerabilities", e);
                throw new McpException(ErrorCodes.INTERNAL_ERROR, "Could not check for vulnerabilities. Try again later.");
            }
            return textResult(uri, jsonMapper.writeValueAsString(report), JSON_MIME);
        }
        throw invalidUri(uri, "use advisory://<id> or vulns://<group>/<artifact>/<version>.");
    }

    private static void requireAdvisoryId(String id, String uri) {
        try {
            ToolInput.requireAdvisoryId(id);
        } catch (IllegalArgumentException e) {
            throw McpException.invalidParams(e.getMessage(), Map.of("uri", uri));
        }
    }

    private OsvClient.Advisory fetchAdvisory(String id, String uri, DiagnosticContext diagnostics) {
        try {
            return osv.advisory(id, diagnostics)
                    .orElseThrow(() -> McpException.invalidParams("Unknown advisory: " + id, Map.of("uri", uri)));
        } catch (McpException e) {
            throw e;
        } catch (SourceException e) {
            throw new McpException(ErrorCodes.INTERNAL_ERROR, e.getMessage());
        } catch (RuntimeException e) {
            logger.warn("Unexpected failure reading advisory", e);
            throw new McpException(ErrorCodes.INTERNAL_ERROR, "Could not read the advisory. Try again later.");
        }
    }

    /** Parses the three plain coordinates of a vulns URI, refusing percent-encoding and other spellings. */
    private static Coordinates parseCoordinates(String rest, String uri) {
        if (rest.indexOf('%') >= 0) {
            throw invalidUri(uri, "do not percent-encode the coordinates; write the plain group, artifact and version "
                    + "exactly as they are.");
        }
        String[] parts = rest.split("/", -1);
        if (parts.length != 3 || parts[0].isEmpty() || parts[1].isEmpty() || parts[2].isEmpty()) {
            throw invalidUri(uri, "use vulns://<group>/<artifact>/<version> with exactly three plain parts.");
        }
        try {
            // Maven coordinates and versions keep their exact case: xerces:xercesImpl and 7.1.0-RC2 are real names.
            ToolInput.requirePackageParts(parts[0], parts[1]);
            ToolInput.requireVersion(parts[2]);
        } catch (IllegalArgumentException e) {
            throw McpException.invalidParams(e.getMessage(), Map.of("uri", uri));
        }
        return new Coordinates(parts[0], parts[1], parts[2]);
    }

    private static McpException invalidUri(String uri, String reason) {
        return McpException.invalidParams("Unsupported resource URI \"" + uri + "\": " + reason, Map.of("uri", uri));
    }

    private static ReadResourceResult textResult(String uri, String text, String mimeType) {
        return ReadResourceResult.builder(List.<ResourceContents>of(
                        TextResourceContents.builder(uri, text).mimeType(mimeType).build()))
                .ttlMs(READ_TTL_MS)
                .cacheScope(CacheScope.PUBLIC)
                .build();
    }

    private CompleteResult complete(String uriTemplate, CompleteRequest request, DiagnosticContext diagnostics) {
        String argument = request.argument().name();
        String typed = request.argument().value();
        if (ADVISORY_TEMPLATE.equals(uriTemplate)) {
            return RecentQueries.complete(recent.ids(), typed);
        }
        return switch (argument) {
            case "group" -> RecentQueries.complete(recent.groups(), typed);
            case "artifact" -> RecentQueries.complete(recent.artifacts(), typed);
            case "version" -> completeVersion(request, typed, diagnostics);
            default -> CompleteResult.of(new Completion(List.of(), 0, false));
        };
    }

    /** Completes the version from deps.dev's version list when the client sends group and artifact as context. */
    private CompleteResult completeVersion(CompleteRequest request, String typed, DiagnosticContext diagnostics) {
        Map<String, String> context = request.context() == null || request.context().arguments() == null
                ? Map.of()
                : request.context().arguments();
        String group = context.get("group");
        String artifact = context.get("artifact");
        if (group == null || artifact == null) {
            return emptyCompletion();
        }
        try {
            ToolInput.requirePackageParts(group, artifact);
        } catch (IllegalArgumentException e) {
            return emptyCompletion();
        }
        Optional<List<DepsDevClient.VersionInfo>> found;
        try {
            found = depsDev.packageVersions(group + ":" + artifact, diagnostics);
        } catch (SourceException e) {
            throw new McpException(ErrorCodes.INTERNAL_ERROR, e.getMessage());
        } catch (RuntimeException e) {
            logger.warn("Unexpected failure completing package versions", e);
            throw new McpException(ErrorCodes.INTERNAL_ERROR, "Could not look up package versions. Try again later.");
        }
        if (found.isEmpty()) {
            return emptyCompletion();
        }
        String prefix = typed == null ? "" : typed.toLowerCase(Locale.ROOT);
        List<String> matches = found.get().stream()
                .map(DepsDevClient.VersionInfo::version)
                .distinct()
                .sorted(VersionRules.mavenOrder().reversed())
                .filter(version -> version.toLowerCase(Locale.ROOT).startsWith(prefix))
                .toList();
        List<String> page = matches.size() > MAX_LISTED_VERSIONS
                ? matches.subList(0, MAX_LISTED_VERSIONS)
                : matches;
        return CompleteResult.of(new Completion(
                List.copyOf(page), matches.size(), matches.size() > MAX_LISTED_VERSIONS));
    }

    private static CompleteResult emptyCompletion() {
        return CompleteResult.of(new Completion(List.of(), 0, false));
    }

    private record Coordinates(String group, String artifact, String version) {
    }
}
