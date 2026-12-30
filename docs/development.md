# Development

How to build and test JarHound, look at the real MCP messages and read its diagnostics. What the modules are and how they work together is in [Architecture](architecture.md#the-modules), and how to run and configure JarHound is in the [Playbook](playbook.md).

## Build

```sh
mvn --batch-mode --no-transfer-progress verify
```

## Tests

The build command also runs the JUnit 5 tests of every module. The smoke test uses the raw client, which calls the workspace server on `samples/`:

```sh
./scripts/smoke-test.sh
```

The sandbox has its own tests in Python, see [Sandbox](sandbox.md), and so has the evaluation: `python3 -m unittest discover -s evals -p 'test_*.py'`. `./scripts/check-docs.sh` finds broken links in the documentation.

## Run without the script

`./jarhound` finds Java, builds missing jars and starts the advisory server when nothing answers on its address. It waits up to 20 seconds for it, stops it at the end and after Ctrl-C, and never stops one that was already running. It passes the host's exit code on.

While you change the code it can be easier to start the parts yourself, each in its own terminal:

```sh
java -jar advisory-server/target/advisory-server.jar
```

```sh
export GEMINI_API_KEY=your-key
java -jar host/target/host.jar "What does orders-service depend on?"
```

The host starts the workspace server by itself. Without the advisory server it prints one line and works with the rest.

## raw-client

```sh
java -jar raw-client/target/raw-client.jar [--trace] [--listen [uri ...]] [--call <tool> [json arguments]] -- <server command...>
```

`--trace` prints every raw message on stderr, marked as sent or received. `--listen` sends `subscriptions/listen` for all three list changes and the URIs given, prints the acknowledgement and each notice as it arrives, and keeps running until Ctrl-C. The exit code is non-zero on a protocol error, a tool error or a server that dies.

See the real messages with `--trace`:

```sh
java -jar raw-client/target/raw-client.jar --trace --call list_services -- java -jar workspace-server/target/workspace-server.jar samples
```

Trimmed output (server log lines are omitted; `...` marks where long lines are shortened; captured before the three newer samples were added; the capability flags are shown as they are now, after the server learned to send notices):

```text
sent: {"jsonrpc":"2.0","id":1,"method":"server/discover","params":{"_meta":{"io.modelcontextprotocol/protocolVersion":"2026-07-28",...}}}
received: {"jsonrpc":"2.0","id":1,"result":{"supportedVersions":["2026-07-28"],"capabilities":{"completions":{},"prompts":{"listChanged":true},"resources":{"subscribe":true,"listChanged":true},"tools":{"listChanged":true}},"instructions":"Call `list_services` first to find the Maven services in the workspace folder, then `list_dependencies` to list the dependencies of one of them.",...}}
server/discover
  server: jarhound-workspace-server 0.1.0-SNAPSHOT
  supportedVersions: 2026-07-28
  capabilities:
    {
      "completions" : { },
      "prompts" : {
        "listChanged" : true
      },
      "resources" : {
        "subscribe" : true,
        "listChanged" : true
      },
      "tools" : {
        "listChanged" : true
      }
    }
  instructions: Call `list_services` first to find the Maven services in the workspace folder, then `list_dependencies` to list the dependencies of one of them.

sent: {"jsonrpc":"2.0","id":2,"method":"tools/list","params":{"_meta":{"io.modelcontextprotocol/protocolVersion":"2026-07-28",...}}}
received: {"jsonrpc":"2.0","id":2,"result":{"tools":[{"name":"list_services",...},{"name":"list_dependencies",...}],"ttlMs":300000,"cacheScope":"private","resultType":"complete",...}}
tools/list (2 tools)
  list_services
    List the Maven projects (services) under the workspace folder. ...
  list_dependencies
    List the resolved Maven dependencies of one service: ...

sent: {"jsonrpc":"2.0","id":3,"method":"tools/call","params":{"_meta":{"io.modelcontextprotocol/protocolVersion":"2026-07-28",...},"name":"list_services","arguments":{}}}
received: {"jsonrpc":"2.0","id":3,"result":{"content":[{"type":"text","text":"{\"services\":[{\"name\":\"inventory-service\",...}]}"}],"structuredContent":{"services":[{"name":"inventory-service",...}],"problems":[]},"resultType":"complete",...}}
tools/call list_services
  content:
    text: {"services":[{"name":"inventory-service","path":"inventory-service","groupId":"com.example.jarhound","artifactId":"inventory-service","version":"1.0.0"},{"name":"orders-service","path":"orders-service","groupId":"com.example.jarhound","artifactId":"orders-service","version":"1.0.0"},{"name":"payments-service","path":"payments-service","groupId":"com.example.jarhound","artifactId":"payments-service","version":"1.0.0"}],"problems":[]}
  structuredContent:
    {
      "services" : [ {
        "name" : "inventory-service",
        "path" : "inventory-service",
        "groupId" : "com.example.jarhound",
        "artifactId" : "inventory-service",
        "version" : "1.0.0"
      }, {
        "name" : "orders-service",
        "path" : "orders-service",
        "groupId" : "com.example.jarhound",
        "artifactId" : "orders-service",
        "version" : "1.0.0"
      }, {
        "name" : "payments-service",
        "path" : "payments-service",
        "groupId" : "com.example.jarhound",
        "artifactId" : "payments-service",
        "version" : "1.0.0"
      } ],
      "problems" : [ ]
    }
```

MCP Inspector 2.13.0 also discovers and calls the server when told to use the modern protocol era:

```sh
npx -y @modelcontextprotocol/inspector@2.13.0 --cli --protocol-era modern \
  --method tools/list -- java -jar workspace-server/target/workspace-server.jar samples

npx -y @modelcontextprotocol/inspector@2.13.0 --cli --protocol-era modern \
  --method tools/call --tool-name list_services -- java -jar workspace-server/target/workspace-server.jar samples
```

## Diagnostics line

The `diagnostics` package of `common` keeps one diagnostic context per unit of work, records downstream calls and logs one structured line at the end. The host writes one diagnostic line per question to `jarhound.log`.

The diagnostics line for each question includes `user-wait-ms`, `approvals`, `approvals-denied` and `elicitations`; it never holds arguments or answers. Each round of a tool call is recorded as its own downstream call. With tool search it records `tools-total`, `tools-loaded`, `tool-definition-chars` (of the last LLM request) and `tool-searches`. With `run_code` it records `code-runs`, `code-errors` and `code-calls`, never the program or its output; calls inside the program count as downstream calls of their server.

With the cache it records `cache-hits`, `cache-misses` and `stale-ms`, the oldest age of a cached result used by the question. Each notice the host receives writes a line of its own with `phase="notice"`, and each listen stream that opens, breaks or ends writes one with `phase="listen"`.

The server lines are described under [Notices](servers.md#notices) and [Resource subscriptions and rechecking](servers.md#resource-subscriptions-and-rechecking).
