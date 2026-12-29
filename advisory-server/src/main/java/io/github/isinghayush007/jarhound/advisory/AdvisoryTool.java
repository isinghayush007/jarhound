package io.github.isinghayush007.jarhound.advisory;

import io.github.isinghayush007.jarhound.common.diagnostics.DiagnosticContext;
import io.modelcontextprotocol.modern.McpSchema.CallToolRequest;
import io.modelcontextprotocol.modern.McpSchema.CallToolResult;
import io.modelcontextprotocol.modern.McpSchema.TextContent;
import io.modelcontextprotocol.modern.McpSchema.Tool;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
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

    private static final Map<String, Object> OUTPUT_SCHEMA = Map.of(
            "type", "object",
            "properties", Map.of(
                    "package", Map.of("type", "string"),
                    "version", Map.of("type", "string"),
                    "status", Map.of(
                            "type", "string",
                            "enum", List.of("vulnerable", "none_known", "unknown")),
                    "vulnerabilities", Map.of(
                            "type", "array",
                            "items", Map.of(
                                    "type", "object",
                                    "properties", Map.of(
                                            "id", Map.of("type", "string"),
                                            "aliases", Map.of(
                                                    "type", "array",
                                                    "items", Map.of("type", "string")),
                                            "severity", Map.of("type", "string"),
                                            "summary", Map.of("type", "string"),
                                            "fixedIn", Map.of("type", List.of("string", "null"))),
                                    "required", List.of("id", "aliases", "severity", "summary", "fixedIn")))),
            "required", List.of("package", "version", "status", "vulnerabilities"));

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

    /** Refines the annotated tool definition with the exact input and output schemas the tool serves. */
    static Tool withSchemas(Tool base) {
        Tool.Builder builder = Tool.builder(base.name(), INPUT_SCHEMA)
                .description(base.description())
                .outputSchema(OUTPUT_SCHEMA)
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
            annotations = @McpTool.McpAnnotations(
                    readOnlyHint = true,
                    destructiveHint = false,
                    idempotentHint = true,
                    openWorldHint = true))
    public CallToolResult queryVulnerabilities(CallToolRequest request) {
        Map<String, Object> arguments = request.arguments() == null ? Map.of() : request.arguments();
        if (!(arguments.get("package") instanceof String packageName) || !isValidPackage(packageName)) {
            return error("Invalid package: use group:artifact with letters, digits, '.', '_' or '-', "
                    + "for example org.apache.logging.log4j:log4j-core.");
        }
        if (!(arguments.get("version") instanceof String version) || !isValidVersion(version)) {
            return error("Invalid version: use a single version without spaces, slashes or control "
                    + "characters, for example 2.14.1.");
        }

        try {
            return query(packageName, version, AdvisoryToolRepository.currentDiagnostics());
        } catch (Failure e) {
            return error(e.getMessage());
        } catch (RuntimeException e) {
            logger.warn("Unexpected failure checking vulnerabilities", e);
            return error("Could not check for vulnerabilities. Try again later.");
        }
    }

    /** Queries OSV.dev and deps.dev in parallel and turns their answers into the tool result. */
    private CallToolResult query(String packageName, String version, DiagnosticContext diagnostics) {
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
            return report(packageName, version, "unknown", List.of());
        }
        List<Map<String, Object>> vulnerabilities = advisories.stream()
                .filter(Objects::nonNull)
                .filter(advisory -> advisory.withdrawn() == null || advisory.withdrawn().isBlank())
                .map(advisory -> vulnerability(advisory, packageName, version))
                .sorted(Comparator.comparingInt((Map<String, Object> entry) ->
                                severityRank((String) entry.get("severity"))).reversed()
                        .thenComparing(entry -> (String) entry.get("id")))
                .toList();
        String status = vulnerabilities.isEmpty() ? "none_known" : "vulnerable";
        return report(packageName, version, status, vulnerabilities);
    }

    /** Returns the version's vulnerabilities with fixedIn resolved, short summary included. */
    private static Map<String, Object> vulnerability(
            OsvClient.Advisory advisory, String packageName, String version) {
        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("id", advisory.id() == null ? "" : advisory.id());
        entry.put("aliases", advisory.aliases() == null ? List.of() : advisory.aliases());
        entry.put("severity", severity(advisory));
        entry.put("summary", shortSummary(advisory.summary()));
        entry.put("fixedIn", VersionRanges.fixedIn(advisory.affected(), packageName, version));
        return entry;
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

    private static CallToolResult report(
            String packageName, String version, String status, List<Map<String, Object>> vulnerabilities) {
        Map<String, Object> content = new LinkedHashMap<>();
        content.put("package", packageName);
        content.put("version", version);
        content.put("status", status);
        content.put("vulnerabilities", vulnerabilities);
        return CallToolResult.builder().structuredContent(content).build();
    }

    private static CallToolResult error(String message) {
        return CallToolResult.builder()
                .addContent(TextContent.builder(message).build())
                .isError(true)
                .build();
    }

    private static <T> T await(Future<T> future) {
        try {
            return future.get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new Failure("Checking vulnerabilities was interrupted.");
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof Failure failure) {
                throw failure;
            }
            logger.warn("Unexpected failure checking vulnerabilities", cause);
            throw new Failure("Could not check for vulnerabilities. Try again later.");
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

    /** A source failure whose message is safe to show to the LLM. */
    static final class Failure extends RuntimeException {

        Failure(String message) {
            super(message);
        }
    }
}
