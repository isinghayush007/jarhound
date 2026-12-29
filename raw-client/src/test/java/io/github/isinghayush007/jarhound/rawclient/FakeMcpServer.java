package io.github.isinghayush007.jarhound.rawclient;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/** Small MCP server used by the tests, driven by a scenario name. */
public final class FakeMcpServer {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final BufferedReader IN =
            new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
    private static final BufferedWriter OUT =
            new BufferedWriter(new OutputStreamWriter(System.out, StandardCharsets.UTF_8));

    public static void main(String[] args) throws Exception {
        String scenario = args[0];
        Path readyFile = Path.of(args[1]);
        Files.writeString(readyFile, "ready");
        switch (scenario) {
            case "reverse" -> reverse();
            case "die" -> die(2);
            case "die-one" -> die(1);
            case "silent" -> silent();
            case "stubborn" -> stubborn(Path.of(args[2]));
            case "late" -> late();
            case "answer-and-exit" -> answerAndExit(false);
            case "answer-large-and-exit" -> answerAndExit(true);
            case "invalid-json" -> invalidJson();
            default -> serve(scenario);
        }
    }

    // Answers each request according to the scenario, with paged tools by default; a few
    // scenarios send a notification first or answer tools/call with an error or input_required instead.
    private static void serve(String scenario) throws IOException {
        if (scenario.equals("stderr")) {
            System.err.println("fake-server-stderr-marker");
        }
        String line;
        while ((line = IN.readLine()) != null) {
            JsonNode request = JSON.readTree(line);
            String method = request.path("method").asString("");
            if (scenario.equals("notify")) {
                send(notification());
            }
            if (scenario.equals("protocol-error") && method.equals("tools/call")) {
                send(error(request, -32602, "Unknown tool: " + request.path("params").path("name").asString("")));
                continue;
            }
            if (scenario.equals("tool-error") && method.equals("tools/call")) {
                send(result(request, toolError()));
                continue;
            }
            if (scenario.equals("input-required") && method.equals("tools/call")) {
                send(result(request, inputRequired()));
                continue;
            }
            if (scenario.equals("listen") && method.equals("subscriptions/listen")) {
                send(listenAck());
                send(listenUpdated());
                send(result(request, (ObjectNode) JSON.readTree("{\"resultType\":\"complete\"}")));
                continue;
            }
            send(result(request, resultFor(request, true)));
        }
    }

    // Reads two requests before answering the second first, with a notification in between.
    private static void reverse() throws IOException {
        JsonNode first = JSON.readTree(IN.readLine());
        JsonNode second = JSON.readTree(IN.readLine());
        send(result(second, resultFor(second, false)));
        send(notification());
        send(result(first, resultFor(first, false)));
    }

    private static void die(int requestsToRead) throws IOException {
        for (int i = 0; i < requestsToRead; i++) {
            IN.readLine();
        }
        System.exit(7);
    }

    private static void silent() throws IOException {
        while (IN.readLine() != null) {
            // Never answer; the client should time out.
        }
    }

    // Writes its pid and sleeps, ignoring stdin close, so the client must terminate it.
    private static void stubborn(Path pidFile) throws Exception {
        Files.writeString(pidFile, Long.toString(ProcessHandle.current().pid()));
        Thread.sleep(600_000);
    }

    // Answers everything at once except tools/call, which answers after a delay on another
    // thread so a timed-out request still gets a late answer.
    private static void late() throws IOException {
        String line;
        while ((line = IN.readLine()) != null) {
            JsonNode request = JSON.readTree(line);
            if (request.path("method").asString("").equals("tools/call")) {
                Thread.ofVirtual().start(() -> {
                    try {
                        Thread.sleep(600);
                        send(result(request, resultFor(request, true)));
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    } catch (IOException e) {
                        throw new IllegalStateException(e);
                    }
                });
            } else {
                send(result(request, resultFor(request, true)));
            }
        }
    }

    // Answers one request and exits at once; the large variant writes 500 KB so the answer
    // cannot fit in the pipe buffer before the process ends.
    private static void answerAndExit(boolean large) throws IOException {
        JsonNode request = JSON.readTree(IN.readLine());
        if (large) {
            ObjectNode result = JSON.createObjectNode();
            result.put("resultType", "complete");
            ObjectNode tool = result.putArray("tools").addObject();
            tool.put("name", "big");
            tool.put("description", "x".repeat(500_000));
            tool.putObject("inputSchema").put("type", "object");
            send(result(request, result));
        } else {
            send(result(request, discoverResult()));
        }
    }

    private static void invalidJson() throws IOException {
        IN.readLine();
        OUT.write("this is not json\n");
        OUT.flush();
    }

    private static ObjectNode resultFor(JsonNode request, boolean paged) {
        return switch (request.path("method").asString("")) {
            case "server/discover" -> discoverResult();
            case "tools/list" -> toolsResult(request, paged);
            case "tools/call" -> callResult(request);
            default -> throw new IllegalArgumentException("Unexpected method: " + request.path("method"));
        };
    }

    private static ObjectNode discoverResult() {
        return (ObjectNode) JSON.readTree("""
                {
                  "resultType": "complete",
                  "supportedVersions": ["2026-07-28"],
                  "capabilities": {"tools": {}},
                  "_meta": {"io.modelcontextprotocol/serverInfo": {"name": "fake-server", "version": "1.2.3"}},
                  "instructions": "Fake server for tests"
                }
                """);
    }

    // Builds the first page with alpha and a nextCursor when paged, and any later page with beta.
    private static ObjectNode toolsResult(JsonNode request, boolean paged) {
        ObjectNode result = JSON.createObjectNode();
        result.put("resultType", "complete");
        ArrayNode tools = result.putArray("tools");
        JsonNode cursor = request.path("params").get("cursor");
        if (cursor == null) {
            ObjectNode alpha = tools.addObject();
            alpha.put("name", "alpha");
            alpha.put("title", "Alpha Tool");
            alpha.put("description", "First tool");
            ObjectNode schema = alpha.putObject("inputSchema");
            schema.put("type", "object");
            schema.putObject("properties").putObject("message").put("type", "string");
            if (paged) {
                result.put("nextCursor", "page-2");
            }
        } else {
            ObjectNode beta = tools.addObject();
            beta.put("name", "beta");
            beta.put("description", "Second tool");
            beta.putObject("inputSchema").put("type", "object").put("additionalProperties", false);
        }
        return result;
    }

    private static ObjectNode callResult(JsonNode request) {
        JsonNode params = request.path("params");
        String name = params.path("name").asString("");
        JsonNode message = params.path("arguments").get("message");
        String text = message != null && message.isTextual()
                ? "echo: " + message.asString() + "\nsecond line"
                : "called " + name;
        ObjectNode result = JSON.createObjectNode();
        result.put("resultType", "complete");
        ObjectNode item = result.putArray("content").addObject();
        item.put("type", "text");
        item.put("text", text);
        result.putObject("structuredContent").put("ok", true);
        result.put("isError", false);
        return result;
    }

    private static ObjectNode toolError() {
        return (ObjectNode) JSON.readTree("""
                {
                  "resultType": "complete",
                  "content": [{"type": "text", "text": "Invalid date: must be in the future"}],
                  "isError": true
                }
                """);
    }

    private static ObjectNode inputRequired() {
        return (ObjectNode) JSON.readTree("""
                {
                  "resultType": "input_required",
                  "inputRequests": {"login": {"method": "elicitation/create", "params": {}}},
                  "requestState": "state-1"
                }
                """);
    }

    private static ObjectNode notification() {
        return (ObjectNode) JSON.readTree("""
                {
                  "jsonrpc": "2.0",
                  "method": "notifications/tools/list_changed",
                  "params": {"_meta": {"io.modelcontextprotocol/subscriptionId": "1"}}
                }
                """);
    }

    private static ObjectNode listenAck() {
        return (ObjectNode) JSON.readTree("""
                {
                  "jsonrpc": "2.0",
                  "method": "notifications/subscriptions/acknowledged",
                  "params": {
                    "notifications": {
                      "toolsListChanged": true,
                      "promptsListChanged": true,
                      "resourcesListChanged": true,
                      "resourceSubscriptions": ["repo://orders/pom.xml"]
                    },
                    "_meta": {"io.modelcontextprotocol/subscriptionId": "1"}
                  }
                }
                """);
    }

    private static ObjectNode listenUpdated() {
        return (ObjectNode) JSON.readTree("""
                {
                  "jsonrpc": "2.0",
                  "method": "notifications/resources/updated",
                  "params": {"uri": "repo://orders/pom.xml",
                             "_meta": {"io.modelcontextprotocol/subscriptionId": "1"}}
                }
                """);
    }

    private static ObjectNode result(JsonNode request, ObjectNode result) {
        ObjectNode response = JSON.createObjectNode();
        response.put("jsonrpc", "2.0");
        response.set("id", request.get("id"));
        response.set("result", result);
        return response;
    }

    private static ObjectNode error(JsonNode request, int code, String message) {
        ObjectNode response = JSON.createObjectNode();
        response.put("jsonrpc", "2.0");
        response.set("id", request.get("id"));
        ObjectNode error = response.putObject("error");
        error.put("code", code);
        error.put("message", message);
        return response;
    }

    private static synchronized void send(JsonNode message) throws IOException {
        OUT.write(JSON.writeValueAsString(message));
        OUT.write('\n');
        OUT.flush();
    }
}
