package io.github.isinghayush007.jarhound.workspace;

import com.fasterxml.jackson.annotation.JsonProperty;
import io.github.isinghayush007.jarhound.common.diagnostics.DiagnosticContext;
import io.github.isinghayush007.jarhound.workspace.WorkspaceScanner.ScanResult;
import io.github.isinghayush007.jarhound.workspace.WorkspaceScanner.ServiceInfo;
import io.modelcontextprotocol.json.McpJsonDefaults;
import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.modern.McpException;
import io.modelcontextprotocol.modern.McpSchema.CallToolOutcome;
import io.modelcontextprotocol.modern.McpSchema.CallToolRequest;
import io.modelcontextprotocol.modern.McpSchema.CallToolResult;
import io.modelcontextprotocol.modern.McpSchema.ElicitFormRequest;
import io.modelcontextprotocol.modern.McpSchema.ElicitResult;
import io.modelcontextprotocol.modern.McpSchema.InputRequiredResult;
import io.modelcontextprotocol.modern.McpSchema.TextContent;
import io.modelcontextprotocol.modern.McpSchema.Tool;
import io.modelcontextprotocol.modern.McpSchema.ToolAnnotations;
import io.modelcontextprotocol.modern.server.InputResponses;
import io.modelcontextprotocol.modern.server.McpRequestContext;
import io.modelcontextprotocol.modern.server.McpSyncResponse;
import java.io.IOException;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import org.apache.maven.artifact.versioning.ComparableVersion;

/**
 * Sets one package to a new version in a service's own pom.xml, and asks the user when a version must be chosen or a
 * major version confirmed. The server remembers nothing between the calls: the signed request state carries it.
 */
final class ApplyUpgradeTool {

    static final String TOOL_NAME = "apply_upgrade";

    private static final String VERSION_QUESTION = "version";
    private static final String CONTINUE_QUESTION = "continue";
    private static final Pattern PACKAGE =
            Pattern.compile("[A-Za-z0-9_][A-Za-z0-9._-]{0,200}:[A-Za-z0-9_][A-Za-z0-9._-]{0,200}");
    private static final Pattern PLAIN_VERSION = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._+-]{0,200}");

    private static final Map<String, Object> INPUT_SCHEMA = Map.of(
            "type", "object",
            "properties", Map.of(
                    "service", Map.of(
                            "type", "string",
                            "description", "A service name or path from list_services."),
                    "package", Map.of(
                            "type", "string",
                            "description", "The Maven package to upgrade, as groupId:artifactId."),
                    "version", Map.of(
                            "type", "string",
                            "description", "The version to set. Pass this, or options when the user should choose."),
                    "options", Map.of(
                            "type", "array",
                            "items", Map.of("type", "string"),
                            "description", "Versions the user may choose from when version is missing.")),
            "required", List.of("service", "package"),
            "additionalProperties", false);

    private static final Map<String, Object> OUTPUT_SCHEMA = Map.of(
            "type", "object",
            "properties", Map.of(
                    "service", Map.of("type", "string"),
                    "package", Map.of("type", "string"),
                    "status", Map.of(
                            "type", "string",
                            "enum", List.of("applied", "no_change", "declined", "cancelled")),
                    "fromVersion", Map.of("type", "string"),
                    "toVersion", Map.of("type", List.of("string", "null")),
                    "file", Map.of("type", "string"),
                    "changedIn", Map.of("type", List.of("string", "null")),
                    "alsoChanges", Map.of("type", "array", "items", Map.of("type", "string")),
                    "message", Map.of("type", "string")),
            "required", List.of("service", "package", "status", "fromVersion", "toVersion", "file", "changedIn",
                    "alsoChanges", "message"));

    private static final String DESCRIPTION = """
            Upgrade one Maven package in one service's own pom.xml to a new version. `service` is a name or path from \
            `list_services`; `package` is `groupId:artifactId`. Pass `version` to set the version directly, or \
            `options` (versions the user may choose from) when `version` is missing; get options from \
            `find_safe_version` of the advisory server (the closest safe one and the newest). The workspace server \
            never looks up versions itself. When the client can ask the user, the tool asks which version when only \
            `options` was given, and asks to confirm a major version change (a different first number). Example: \
            {"service": "orders-service", "package": "org.apache.logging.log4j:log4j-core", \
            "options": ["2.25.4", "3.0.0"]}. It only changes a version and never reformats the pom.xml; edits must be \
            switched on with edits=on in workspace.properties.""";

    private final WorkspaceScanner scanner;
    private final ServiceDependencies dependencies;
    private final McpJsonMapper json = McpJsonDefaults.getMapper();

    private ApplyUpgradeTool(WorkspaceScanner scanner, ServiceDependencies dependencies) {
        this.scanner = scanner;
        this.dependencies = dependencies;
    }

    static WorkspaceTool create(
            WorkspaceScanner scanner, ServiceDependencies dependencies, WorkspaceSettings settings) {
        Tool definition = Tool.builder(TOOL_NAME, INPUT_SCHEMA)
                .description(DESCRIPTION)
                .outputSchema(OUTPUT_SCHEMA)
                .annotations(ToolAnnotations.builder()
                        .readOnlyHint(false)
                        .destructiveHint(true)
                        .idempotentHint(true)
                        .openWorldHint(true)
                        .build())
                .build();
        ApplyUpgradeTool tool = new ApplyUpgradeTool(scanner, dependencies);
        return new WorkspaceTool(
                definition,
                (context, request, diagnostics) ->
                        McpSyncResponse.result(tool.call(context, request, diagnostics)),
                settings::editsEnabled);
    }

    /** The arguments of a call. A retry must bring the same ones as the call that asked the question. */
    private record Arguments(
            String service, @JsonProperty("package") String pkg, String version, List<String> options) {
    }

    /** What is known about the upgrade so far. The fingerprint is there as soon as a question was asked. */
    private record Upgrade(
            Arguments arguments,
            String service,
            String path,
            String fromVersion,
            String toVersion,
            String fingerprint) {

        private Upgrade to(String version) {
            return new Upgrade(arguments, service, path, fromVersion, version, fingerprint);
        }

        private Upgrade withFingerprint(String value) {
            return new Upgrade(arguments, service, path, fromVersion, toVersion, value);
        }

        private boolean isMajor() {
            return isMajor(toVersion);
        }

        private boolean isMajor(String version) {
            return !version.split("[^0-9A-Za-z]")[0].equals(fromVersion.split("[^0-9A-Za-z]")[0]);
        }
    }

    private CallToolOutcome call(McpRequestContext context, CallToolRequest request, DiagnosticContext diagnostics) {
        try {
            Arguments arguments = arguments(request);
            return request.requestState() == null
                    ? start(context, arguments, diagnostics)
                    : resume(context, request, arguments, diagnostics);
        } catch (EditException e) {
            return error(e.getMessage());
        } catch (IOException e) {
            // The message of an IOException can hold the user's folder names.
            return error("Could not read or write the pom.xml: " + e.getClass().getSimpleName() + ".");
        }
    }

    private Arguments arguments(CallToolRequest request) {
        Map<String, Object> given = request.arguments() == null ? Map.of() : request.arguments();
        Arguments arguments;
        try {
            arguments = json.convertValue(given, Arguments.class);
        } catch (IllegalArgumentException e) {
            throw new EditException("The arguments do not fit the tool's input schema.");
        }
        if (arguments.service() == null || arguments.service().isBlank()) {
            throw new EditException("service must be a non-empty string.");
        }
        if (arguments.pkg() == null || !PACKAGE.matcher(arguments.pkg()).matches()) {
            throw new EditException("package must be groupId:artifactId, such as org.apache.logging.log4j:log4j-core.");
        }
        return arguments;
    }

    // ---- the two steps ----

    private CallToolOutcome start(McpRequestContext context, Arguments arguments, DiagnosticContext diagnostics)
            throws IOException {
        if (arguments.version() == null && (arguments.options() == null || arguments.options().isEmpty())) {
            throw new EditException("Pass `version` to set the version directly, or `options` with the versions the "
                    + "user may choose from.");
        }
        ServiceInfo service;
        String fromVersion;
        try {
            service = scanner.scan().resolve(arguments.service());
            fromVersion = resolvedVersion(dependencies.list(service, diagnostics), arguments.pkg());
        } catch (ScanResult.UnknownService | ServiceDependencies.Failed e) {
            throw new EditException(e.getMessage());
        }
        Upgrade upgrade =
                new Upgrade(arguments, service.name(), service.path(), fromVersion, arguments.version(), null);
        List<String> versions = arguments.version() == null ? arguments.options() : List.of(arguments.version());
        versions.forEach(version -> refuseBadVersion(version, upgrade));
        if (arguments.version() != null) {
            return proceed(context, upgrade, diagnostics);
        }
        if (!context.clientCapabilities().supportsElicitationForm()) {
            throw new EditException("This client cannot ask the user to choose a version. Ask the user in the chat, "
                    + "then call apply_upgrade again with `version` set to one of: "
                    + String.join(", ", versions) + ".");
        }
        return ask(VERSION_QUESTION, versionQuestion(upgrade), upgrade, diagnostics);
    }

    /** Continues with the user's answer. The state is signed, so only the answer and the arguments are checked. */
    private CallToolOutcome resume(
            McpRequestContext context, CallToolRequest request, Arguments arguments, DiagnosticContext diagnostics)
            throws IOException {
        Upgrade upgrade = json.readValue(request.requestState(), Upgrade.class);
        if (!upgrade.arguments().equals(arguments)) {
            throw new EditException("The arguments do not belong to the request state; start again with the original "
                    + "arguments.");
        }
        String question = upgrade.toVersion() == null ? VERSION_QUESTION : CONTINUE_QUESTION;
        ElicitResult answer = answer(request, question);
        if (answer.action() == ElicitResult.Action.CANCEL) {
            return stopped(upgrade, "cancelled", diagnostics);
        }
        if (answer.action() == ElicitResult.Action.DECLINE) {
            return stopped(upgrade, "declined", diagnostics);
        }
        if (answer.content() != null && answer.content().keySet().stream().anyMatch(key -> !key.equals(question))) {
            throw new EditException("The answer does not fit the form. Nothing was changed.");
        }
        Object value = answer.content() == null ? null : answer.content().get(question);
        if (question.equals(VERSION_QUESTION)) {
            if (!(value instanceof String version) || !arguments.options().contains(version)) {
                throw new EditException("The answer is not one of the offered versions. Nothing was changed.");
            }
            return proceed(context, upgrade.to(version), diagnostics);
        }
        if (!(value instanceof Boolean confirmed)) {
            throw new EditException("The answer must be true or false. Nothing was changed.");
        }
        return confirmed ? apply(upgrade, diagnostics) : stopped(upgrade, "declined", diagnostics);
    }

    /** The version is known: applies it, or asks first when it is a new major version. */
    private CallToolOutcome proceed(McpRequestContext context, Upgrade upgrade, DiagnosticContext diagnostics)
            throws IOException {
        String from = upgrade.fromVersion();
        String to = upgrade.toVersion();
        String pkg = upgrade.arguments().pkg();
        if (compare(to, from) == 0) {
            return result(upgrade, "no_change", null, List.of(),
                    "Package " + pkg + " is already at version " + to + "; nothing was changed.", diagnostics);
        }
        if (!upgrade.isMajor()) {
            return apply(upgrade, diagnostics);
        }
        String change = "Upgrading " + pkg + " from " + from + " to " + to + " is a major version change";
        if (!context.clientCapabilities().supportsElicitationForm()) {
            throw new EditException(change + "; this change needs a client that can ask the user to confirm. "
                    + "Nothing was changed.");
        }
        ElicitFormRequest question = form(
                change + " and may break your code. Continue?",
                CONTINUE_QUESTION,
                Map.of("type", "boolean", "title", "Continue?"));
        return ask(CONTINUE_QUESTION, question, upgrade, diagnostics);
    }

    private CallToolOutcome apply(Upgrade upgrade, DiagnosticContext diagnostics) throws IOException {
        PomEdit.Result edit;
        PomFile.EDITING.lock();
        try {
            PomFile pom = PomFile.read(scanner.root(), upgrade.path());
            if (upgrade.fingerprint() != null && !upgrade.fingerprint().equals(pom.fingerprint())) {
                throw new EditException("The pom.xml for service " + upgrade.service()
                        + " changed while the question was open. Nothing was changed; start again.");
            }
            edit = edit(pom, upgrade, upgrade.toVersion());
            pom.write(edit.text(), pom.fingerprint());
        } finally {
            PomFile.EDITING.unlock();
        }
        String message = "Upgraded " + upgrade.arguments().pkg() + " from " + upgrade.fromVersion() + " to "
                + upgrade.toVersion() + " in " + file(upgrade) + ".";
        if (!edit.alsoChanges().isEmpty()) {
            message += " The same property also changes " + String.join(", ", edit.alsoChanges()) + ".";
        }
        return result(upgrade, "applied", edit.changedIn(), edit.alsoChanges(), message, diagnostics);
    }

    private PomEdit.Result edit(PomFile pom, Upgrade upgrade, String version) throws IOException {
        String pkg = upgrade.arguments().pkg();
        refuseModules(upgrade.path(), pom.text(), pkg, new HashSet<>());
        return PomEdit.apply(pom.text(), pkg, upgrade.fromVersion(), version);
    }

    /** A version set in a module wins over the one in the service's pom.xml, so an edit there would do nothing. */
    private void refuseModules(String folder, String pom, String pkg, Set<String> seen) throws IOException {
        for (String module : PomEdit.modules(pom)) {
            String path = Path.of(folder, module).normalize().toString();
            if (!seen.add(path)) {
                continue;
            }
            String modulePom = PomFile.read(scanner.root(), path).text();
            if (PomEdit.setsVersion(modulePom, pkg)) {
                throw new EditException("Package " + pkg + " has its version set in module pom " + path
                        + "/pom.xml; cannot change it from the service's own pom.xml.");
            }
            refuseModules(path, modulePom, pkg, seen);
        }
    }

    // ---- questions and answers ----

    /** Asks only when the answer can be used: an upgrade that would be refused anyway is refused now. */
    private CallToolOutcome ask(
            String key, ElicitFormRequest question, Upgrade upgrade, DiagnosticContext diagnostics) throws IOException {
        Upgrade asked = upgrade;
        if (upgrade.fingerprint() == null) {
            PomFile pom = PomFile.read(scanner.root(), upgrade.path());
            Arguments arguments = upgrade.arguments();
            edit(pom, upgrade, arguments.version() == null ? arguments.options().getFirst() : arguments.version());
            asked = upgrade.withFingerprint(pom.fingerprint());
        }
        diagnostics.add("outcome", key.equals(VERSION_QUESTION) ? "asked_version" : "asked_major");
        return InputRequiredResult.builder()
                .elicit(key, question)
                .requestState(json.writeValueAsString(asked))
                .build();
    }

    private static ElicitFormRequest versionQuestion(Upgrade upgrade) {
        List<Map<String, String>> choices = upgrade.arguments().options().stream()
                .distinct()
                .map(version -> Map.of(
                        "const", version,
                        "title", version + " (from " + upgrade.fromVersion() + ")"
                                + (upgrade.isMajor(version) ? ", new major version" : "")))
                .toList();
        return form(
                "Which version of " + upgrade.arguments().pkg() + " should I upgrade to from "
                        + upgrade.fromVersion() + "?",
                VERSION_QUESTION,
                Map.of("type", "string", "title", "Version", "oneOf", choices));
    }

    private static ElicitFormRequest form(String message, String key, Map<String, Object> field) {
        return ElicitFormRequest.builder(message, Map.of(
                        "type", "object",
                        "properties", Map.of(key, field),
                        "required", List.of(key)))
                .build();
    }

    private ElicitResult answer(CallToolRequest request, String question) {
        ElicitResult answer;
        try {
            answer = request.inputResponses() == null
                    ? null
                    : InputResponses.get(request.inputResponses(), question, ElicitResult.class, json);
        } catch (McpException e) {
            throw new EditException("The answer to the " + question + " question does not fit the form. "
                    + "Nothing was changed.");
        }
        if (answer == null) {
            throw new EditException("An answer to the " + question + " question is missing. Nothing was changed.");
        }
        return answer;
    }

    // ---- results ----

    private static CallToolResult stopped(Upgrade upgrade, String status, DiagnosticContext diagnostics) {
        String to = upgrade.toVersion() == null ? "" : " to " + upgrade.toVersion();
        return result(upgrade, status, null, List.of(),
                "The user " + status + " the upgrade of " + upgrade.arguments().pkg() + to + ". Nothing was changed. "
                        + "Do not try again on your own; ask the user first.",
                diagnostics);
    }

    private static CallToolResult result(
            Upgrade upgrade,
            String status,
            String changedIn,
            List<String> alsoChanges,
            String message,
            DiagnosticContext diagnostics) {
        diagnostics.add("outcome", status);
        Map<String, Object> content = new LinkedHashMap<>();
        content.put("service", upgrade.service());
        content.put("package", upgrade.arguments().pkg());
        content.put("status", status);
        content.put("fromVersion", upgrade.fromVersion());
        content.put("toVersion", upgrade.toVersion());
        content.put("file", file(upgrade));
        content.put("changedIn", changedIn);
        content.put("alsoChanges", alsoChanges);
        content.put("message", message);
        return CallToolResult.builder().structuredContent(content).build();
    }

    private static CallToolResult error(String message) {
        return CallToolResult.builder()
                .addContent(TextContent.builder(message).build())
                .isError(true)
                .build();
    }

    private static String file(Upgrade upgrade) {
        return Path.of(upgrade.path(), "pom.xml").normalize().toString();
    }

    // ---- versions ----

    /** The version Maven resolved for the package. Several versions of it, by classifier, are refused. */
    private static String resolvedVersion(Map<String, Object> listed, String pkg) {
        List<String> versions = ((List<?>) listed.get("dependencies")).stream()
                .map(dependency -> (Map<?, ?>) dependency)
                .filter(dependency -> pkg.equals(dependency.get("package")))
                .map(dependency -> (String) dependency.get("version"))
                .distinct()
                .toList();
        if (versions.isEmpty()) {
            throw new EditException("Package " + pkg + " is not in the resolved dependencies of this service. "
                    + "Use list_dependencies to see its dependencies.");
        }
        if (versions.size() > 1) {
            throw new EditException("Package " + pkg + " resolves to more than one version ("
                    + String.join(", ", versions) + "); cannot choose which to change.");
        }
        return versions.getFirst();
    }

    private static void refuseBadVersion(String version, Upgrade upgrade) {
        if (version == null || !PLAIN_VERSION.matcher(version).matches()) {
            throw new EditException("Every version must be a plain version, such as 2.25.4: no property references, "
                    + "version ranges, spaces or XML.");
        }
        if (compare(version, upgrade.fromVersion()) < 0) {
            throw new EditException("Version " + version + " is lower than the current version "
                    + upgrade.fromVersion() + " of " + upgrade.arguments().pkg()
                    + "; a lower version is refused. Nothing was changed.");
        }
    }

    private static int compare(String left, String right) {
        return new ComparableVersion(left).compareTo(new ComparableVersion(right));
    }
}
