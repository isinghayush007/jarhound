package io.github.isinghayush007.jarhound.workspace;

import io.github.isinghayush007.jarhound.common.diagnostics.DiagnosticContext;
import io.github.isinghayush007.jarhound.workspace.PomEdit.EditException;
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
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CharsetEncoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermission;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.apache.maven.artifact.versioning.ComparableVersion;

/** Applies a version upgrade to one service's own pom.xml, asking the user at most two questions on the way. */
final class ApplyUpgradeTool {

    static final String TOOL_NAME = "apply_upgrade";

    private static final String KEY_VERSION = "version";
    private static final String KEY_CONTINUE = "continue";
    private static final Pattern PACKAGE = Pattern.compile("^[A-Za-z0-9_][A-Za-z0-9._-]*:[A-Za-z0-9_][A-Za-z0-9._-]*$");
    private static final Pattern PLAIN_VERSION = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._+-]*");
    private static final Pattern XML_ENCODING = Pattern.compile("encoding\\s*=\\s*[\"']([^\"']+)[\"']");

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

    private static final Map<String, Object> OUTPUT_SCHEMA = outputSchema();

    private static final String DESCRIPTION =
            "Upgrade one Maven package in one service's own pom.xml to a new version. `service` is a name "
                    + "or path from `list_services`; `package` is `groupId:artifactId`. Pass `version` to set "
                    + "the version directly, or `options` (versions the user may choose from) when `version` "
                    + "is missing; get options from `find_safe_version` of the advisory server (the closest "
                    + "safe one and the newest). The workspace server never looks up versions itself. When the "
                    + "client can ask the user, the tool asks which version when only `options` was given, and "
                    + "asks to confirm a major version change (a different first number). Example: "
                    + "{\"service\": \"orders-service\", \"package\": \"org.apache.logging.log4j:log4j-core\", "
                    + "\"options\": [\"2.25.4\", \"3.0.0\"]}. It only changes a version and never reformats the "
                    + "pom.xml; edits must be switched on with edits=on in workspace.properties.";

    private final WorkspaceScanner scanner;
    private final ServiceDependencies dependencies;
    private final WorkspaceSettings settings;
    private final McpJsonMapper json = McpJsonDefaults.getMapper();
    private final ConcurrentHashMap<String, ReentrantLock> locks = new ConcurrentHashMap<>();

    private ApplyUpgradeTool(WorkspaceScanner scanner, ServiceDependencies dependencies, WorkspaceSettings settings) {
        this.scanner = scanner;
        this.dependencies = dependencies;
        this.settings = settings;
    }

    static WorkspaceTool create(WorkspaceScanner scanner, ServiceDependencies dependencies, WorkspaceSettings settings) {
        ApplyUpgradeTool tool = new ApplyUpgradeTool(scanner, dependencies, settings);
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
        return new WorkspaceTool(
                definition,
                (context, request, diagnostics) -> tool.call(context, request, diagnostics),
                settings::editsEnabled);
    }

    private static Map<String, Object> outputSchema() {
        Map<String, Object> properties = new LinkedHashMap<>();
        properties.put("service", Map.of("type", "string"));
        properties.put("package", Map.of("type", "string"));
        properties.put("status", Map.of(
                "type", "string",
                "enum", List.of("applied", "no_change", "declined", "cancelled")));
        properties.put("fromVersion", Map.of("type", "string"));
        properties.put("toVersion", Map.of("type", List.of("string", "null")));
        properties.put("file", Map.of("type", "string"));
        properties.put("changedIn", Map.of("type", List.of("string", "null")));
        properties.put("alsoChanges", Map.of("type", "array", "items", Map.of("type", "string")));
        properties.put("message", Map.of("type", "string"));
        return Map.of(
                "type", "object",
                "properties", properties,
                "required", List.copyOf(properties.keySet()));
    }

    private CallToolOutcome call(
            McpRequestContext context, CallToolRequest request, DiagnosticContext diagnostics) {
        try {
            return execute(context, request, diagnostics);
        } catch (ToolFailure | EditException e) {
            return error(e.getMessage());
        } catch (IOException e) {
            return error("Could not access the pom.xml: " + oneLine(e.getMessage()));
        }
    }

    private CallToolOutcome execute(
            McpRequestContext context, CallToolRequest request, DiagnosticContext diagnostics)
            throws IOException, EditException {
        Map<String, Object> arguments = request.arguments() == null ? Map.of() : request.arguments();
        String serviceArg = requiredString(arguments, "service");
        String pkg = requiredString(arguments, "package");
        if (!PACKAGE.matcher(pkg).matches() || pkg.length() > 500) {
            throw new ToolFailure("package must be groupId:artifactId, such as "
                    + "org.apache.logging.log4j:log4j-core.");
        }
        String versionArg = optionalString(arguments, "version");
        List<String> rawOptions = optionalStringList(arguments, "options");
        if (versionArg != null) {
            requirePlainVersion(versionArg, "version");
        }
        if (rawOptions != null) {
            for (String option : rawOptions) {
                if (option == null) {
                    throw new ToolFailure("options must be a list of version strings.");
                }
            }
            rawOptions = List.copyOf(rawOptions);
        }

        if (request.requestState() != null) {
            State state = readState(request.requestState());
            if (!belongsToState(state, serviceArg, pkg, versionArg, rawOptions)) {
                throw new ToolFailure("The arguments do not belong to the request state; start again with the "
                        + "original arguments.");
            }
            return continueFromState(context, request, state, diagnostics);
        }
        if (request.inputResponses() != null && !request.inputResponses().isEmpty()) {
            throw new ToolFailure("inputResponses were sent without requestState; start again.");
        }
        return startFresh(context, serviceArg, pkg, versionArg, rawOptions, diagnostics);
    }

    // ---- first call: resolve the service and decide which question, if any, is needed ----

    private CallToolOutcome startFresh(
            McpRequestContext context,
            String serviceArg,
            String pkg,
            String versionArg,
            List<String> rawOptions,
            DiagnosticContext diagnostics)
            throws IOException, EditException {
        if (versionArg == null && (rawOptions == null || rawOptions.isEmpty())) {
            throw new ToolFailure("Pass `version` to set the version directly, or `options` with the versions the "
                    + "user may choose from.");
        }

        ScanResult scan;
        try {
            scan = scanner.scan();
        } catch (IOException e) {
            throw new ToolFailure("Could not read the workspace folder: " + oneLine(e.getMessage()));
        }
        ServiceInfo service;
        try {
            service = scan.resolve(serviceArg);
        } catch (ScanResult.UnknownService e) {
            throw new ToolFailure(e.getMessage());
        }
        Map<String, Object> listed;
        try {
            listed = dependencies.list(service, diagnostics);
        } catch (ServiceDependencies.Failed e) {
            throw new ToolFailure(e.getMessage());
        }
        String fromVersion = resolvedVersion(listed, pkg, service);

        if (versionArg != null) {
            int order = compareVersions(versionArg, fromVersion);
            if (order < 0) {
                throw new ToolFailure("Version " + versionArg + " is lower than the current version "
                        + fromVersion + " of " + pkg + "; a lower version is refused. Nothing was changed.");
            }
            if (order == 0) {
                return result(service.name(), service.path(), pkg, "no_change", fromVersion, versionArg,
                        null, List.of(), "Package " + pkg + " is already at version " + versionArg
                                + "; nothing was changed.", diagnostics);
            }
            if (isMajor(fromVersion, versionArg)) {
                if (!context.clientCapabilities().supportsElicitationForm()) {
                    throw new ToolFailure(majorNeedsClient(pkg, fromVersion, versionArg));
                }
                PomContent pom = readPom(service.path(), service.name());
                checkModules(service.path(), service.name(), pom.text(), pkg);
                PomEdit.apply(pom.text(), pkg, fromVersion, versionArg);
                State state = new State(serviceArg, service.name(), service.path(), pkg, fromVersion,
                        versionArg, rawOptions, versionArg, fingerprint(pom.bytes()));
                return inputRequired(KEY_CONTINUE, continueQuestion(pkg, fromVersion, versionArg), state,
                        "asked_major", diagnostics);
            }
            return applyFresh(service, pkg, fromVersion, versionArg, diagnostics);
        }

        List<String> offered = validateOptions(rawOptions, fromVersion, pkg);
        if (!context.clientCapabilities().supportsElicitationForm()) {
            throw new ToolFailure("This client cannot ask the user to choose a version. Ask the user in the chat, "
                    + "then call apply_upgrade again with `version` set to one of: "
                    + String.join(", ", offered) + ".");
        }
        PomContent pom = readPom(service.path(), service.name());
        checkModules(service.path(), service.name(), pom.text(), pkg);
        State state = new State(serviceArg, service.name(), service.path(), pkg, fromVersion,
                null, rawOptions, null, fingerprint(pom.bytes()));
        return inputRequired(KEY_VERSION, versionQuestion(pkg, fromVersion, offered), state, "asked_version",
                diagnostics);
    }

    // ---- retries: open the state, validate the answer and continue or finish ----

    private CallToolOutcome continueFromState(
            McpRequestContext context, CallToolRequest request, State state, DiagnosticContext diagnostics)
            throws IOException, EditException {
        if (state.chosenVersion() == null) {
            ElicitResult answer = answer(request.inputResponses(), KEY_VERSION);
            if (answer.action() == ElicitResult.Action.DECLINE) {
                return stopped(state, "declined", null, diagnostics);
            }
            if (answer.action() == ElicitResult.Action.CANCEL) {
                return stopped(state, "cancelled", null, diagnostics);
            }
            String chosen = acceptedVersion(answer);
            List<String> offered = offeredFromState(state);
            if (!offered.contains(chosen)) {
                throw new ToolFailure("The chosen version was not offered. Nothing was changed.");
            }
            requirePlainVersion(chosen, "version");
            int order = compareVersions(chosen, state.fromVersion());
            if (order < 0) {
                throw new ToolFailure("Version " + chosen + " is lower than the current version "
                        + state.fromVersion() + " of " + state.pkg() + "; a lower version is refused. Nothing was changed.");
            }
            if (order == 0) {
                return result(state.serviceName(), state.servicePath(), state.pkg(), "no_change",
                        state.fromVersion(), chosen, null, List.of(), "Package " + state.pkg()
                                + " is already at version " + chosen + "; nothing was changed.", diagnostics);
            }
            State chosenState = new State(state.service(), state.serviceName(), state.servicePath(), state.pkg(),
                    state.fromVersion(), state.version(), state.options(), chosen, state.fingerprint());
            if (isMajor(state.fromVersion(), chosen)) {
                if (!context.clientCapabilities().supportsElicitationForm()) {
                    throw new ToolFailure(majorNeedsClient(state.pkg(), state.fromVersion(), chosen));
                }
                checkUnchanged(state);
                return inputRequired(KEY_CONTINUE, continueQuestion(state.pkg(), state.fromVersion(), chosen),
                        chosenState, "asked_major", diagnostics);
            }
            return applyState(state, chosen, diagnostics);
        }

        ElicitResult answer = answer(request.inputResponses(), KEY_CONTINUE);
        if (answer.action() == ElicitResult.Action.DECLINE) {
            return stopped(state, "declined", state.chosenVersion(), diagnostics);
        }
        if (answer.action() == ElicitResult.Action.CANCEL) {
            return stopped(state, "cancelled", state.chosenVersion(), diagnostics);
        }
        boolean keep = acceptedBoolean(answer);
        if (!keep) {
            return stopped(state, "declined", state.chosenVersion(), diagnostics);
        }
        String chosen = state.chosenVersion();
        requirePlainVersion(chosen, "version");
        if (compareVersions(chosen, state.fromVersion()) < 0) {
            throw new ToolFailure("Version " + chosen + " is lower than the current version "
                    + state.fromVersion() + " of " + state.pkg() + "; a lower version is refused. Nothing was changed.");
        }
        return applyState(state, chosen, diagnostics);
    }

    /** Re-reads the pom under a per-file lock, checks the fingerprint, edits and writes atomically. */
    private CallToolOutcome applyState(State state, String chosen, DiagnosticContext diagnostics)
            throws IOException, EditException {
        ReentrantLock lock = lockFor(state.servicePath());
        lock.lock();
        try {
            PomContent pom = checkUnchanged(state);
            PomEdit.Result edit = PomEdit.apply(pom.text(), state.pkg(), state.fromVersion(), chosen);
            byte[] newBytes = encode(pom, edit.text());
            writePom(pomPath(state.servicePath()), newBytes);
            String file = fileOf(state.servicePath());
            return result(state.serviceName(), state.servicePath(), state.pkg(), "applied",
                    state.fromVersion(), chosen, edit.changedIn(), edit.alsoChanges(),
                    appliedMessage(state.pkg(), state.fromVersion(), chosen, file, edit), diagnostics);
        } finally {
            lock.unlock();
        }
    }

    /** Applies an upgrade on the first call (no question is open), reading the file under the lock. */
    private CallToolOutcome applyFresh(
            ServiceInfo service, String pkg, String fromVersion, String chosen, DiagnosticContext diagnostics)
            throws IOException, EditException {
        ReentrantLock lock = lockFor(service.path());
        lock.lock();
        try {
            PomContent pom = readPom(service.path(), service.name());
            checkModules(service.path(), service.name(), pom.text(), pkg);
            PomEdit.Result edit = PomEdit.apply(pom.text(), pkg, fromVersion, chosen);
            byte[] newBytes = encode(pom, edit.text());
            writePom(pomPath(service.path()), newBytes);
            String file = fileOf(service.path());
            String message = appliedMessage(pkg, fromVersion, chosen, file, edit);
            return result(service.name(), service.path(), pkg, "applied", fromVersion, chosen,
                    edit.changedIn(), edit.alsoChanges(), message, diagnostics);
        } finally {
            lock.unlock();
        }
    }

    private PomContent checkUnchanged(State state) throws IOException, EditException {
        PomContent pom = readPom(state.servicePath(), state.serviceName());
        if (!fingerprint(pom.bytes()).equals(state.fingerprint())) {
            throw new ToolFailure("The pom.xml for service " + state.serviceName()
                    + " changed while the question was open. Nothing was changed; start again.");
        }
        checkModules(state.servicePath(), state.serviceName(), pom.text(), state.pkg());
        return pom;
    }

    // ---- answers and questions ----

    private ElicitResult answer(Map<String, Object> inputResponses, String key) {
        if (inputResponses == null) {
            throw new ToolFailure("An answer to the " + key + " question is missing. Nothing was changed.");
        }
        ElicitResult answer;
        try {
            answer = InputResponses.get(inputResponses, key, ElicitResult.class, json);
        } catch (McpException e) {
            throw new ToolFailure("The answer does not fit the form: " + oneLine(e.getMessage())
                    + ". Nothing was changed.");
        }
        if (answer == null) {
            throw new ToolFailure("An answer to the " + key + " question is missing. Nothing was changed.");
        }
        return answer;
    }

    private static String acceptedVersion(ElicitResult answer) {
        Map<String, Object> content = answer.content();
        if (content == null || !content.keySet().equals(Set.of(KEY_VERSION))) {
            throw new ToolFailure("The answer is missing the version. Nothing was changed.");
        }
        Object value = content.get(KEY_VERSION);
        if (!(value instanceof String version)) {
            throw new ToolFailure("The answer must be one of the offered versions. Nothing was changed.");
        }
        return version;
    }

    private static boolean acceptedBoolean(ElicitResult answer) {
        Map<String, Object> content = answer.content();
        if (content == null || !content.keySet().equals(Set.of(KEY_CONTINUE))) {
            throw new ToolFailure("The answer is missing the confirmation. Nothing was changed.");
        }
        Object value = content.get(KEY_CONTINUE);
        if (!(value instanceof Boolean keep)) {
            throw new ToolFailure("The answer must be true or false. Nothing was changed.");
        }
        return keep;
    }

    private static ElicitFormRequest versionQuestion(String pkg, String fromVersion, List<String> offered) {
        List<Map<String, String>> choices = offered.stream()
                .map(version -> Map.of(
                        "const", version,
                        "title", version + " (from " + fromVersion + ")"
                                + (isMajor(fromVersion, version) ? " — new major version" : "")))
                .toList();
        Map<String, Object> field = Map.of(
                "type", "string",
                "title", "Version",
                "oneOf", choices);
        Map<String, Object> schema = Map.of(
                "type", "object",
                "properties", Map.of(KEY_VERSION, field),
                "required", List.of(KEY_VERSION));
        return ElicitFormRequest.builder(
                        "Which version of " + pkg + " should I upgrade to from " + fromVersion + "?", schema)
                .build();
    }

    private static ElicitFormRequest continueQuestion(String pkg, String fromVersion, String chosen) {
        Map<String, Object> field = Map.of(
                "type", "boolean",
                "title", "Continue?");
        Map<String, Object> schema = Map.of(
                "type", "object",
                "properties", Map.of(KEY_CONTINUE, field),
                "required", List.of(KEY_CONTINUE));
        return ElicitFormRequest.builder(
                        "Upgrade " + pkg + " from " + fromVersion + " to " + chosen
                                + "? This is a major version change and may break your code.",
                        schema)
                .build();
    }

    private CallToolOutcome inputRequired(
            String key,
            ElicitFormRequest form,
            State state,
            String outcome,
            DiagnosticContext diagnostics) {
        diagnostics.add("outcome", outcome);
        InputRequiredResult result = InputRequiredResult.builder()
                .elicit(key, form)
                .requestState(writeState(state))
                .build();
        return result;
    }

    private CallToolOutcome stopped(
            State state, String status, String chosen, DiagnosticContext diagnostics) {
        String message = "The user " + (status.equals("declined") ? "declined" : "cancelled")
                + " the upgrade of " + state.pkg()
                + (chosen == null ? "" : " to " + chosen)
                + ". Nothing was changed. Do not try again on your own; ask the user first.";
        return result(state.serviceName(), state.servicePath(), state.pkg(), status, state.fromVersion(),
                chosen, null, List.of(), message, diagnostics);
    }

    private static String majorNeedsClient(String pkg, String fromVersion, String chosen) {
        return "Upgrading " + pkg + " from " + fromVersion + " to " + chosen
                + " is a major version change; this change needs a client that can ask the user to confirm. "
                + "Nothing was changed.";
    }

    private static List<String> validateOptions(List<String> rawOptions, String fromVersion, String pkg) {
        if (rawOptions == null || rawOptions.isEmpty()) {
            throw new ToolFailure("options must list at least one version.");
        }
        LinkedHashSet<String> offered = new LinkedHashSet<>();
        for (String option : rawOptions) {
            requirePlainVersion(option, "options");
            if (compareVersions(option, fromVersion) < 0) {
                throw new ToolFailure("Option " + option + " is lower than the current version " + fromVersion
                        + " of " + pkg + "; a lower version is refused. Nothing was changed.");
            }
            offered.add(option);
        }
        return List.copyOf(offered);
    }

    private static List<String> offeredFromState(State state) {
        if (state.options() == null) {
            return List.of();
        }
        LinkedHashSet<String> offered = new LinkedHashSet<>();
        for (String option : state.options()) {
            requirePlainVersion(option, "options");
            offered.add(option);
        }
        return List.copyOf(offered);
    }

    private String resolvedVersion(Map<String, Object> listed, String pkg, ServiceInfo service) {
        Object raw = listed.get("dependencies");
        if (!(raw instanceof List<?> dependencies)) {
            throw new ToolFailure("Maven returned no dependencies for service " + service.name() + ".");
        }
        LinkedHashSet<String> versions = new LinkedHashSet<>();
        for (Object item : dependencies) {
            if (item instanceof Map<?, ?> dependency) {
                if (pkg.equals(dependency.get("package")) && dependency.get("version") instanceof String version) {
                    versions.add(version);
                }
            }
        }
        if (versions.isEmpty()) {
            throw new ToolFailure("Package " + pkg + " is not in the resolved dependencies of service "
                    + service.name() + ". Use list_dependencies to see its dependencies.");
        }
        if (versions.size() > 1) {
            throw new ToolFailure("Package " + pkg + " resolves to more than one version ("
                    + String.join(", ", versions) + "); cannot choose which to change.");
        }
        return versions.iterator().next();
    }

    private CallToolOutcome result(
            String serviceName,
            String servicePath,
            String pkg,
            String status,
            String fromVersion,
            String toVersion,
            String changedIn,
            List<String> alsoChanges,
            String message,
            DiagnosticContext diagnostics) {
        diagnostics.add("outcome", status);
        Map<String, Object> value = new LinkedHashMap<>();
        value.put("service", serviceName);
        value.put("package", pkg);
        value.put("status", status);
        value.put("fromVersion", fromVersion);
        value.put("toVersion", toVersion);
        value.put("file", fileOf(servicePath));
        value.put("changedIn", changedIn);
        value.put("alsoChanges", alsoChanges);
        value.put("message", message);
        return CallToolResult.builder().structuredContent(value).build();
    }

    private static CallToolResult error(String message) {
        return CallToolResult.builder()
                .addContent(TextContent.builder(message == null ? "Unknown error" : message).build())
                .isError(true)
                .build();
    }

    private static String appliedMessage(
            String pkg, String fromVersion, String chosen, String file, PomEdit.Result edit) {
        String message = "Upgraded " + pkg + " from " + fromVersion + " to " + chosen + " in " + file + ".";
        if ("property".equals(edit.changedIn()) && !edit.alsoChanges().isEmpty()) {
            message += " The same property also changes " + String.join(", ", edit.alsoChanges()) + ".";
        }
        return message;
    }

    private static String fileOf(String servicePath) {
        return ".".equals(servicePath) ? "pom.xml" : servicePath + "/pom.xml";
    }

    // ---- state ----

    private record State(
            String service,
            String serviceName,
            String servicePath,
            String pkg,
            String fromVersion,
            String version,
            List<String> options,
            String chosenVersion,
            String fingerprint) {
    }

    private String writeState(State state) {
        try {
            return json.writeValueAsString(state);
        } catch (IOException e) {
            throw new ToolFailure("Could not encode the request state; start again.");
        }
    }

    private State readState(String value) {
        try {
            State state = json.readValue(value, State.class);
            if (state == null || state.service() == null || state.serviceName() == null
                    || state.servicePath() == null || state.pkg() == null || state.fromVersion() == null
                    || state.fingerprint() == null) {
                throw new ToolFailure("The request state is not valid; start again.");
            }
            return state;
        } catch (IOException | RuntimeException e) {
            if (e instanceof ToolFailure failure) {
                throw failure;
            }
            throw new ToolFailure("The request state is not valid; start again.");
        }
    }

    private static boolean belongsToState(
            State state, String serviceArg, String pkg, String versionArg, List<String> rawOptions) {
        return state.service().equals(serviceArg)
                && state.pkg().equals(pkg)
                && Objects.equals(state.version(), versionArg)
                && Objects.equals(state.options(), rawOptions);
    }

    private static final class ToolFailure extends RuntimeException {
        ToolFailure(String message) {
            super(message);
        }
    }

    // ---- argument helpers ----

    private static String requiredString(Map<String, Object> arguments, String key) {
        Object value = arguments.get(key);
        if (!(value instanceof String text) || text.isBlank()) {
            throw new ToolFailure(key + " must be a non-empty string.");
        }
        return text;
    }

    private static String optionalString(Map<String, Object> arguments, String key) {
        Object value = arguments.get(key);
        if (value == null) {
            return null;
        }
        if (!(value instanceof String text)) {
            throw new ToolFailure(key + " must be a string.");
        }
        return text;
    }

    private static List<String> optionalStringList(Map<String, Object> arguments, String key) {
        Object value = arguments.get(key);
        if (value == null) {
            return null;
        }
        if (!(value instanceof List<?> list)) {
            throw new ToolFailure(key + " must be a list of version strings.");
        }
        List<String> strings = new ArrayList<>();
        for (Object item : list) {
            if (!(item instanceof String text)) {
                throw new ToolFailure(key + " must be a list of version strings.");
            }
            strings.add(text);
        }
        return strings;
    }

    private static void requirePlainVersion(String version, String label) {
        if (version == null || !PLAIN_VERSION.matcher(version).matches() || version.length() > 200) {
            throw new ToolFailure(label + " must be a plain version, such as 2.25.4: no property references, "
                    + "version ranges, spaces or XML.");
        }
    }

    private static int compareVersions(String left, String right) {
        return new ComparableVersion(left).compareTo(new ComparableVersion(right));
    }

    private static boolean isMajor(String fromVersion, String toVersion) {
        Long fromMajor = leadingNumber(fromVersion);
        Long toMajor = leadingNumber(toVersion);
        if (fromMajor != null && toMajor != null) {
            return !fromMajor.equals(toMajor);
        }
        return !firstSegment(fromVersion).equals(firstSegment(toVersion));
    }

    private static Long leadingNumber(String version) {
        int end = 0;
        while (end < version.length() && Character.isDigit(version.charAt(end))) {
            end++;
        }
        if (end == 0 || end > 18) {
            return null;
        }
        return Long.parseLong(version.substring(0, end));
    }

    private static String firstSegment(String version) {
        int dot = version.indexOf('.');
        return dot < 0 ? version : version.substring(0, dot);
    }

    // ---- file handling: encoding, fingerprint, safe read and atomic write ----

    private record PomContent(byte[] bytes, String text, Charset charset, byte[] bom) {
    }

    private PomContent readPom(String servicePath, String serviceName) throws IOException {
        Path pom = safePomPath(servicePath, serviceName);
        byte[] bytes;
        try (InputStream in = Files.newInputStream(pom, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
            bytes = in.readAllBytes();
        }
        return decode(bytes);
    }

    private Path safePomPath(String servicePath, String serviceName) throws IOException {
        Path root = scanner.root();
        Path rootReal = root.toRealPath();
        Path expectedDir = rootReal.resolve(servicePath).normalize();
        if (!expectedDir.startsWith(rootReal)) {
            throw new ToolFailure("pom.xml for service " + serviceName + " is not inside the workspace.");
        }
        if (!Files.isDirectory(expectedDir, LinkOption.NOFOLLOW_LINKS)) {
            throw new ToolFailure("Service " + serviceName + " is no longer in the workspace; start again.");
        }
        Path dirReal = expectedDir.toRealPath();
        if (!dirReal.equals(expectedDir) || !dirReal.startsWith(rootReal)) {
            throw new ToolFailure("pom.xml for service " + serviceName + " is not inside the workspace.");
        }
        Path pom = expectedDir.resolve("pom.xml");
        if (Files.isSymbolicLink(pom)) {
            throw new ToolFailure("pom.xml for service " + serviceName + " is a symbolic link; refusing to edit it.");
        }
        if (!Files.isRegularFile(pom, LinkOption.NOFOLLOW_LINKS)) {
            throw new ToolFailure("pom.xml for service " + serviceName + " is no longer readable; start again.");
        }
        Path pomReal = pom.toRealPath();
        if (!pomReal.equals(dirReal.resolve("pom.xml"))) {
            throw new ToolFailure("pom.xml for service " + serviceName + " is a symbolic link; refusing to edit it.");
        }
        return pom;
    }

    private Path pomPath(String servicePath) throws IOException {
        return safePomPath(servicePath, servicePath);
    }

    private static PomContent decode(byte[] bytes) {
        byte[] bom;
        Charset charset;
        int offset;
        if (startsWith(bytes, 0xEF, 0xBB, 0xBF)) {
            bom = Arrays.copyOfRange(bytes, 0, 3);
            charset = StandardCharsets.UTF_8;
            offset = 3;
        } else if (startsWith(bytes, 0xFE, 0xFF)) {
            bom = Arrays.copyOfRange(bytes, 0, 2);
            charset = StandardCharsets.UTF_16BE;
            offset = 2;
        } else if (startsWith(bytes, 0xFF, 0xFE)) {
            bom = Arrays.copyOfRange(bytes, 0, 2);
            charset = StandardCharsets.UTF_16LE;
            offset = 2;
        } else {
            bom = new byte[0];
            offset = 0;
            String head = new String(bytes, 0, Math.min(bytes.length, 300), StandardCharsets.ISO_8859_1);
            Matcher matcher = XML_ENCODING.matcher(head);
            String name = matcher.find() ? matcher.group(1) : "UTF-8";
            try {
                charset = Charset.forName(name);
            } catch (RuntimeException e) {
                throw new ToolFailure("pom.xml declares an unsupported encoding: " + name + ".");
            }
        }
        CharsetDecoder decoder = charset.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT);
        String text;
        try {
            text = decoder.decode(ByteBuffer.wrap(bytes, offset, bytes.length - offset)).toString();
        } catch (CharacterCodingException e) {
            throw new ToolFailure("pom.xml is not valid " + charset.name() + " text.");
        }
        return new PomContent(bytes, text, charset, bom);
    }

    private static byte[] encode(PomContent pom, String text) {
        CharsetEncoder encoder = pom.charset().newEncoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT);
        ByteBuffer buffer;
        try {
            buffer = encoder.encode(CharBuffer.wrap(text));
        } catch (CharacterCodingException e) {
            throw new ToolFailure("The edited pom.xml cannot be written in its encoding " + pom.charset().name() + ".");
        }
        byte[] body = new byte[buffer.remaining()];
        buffer.get(body);
        byte[] result = new byte[pom.bom().length + body.length];
        System.arraycopy(pom.bom(), 0, result, 0, pom.bom().length);
        System.arraycopy(body, 0, result, pom.bom().length, body.length);
        return result;
    }

    private static boolean startsWith(byte[] bytes, int... prefix) {
        if (bytes.length < prefix.length) {
            return false;
        }
        for (int i = 0; i < prefix.length; i++) {
            if ((bytes[i] & 0xFF) != prefix[i]) {
                return false;
            }
        }
        return true;
    }

    private static String fingerprint(byte[] bytes) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is not available", e);
        }
    }

    private void writePom(Path pom, byte[] newBytes) throws IOException {
        Path temp = null;
        try {
            Path parent = pom.getParent();
            temp = Files.createTempFile(parent, ".jarhound-pom-", ".tmp");
            Files.write(temp, newBytes, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING);
            copyPermissions(pom, temp);
            if (Files.isSymbolicLink(pom)) {
                throw new ToolFailure("pom.xml became a symbolic link; nothing was written.");
            }
            try {
                Files.move(temp, pom, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(temp, pom, StandardCopyOption.REPLACE_EXISTING);
            }
            temp = null;
        } finally {
            if (temp != null) {
                try {
                    Files.deleteIfExists(temp);
                } catch (IOException ignored) {
                    // A leftover temporary file must not replace the tool's error.
                }
            }
        }
    }

    private static void copyPermissions(Path source, Path target) throws IOException {
        Set<PosixFilePermission> permissions = null;
        try {
            permissions = Files.getPosixFilePermissions(source, LinkOption.NOFOLLOW_LINKS);
        } catch (UnsupportedOperationException e) {
            return;
        }
        try {
            Files.setPosixFilePermissions(target, permissions);
        } catch (UnsupportedOperationException ignored) {
            // The filesystem does not support POSIX permissions.
        }
    }

    private ReentrantLock lockFor(String servicePath) {
        String key;
        try {
            key = safePomPath(servicePath, servicePath).toRealPath().toString();
        } catch (IOException e) {
            throw new ToolFailure("Cannot access the workspace folder.");
        }
        return locks.computeIfAbsent(key, path -> new ReentrantLock());
    }

    // ---- module poms ----

    /** Refuses when any module's own pom.xml sets the package's version, since the root pom cannot change it. */
    private void checkModules(String servicePath, String serviceName, String rootPomText, String pkg)
            throws IOException, EditException {
        List<String> modules = PomEdit.modules(rootPomText);
        if (modules.isEmpty()) {
            return;
        }
        Path rootReal = scanner.root().toRealPath();
        Path serviceDir = rootReal.resolve(servicePath).normalize();
        Set<Path> visited = new LinkedHashSet<>();
        checkModuleList(rootReal, serviceDir, modules, pkg, visited);
    }

    private void checkModuleList(
            Path rootReal, Path baseDir, List<String> modules, String pkg, Set<Path> visited)
            throws IOException, EditException {
        for (String module : modules) {
            Path dir = baseDir.resolve(module).normalize();
            if (!dir.startsWith(rootReal) || Files.isSymbolicLink(dir)
                    || !Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) {
                continue;
            }
            Path dirReal = dir.toRealPath();
            if (!dirReal.startsWith(rootReal) || !visited.add(dirReal)) {
                continue;
            }
            Path pom = dirReal.resolve("pom.xml");
            if (Files.isSymbolicLink(pom) || !Files.isRegularFile(pom, LinkOption.NOFOLLOW_LINKS)) {
                continue;
            }
            PomContent content;
            try {
                byte[] bytes;
                try (InputStream in = Files.newInputStream(pom, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
                    bytes = in.readAllBytes();
                }
                content = decode(bytes);
            } catch (ToolFailure | IOException e) {
                continue;
            }
            Path modulePom = dirReal.resolve("pom.xml");
            boolean setsVersion;
            try {
                setsVersion = PomEdit.moduleSetsVersion(content.text(), pkg);
            } catch (EditException e) {
                throw new ToolFailure("Module pom " + rootReal.relativize(modulePom) + ": " + e.getMessage());
            }
            if (setsVersion) {
                throw new ToolFailure("Package " + pkg + " has its version set in module pom "
                        + rootReal.relativize(modulePom) + "; cannot change it from the "
                        + "service's own pom.xml.");
            }
            checkModuleList(rootReal, dirReal, PomEdit.modules(content.text()), pkg, visited);
        }
    }

    private static String oneLine(String message) {
        if (message == null || message.isBlank()) {
            return "Unknown error";
        }
        return message.replaceAll("\\R+", " ").strip();
    }
}
