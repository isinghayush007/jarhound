package io.github.isinghayush007.jarhound.workspace;

import io.modelcontextprotocol.json.McpJsonDefaults;
import io.modelcontextprotocol.modern.McpSchema.CacheScope;
import io.modelcontextprotocol.modern.McpSchema.Implementation;
import io.modelcontextprotocol.modern.server.HmacRequestStateCodec;
import io.modelcontextprotocol.modern.server.McpServer;
import io.modelcontextprotocol.modern.server.feature.PromptsFeature;
import io.modelcontextprotocol.modern.server.feature.ResourcesFeature;
import io.modelcontextprotocol.modern.server.feature.ToolsFeature;
import io.modelcontextprotocol.modern.server.transport.StdioMcpTransport;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.List;

public final class WorkspaceServer {

    static final String SERVER_NAME = "jarhound-workspace-server";
    static final String SERVER_VERSION = "0.1.0-SNAPSHOT";
    static final String INSTRUCTIONS =
            "Call `list_services` first to find the Maven services in the workspace folder, then "
                    + "`list_dependencies` to list the dependencies of one of them.";

    private WorkspaceServer() {
    }

    public static void main(String[] args) {
        Startup startup = parseArgs(args);
        McpServer server = createServer(startup.folder(), startup.configFolder());
        new StdioMcpTransport(server, McpJsonDefaults.getMapper()).start().block();
    }

    /** Builds the MCP server with the workspace tools, the Maven timeout and the optional config folder. */
    static McpServer createServer(Path folder, Path configFolder) {
        var scanner = new WorkspaceScanner(folder);
        // Tests shorten the timeout through this property to exercise a hanging Maven quickly.
        long timeoutMs = Long.getLong("jarhound.maven.timeoutMs", MavenProcess.DEFAULT_TIMEOUT_MS);
        var maven = new MavenProcess(timeoutMs);
        var dependencies = new ServiceDependencies(scanner, maven);
        var settings = new WorkspaceSettings(configFolder);
        var repository = new WorkspaceToolRepository(List.of(
                ListServicesTool.create(scanner),
                ListDependenciesTool.create(scanner, dependencies),
                ApplyUpgradeTool.create(scanner, dependencies, settings),
                CheckBuildTool.create(scanner, maven, settings)));
        var resources = new WorkspaceResourceRepository(scanner, dependencies);
        var promptFolder = new PromptFolder(configFolder);
        promptFolder.refresh();
        var prompts = new WorkspacePromptRepository(scanner, promptFolder);
        var notices = new WorkspaceNotices(scanner, settings, promptFolder, configFolder);
        // The key is random per start: the server speaks stdio, so one process serves the whole session
        // and state only has to open inside it. State expires after 10 minutes by default; tests shorten
        // it through this property to exercise expiry quickly.
        long stateTtlMs = Long.getLong("jarhound.state.ttlMs", 600_000L);
        byte[] stateKey = new byte[32];
        new SecureRandom().nextBytes(stateKey);
        var codec = HmacRequestStateCodec.builder()
                .key(stateKey)
                .ttl(Duration.ofMillis(stateTtlMs))
                .jsonMapper(McpJsonDefaults.getMapper())
                .build();
        return McpServer.builder()
                .serverInfo(Implementation.builder(SERVER_NAME, SERVER_VERSION).build())
                .instructions(INSTRUCTIONS)
                .requestStateCodec(codec)
                .feature(ToolsFeature.ofSync(repository))
                .feature(ResourcesFeature.ofSync(
                        resources,
                        McpJsonDefaults.getMapper(),
                        WorkspaceResourceRepository.LIST_TTL_MS,
                        CacheScope.PRIVATE))
                .feature(PromptsFeature.ofSync(
                        prompts,
                        McpJsonDefaults.getMapper(),
                        WorkspacePromptRepository.LIST_TTL_MS,
                        CacheScope.PRIVATE))
                .subscriptions(notices.publisher())
                .restrictSubscriptions(notices.restriction())
                .build();
    }

    private record Startup(Path folder, Path configFolder) {
    }

    /** Checks the workspace folder and the optional config folder arguments, or exits with a clear message. */
    private static Startup parseArgs(String[] args) {
        if (args.length < 1 || args.length > 2) {
            return fail("Usage: java -jar workspace-server.jar <folder> [config-folder]");
        }
        if (args[0].isEmpty()) {
            return fail("Workspace folder must not be empty.");
        }
        if (args.length == 2 && args[1].isEmpty()) {
            return fail("Config folder must not be empty.");
        }
        Path folder = Path.of(args[0]).toAbsolutePath().normalize();
        if (!Files.exists(folder)) {
            return fail("Workspace folder does not exist: " + folder);
        }
        if (!Files.isDirectory(folder)) {
            return fail("Workspace folder is not a directory: " + folder);
        }
        if (!Files.isReadable(folder)) {
            return fail("Workspace folder is not readable: " + folder);
        }
        Path configFolder = args.length == 2 ? Path.of(args[1]).toAbsolutePath().normalize() : null;
        try {
            return new Startup(folder.toRealPath(), configFolder);
        } catch (IOException e) {
            return fail("Cannot open workspace folder " + folder + ": " + e.getMessage());
        }
    }

    private static <T> T fail(String message) {
        System.err.println(message);
        System.exit(1);
        return null;
    }
}
