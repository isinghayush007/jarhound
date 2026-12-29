package io.github.isinghayush007.jarhound.workspace;

import io.modelcontextprotocol.json.McpJsonDefaults;
import io.modelcontextprotocol.modern.McpSchema.CacheScope;
import io.modelcontextprotocol.modern.McpSchema.Implementation;
import io.modelcontextprotocol.modern.server.McpServer;
import io.modelcontextprotocol.modern.server.feature.PromptsFeature;
import io.modelcontextprotocol.modern.server.feature.ResourcesFeature;
import io.modelcontextprotocol.modern.server.feature.ToolsFeature;
import io.modelcontextprotocol.modern.server.transport.StdioMcpTransport;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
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
        Path folder = parseFolder(args);
        McpServer server = createServer(folder);
        new StdioMcpTransport(server, McpJsonDefaults.getMapper()).start().block();
    }

    /** Builds the MCP server with the workspace tools and the configured Maven timeout. */
    static McpServer createServer(Path folder) {
        var scanner = new WorkspaceScanner(folder);
        // Tests shorten the timeout through this property to exercise a hanging Maven quickly.
        long timeoutMs = Long.getLong("jarhound.maven.timeoutMs", MavenProcess.DEFAULT_TIMEOUT_MS);
        var dependencies = new ServiceDependencies(scanner, new MavenProcess(timeoutMs));
        var repository = new WorkspaceToolRepository(List.of(
                ListServicesTool.create(scanner),
                ListDependenciesTool.create(scanner, dependencies)));
        var resources = new WorkspaceResourceRepository(scanner, dependencies);
        var prompts = new WorkspacePromptRepository(scanner);
        return McpServer.builder()
                .serverInfo(Implementation.builder(SERVER_NAME, SERVER_VERSION).build())
                .instructions(INSTRUCTIONS)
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
                .build();
    }

    /** Checks the single folder argument and returns its real path, or exits with a clear message. */
    private static Path parseFolder(String[] args) {
        if (args.length != 1) {
            return fail("Usage: java -jar workspace-server.jar <folder>");
        }
        if (args[0].isEmpty()) {
            return fail("Workspace folder must not be empty.");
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
        try {
            return folder.toRealPath();
        } catch (IOException e) {
            return fail("Cannot open workspace folder " + folder + ": " + e.getMessage());
        }
    }

    private static Path fail(String message) {
        System.err.println(message);
        System.exit(1);
        return null;
    }
}
