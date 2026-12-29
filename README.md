# JarHound

JarHound is a Java agent that finds and fixes vulnerable Maven dependencies. It is built on MCP.

Status: the workspace server, the raw client and the host work today. The host calls the workspace server's read-only tools.

## Modules

- `common`: code that at least two modules need, one package per topic. Its `diagnostics` package keeps one diagnostic context per unit of work, records downstream calls and logs one structured line at the end.
- `workspace-server`: an MCP server over stdio. It lists the Maven projects under a folder, reads their dependencies, exposes them as resources, and offers a prompt that starts an upgrade plan.
- `advisory-server`: an MCP server over Streamable HTTP at `/mcp`, built with Spring Boot, Spring AI and the modern MCP protocol. It looks up known vulnerabilities and versions for Maven packages in OSV.dev and deps.dev.
- `raw-client`: an MCP 2026-07-28 client written by hand, with no SDK, used as a smoke test and to show the real messages. It runs `server/discover`, `tools/list` and an optional `--call`, and can trace every message.
- `host`: the program you run. It reads config, asks an LLM in the OpenAI chat format, keeps the conversation, and writes one diagnostic line per question to `jarhound.log`.
- `sandbox`: a Docker container that runs Python code written by the LLM and talks to the host in lines of JSON over stdin and stdout. The LLM calls our MCP tools as Python functions through it.

Warning: Maven can load extensions from a project (`.mvn/`, build extensions), so point the server only at folders you trust.

## What the workspace server offers

| Kind | Name | What it does |
| --- | --- | --- |
| Tool | `list_services` | Lists the Maven services under the workspace folder. |
| Tool | `list_dependencies` | Lists one service's direct and transitive dependencies by running Maven. |
| Resource | `repo://services` | The services list as JSON, the same content as `list_services`. |
| Resource template | `repo://{service}/pom.xml` | The raw `pom.xml` of one service, as XML. |
| Resource template | `repo://{service}/dependencies` | The dependency list of one service as JSON, the same content as `list_dependencies`. |
| Prompt | `plan_upgrades` | Starts an upgrade plan for one service, with the required `service` argument. |
| Completion | `service` argument of `plan_upgrades` and both templates | Completes service names or paths as the user types, ignoring case. |

## What the advisory server offers

| Kind | Name | What it does |
| --- | --- | --- |
| Tool | `query_vulnerabilities` | Checks one Maven package version (`group:artifact` and `version`) against OSV.dev and deps.dev, and returns `vulnerable`, `none_known` or `unknown` with each advisory's id, aliases, severity, short summary and fixed version. |
| Tool | `list_versions` | Lists the versions of one Maven package (`group:artifact`), newest first in Maven's version order, at most 50, with the highest stable and newest pre-release version. |
| Tool | `find_safe_version` | Finds the closest stable version above a Maven package version (`group:artifact` and `version`) in the same line of builds with no known vulnerability in OSV.dev, and the newest one, or says it is already safe or has no safe version. |

## Sandbox

The sandbox runs one short Python program written by the LLM and sends only what the program prints back to the LLM. The program is untrusted: the LLM may have read instructions in someone's README. It calls tools by name, for example `workspace.list_dependencies(service="orders-service")`, and the host answers each call.

What the container prevents:

- Network access, DNS lookups and reaching the host machine or cloud metadata.
- Reading or writing the host's files; the only writable place is a small `/tmp`, which cannot execute files.
- Writing anywhere but `/tmp` in the container, becoming root, getting new privileges or using Linux capabilities.
- Using more than 256 MB of memory, one CPU, 64 processes or 16 MB of `/tmp`.
- Running too long: the host stops the container, and that works even when the program ignores signals.

What it does not prevent:

- A program can write its own JSON lines to file descriptor 1 and fake a `call` or a `done`. The host checks every call and treats the output as untrusted, so this is accepted; the runner still runs to the end.
- The host must enforce the time limit and limit how many tool calls a program may make.
- The program and the runner share one process, so the runner is not a security boundary between the program and the protocol.

Build and test the sandbox (needs Docker, and Python 3 for the tests):

```sh
docker build -t jarhound-sandbox sandbox
python3 -m unittest discover -s sandbox -p 'test_runner.py' -v
```

Start it by hand, writing one `run` line to stdin:

```sh
sandbox/run.sh < run-line.json
```

The host will use the same Docker options, which are written down and explained in `sandbox/run.sh`.

## Build

```sh
mvn --batch-mode --no-transfer-progress verify
```

## Ask a question

Build the jars first, then ask a question about the sample workspace:

```sh
mvn --batch-mode --no-transfer-progress verify
export GEMINI_API_KEY=your-key
java -jar host/target/host.jar "What does orders-service depend on?"
```

Get a free Gemini key from Google AI Studio (https://aistudio.google.com/apikey). The host starts the MCP servers from its configuration and offers the LLM only the tools listed as read-only. By default it starts the workspace server on the `samples` folder (or `JARHOUND_WORKSPACE`) and offers `list_services` and `list_dependencies`; the LLM cannot call any other tool. Each tool call prints one short line on stderr.

Without a question it reads one question per line until `exit` or end of input, and keeps the conversation between questions:

```sh
java -jar host/target/host.jar
```

Answers go to stdout, short status lines go to stderr, and logs go to `jarhound.log`.

Google's free tier uses your content to improve Google's products, so only use it with public or sample projects, never private code.

To use Ollama instead, point the base URL at its OpenAI-compatible endpoint and choose a model you have pulled. A localhost address needs no key:

```sh
JARHOUND_LLM_BASE_URL=http://localhost:11434/v1 \
JARHOUND_LLM_MODEL=llama3.2 \
java -jar host/target/host.jar
```

The configuration lives in `host/src/main/resources/application.yaml` under `jarhound.llm` (`base-url`, `api-key`, `model`, `timeout` in milliseconds). Environment variables such as `JARHOUND_LLM_BASE_URL` or system properties override it. The rest of the configuration is under `jarhound`: `servers` (each with `command` and `read-only-tools`), `tool-timeout`, `max-rounds` and `max-tokens-per-question`. If the default model is overloaded, pick another one, for example:

```sh
JARHOUND_LLM_MODEL=gemini-3.5-flash-lite java -jar host/target/host.jar "What does orders-service depend on?"
```

## Try it

Build the jars, then run the smoke test (the raw client calls the workspace server on `samples/`):

```sh
mvn --batch-mode --no-transfer-progress verify
./scripts/smoke-test.sh
```

See the real messages with `--trace`:

```sh
java -jar raw-client/target/raw-client.jar --trace --call list_services -- java -jar workspace-server/target/workspace-server.jar samples
```

Trimmed output (server log lines are omitted; `...` marks where long lines are shortened):

```text
sent: {"jsonrpc":"2.0","id":1,"method":"server/discover","params":{"_meta":{"io.modelcontextprotocol/protocolVersion":"2026-07-28",...}}}
received: {"jsonrpc":"2.0","id":1,"result":{"supportedVersions":["2026-07-28"],"capabilities":{"completions":{},"prompts":{"listChanged":false},"resources":{"subscribe":false,"listChanged":false},"tools":{"listChanged":false}},"instructions":"Call `list_services` first to find the Maven services in the workspace folder, then `list_dependencies` to list the dependencies of one of them.",...}}
server/discover
  server: jarhound-workspace-server 0.1.0-SNAPSHOT
  supportedVersions: 2026-07-28
  capabilities:
    {
      "completions" : { },
      "prompts" : {
        "listChanged" : false
      },
      "resources" : {
        "subscribe" : false,
        "listChanged" : false
      },
      "tools" : {
        "listChanged" : false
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

## Run the workspace server

```sh
java -jar workspace-server/target/workspace-server.jar samples
```

## Run the advisory server

```sh
java -jar advisory-server/target/advisory-server.jar
```

It listens on `127.0.0.1:8090` only, with the MCP endpoint at `http://127.0.0.1:8090/mcp`. Requests that send an `Origin` header, or a foreign `Host` header, are refused.

## raw-client

```sh
java -jar raw-client/target/raw-client.jar [--trace] [--call <tool> [json arguments]] -- <server command...>
```

`--trace` prints every raw message on stderr, marked as sent or received. The exit code is non-zero on a protocol error, a tool error or a server that dies.
