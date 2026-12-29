# Development

Status: the workspace server, the advisory server, the raw client and the host work today. The host calls the read-only tools of the workspace server over stdio and of the advisory server over HTTP, can also connect to GitHub's own MCP server over Docker, and can run Python programs that call those tools inside the sandbox when Docker is available. It asks the user before running a tool from `approval-tools`.

## Modules

- `common`: code that at least two modules need, one package per topic.
- `workspace-server`: an MCP server over stdio. It lists the Maven projects under a folder, reads their dependencies, exposes them as resources, offers prompts, tells clients when files change, and can apply a version upgrade to a service's own `pom.xml` when edits are switched on.
- `advisory-server`: an MCP server over Streamable HTTP at `/mcp`, built with Spring Boot, Spring AI and the modern MCP protocol. It looks up known vulnerabilities and versions for Maven packages in OSV.dev and deps.dev.
- `raw-client`: an MCP 2026-07-28 client written by hand, with no SDK, used as a smoke test and to show the real messages. It runs `server/discover`, `tools/list` and an optional `--call`, can listen for notices with `--listen`, and can trace every message.
- `host`: the program you run. It reads config, asks an LLM in the OpenAI chat format, keeps the conversation, calls the MCP servers, and writes one diagnostic line per question to `jarhound.log`.
- `jarhound`: the script that starts everything. It finds Java 21 or later, builds missing jars, starts the advisory server when nothing answers on its address, and stops it at the end.
- `sandbox`: a Docker container that runs Python code written by the LLM and talks to the host in lines of JSON over stdin and stdout. The LLM calls our MCP tools as Python functions through it.
- `evals`: the evaluation questions, a replay server for OSV.dev and deps.dev, the runner and the report (Python, standard library only). See [Evaluation](evaluation.md).

## Build

```sh
mvn --batch-mode --no-transfer-progress verify
```

## Tests

The build command also runs the JUnit 5 tests of every module. The smoke test uses the raw client, which calls the workspace server on `samples/`:

```sh
./scripts/smoke-test.sh
```

## The jarhound script

The script finds Java 21 or later (`JAVA_HOME`, then `/usr/libexec/java_home -v 21` on a Mac, then `java` on the PATH), builds the jars with Maven when one is missing, and starts the advisory server when nothing answers on its address. The advisory server's output goes to `advisory.log`. It waits up to 20 seconds for the advisory server, stops it at the end and after Ctrl-C, and never stops one that was already running. It passes the host's exit code on.

From another folder, use the path to the script, for example `/path/to/jarhound/jarhound "What does orders-service depend on?"`.

Or without a question, to ask several questions in one session:

```sh
./jarhound
```

## Ask a question

Build the jars first ([Build](#build)), then ask a question about the sample workspace:

```sh
export GEMINI_API_KEY=your-key
java -jar host/target/host.jar "What does orders-service depend on?"
```

The host opens the MCP servers from its configuration at the same time and offers the LLM the tools listed as `read-only-tools` and `approval-tools`; a tool in neither list is never offered or run, and a server's own tool annotations change nothing. Read-only tools run at once. A tool in `approval-tools` is asked first, one call at a time, in the LLM's order. By default it starts the workspace server on the `samples` folder (or `JARHOUND_WORKSPACE`) with the config folder `config/workspace` (`edits=off`), and connects to the advisory server at `JARHOUND_ADVISORY_URL` (default `http://127.0.0.1:8090/mcp`) with `query_vulnerabilities`, `list_versions` and `find_safe_version`. The workspace server gets `list_services` and `list_dependencies` as read-only tools and `apply_upgrade` and `check_build` as approval tools. If the advisory server is not running, one line says how to start it and the host works without it. Each tool call prints one short line on stderr.

Without a question it reads one question per line until `exit` or end of input, and keeps the conversation between questions:

```sh
java -jar host/target/host.jar
```

Answers go to stdout, short status lines go to stderr, and logs go to `jarhound.log`.

To use Ollama instead, point the base URL at its OpenAI-compatible endpoint and choose a model you have pulled. A localhost address needs no key:

```sh
JARHOUND_LLM_BASE_URL=http://localhost:11434/v1 \
JARHOUND_LLM_MODEL=llama3.2 \
java -jar host/target/host.jar
```

### Configuration

The settings are in `host/src/main/resources/application.yaml`, all under `jarhound`. An environment variable overrides each of them: `jarhound.llm.base-url` becomes `JARHOUND_LLM_BASE_URL`, and `jarhound.tool-search` becomes `JARHOUND_TOOLSEARCH` (dashes are left out). All times are in milliseconds.

| Setting | Default | What it does |
| --- | --- | --- |
| `llm.base-url`, `llm.api-key`, `llm.model`, `llm.timeout` | Gemini, `GEMINI_API_KEY` | Which LLM to ask, in the OpenAI chat format. |
| `servers.<name>` | `workspace`, `advisory` | One MCP server, see below. Names match `[a-z0-9-]{1,20}`. |
| `tool-timeout` | `120000` | How long one round of a tool call may take. The time the user takes to answer doesn't count. |
| `max-rounds` | `20` | LLM requests per question; enough to check about ten packages one by one. |
| `max-tokens-per-question` | `200000` | Stops a question that uses too many tokens. |
| `run-code` | `auto` | Generated code: `auto`, `on` or `off`, see [Run code](sandbox.md#run-code). |
| `tool-search` | `auto` | `auto`, `on` or `off`, see [Tool search](#tool-search). |
| `context-budget` | `128000` | Tokens the 5% rule of tool search is worked out from. |
| `cache`, `notices` | `true` | See [Caching and change notices](#caching-and-change-notices). |

Each server has either a `command` (stdio) or a `url` (Streamable HTTP), and:

| Setting | What it does |
| --- | --- |
| `read-only-tools` | Tools that run without asking. |
| `approval-tools` | Tools that ask the user first, even when `read-only-tools` matches them too. |
| `tool-timeouts` | A longer or shorter time for one tool, such as `check_build: 660000`. |
| `env` | Names of environment variables this server may see besides the harmless ones. |
| `always-loaded` | `true` sends the tools with every request even when tool search is on. |

An entry in the two tool lists is an exact name or a pattern where `*` stands for any characters, such as `get_*`; an entry starting with `!` leaves out a tool that another entry matched. The `github` profile is a second YAML document in the same file and only adds the GitHub server.

If the default model is overloaded, pick another one:

```sh
JARHOUND_LLM_MODEL=gemini-3.5-flash-lite java -jar host/target/host.jar "What does orders-service depend on?"
```

## Approval and questions

The user sees two different kinds of question.

Before the host runs a tool from `approval-tools`, it shows the server, the tool and the exact arguments as JSON, and asks:

```
workspace wants to run apply_upgrade with arguments:
{
  "service": "orders-service",
  "package": "org.apache.logging.log4j:log4j-core",
  "options": [ "2.25.4", "3.0.0" ]
}
Allow this? [y/N]
```

Only `y` or `yes` allows the call; anything else, a blank line or the end of input refuses it. Arguments longer than 2,000 characters are refused without showing them. Control characters and characters that could mislead, such as right-to-left marks, are shown as escapes.

A server can also ask a question in the middle of a tool call, as a form. The host shows which server asks and its message, then each field with its title, description, type, limits, format, default and whether it is required. Choices are numbered. `/decline` and `/cancel` work at every field, and the end of input cancels. A field the host cannot show, such as a nested object or an unsupported format, is declined with a line.

```
workspace asks: Which version of org.apache.logging.log4j:log4j-core should I upgrade to from 2.14.1?
workspace: Version (required) - one choice (1-2)
workspace:   1) 2.25.4 (from 2.14.1)
workspace:   2) 3.0.0 (from 2.14.1), new major version
```

After the fields, the host shows every answer and asks `Send this to <server>? [y] send, [e] change, /decline, /cancel`. Only `y` or `yes` sends the answer. `e` asks the fields again with the earlier answers as defaults. A form without fields, used only to ask for approval, shows this question alone.

To switch edits on for the default workspace server, change `edits=off` to `edits=on` in `config/workspace/workspace.properties`. The host passes that config folder to the workspace server, so `apply_upgrade` is offered and always asks for approval first. Keep the config folder outside the workspace folder: a cloned project cannot switch edits on by itself.

While a long tool runs, such as `check_build`, the server can report progress at most twice a second; the host prints progress at most once a second:

```
workspace: check_build: orders-service: compiler:compile
```

## Prompts, resources and help

In a session you can run a prompt of a server, attach a resource to a question, and list what the servers offer:

- `/plan_upgrades orders-service` runs the `plan_upgrades` prompt with `orders-service`.
- `Is @repo://orders-service/pom.xml up to date?` attaches that resource to the question.
- `/help` lists every server's prompts, resources and templates.

When two servers use the same prompt or resource name, give the server first, such as
`/workspace:plan_upgrades orders-service` or `@workspace:repo://orders-service/pom.xml`. An argument with
spaces goes in double quotes, and the last argument takes the rest of the line. A question can attach at
most 10 resources. `/exit` leaves the session like `exit`.

In a real terminal, Tab completes prompt names, their arguments and `@` resources and template variables, the arrow keys recall earlier lines of this session, Ctrl-C clears the line or stops a running question, and Ctrl-D ends the session. Keys typed while a question is working are kept for the next prompt line and never answer an approval or form:

```text
> /plan_upgrades ord<TAB>
> /plan_upgrades orders-service
> @repo://ord<TAB>
> @repo://orders-service/
```

## Tool search

With many tools their definitions are sent in every LLM request and use a lot of tokens. With `tool-search: auto` (the default), JarHound compares the size of all tool definitions (their characters divided by 4) with 5% of `context-budget` (128000 by default) and turns search on when the definitions are larger. With search on, the LLM gets the tools of servers marked `always-loaded: true` (the workspace and advisory tools), the host's own `search_tools` tool, and none from a server marked `always-loaded: false`.

`search_tools(query)` is an in-memory Lucene index over each tool's name, description, and parameter names and descriptions, with the name counting most. It returns the five best matches with their name, server and one line of description, and JarHound adds their full definitions to the next LLM request and keeps them for the rest of the conversation, after the tools that are always there. Calling an allowed tool that is not loaded yet also loads it. When nothing matches, the tool says so and names the connected servers and what they are about. A failed question is rolled back, but tools already loaded stay. `tool-search: on` uses search always, and `off` sends every read-only tool in every request. Tool definitions are read when a server connects and read again when its `tools/list_changed` notice arrives, so a server that adds or removes tools is followed without restarting; a new always-loaded tool joins the next LLM request at the end of the always-loaded tools, keeping the prefix already sent to the provider stable for its prompt cache. The 5% rule under `tool-search: auto` is decided once when the host starts and is not worked out again in the middle of a conversation.

## Caching and change notices

The host keeps results from `prompts/list`, `resources/list`, `resources/templates/list` and `resources/read` in memory.

### What is kept

- The key is the server, the method and its parameters (the cursor or URI).
- A result is kept only when the server gives it a positive `ttlMs`, for that long: the workspace server gives 600000 ms for a `pom.xml` and a dependency list, and 300000 ms for lists; the advisory server gives its own list and resource TTLs.
- Results with no `ttlMs` or `0`, errors, `tools/call`, `prompts/get` and any result that went through an elicitation or another input round are never kept.
- The cache holds at most 200 entries and drops the least recently used first. Two reads of the same thing at the same time make one server call.
- `tools/list` and `server/discover` are cached by the MCP SDK itself; after a `tools/list_changed` notice the host lists the tools again with `skipCache()`.
- All results belong to the one user of the process and are never written to disk, so a server's `cacheScope: private` needs no separate handling.

### What clears it

| Event | What is cleared |
| --- | --- |
| `resources/updated` | The cached read of that URI. |
| `resources/list_changed` | The resource lists and resource templates of that server and its cached resource reads; its attachments are marked stale, like a tool with side effects. |
| `prompts/list_changed` | The prompt list of that server. |
| `tools/list_changed` | The host reads the tool list again and updates the offered tools and the search index; a removed tool is no longer offered or found, and a call to it gets the normal unknown-tool answer. |
| A tool from `approval-tools` has run (or any tool that is not read-only by our configuration) | All cached resources of that server are dropped at once, without waiting for a notice. A server's own `readOnlyHint` annotation changes nothing. |
| A stream opens again after a break | Everything cached from that server is dropped, because notices may have been lost in between, and the host reads `tools/list` again. While a stream is broken, nothing from that server is kept longer than 30000 ms, whatever its `ttlMs` says. |
| A notice arrives while a read is in flight | That one answer still goes through, but it is not kept. |

### Listen streams

The host opens one `subscriptions/listen` stream per server after `server/discover`, asking only for the kinds of list change the server's capabilities promise; a server that promises none gets no stream. Attaching a resource subscribes to it first and reads it second.

The stream filter cannot be changed, so a new URI opens a new stream, waits up to 2000 ms for the server to acknowledge it, and then closes the old one; the old stream stays alive and its notices count until it is closed. The host keeps at most 50 URIs and forgets the oldest. Only what the server leaves out of the acknowledgement is rejected and lives by `ttlMs` alone; a subscription that times out stays wanted for the next open.

A stream that breaks is reopened after 1, 2, 4 and so on seconds, up to 60 seconds, with some randomness. Streams run on their own threads and stop when the host ends.

### Following changes in the conversation

When a resource that was attached earlier is read again, its new text goes into the next question with a sentence saying that it replaces the earlier content only when the text actually differs; the host remembers a hash of each attachment. A vanished resource is reported once in the attachment and forgotten; another refresh error prints one status line per server and is tried again on the next question. A question that fails does not keep its attachments.

Each notice writes one diagnostics line with `phase="notice"`; each stream opening, breaking or ending writes one with `phase="listen"`. While the user types, a change from a server appears above the prompt line; several within a second count as one, and nothing prints during an approval or form. A line looks like `workspace: orders-service/pom.xml changed` or `workspace: 2 new tools: apply_upgrade, check_build`. The question diagnostics line has `cache-hits`, `cache-misses` and `stale-ms`, the oldest age of a cached result used by that question.

Set `jarhound.cache: false` or `jarhound.notices: false` (or `JARHOUND_CACHE=false`, `JARHOUND_NOTICES=false`) to measure their effect. With both off, every read goes to the server and no listen stream is opened.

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

The server lines are described under [Notices](servers.md#notices) and [Resource subscriptions and rechecking](servers.md#resource-subscriptions-and-rechecking).
