package io.github.isinghayush007.jarhound.workspace;

import io.github.isinghayush007.jarhound.common.diagnostics.RequestDiagnostics;
import io.github.isinghayush007.jarhound.common.diagnostics.DiagnosticContext;
import io.github.isinghayush007.jarhound.workspace.WorkspaceScanner.ScanResult;
import io.github.isinghayush007.jarhound.workspace.WorkspaceScanner.ServiceInfo;
import io.modelcontextprotocol.json.McpJsonDefaults;
import io.modelcontextprotocol.modern.McpException;
import io.modelcontextprotocol.modern.McpSchema;
import io.modelcontextprotocol.modern.McpSchema.CacheScope;
import io.modelcontextprotocol.modern.McpSchema.ErrorCodes;
import io.modelcontextprotocol.modern.McpSchema.ReadResourceResult;
import io.modelcontextprotocol.modern.McpSchema.Resource;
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
import java.io.IOException;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Serves the workspace resources: the service list, one service's pom.xml and one service's dependency list. */
final class WorkspaceResourceRepository implements McpSyncResourceRepository {

    static final long LIST_TTL_MS = 300_000;
    static final long CONTENT_TTL_MS = 600_000;

    private static final String PREFIX = "repo://";
    static final String SERVICES_URI = "repo://services";
    private static final String POM_SUFFIX = "/pom.xml";
    private static final String DEPS_SUFFIX = "/dependencies";
    private static final String POM_TEMPLATE = "repo://{service}/pom.xml";
    private static final String DEPS_TEMPLATE = "repo://{service}/dependencies";
    private static final String JSON_MIME = "application/json";
    private static final String XML_MIME = "application/xml";

    private static final ResourceTemplate POM_TEMPLATE_DEFINITION = ResourceTemplate.builder(
                    POM_TEMPLATE, "Service pom.xml")
            .description("The raw pom.xml of one service, selected by service name or path.")
            .mimeType(XML_MIME)
            .build();
    private static final ResourceTemplate DEPS_TEMPLATE_DEFINITION = ResourceTemplate.builder(
                    DEPS_TEMPLATE, "Service dependencies")
            .description("The dependency list of one service as JSON, the same content as list_dependencies.")
            .mimeType(JSON_MIME)
            .build();

    private final WorkspaceScanner scanner;
    private final ServiceDependencies dependencies;
    private final RequestDiagnostics requests = new RequestDiagnostics();

    WorkspaceResourceRepository(WorkspaceScanner scanner, ServiceDependencies dependencies) {
        this.scanner = scanner;
        this.dependencies = dependencies;
    }

    @Override
    public ResourcesPage list(McpRequestContext context, String cursor) {
        if (cursor != null) {
            throw McpException.invalidParams("Unknown cursor: " + cursor);
        }
        return new ResourcesPage(resources(scanOrFail()), null, LIST_TTL_MS, CacheScope.PRIVATE);
    }

    /** The resources listed for a scan: the services list and each service's pom.xml. */
    static List<Resource> resources(ScanResult scan) {
        List<Resource> resources = new ArrayList<>();
        resources.add(Resource.builder(SERVICES_URI, "services")
                .description("The Maven services in the workspace folder as JSON, the same content as list_services.")
                .mimeType(JSON_MIME)
                .build());
        scan.services().forEach(service -> resources.add(Resource.builder(
                        PREFIX + encode(service.path()) + POM_SUFFIX,
                        service.path() + POM_SUFFIX)
                .description("The raw pom.xml of service " + service.name() + ".")
                .mimeType(XML_MIME)
                .build()));
        return List.copyOf(resources);
    }

    @Override
    public ResourceTemplatesPage listTemplates(McpRequestContext context, String cursor) {
        if (cursor != null) {
            throw McpException.invalidParams("Unknown cursor: " + cursor);
        }
        return new ResourceTemplatesPage(
                List.of(POM_TEMPLATE_DEFINITION, DEPS_TEMPLATE_DEFINITION), null, LIST_TTL_MS, CacheScope.PRIVATE);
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
            case POM_TEMPLATE -> POM_TEMPLATE_DEFINITION;
            case DEPS_TEMPLATE -> DEPS_TEMPLATE_DEFINITION;
            default -> null;
        };
        if (definition == null) {
            requests.recordFailure(
                    McpSchema.METHOD_COMPLETION_COMPLETE,
                    "uri",
                    uriTemplate,
                    McpException.invalidParams("Unknown resource template: " + uriTemplate));
            return null;
        }
        return McpSyncResourceTemplate.of(definition).withCompletionHandler((requestContext, request) ->
                requests.record(
                        McpSchema.METHOD_COMPLETION_COMPLETE,
                        "uri",
                        uriTemplate,
                        diagnostics -> ServiceCompletion.complete(scanner, request)));
    }

    @Override
    public boolean supportsSubscribe() {
        return true;
    }

    @Override
    public boolean supportsCompletion() {
        return true;
    }

    /** Reads the resource named by the URI, rejecting malformed URIs and unknown services with invalid params. */
    private ReadResourceResult read(String uri, DiagnosticContext diagnostics) {
        Parsed parsed = parse(uri);
        ScanResult scan = scanOrFail();
        String text;
        String mimeType;
        if (parsed.kind() == Kind.SERVICES) {
            text = toJson(scan);
            mimeType = JSON_MIME;
        } else {
            ServiceInfo service = resolve(scan, parsed.service(), uri);
            if (parsed.kind() == Kind.POM) {
                text = readPom(service);
                mimeType = XML_MIME;
            } else {
                text = toJson(listDependencies(service, diagnostics));
                mimeType = JSON_MIME;
            }
        }
        long ttlMs = parsed.kind() == Kind.SERVICES ? LIST_TTL_MS : CONTENT_TTL_MS;
        return ReadResourceResult.builder(List.<ResourceContents>of(
                        TextResourceContents.builder(uri, text).mimeType(mimeType).build()))
                .ttlMs(ttlMs)
                .cacheScope(CacheScope.PRIVATE)
                .build();
    }

    private static ServiceInfo resolve(ScanResult scan, String requested, String uri) {
        try {
            return scan.resolve(requested);
        } catch (ScanResult.UnknownService e) {
            throw McpException.invalidParams(e.getMessage(), Map.of("uri", uri));
        }
    }

    private Map<String, Object> listDependencies(ServiceInfo service, DiagnosticContext diagnostics) {
        try {
            return dependencies.list(service, diagnostics);
        } catch (ServiceDependencies.Failed e) {
            throw new McpException(ErrorCodes.INTERNAL_ERROR, e.getMessage());
        }
    }

    /** Reads the service's own pom.xml without following a symbolic link. */
    private String readPom(ServiceInfo service) {
        Path pom = scanner.directory(service).resolve("pom.xml");
        if (Files.isSymbolicLink(pom) || !Files.isRegularFile(pom, LinkOption.NOFOLLOW_LINKS)) {
            throw new McpException(
                    ErrorCodes.INTERNAL_ERROR,
                    "pom.xml for service " + service.path() + " is not a readable file.");
        }
        try (var in = Files.newInputStream(pom, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new McpException(
                    ErrorCodes.INTERNAL_ERROR,
                    "Could not read pom.xml for service " + service.path() + ": " + e.getMessage());
        }
    }

    private ScanResult scanOrFail() {
        try {
            return scanner.scan();
        } catch (IOException e) {
            throw new McpException(
                    ErrorCodes.INTERNAL_ERROR, "Could not read the workspace folder: " + e.getMessage());
        }
    }

    private static String toJson(Object value) {
        try {
            return McpJsonDefaults.getMapper().writeValueAsString(value);
        } catch (IOException e) {
            throw new McpException(ErrorCodes.INTERNAL_ERROR, "Could not write resource JSON: " + e.getMessage());
        }
    }

    /** Splits a resource URI into the services list or a service and the kind of its content, decoding the service once. */
    private static Parsed parse(String uri) {
        if (SERVICES_URI.equals(uri)) {
            return new Parsed(null, Kind.SERVICES);
        }
        if (!uri.startsWith(PREFIX)) {
            throw invalidUri(uri);
        }
        String rest = uri.substring(PREFIX.length());
        Kind kind;
        String suffix;
        if (rest.endsWith(POM_SUFFIX)) {
            kind = Kind.POM;
            suffix = POM_SUFFIX;
        } else if (rest.endsWith(DEPS_SUFFIX)) {
            kind = Kind.DEPENDENCIES;
            suffix = DEPS_SUFFIX;
        } else {
            throw invalidUri(uri);
        }
        String rawService = rest.substring(0, rest.length() - suffix.length());
        if (rawService.isEmpty()) {
            throw invalidUri(uri);
        }
        String service = percentDecode(rawService, uri);
        if (service.isEmpty()) {
            throw invalidUri(uri);
        }
        return new Parsed(service, kind);
    }

    private static McpException invalidUri(String uri) {
        return McpException.invalidParams(
                "Unsupported resource URI \"" + uri + "\". Use repo://services, repo://<service>/pom.xml or "
                        + "repo://<service>/dependencies, with the service name or path percent-encoded.",
                Map.of("uri", uri));
    }

    /** Decodes percent escapes once as UTF-8 and rejects raw characters that a URI must percent-encode. */
    private static String percentDecode(String raw, String uri) {
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (c <= 0x20 || c >= 0x7f || c == '/' || c == '?' || c == '#') {
                throw McpException.invalidParams(
                        "Resource URI \"" + uri + "\" must percent-encode the service name or path.",
                        Map.of("uri", uri));
            }
        }
        String decoded;
        try {
            decoded = URLDecoder.decode(raw.replace("+", "%2B"), StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            throw McpException.invalidParams(
                    "Resource URI \"" + uri + "\" has an invalid percent escape.", Map.of("uri", uri));
        }
        if (decoded.indexOf(0xFFFD) >= 0) {
            throw McpException.invalidParams(
                    "Resource URI \"" + uri + "\" has invalid percent-encoded UTF-8.", Map.of("uri", uri));
        }
        return decoded;
    }

    /** All URIs the server sends notices for for one service: pom and dependencies, by path and by unique name. */
    static ServiceUris noticeUris(ServiceInfo service, ScanResult scan) {
        Set<String> pom = new LinkedHashSet<>();
        Set<String> dependencies = new LinkedHashSet<>();
        List<String> names = new ArrayList<>();
        names.add(service.path());
        if (scan.services().stream().filter(other -> other.name().equals(service.name())).count() == 1) {
            names.add(service.name());
        }
        for (String name : names) {
            pom.add(pomUri(name));
            dependencies.add(dependenciesUri(name));
        }
        return new ServiceUris(Set.copyOf(pom), Set.copyOf(dependencies));
    }

    /** Whether a subscription acknowledgement keeps this URI: one the server sends notices for, or services. */
    static boolean accepted(String uri, ScanResult scan) {
        if (SERVICES_URI.equals(uri)) {
            return true;
        }
        try {
            Parsed parsed = parse(uri);
            ServiceInfo service = scan.resolve(parsed.service());
            ServiceUris uris = noticeUris(service, scan);
            return (parsed.kind() == Kind.POM ? uris.pom() : uris.dependencies()).contains(uri);
        } catch (McpException | ScanResult.UnknownService e) {
            return false;
        }
    }

    static String pomUri(String servicePath) {
        return PREFIX + encode(servicePath) + POM_SUFFIX;
    }

    static String dependenciesUri(String servicePath) {
        return PREFIX + encode(servicePath) + DEPS_SUFFIX;
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
    }

    private enum Kind {
        SERVICES,
        POM,
        DEPENDENCIES
    }

    private record Parsed(String service, Kind kind) {
    }

    record ServiceUris(Set<String> pom, Set<String> dependencies) {
    }
}
