package io.github.isinghayush007.jarhound.advisory;

import io.github.isinghayush007.jarhound.advisory.VulnerabilityLookup.VulnerabilityReport;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.mcp.annotation.McpTool;
import org.springframework.ai.mcp.annotation.McpToolParam;
import org.springframework.stereotype.Component;

/** The query_vulnerabilities tool: asks OSV.dev and deps.dev about one Maven package version. */
@Component
final class QueryVulnerabilitiesTool {

    static final String TOOL_NAME = "query_vulnerabilities";

    private static final Logger logger = LoggerFactory.getLogger(QueryVulnerabilitiesTool.class);

    private static final String DESCRIPTION =
            "Check a Maven package version for known vulnerabilities in OSV.dev, using deps.dev to "
                    + "confirm the version exists. `package` is Maven coordinates in group:artifact form, "
                    + "such as org.apache.logging.log4j:log4j-core. Returns status `vulnerable` with the "
                    + "matching advisories (most severe first), `none_known` when both sources know the "
                    + "version and no advisory matches, or `unknown` when deps.dev does not know the "
                    + "version. `unknown` means a typo or a private package, not that the package is safe. "
                    + "Each advisory has id, aliases, severity (LOW to CRITICAL, or UNKNOWN), a short "
                    + "summary, fixedIn: the version that fixes the range containing the requested "
                    + "version, or null when that range has no fix, and recorded: true when it comes from "
                    + "the local recorded demo file instead of OSV.dev. Example arguments: "
                    + "{\"package\": \"org.apache.logging.log4j:log4j-core\", \"version\": \"2.14.1\"}.";

    private final VulnerabilityLookup lookup;

    QueryVulnerabilitiesTool(VulnerabilityLookup lookup) {
        this.lookup = lookup;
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
    public VulnerabilityReport queryVulnerabilities(
            @McpToolParam(description = "Maven coordinates as group:artifact, for example org.apache.logging.log4j:log4j-core.")
            String packageName,
            @McpToolParam(description = "The exact version to check, for example 2.14.1.")
            String version) {
        ToolInput.requirePackage(packageName);
        ToolInput.requireVersion(version);
        try {
            return lookup.query(packageName, version, AdvisoryToolRepository.currentDiagnostics());
        } catch (SourceException e) {
            throw e;
        } catch (RuntimeException e) {
            logger.warn("Unexpected failure checking vulnerabilities", e);
            throw new IllegalStateException("Could not check for vulnerabilities. Try again later.");
        }
    }
}
