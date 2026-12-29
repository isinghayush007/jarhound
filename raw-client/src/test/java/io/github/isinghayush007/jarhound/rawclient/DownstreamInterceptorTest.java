package io.github.isinghayush007.jarhound.rawclient;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.isinghayush007.jarhound.common.diagnostics.DiagnosticContext;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

class DownstreamInterceptorTest {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    @Test
    void recordsEachRequestAsADownstreamCall() throws Exception {
        DiagnosticContext diagnostics = new DiagnosticContext();
        try (StdioConnection connection = TestSupport.connect("happy", Duration.ofSeconds(5))) {
            McpClient client = new McpClient(DownstreamInterceptor.wrap(connection, diagnostics));

            client.discover();
            client.listTools();
            client.callTool("alpha", JSON.createObjectNode());
        }

        assertThat(diagnostics.snapshot())
                .containsEntry("status", "Success")
                .containsEntry("downstream-mcp-calls", "4")
                .containsEntry("downstream-mcp-failures", "0")
                .doesNotContainKey("downstream-mcp-errors");
    }

    @Test
    void recordsAProtocolErrorAsAFailedDownstreamCall() {
        DiagnosticContext diagnostics = new DiagnosticContext();
        RequestSender failing = request -> {
            throw new McpException("JSON-RPC error -32602: Unknown tool: nope");
        };
        McpClient client = new McpClient(DownstreamInterceptor.wrap(failing, diagnostics));

        assertThatThrownBy(() -> client.callTool("nope", JSON.createObjectNode()))
                .isInstanceOf(McpException.class);

        assertThat(diagnostics.snapshot())
                .containsEntry("downstream-mcp-calls", "1")
                .containsEntry("downstream-mcp-failures", "1")
                .containsEntry("downstream-mcp-errors", "JSON-RPC error -32602: Unknown tool: nope");
    }

    @Test
    void recordsAToolErrorAsAFailedDownstreamCall() {
        DiagnosticContext diagnostics = new DiagnosticContext();
        RequestSender toolError = request -> JSON.readTree("""
                {"resultType": "complete", "content": [{"type": "text", "text": "Invalid date"}], "isError": true}
                """);
        McpClient client = new McpClient(DownstreamInterceptor.wrap(toolError, diagnostics));

        McpClient.ToolResult result = client.callTool("check", JSON.createObjectNode());

        assertThat(result.isError()).isTrue();
        assertThat(diagnostics.snapshot())
                .containsEntry("downstream-mcp-calls", "1")
                .containsEntry("downstream-mcp-failures", "1")
                .containsEntry("downstream-mcp-errors", "Tool error");
    }

    @Test
    void recordsATimeoutAsAFailedDownstreamCall() throws Exception {
        DiagnosticContext diagnostics = new DiagnosticContext();
        try (StdioConnection connection = TestSupport.connect("silent", Duration.ofMillis(300))) {
            McpClient client = new McpClient(DownstreamInterceptor.wrap(connection, diagnostics));

            assertThatThrownBy(client::discover).isInstanceOf(McpException.class);
        }

        assertThat(diagnostics.snapshot())
                .containsEntry("downstream-mcp-calls", "1")
                .containsEntry("downstream-mcp-failures", "1");
        assertThat(diagnostics.snapshot().get("downstream-mcp-errors"))
                .contains("timed out after 300 ms");
    }
}
