package io.github.isinghayush007.jarhound.advisory;

import com.fasterxml.jackson.annotation.JsonProperty;
import io.github.isinghayush007.jarhound.common.diagnostics.DiagnosticContext;
import io.swagger.v3.oas.annotations.media.Schema;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.mcp.annotation.McpTool;
import org.springframework.ai.mcp.annotation.McpToolParam;
import org.springframework.stereotype.Component;

/** The list_versions and find_safe_version tools: lists a package's versions and finds a safe upgrade. */
@Component
final class VersionTools {

    static final String LIST_VERSIONS = "list_versions";
    static final String FIND_SAFE_VERSION = "find_safe_version";

    private static final Logger logger = LoggerFactory.getLogger(VersionTools.class);
    private static final int MAX_LISTED_VERSIONS = 50;

    private static final String LIST_VERSIONS_DESCRIPTION =
            "List the versions of a Maven package, newest first in Maven's version order. `package` is "
                    + "Maven coordinates in group:artifact form, such as org.apache.logging.log4j:log4j-core. "
                    + "Returns at most the 50 newest versions with publishedAt and whether each is a "
                    + "pre-release, plus the total count, the highest stable version and the highest "
                    + "pre-release when it is newer than the highest stable version. Returns status `found`, "
                    + "or `unknown` when deps.dev does not know the package. Example arguments: "
                    + "{\"package\": \"org.apache.logging.log4j:log4j-core\"}.";

    private static final String FIND_SAFE_VERSION_DESCRIPTION =
            "Find a safe upgrade for a Maven package version: the closest stable version above it in the "
                    + "same line of builds with no known vulnerability in OSV.dev, plus the newest such "
                    + "version. `package` is Maven coordinates in group:artifact form, such as "
                    + "org.apache.logging.log4j:log4j-core; `version` is the exact version to start from. "
                    + "Returns status `upgrade_available`, `already_safe` when the asked version has no known "
                    + "vulnerability, `no_safe_version` when no higher stable version in the same line is "
                    + "safe (noting in `reason` the newest safe version from another line when one exists), "
                    + "or `unknown` when deps.dev does not know the package version. Pre-releases are "
                    + "never recommended. Example arguments: "
                    + "{\"package\": \"org.apache.logging.log4j:log4j-core\", \"version\": \"2.14.1\"}.";

    private final DepsDevClient depsDev;
    private final OsvClient osv;
    private final RecentQueries recent;
    private final RecordedAdvisories recorded;

    VersionTools(DepsDevClient depsDev, OsvClient osv, RecentQueries recent, RecordedAdvisories recorded) {
        this.depsDev = depsDev;
        this.osv = osv;
        this.recent = recent;
        this.recorded = recorded;
    }

    @McpTool(
            name = LIST_VERSIONS,
            description = LIST_VERSIONS_DESCRIPTION,
            generateOutputSchema = true,
            annotations = @McpTool.McpAnnotations(
                    readOnlyHint = true,
                    destructiveHint = false,
                    idempotentHint = true,
                    openWorldHint = true))
    public PackageVersions listVersions(
            @McpToolParam(description = "Maven coordinates as group:artifact, for example org.apache.logging.log4j:log4j-core.")
            String packageName) {
        ToolInput.requirePackage(packageName);
        try {
            return listVersions(packageName, AdvisoryToolRepository.currentDiagnostics());
        } catch (SourceException e) {
            throw e;
        } catch (RuntimeException e) {
            logger.warn("Unexpected failure listing package versions", e);
            throw new IllegalStateException("Could not look up package versions. Try again later.");
        }
    }

    @McpTool(
            name = FIND_SAFE_VERSION,
            description = FIND_SAFE_VERSION_DESCRIPTION,
            generateOutputSchema = true,
            annotations = @McpTool.McpAnnotations(
                    readOnlyHint = true,
                    destructiveHint = false,
                    idempotentHint = true,
                    openWorldHint = true))
    public SafeVersionReport findSafeVersion(
            @McpToolParam(description = "Maven coordinates as group:artifact, for example org.apache.logging.log4j:log4j-core.")
            String packageName,
            @McpToolParam(description = "The exact version to start from, for example 2.14.1.")
            String version) {
        ToolInput.requirePackage(packageName);
        ToolInput.requireVersion(version);
        try {
            return findSafeVersion(packageName, version, AdvisoryToolRepository.currentDiagnostics());
        } catch (SourceException e) {
            throw e;
        } catch (RuntimeException e) {
            logger.warn("Unexpected failure finding a safe version", e);
            throw new IllegalStateException("Could not find a safe version. Try again later.");
        }
    }

    /** Sorts deps.dev's versions newest first and picks the latest stable and newest pre-release. */
    private PackageVersions listVersions(String packageName, DiagnosticContext diagnostics) {
        Optional<List<DepsDevClient.VersionInfo>> found = depsDev.packageVersions(packageName, diagnostics);
        if (found.isEmpty()) {
            return new PackageVersions(packageName, VersionStatus.unknown, null, null, 0, List.of());
        }
        recent.recordPackage(packageName);
        List<DepsDevClient.VersionInfo> all = found.get();
        List<DepsDevClient.VersionInfo> newestFirst = all.stream()
                .sorted(Comparator.comparing(DepsDevClient.VersionInfo::version, VersionRules.mavenOrder()).reversed())
                .toList();
        boolean hasNonDateVersions = newestFirst.stream()
                .anyMatch(info -> !VersionRules.isDateVersion(info.version()));
        List<DepsDevClient.VersionInfo> headlinePool = hasNonDateVersions
                ? newestFirst.stream()
                        .filter(info -> !VersionRules.isDateVersion(info.version()))
                        .toList()
                : newestFirst;
        String latestStable = headlinePool.stream()
                .map(DepsDevClient.VersionInfo::version)
                .filter(version -> !VersionRules.isPrerelease(version))
                .findFirst()
                .orElse(null);
        String highestPrerelease = headlinePool.stream()
                .map(DepsDevClient.VersionInfo::version)
                .filter(VersionRules::isPrerelease)
                .findFirst()
                .orElse(null);
        String latestPrerelease = highestPrerelease == null
                ? null
                : (latestStable == null || VersionRules.compare(highestPrerelease, latestStable) > 0)
                        ? highestPrerelease
                        : null;
        List<VersionEntry> listed = newestFirst.stream()
                .limit(MAX_LISTED_VERSIONS)
                .map(info -> new VersionEntry(
                        info.version(), info.publishedAt(), VersionRules.isPrerelease(info.version())))
                .toList();
        return new PackageVersions(
                packageName, VersionStatus.found, latestStable, latestPrerelease, all.size(), listed);
    }

    /** Checks the asked version and every higher stable version, in its line and other lines, in one OSV.dev batch. */
    private SafeVersionReport findSafeVersion(String packageName, String version, DiagnosticContext diagnostics) {
        Optional<List<DepsDevClient.VersionInfo>> found = depsDev.packageVersions(packageName, diagnostics);
        if (found.isEmpty() || found.get().stream().noneMatch(info -> version.equals(info.version()))) {
            return new SafeVersionReport(packageName, version, SafeStatus.unknown, null, null, null,
                    "deps.dev does not have " + packageName + " version " + version + ".");
        }
        recent.recordPackage(packageName);
        String line = VersionRules.buildLine(version);
        List<String> stableAbove = found.get().stream()
                .map(DepsDevClient.VersionInfo::version)
                .filter(candidate -> !VersionRules.isPrerelease(candidate))
                .filter(candidate -> VersionRules.compare(candidate, version) > 0)
                .distinct()
                .sorted(VersionRules.mavenOrder())
                .toList();
        List<String> candidates = stableAbove.stream()
                .filter(candidate -> VersionRules.buildLine(candidate).equals(line))
                .toList();
        // Other lines are checked so a no-safe answer can name a safe version elsewhere, without offering it.
        List<String> otherLineCandidates = stableAbove.stream()
                .filter(candidate -> !VersionRules.buildLine(candidate).equals(line))
                .toList();
        List<String> queries = new ArrayList<>(stableAbove.size() + 1);
        queries.add(version);
        queries.addAll(candidates);
        queries.addAll(otherLineCandidates);
        List<Boolean> safe = osv.safeVersions(packageName, queries, diagnostics);

        boolean askedSafe = safe.get(0);
        List<String> safeAbove = new ArrayList<>();
        for (int index = 0; index < candidates.size(); index++) {
            if (safe.get(index + 1)) {
                safeAbove.add(candidates.get(index));
            }
        }
        List<String> safeOtherLines = new ArrayList<>();
        int otherOffset = candidates.size() + 1;
        for (int index = 0; index < otherLineCandidates.size(); index++) {
            if (safe.get(otherOffset + index)) {
                safeOtherLines.add(otherLineCandidates.get(index));
            }
        }
        String recordedNote = queries.stream()
                .anyMatch(queried -> recorded.affecting(packageName, queried).stream()
                        .anyMatch(advisory -> !advisory.isWithdrawn()))
                ? " A recorded demo advisory was included in this check, not a real vulnerability."
                : "";
        String newestSafe = safeAbove.isEmpty() ? null : safeAbove.get(safeAbove.size() - 1);
        if (askedSafe) {
            return new SafeVersionReport(packageName, version, SafeStatus.already_safe, null, null, newestSafe,
                    "Version " + version + " has no known vulnerability." + recordedNote);
        }
        if (safeAbove.isEmpty()) {
            String reason = "No stable version above " + version + " in the same line of builds is known to be safe.";
            if (!safeOtherLines.isEmpty()) {
                reason = "No stable version above " + version + " in the same line of builds is known to be safe, but "
                        + safeOtherLines.get(safeOtherLines.size() - 1)
                        + ", from another line of builds, is safe.";
            }
            return new SafeVersionReport(
                    packageName, version, SafeStatus.no_safe_version, null, null, null, reason + recordedNote);
        }
        String safeVersion = safeAbove.get(0);
        return new SafeVersionReport(packageName, version, SafeStatus.upgrade_available, safeVersion,
                VersionRules.majorChange(version, safeVersion), newestSafe,
                "Version " + version + " has known vulnerabilities; " + safeVersion
                        + " is the closest safe stable version above it." + recordedNote);
    }

    enum VersionStatus {
        found,
        unknown
    }

    enum SafeStatus {
        already_safe,
        upgrade_available,
        no_safe_version,
        unknown
    }

    record VersionEntry(String version, String publishedAt, boolean prerelease) {
    }

    record PackageVersions(
            @JsonProperty(value = "package", required = true) String packageName,
            VersionStatus status,
            @Schema(nullable = true) String latestStable,
            @Schema(nullable = true) String latestPrerelease,
            int total,
            List<VersionEntry> versions) {
    }

    record SafeVersionReport(
            @JsonProperty(value = "package", required = true) String packageName,
            String version,
            SafeStatus status,
            @Schema(nullable = true) String safeVersion,
            @Schema(nullable = true) Boolean majorChange,
            @Schema(nullable = true) String newestSafeVersion,
            String reason) {
    }
}
