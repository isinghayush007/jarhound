# JarHound

JarHound is a Java agent that finds and fixes vulnerable Maven dependencies. It is built on MCP.

Status: the workspace server, the advisory server, the raw client and the host work today. The host calls the read-only tools of the workspace server over stdio and of the advisory server over HTTP, can also connect to GitHub's own MCP server over Docker, and can run Python programs that call those tools inside the sandbox when Docker is available. It asks the user before running a tool from `approval-tools`.

## Modules

- `common`: code that at least two modules need, one package per topic. Its `diagnostics` package keeps one diagnostic context per unit of work, records downstream calls and logs one structured line at the end.
- `workspace-server`: an MCP server over stdio. It lists the Maven projects under a folder, reads their dependencies, exposes them as resources, offers prompts, tells clients when files change, and can apply a version upgrade to a service's own `pom.xml` when edits are switched on.
- `advisory-server`: an MCP server over Streamable HTTP at `/mcp`, built with Spring Boot, Spring AI and the modern MCP protocol. It looks up known vulnerabilities and versions for Maven packages in OSV.dev and deps.dev.
- `raw-client`: an MCP 2026-07-28 client written by hand, with no SDK, used as a smoke test and to show the real messages. It runs `server/discover`, `tools/list` and an optional `--call`, can listen for notices with `--listen`, and can trace every message.
- `host`: the program you run. It reads config, asks an LLM in the OpenAI chat format, keeps the conversation, calls the MCP servers, and writes one diagnostic line per question to `jarhound.log`.
- `jarhound`: the script that starts everything. It finds Java 21 or later, builds missing jars, starts the advisory server when nothing answers on its address, and stops it at the end.
- `sandbox`: a Docker container that runs Python code written by the LLM and talks to the host in lines of JSON over stdin and stdout. The LLM calls our MCP tools as Python functions through it.
- `evals`: the evaluation questions, a replay server for OSV.dev and deps.dev, the runner and the report (Python, standard library only). See [Evaluation](#evaluation).

Warning: Maven can load extensions from a project (`.mvn/`, build extensions), so point the server only at folders you trust.

## What the workspace server offers

| Kind | Name | What it does |
| --- | --- | --- |
| Tool | `list_services` | Lists the Maven services under the workspace folder. |
| Tool | `list_dependencies` | Lists one service's direct and transitive dependencies by running Maven. |
| Tool | `apply_upgrade` | Sets one Maven package to a new version in a service's own `pom.xml`, asking the user when needed. Only listed when edits are switched on. |
| Tool | `check_build` | Runs `mvn verify` in one service and reports `passed`, `failed` or `timed_out`, with the failing step and short errors. Only listed when edits are switched on. |
| Resource | `repo://services` | The services list as JSON, the same content as `list_services`. |
| Resource template | `repo://{service}/pom.xml` | The raw `pom.xml` of one service, as XML. |
| Resource template | `repo://{service}/dependencies` | The dependency list of one service as JSON, the same content as `list_dependencies`. |
| Prompt | `plan_upgrades` | Starts an upgrade plan for one service, with the required `service` argument. |
| Prompt files | `prompts/*.md` in the config folder | One prompt per valid file; see [Prompts folder](#prompts-folder). |
| Completion | `service` argument of `plan_upgrades` and both templates | Completes service names or paths as the user types, ignoring case. |

## Notices

`server/discover` says `resources.subscribe`, `resources.listChanged`, `tools.listChanged` and `prompts.listChanged` are all true. A client opens a `subscriptions/listen` stream with a filter and gets these notices while it listens:

| Notice | Sent when |
| --- | --- |
| `resources/updated` with `repo://{service}/pom.xml` | The service's `pom.xml` was saved, by anyone: an editor, `git checkout` or `apply_upgrade`. |
| `resources/updated` with `repo://{service}/dependencies` | The `pom.xml` of the service, of one of its modules, or of a parent inside the workspace was saved. |
| `resources/list_changed`, and `resources/updated` with `repo://services` | A Maven project was added, removed or renamed. |
| `tools/list_changed` | `edits=on` or `off` changed in `workspace.properties`. |
| `prompts/list_changed` | A file in the prompts folder was added, removed or changed. |

The match in the SDK is by exact text. A service in a subfolder has one URI in the resource list, such as `repo://team%2Forders-app/pom.xml`, and a read also accepts its name, such as `repo://orders-app/pom.xml`. The server sends updates in both forms when the name is not shared by two services. The acknowledgement lists the URIs the server will send notices for; other spellings and unknown services are left out. When a project is added, the client gets `resources/list_changed` and can listen again.

Resources that can change carry hints: `ttlMs` is `600000` for a `pom.xml` and for a dependency list, and `300000` for lists (resources, templates, prompts and tools), with `cacheScope` `private`. A read of `repo://services` also uses `300000`.

The server watches every folder in the workspace with `java.nio.file.WatchService`, except hidden folders, `target` and `node_modules`, plus the config folder with its prompts folder. It does not follow symbolic links. A burst of events is one notice: it waits until 200 ms passed without another event, and at most 1000 ms after the first. Before sending a notice about a `pom.xml` it compares a hash of the content, so saving a file without a change sends nothing. Replacing a file by moving a new one over it, or deleting and creating it, is one change. An overflow of the watcher scans again and sends what differs.

A notice is sent only after the new content can be read: the server updates what it serves before sending the notice, so a read right after a notice never gives the old content.

The watcher runs all the time, also while nobody listens. That is simpler: switching it off would need a catch-up scan when the first client subscribes, and the server still needs a starting hash to tell a real change from the state at subscription. On macOS the JDK's `WatchService` polls every 2 seconds. The public API has no way to make that shorter (the sensitivity modifier is ignored by the polling implementation), so a notice can arrive up to about two seconds after a file changes, plus the 200 ms burst wait. Every watched folder is checked every 2 seconds, so a workspace with many folders costs more while idle.

Each notice, or each burst of the same notice, writes one diagnostics line with `phase="notice"`, `method`, `uris` (the number of resource URIs told) and `delay-ms` (from the first file event to the notice; on macOS up to about 2 seconds of polling come before the event and are not included in `delay-ms`). Notice lines are written for every change while at least one listen stream is open; the SDK drops broadcasts that no stream asked for. A listen stream writes one `stream-start` line and one `stream-end` line with its signal and duration. No file content is logged.

### Prompts folder

With a config folder, the workspace server also loads prompts from `prompts/*.md` inside it. Each `*.md` file is one prompt:

- the name comes from the file name and uses only `a-z`, `0-9`, `_` and `-`;
- the first line is `# title or description`;
- the rest is the user message; each `{{name}}` in it makes a required argument `name`.

A bad file is left out with one line in the log. `plan_upgrades` stays built in and cannot be replaced. `config/workspace/prompts/audit_dependencies.md` is an example that takes a `service` argument.

### Try the notices in two terminals

Build the jars first, then start a listener on the sample workspace in the first terminal:

```sh
java -jar raw-client/target/raw-client.jar --listen repo://orders-service/pom.xml -- \
  java -jar workspace-server/target/workspace-server.jar samples config/workspace
```

It prints `notifications/subscriptions/acknowledged` and then each notice as it arrives. In the second terminal, save a change to `samples/orders-service/pom.xml`, for example with an editor. The first terminal prints:

```text
notification: notifications/resources/updated
  {
    "uri" : "repo://orders-service/pom.xml",
    "_meta" : {
      "io.modelcontextprotocol/subscriptionId" : 1
    }
  }
```

Press Ctrl-C to stop listening.

## Switch edits on

`apply_upgrade` changes a file and `check_build` runs the project's code, so both are off by default. Start the server with a second argument: a config folder whose `workspace.properties` contains `edits=on`:

```sh
java -jar workspace-server/target/workspace-server.jar samples config/workspace
```

The repository's `config/workspace/workspace.properties` has `edits=off` and a comment. The config folder is kept outside the workspace folder on purpose, so a cloned project cannot switch edits on. Without the config folder, the file, or the line, edits are off: `apply_upgrade` and `check_build` are not listed and calling them is answered like an unknown tool. The file is read again every time tools are listed or looked up. `build-timeout` in the same file sets how many milliseconds a `check_build` build may run before it and its child processes are stopped (`600000` by default).

Warning: `check_build` runs the project's own code, including its tests and build plugins, so only build folders you trust.

`apply_upgrade` has the arguments `service`, `package` (`groupId:artifactId`), and either `version` or `options` (versions the user may choose from, for example from `find_safe_version` of the advisory server). It asks the user at most two questions, as MCP form elicitation requests:

- *Which version?* when only `options` was given. Each option shows its version and the current one, and marks a new major version.
- *Continue?* when the chosen version's first number differs from the current one, because a major version may break the code. Answering "no" is the same as declining.

The server keeps no state between requests; the signed `requestState` carries what it needs and expires after 10 minutes. If a client cannot ask, the tool returns a clear error instead: it lists the options so the LLM can ask in chat, or says that a major change needs a client that can ask. A declined or cancelled question changes nothing. The edit changes only the version text (a direct version, a property, or a new `dependencyManagement` entry for a transitive package) and leaves comments, formatting, line endings and encoding as they were. Uncommon forms are refused with a message that says to change the file by hand, such as a version range, a property from another file, a profile, a version set in a module's own `pom.xml`, or a self-closing `dependencyManagement`.

## What the advisory server offers

| Kind | Name | What it does |
| --- | --- | --- |
| Tool | `query_vulnerabilities` | Checks one Maven package version (`group:artifact` and `version`) against OSV.dev and deps.dev, and returns `vulnerable`, `none_known` or `unknown` with each advisory's id, aliases, severity, short summary and fixed version. |
| Tool | `list_versions` | Lists the versions of one Maven package (`group:artifact`), newest first in Maven's version order, at most 50, with the highest stable and newest pre-release version. |
| Tool | `find_safe_version` | Finds the closest stable version above a Maven package version (`group:artifact` and `version`) in the same line of builds with no known vulnerability in OSV.dev, and the newest one, or says it is already safe or has no safe version. |
| Resource template | `advisory://{id}` | One OSV.dev advisory as Markdown text: title, id and aliases, severity, dates, the affected Maven packages with fixed versions, the quoted details and up to ten references. |
| Resource template | `vulns://{group}/{artifact}/{version}` | The same JSON as `query_vulnerabilities` for one Maven package version. A client can also listen for updates to it with `subscriptions/listen`. |
| Prompt | `explain_advisory` | Starts a plain-words explanation of one advisory, with the required `id` argument, a text instruction and a resource link to `advisory://{id}`. |
| Completion | `version` argument of the `vulns` template | Completes from deps.dev's real version list using the `group` and `artifact` context arguments, newest first, at most 100. |
| Completion | `id` argument of `explain_advisory` and `advisory://{id}`, and `group` and `artifact` of `vulns://{group}/{artifact}/{version}` | Completes from the packages and advisory ids this server was asked about since it started. |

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

## Run code

When Docker and the `jarhound-sandbox` image are available, the host also offers the LLM a `run_code` tool. The LLM writes a short Python program that calls the MCP tools as Python functions, and the host runs it in the sandbox. This is useful when a question needs many similar calls, filtering or counting, because only what the program prints goes back to the LLM. The direct tool calls stay available next to it.

Switch it with `jarhound.run-code`:

- `auto` (the default): offered when Docker answers and the `jarhound-sandbox` image exists. The host checks this once at the start, at the same time as it connects to the MCP servers, and waits at most 2 seconds.
- `on`: always offered; if Docker is missing when the program runs, the LLM gets a clear error.
- `off`: never offered.

`./jarhound --code` rebuilds the `jarhound-sandbox` image before running the host, so an updated runner is picked up; with cached layers it takes about a second and prints nothing unless the build fails. `--code` and `--github` can be given together, in either order, before the question.

What protects the user:

- The program runs in the container described under [Sandbox](#sandbox): no network, no host files, 256 MB of memory, one CPU, a 60 s program limit, 180 s in total and at most 300 tool calls. The host stops the container when a limit is reached.
- The program sees only the read-only tools configured for each server. The host checks every call again: the tool is known, allowed by `read-only-tools`, and the arguments match its schema, then it goes through the same `tools/call` path and diagnostics as a direct call. A refused or failed call raises `ToolError` in Python. Tools in `approval-tools` are not in `run_code`'s signatures and the host refuses any call to them from a program, so they can only be called directly and the user is always asked.
- The program is shown on stderr before it runs, because it is code that runs with the user's data. The calls inside are not printed one by one. A finished program gets one line with its call count and time; a failed program gets `run_code failed after N calls:` and the reason in short.
- The LLM sees what the program printed, and for a failure the reason with the line number. After three failed programs in one question, `run_code` tells the LLM to use direct calls. If the sandbox itself cannot start, the first result tells the LLM to use direct calls and further programs in that question are refused.
- Diagnostics record `code-runs`, `code-errors` and `code-calls`, never the program or its output. Calls inside the program count as downstream calls of their server.

`run_code`'s description lists only the signatures of the always-loaded tools that do not need approval, such as the workspace and advisory read-only tools, so it stays small and does not change during a conversation. The servers are ready to use as objects, and importing them by name also works. A program can still call every allowed read-only tool, loaded or not, through the same checks; with tool search on, tools found with `search_tools` are called the same way, as `server.tool(...)`, for example `github.get_commit(...)`.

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

Get a free Gemini key from Google AI Studio (https://aistudio.google.com/apikey). The host opens the MCP servers from its configuration at the same time and offers the LLM the tools listed as `read-only-tools` and `approval-tools`; a tool in neither list is never offered or run, and a server's own tool annotations change nothing. Read-only tools run at once. A tool in `approval-tools` is asked first, one call at a time, in the LLM's order. By default it starts the workspace server on the `samples` folder (or `JARHOUND_WORKSPACE`) with the config folder `config/workspace` (`edits=off`), and connects to the advisory server at `JARHOUND_ADVISORY_URL` (default `http://127.0.0.1:8090/mcp`) with `query_vulnerabilities`, `list_versions` and `find_safe_version`. The workspace server gets `list_services` and `list_dependencies` as read-only tools and `apply_upgrade` and `check_build` as approval tools. If the advisory server is not running, one line says how to start it and the host works without it. Each tool call prints one short line on stderr.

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

The configuration lives in `host/src/main/resources/application.yaml` under `jarhound.llm` (`base-url`, `api-key`, `model`, `timeout` in milliseconds). Environment variables such as `JARHOUND_LLM_BASE_URL` or system properties override it. The rest of the configuration is under `jarhound`: `servers` (each with either `command` or `url`, `read-only-tools`, `approval-tools`, `tool-timeouts`, an optional `env` list and `always-loaded`), `tool-timeout`, `max-rounds` (20 by default, enough to check about ten packages one by one), `max-tokens-per-question`, `run-code` (`auto`, `on` or `off`), `tool-search` (`auto`, `on` or `off`), `context-budget` (128000 by default), and the switches `cache` and `notices` (both `true` by default; see [Caching and change notices](#caching-and-change-notices)). A `read-only-tools` or `approval-tools` entry is an exact tool name or a pattern where `*` stands for any characters, such as `get_*` or `*_read`; an entry starting with `!` excludes a tool that another entry matched. A tool in `approval-tools` always asks first, even when a `read-only-tools` pattern also matches it. `tool-timeout` is the time one round of a tool call may take, in milliseconds; `tool-timeouts` sets it for one tool, such as `check_build: 660000`. The time the user takes to answer does not count against it. Server names must match `[a-z0-9-]{1,20}`. The `github` profile is a second YAML document in the same file, so it only adds the GitHub server when the profile is active. If the default model is overloaded, pick another one, for example:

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

While a long tool runs, such as `check_build`, the server can report progress at most once a second:

```
workspace: check_build: orders-service: compiler:compile
```

The diagnostics line for each question includes `user-wait-ms`, `approvals`, `approvals-denied` and `elicitations`; it never holds arguments or answers. Each round of a tool call is recorded as its own downstream call.

## Prompts, resources and help

In a session you can run a prompt of a server, attach a resource to a question, and list what the servers offer:

- `/plan_upgrades orders-service` runs the `plan_upgrades` prompt with `orders-service`.
- `Is @repo://orders-service/pom.xml up to date?` attaches that resource to the question.
- `/help` lists every server's prompts, resources and templates.

When two servers use the same prompt or resource name, give the server first, such as
`/workspace:plan_upgrades orders-service` or `@workspace:repo://orders-service/pom.xml`. An argument with
spaces goes in double quotes, and the last argument takes the rest of the line. A question can attach at
most 10 resources. `/exit` leaves the session like `exit`.

## Tool search

With many tools their definitions are sent in every LLM request and use a lot of tokens. With `tool-search: auto` (the default), JarHound compares the size of all tool definitions (their characters divided by 4) with 5% of `context-budget` (128000 by default) and turns search on when the definitions are larger. With search on, the LLM gets the tools of servers marked `always-loaded: true` (the workspace and advisory tools), the host's own `search_tools` tool, and none from a server marked `always-loaded: false`.

`search_tools(query)` is an in-memory Lucene index over each tool's name, description, and parameter names and descriptions, with the name counting most. It returns the five best matches with their name, server and one line of description, and JarHound adds their full definitions to the next LLM request and keeps them for the rest of the conversation, after the tools that are always there. Calling an allowed tool that is not loaded yet also loads it. When nothing matches, the tool says so and names the connected servers and what they are about. A failed question is rolled back, but tools already loaded stay. `tool-search: on` uses search always, and `off` sends every read-only tool in every request. Tool definitions are read when a server connects and read again when its `tools/list_changed` notice arrives, so a server that adds or removes tools is followed without restarting; a new always-loaded tool joins the next LLM request at the end of the always-loaded tools, keeping the prefix already sent to the provider stable for its prompt cache. The 5% rule under `tool-search: auto` is decided once when the host starts and is not worked out again in the middle of a conversation. The diagnostics line records `tools-total`, `tools-loaded`, `tool-definition-chars` (of the last LLM request) and `tool-searches`.

## Caching and change notices

The host keeps results from `prompts/list`, `resources/list`, `resources/templates/list` and `resources/read` in memory. The key is the server, the method and its parameters (the cursor or URI). A result is kept only when the server gives it a positive `ttlMs`, for that long: the workspace server gives 600000 ms for a `pom.xml` and a dependency list, and 300000 ms for lists; the advisory server gives its own list and resource TTLs. Results with no `ttlMs` or `0`, errors, `tools/call`, `prompts/get` and any result that went through an elicitation or another input round are never kept. The cache holds at most 200 entries and drops the least recently used first. Two reads of the same thing at the same time make one server call. `tools/list` and `server/discover` are cached by the MCP SDK itself; after a `tools/list_changed` notice the host lists the tools again with `skipCache()`. All results belong to the one user of the process and are never written to disk, so a server's `cacheScope: private` needs no separate handling.

These things clear it:

- `resources/updated` drops the cached read of that URI.
- `resources/list_changed` drops the resource lists, resource templates and cached resource reads of that server and marks its attachments stale, like a tool with side effects; `prompts/list_changed` drops its prompt list.
- `tools/list_changed` makes the host read the tool list again and update the offered tools and the search index. A removed tool is no longer offered or found, and a call to it gets the normal unknown-tool answer.
- After a tool from `approval-tools` has run (or any tool that is not read-only by our configuration), all cached resources of that server are dropped at once, without waiting for a notice. A server's own `readOnlyHint` annotation changes nothing.
- When a stream opens again after a break, everything cached from that server is dropped, because notices may have been lost in between, and the host reads `tools/list` again. While a stream is broken, nothing from that server is kept longer than 30000 ms, whatever its `ttlMs` says.
- A notice that arrives while a read is in flight still lets that one answer through, but the answer is not kept.

The host opens one `subscriptions/listen` stream per server after `server/discover`, asking only for the kinds of list change the server's capabilities promise; a server that promises none gets no stream. Attaching a resource subscribes to it first and reads it second. The stream filter cannot be changed, so a new URI opens a new stream, waits up to 2000 ms for the server to acknowledge it, and then closes the old one; the old stream stays alive and its notices count until it is closed. The host keeps at most 50 URIs and forgets the oldest. Only what the server leaves out of the acknowledgement is rejected and lives by `ttlMs` alone; a subscription that times out stays wanted for the next open. A stream that breaks is reopened after 1, 2, 4 and so on seconds, up to 60 seconds, with some randomness. Streams run on their own threads and stop when the host ends.

The conversation follows the changes too. When a resource that was attached earlier is read again, its new text goes into the next question with a sentence saying that it replaces the earlier content only when the text actually differs; the host remembers a hash of each attachment. A vanished resource is reported once in the attachment and forgotten; another refresh error prints one status line per server and is tried again on the next question. A question that fails does not keep its attachments. Each notice writes one diagnostics line with `phase="notice"`; each stream opening, breaking or ending writes one with `phase="listen"`. Between questions, the user gets one line per server for the notices gathered (several within a second count as one), such as `workspace: orders-service/pom.xml changed` or `workspace: 2 new tools: apply_upgrade, check_build`. The question diagnostics line has `cache-hits`, `cache-misses` and `stale-ms`, the oldest age of a cached result used by that question.

Set `jarhound.cache: false` or `jarhound.notices: false` (or `JARHOUND_CACHE=false`, `JARHOUND_NOTICES=false`) to measure their effect. With both off, every read goes to the server and no listen stream is opened.

## Try it

With `GEMINI_API_KEY` exported (see [Ask a question](#ask-a-question)), run the script from the repository folder:

```sh
./jarhound "What does orders-service depend on?"
```

From another folder, use the path to the script, for example `/path/to/jarhound/jarhound "What does orders-service depend on?"`.

Or without a question, to ask several questions in one session:

```sh
./jarhound
```

The script finds Java 21 or later (`JAVA_HOME`, then `/usr/libexec/java_home -v 21` on a Mac, then `java` on the PATH), builds the jars with Maven when one is missing, and starts the advisory server when nothing answers on its address. The advisory server's output goes to `advisory.log`. It waits up to 20 seconds for the advisory server, stops it at the end and after Ctrl-C, and never stops one that was already running. It passes the host's exit code on.

The smoke test uses the raw client, which calls the workspace server on `samples/`:

```sh
mvn --batch-mode --no-transfer-progress verify
./scripts/smoke-test.sh
```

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

## GitHub

JarHound can also connect to GitHub's own MCP server in Docker. It offers 97 tools, whose definitions are about 127,000 characters, so search is usually on and the LLM finds the few tools it needs with `search_tools`.

```sh
export GITHUB_PERSONAL_ACCESS_TOKEN=your-fine-grained-token
./jarhound --github "What issues are open in my repository?"
```

`--github` activates the `github` Spring profile and checks Docker and `GITHUB_PERSONAL_ACCESS_TOKEN` first, saying which one is missing. Create a fine-grained personal access token for one repository with read and write access to issues. The profile runs `docker run -i --rm --name jarhound-github-<unique> -v ./config/certificates:/etc/jarhound-certificates:ro -e SSL_CERT_DIR=/etc/ssl/certs:/etc/jarhound-certificates -e GITHUB_PERSONAL_ACCESS_TOKEN -e GITHUB_TOOLSETS=all ghcr.io/github/github-mcp-server:v2.4.2 stdio`.

If a web filter on your network replaces TLS certificates, put the filter's root certificate as a `.pem` file in `config/certificates/`; the folder is mounted read-only into the GitHub container and added to `SSL_CERT_DIR`. Its `.gitignore` keeps every file in it out of git, and certificate checking is never switched off.

A server process gets only a short list of harmless environment variables (`PATH`, `HOME`, `USER`, `LANG`, `LC_*`, `TMPDIR`, `JAVA_HOME`, `MAVEN_*`, `DOCKER_*` and proxy settings) plus the names in its own `env` list. Only `github` lists `GITHUB_PERSONAL_ACCESS_TOKEN`, so the token does not reach the workspace server or the advisory server. The container is removed when the host closes the server, even if the Docker command was killed.

Only tools matching `get_*`, `list_*`, `search_*`, the four read-only tools `issue_read`, `pull_request_read`, `custom_properties_read` and `repository_ruleset_read`, and the two approval tools `issue_write` and `add_issue_comment` are offered, 54 tools in all. The two approval tools ask the user before they run. `get_secret_scanning_alert` and `list_secret_scanning_alerts` are left out: they return found secrets in plain text, which would be sent to the LLM provider. The container gets `GITHUB_EXCLUDE_TOOLS` so GitHub's server leaves them out too, and `!` entries in `read-only-tools` make the host exclude them even if the server still lists them. `mark_all_notifications_read` is left out on purpose because `*_read` would match it and it changes notifications.

## Run the workspace server

```sh
java -jar workspace-server/target/workspace-server.jar samples
```

## Run the advisory server

```sh
java -jar advisory-server/target/advisory-server.jar
```

It listens on `127.0.0.1:8090` only, with the MCP endpoint at `http://127.0.0.1:8090/mcp`. Requests that send an `Origin` header, or a foreign `Host` header, are refused.

### Resource subscriptions and rechecking

`server/discover` says `resources.subscribe: true`, so a client can open a `subscriptions/listen` stream and put one or more `vulns://{group}/{artifact}/{version}` URIs in `resourceSubscriptions`. The server keeps the URIs that clients listen to right now and rechecks only those; when one ends its stream, its URIs stop being checked.

Every `900000` ms (`jarhound.advisory.recheck-interval`) the server checks all listened URIs with OSV.dev's `querybatch`, at most 1000 per request. One subscribed URI and a hundred subscribed URIs take one request per check, so four requests an hour at the default interval; 1500 URIs take two requests per check. Each version whose advisory ids or last-change times differ is loaded again through the normal lookup path, which costs one `/v1/query` request to OSV.dev and one deps.dev request for that version. A first look after a client starts listening sets the starting point without sending a notice. Failed checks are logged and tried again at the next check; they send no notice and keep the last known state.

For a subscribed URI the server keeps the last answer loaded by a check. It stores the new answer before sending `notifications/resources/updated`, so a client that reads at once gets the new content. A `resources/read` of a URI that is not kept goes to OSV.dev and deps.dev as before. The `query_vulnerabilities` tool always asks the sources, so the tool and the resource can differ for at most one check. Notices are sent by one server instance to its own clients; several instances would need a shared message channel.

The MCP SDK always advertises `listChanged: true` for tools, prompts and resources when `subscriptions/listen` is on, and offers no setting to turn it off. This server never sends list-changed notifications because none of its lists change while it runs.

Each check writes one diagnostics line with `phase="recheck"`, the number of URIs, how many changed and its downstream calls. Each listen stream writes one line when it starts and one when it ends.

### Recorded advisories for demos and tests

`JARHOUND_ADVISORY_RECORDED_FILE` names a JSON file in OSV's format (`{"vulns": [...]}`). Its advisories are added to OSV.dev's real answers for the packages and versions they affect, in the tools, resources and recheck checks. A recorded advisory is marked with `"recorded": true` in the JSON and a **Recorded** line in Markdown, so nobody takes it for a real one. The server logs that recorded advisory mode is on at the start.

`config/advisory/recorded.json` holds an invented example, `JARHOUND-DEMO-0001`, for `commons-collections:commons-collections` version `3.2.2`:

```sh
JARHOUND_ADVISORY_RECORDED_FILE=config/advisory/recorded.json \
  java -jar advisory-server/target/advisory-server.jar
```

The file is watched. A change starts a check at once, so a new advisory reaches a listener that is already listening within two seconds. A half-written, empty or invalid file is logged and the last good recorded advisories stay in use; deleting the file clears them.

## Evaluation

The evaluation checks whether the agent gives right answers on the sample services, and later
measures what tool search, generated code and caching save. Questions and their accepted
answers are in `evals/tasks.json`: each has an `id`, a `question`, `needs` (the servers it uses,
`workspace` and/or `advisory`) and `answer`, a list of accepted answer sets. The runner adds the
same instruction to every question: end with one line `ANSWER: ...` (or `ANSWER: unknown`).
A question counts as solved when the last `ANSWER` line matches one of its accepted answer sets
after trimming, lower case and removing quotes, markdown marks and a final full stop. The text
around the answer line is not judged, and a missing `ANSWER` line counts as not solved.

The four `audit-...` questions are the hard ones: they need the known vulnerabilities of 32 to 48
package versions. Their answers were worked out from the tools' own results by a script, without
an LLM, and hold for the recorded OSV.dev and deps.dev answers in `evals/recorded/`.

A run stopped by a rate limit or an overloaded model is not counted as a wrong answer: it is
kept apart, retried, and counted in its own column. A crash, timeout or other host error is
recorded as an error and counts as not solved. A run whose answer has no diagnostics line is
recorded as an error and left out of the medians. A run that is not solved also keeps the last
4,000 characters of the host's stderr in its saved record, so failures can be read afterwards.

### Run the evaluation

Build the jars first, get an API key and export it (the key stays in the environment and is
never written to a result file):

```sh
mvn --batch-mode --no-transfer-progress verify
export GEMINI_API_KEY=your-key
python3 evals/run_evals.py --runs 3 --name baseline
```

Each run gets a fresh temporary folder, runs `java -jar host/target/host.jar "<question>"`, and
reads the `diagnostics` line from `jarhound.log`. Every finished run is appended at once to
`evals/results/<name>.jsonl`; run the same command again to continue where it stopped. Useful
options: `--tasks a,b`, `--model`, `--set KEY=VALUE` (environment for the host), `--pause`
(seconds between runs), `--timeout` (seconds per run, default 180) and `--record`. The runner
starts the replay server and the advisory server on free ports when a selected question needs
them, and stops them at the end and on Ctrl-C. It sets `JARHOUND_WORKSPACE` to the repository's
`samples` folder and, when the advisory server is running, `JARHOUND_ADVISORY_URL` to its MCP
endpoint for the host; these names must match the host configuration, and `--set` overrides
them. The advisory server gets `JARHOUND_ADVISORY_OSV_URL` and
`JARHOUND_ADVISORY_DEPS_DEV_URL`.

`--github` connects GitHub's MCP server for every question (it needs Docker and
`GITHUB_PERSONAL_ACCESS_TOKEN`) and adds five questions about merged pull requests of this
repository, whose answers can't change. With it, the host has more than 50 tools, so tool search can be
compared with sending every definition: add `--set JARHOUND_TOOLSEARCH=off` to a second run.
Without `--github` these five questions are left out.

### Recorded answers

OSV.dev answers change when a new advisory is published, so the evaluation replays recorded
answers instead of calling the real services. `evals/recorded/recorded.json` holds answers
recorded on 2026-12-29 for every package in the samples, `log4j-core` 2.99.9, and the
version lists and batch queries for `log4j-core`, `commons-lang3` and `commons-collections`.
Run with `--record` during the first real runs: it answers from the recording where it can,
calls OSV.dev and deps.dev only for requests that are missing, and saves those. In normal
replay mode a request that was not recorded gets HTTP 501, is printed, and stops the evaluation
with an error, so a stale recording shows up at once. `evals/replay.py --record` and `--replay`
can also be run by hand; the advisory server is pointed at it with
`JARHOUND_ADVISORY_OSV_URL` and `JARHOUND_ADVISORY_DEPS_DEV_URL`.

### Report

```sh
python3 evals/report.py baseline
python3 evals/report.py baseline tools --update-readme
```

The report prints one Markdown table with one row per results file: model, UTC date, runs,
solved percent, median tokens (input plus output), median LLM requests, median tool calls,
median time in milliseconds, the number of runs without an `ANSWER` line and the number of
rate-limited attempts kept apart. Medians cover runs that wrote a diagnostics line.
`--update-readme` replaces the table between the `evals-results:start` and
`evals-results:end` comments in this README.

### What the numbers do not say

- The samples are six tiny services with fourteen questions (nineteen with
  `--github`), not a benchmark of real projects.
- A row is one model on one date. It says nothing about another model, a later date, or a new
  advisory published after the answers were recorded.
- Tokens are what the provider reported as input plus output tokens; there is no cost estimate
  and no measure of answer quality beyond the accepted answers.
- Time is the question's `total-latency-ms` from the diagnostics line on one machine; JVM and
  Spring startup are not included. Medians hide the spread, and crashed or timed-out runs
  without a diagnostics line are not in the token and time medians.
- Only the last `ANSWER` line is judged. A right answer written only in prose, or with an extra
  value on the line, counts as not solved.
- Two of the fourteen questions accept `unknown`, so an agent that always answers `ANSWER: unknown`
  solves 2 of 14; read the table with that baseline in mind.
- Questions whose `needs` includes `advisory` use the advisory server, which the evaluation starts
  against the recorded answers in `evals/recorded/`.

## Evaluation results

<!-- evals-results:start -->
_No results recorded yet._
<!-- evals-results:end -->

## raw-client

```sh
java -jar raw-client/target/raw-client.jar [--trace] [--listen [uri ...]] [--call <tool> [json arguments]] -- <server command...>
```

`--trace` prints every raw message on stderr, marked as sent or received. `--listen` sends `subscriptions/listen` for all three list changes and the URIs given, prints the acknowledgement and each notice as it arrives, and keeps running until Ctrl-C. The exit code is non-zero on a protocol error, a tool error or a server that dies.
