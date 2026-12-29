package io.github.isinghayush007.jarhound.advisory;

import com.fasterxml.jackson.annotation.JsonProperty;
import io.github.isinghayush007.jarhound.common.diagnostics.DiagnosticContext;
import io.modelcontextprotocol.modern.McpSchema.CallToolRequest;
import io.modelcontextprotocol.modern.McpSchema.Tool;
import io.swagger.v3.oas.annotations.media.Schema;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.mcp.annotation.McpTool;
import org.springframework.stereotype.Component;

/** The query_vulnerabilities tool: asks OSV.dev and deps.dev about one Maven package version. */
@Component
final class AdvisoryTool {

    static final String TOOL_NAME = "query_vulnerabilities";

    private static final Logger logger = LoggerFactory.getLogger(AdvisoryTool.class);
    private static final int MAX_SUMMARY_LENGTH = 200;

    // Spring AI builds the input schema from method parameter names, and Java cannot name a
    // parameter `package`; the method takes CallToolRequest for that argument, so the input schema
    // stays hand-written while the output schema is generated from VulnerabilityReport.
    private static final Map<String, Object> INPUT_SCHEMA = Map.of(
            "type", "object",
            "properties", Map.of(
                    "package", Map.of(
                            "type", "string",
                            "description", "Maven coordinates as group:artifact, for example org.apache.logging.log4j:log4j-core."),
                    "version", Map.of(
                            "type", "string",
                            "description", "The exact version to check, for example 2.14.1.")),
            "required", List.of("package", "version"),
            "additionalProperties", false);

    private static final String DESCRIPTION =
            "Check a Maven package version for known vulnerabilities in OSV.dev, using deps.dev to "
                    + "confirm the version exists. `package` is Maven coordinates in group:artifact form, "
                    + "such as org.apache.logging.log4j:log4j-core. Returns status `vulnerable` with the "
                    + "matching advisories (most severe first), `none_known` when both sources know the "
                    + "version and no advisory matches, or `unknown` when deps.dev does not know the "
                    + "version. `unknown` means a typo or a private package, not that the package is safe. "
                    + "Each advisory has id, aliases, severity (LOW to CRITICAL, or UNKNOWN), a short "
                    + "summary, and fixedIn: the version that fixes the range containing the requested "
                    + "version, or null when that range has no fix.";

    private final OsvClient osv;
    private final DepsDevClient depsDev;

    AdvisoryTool(OsvClient osv, DepsDevClient depsDev) {
        this.osv = osv;
        this.depsDev = depsDev;
    }

    /** Refines the tool definition with the hand-written input schema, keeping Spring AI's output schema. */
    static Tool withInputSchema(Tool base) {
        Tool.Builder builder = Tool.builder(base.name(), INPUT_SCHEMA)
                .description(base.description())
                .outputSchema(base.outputSchema())
                .annotations(base.annotations());
        if (base.title() != null) {
            builder.title(base.title());
        }
        if (base.meta() != null) {
            builder.meta(base.meta());
        }
        if (base.icons() != null) {
            builder.icons(base.icons());
        }
        return builder.build();
    }

    @McpTool(
            name = TOOL_NAME,
            description = DESCRIPTION,
            generateOutputSchema = true,
            annotations = @McpTool.McpAnnotations(
                    readOnlyHint = true,
                    destructiveHint = false,
                    idempotentHint = true,
                    openWorldHint = true))
    public VulnerabilityReport queryVulnerabilities(CallToolRequest request) {
        Map<String, Object> arguments = request.arguments() == null ? Map.of() : request.arguments();
        if (!(arguments.get("package") instanceof String packageName) || !isValidPackage(packageName)) {
            throw new IllegalArgumentException("Invalid package: use group:artifact with letters, digits, '.', '_' or '-', "
                    + "for example org.apache.logging.log4j:log4j-core.");
        }
        if (!(arguments.get("version") instanceof String version) || !isValidVersion(version)) {
            throw new IllegalArgumentException("Invalid version: use a single version without spaces, slashes or control "
                    + "characters, for example 2.14.1.");
        }
        try {
            return query(packageName, version, AdvisoryToolRepository.currentDiagnostics());
        } catch (SourceException e) {
            throw e;
        } catch (RuntimeException e) {
            logger.warn("Unexpected failure checking vulnerabilities", e);
            throw new IllegalStateException("Could not check for vulnerabilities. Try again later.");
        }
    }

    /** Queries OSV.dev and deps.dev in parallel and turns their answers into the tool result. */
    private VulnerabilityReport query(String packageName, String version, DiagnosticContext diagnostics) {
        List<OsvClient.Advisory> advisories;
        boolean known;
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<List<OsvClient.Advisory>> osvTask =
                    executor.submit(() -> osv.query(packageName, version, diagnostics));
            Future<Boolean> depsDevTask =
                    executor.submit(() -> depsDev.knows(packageName, version, diagnostics));
            advisories = await(osvTask);
            known = await(depsDevTask);
        }

        if (!known) {
            return new VulnerabilityReport(packageName, version, Status.unknown, List.of());
        }
        List<Vulnerability> vulnerabilities = advisories.stream()
                .filter(Objects::nonNull)
                .filter(advisory -> advisory.withdrawn() == null || advisory.withdrawn().isBlank())
                .map(advisory -> new Vulnerability(
                        advisory.id() == null ? "" : advisory.id(),
                        advisory.aliases() == null ? List.of() : advisory.aliases(),
                        severity(advisory),
                        shortSummary(advisory.summary()),
                        VersionRanges.fixedIn(advisory.affected(), packageName, version)))
                .sorted(Comparator.comparingInt((Vulnerability vulnerability) ->
                                severityRank(vulnerability.severity())).reversed()
                        .thenComparing(Vulnerability::id))
                .toList();
        Status status = vulnerabilities.isEmpty() ? Status.none_known : Status.vulnerable;
        return new VulnerabilityReport(packageName, version, status, vulnerabilities);
    }

    private static String severity(OsvClient.Advisory advisory) {
        String severity = advisory.databaseSpecific() == null
                ? null
                : advisory.databaseSpecific().severity();
        if (severity == null || severity.isBlank()) {
            return "UNKNOWN";
        }
        return severity.strip().toUpperCase(Locale.ROOT);
    }

    private static int severityRank(String severity) {
        return switch (severity) {
            case "CRITICAL" -> 5;
            case "HIGH" -> 4;
            case "MODERATE", "MEDIUM" -> 3;
            case "LOW" -> 2;
            default -> 1;
        };
    }

    private static String shortSummary(String summary) {
        if (summary == null) {
            return "";
        }
        String oneLine = summary.strip().replaceAll("\\s+", " ");
        return oneLine.length() <= MAX_SUMMARY_LENGTH
                ? oneLine
                : oneLine.substring(0, MAX_SUMMARY_LENGTH - 3) + "...";
    }

    private static <T> T await(Future<T> future) {
        try {
            return future.get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Checking vulnerabilities was interrupted.");
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof RuntimeException runtime) {
                throw runtime;
            }
            throw new IllegalStateException("Could not check for vulnerabilities. Try again later.");
        }
    }

    private static boolean isValidPackage(String value) {
        String[] parts = value.split(":", -1);
        return parts.length == 2 && validCoordinatePart(parts[0]) && validCoordinatePart(parts[1]);
    }

    private static boolean validCoordinatePart(String part) {
        return !part.isEmpty()
                && !part.contains("..")
                && part.matches("[A-Za-z0-9][A-Za-z0-9._-]*");
    }

    private static boolean isValidVersion(String value) {
        return !value.contains("..")
                && value.matches("[A-Za-z0-9][A-Za-z0-9._+~-]*");
    }

    enum Status {
        vulnerable,
        none_known,
        unknown
    }

    record Vulnerability(
            String id,
            List<String> aliases,
            String severity,
            String summary,
            @Schema(nullable = true) String fixedIn) {
    }

    record VulnerabilityReport(
            @JsonProperty(value = "package", required = true) String packageName,
            String version,
            Status status,
            List<Vulnerability> vulnerabilities) {
    }
}
