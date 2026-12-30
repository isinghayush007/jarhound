# JarHound

JarHound is a Java agent that finds and fixes vulnerable Maven dependencies, built to learn MCP (the 2026-07-28 version) from both sides: the host and its client, and two of the three servers it talks to.

You ask in plain English. The LLM decides which tools it needs, the host runs them through MCP, and anything that changes a file or opens an issue waits for your yes. For big questions the LLM writes a short Python program, which calls the tools from inside a locked Docker container.

Plain-language notes on MCP, with diagrams, are in [docs/mcp.md](docs/mcp.md) ([illustrated HTML version](docs/mcp.html)).

![A session with JarHound: it finds two services affected by Log4Shell with a generated program, upgrades one of them after approval, checks the build and writes an upgrade plan](docs/demo.gif)

A real session with a free Gemini model, 47 seconds; waiting times are shortened.

## Try it

You need Java 21, Maven and a free Gemini key from [Google AI Studio](https://aistudio.google.com/apikey). Docker is needed only for generated code and GitHub. Clone it and run:

```sh
git clone https://github.com/isinghayush007/jarhound.git && cd jarhound
export GEMINI_API_KEY=your-key
./jarhound "What does orders-service depend on?"
```

`./jarhound` finds Java 21 or later, builds missing jars with Maven, starts the advisory server when nothing answers on its address, and stops it at the end. Without a question it reads one line per question and keeps the conversation. Configuration, approval and the rest are in [docs/development.md](docs/development.md); the servers are in [docs/servers.md](docs/servers.md).

Three questions worth asking:

- `Which services in the workspace are affected by Log4Shell (CVE-2021-44228)? List their names as a comma-separated list.`
- `What is the closest version of org.apache.logging.log4j:log4j-core newer than 2.14.1 that has no known vulnerabilities? Answer as one version number.`
- `Which direct dependency of notifications-service brings in log4j-core? Answer with its artifactId.`

## How it works

```mermaid
flowchart LR
    You[you] -->|question| Host[host]
    Host -->|messages and tool results| LLM[LLM]
    LLM -->|tool calls and answer| Host
    Host -->|stdio| Workspace[workspace server]
    Host -->|Streamable HTTP| Advisory[advisory server]
    Host -->|Docker stdio| GitHub[GitHub MCP server]
    Host -->|Docker stdin and stdout| Sandbox[sandbox: generated Python]
    Sandbox -->|tool calls| Host
```

One real question, `Which services in the workspace are affected by Log4Shell (CVE-2021-44228)?`:

1. You run `./jarhound "..."`; the script finds Java 21, builds missing jars and starts the advisory server when nothing answers on `http://127.0.0.1:8090/mcp`.
2. The host connects to the workspace server over stdio and the advisory server over HTTP, then sends the question and the offered tool definitions to the LLM.
3. The LLM calls `list_services`; the host checks it is allowed and sends `tools/call` to the workspace server.
4. The workspace server scans the folder and returns structured content; the host passes the result back to the LLM.
5. The LLM calls `list_dependencies` and `query_vulnerabilities`; the advisory server asks OSV.dev and deps.dev and returns the advisories.
6. The LLM writes the answer for `orders-service` and `notifications-service`; the host prints it and writes one diagnostics line to `jarhound.log`.

## What it shows of MCP

| Concept | What happens in JarHound | Code |
| --- | --- | --- |
| Messages by hand | The raw client speaks the 2026-07-28 JSON-RPC protocol itself, with no SDK: `server/discover`, `tools/list`, `tools/call`, `--listen` and `--trace`. | [McpClient](raw-client/src/main/java/io/github/isinghayush007/jarhound/rawclient/McpClient.java) |
| stdio and HTTP | The workspace server speaks stdio; the advisory server is Spring Boot and Spring AI over Streamable HTTP at `/mcp`; the host opens both at startup. | [WorkspaceServer](workspace-server/src/main/java/io/github/isinghayush007/jarhound/workspace/WorkspaceServer.java), [AdvisoryServer](advisory-server/src/main/java/io/github/isinghayush007/jarhound/advisory/AdvisoryServer.java) |
| Tools and structured results | `list_services`, `list_dependencies`, `query_vulnerabilities`, `list_versions` and `find_safe_version` return text content and `structuredContent`; the host turns both into messages for the LLM. | [ListDependenciesTool](workspace-server/src/main/java/io/github/isinghayush007/jarhound/workspace/ListDependenciesTool.java), [ToolCalls](host/src/main/java/io/github/isinghayush007/jarhound/host/ToolCalls.java) |
| Resources and templates | `repo://services`, `repo://{service}/pom.xml` and `repo://{service}/dependencies` on the workspace server; `advisory://{id}` and `vulns://{group}/{artifact}/{version}` on the advisory server. | [WorkspaceResourceRepository](workspace-server/src/main/java/io/github/isinghayush007/jarhound/workspace/WorkspaceResourceRepository.java), [AdvisoryResourceRepository](advisory-server/src/main/java/io/github/isinghayush007/jarhound/advisory/AdvisoryResourceRepository.java) |
| Prompts and completion | `plan_upgrades`, `explain_advisory` and prompt files in `prompts/*.md`; service names, advisory ids, packages and versions are completed as you type. | [WorkspacePromptRepository](workspace-server/src/main/java/io/github/isinghayush007/jarhound/workspace/WorkspacePromptRepository.java), [ServiceCompletion](workspace-server/src/main/java/io/github/isinghayush007/jarhound/workspace/ServiceCompletion.java), [PromptFolder](workspace-server/src/main/java/io/github/isinghayush007/jarhound/workspace/PromptFolder.java), [AdvisoryPromptRepository](advisory-server/src/main/java/io/github/isinghayush007/jarhound/advisory/AdvisoryPromptRepository.java), [RecentQueries](advisory-server/src/main/java/io/github/isinghayush007/jarhound/advisory/RecentQueries.java), [LineCompleter](host/src/main/java/io/github/isinghayush007/jarhound/host/LineCompleter.java) |
| Elicitation with `requestState` | `apply_upgrade` asks *Which version?* and *Continue?* as MCP form elicitation; the signed `requestState` carries state between rounds and expires after 10 minutes. The host shows the form and confirms the answers. | [ApplyUpgradeTool](workspace-server/src/main/java/io/github/isinghayush007/jarhound/workspace/ApplyUpgradeTool.java), [Form](host/src/main/java/io/github/isinghayush007/jarhound/host/Form.java) |
| Progress | `check_build` sends progress notifications as Maven goals start; the host prints them at most once a second while the tool runs. | [CheckBuildTool](workspace-server/src/main/java/io/github/isinghayush007/jarhound/workspace/CheckBuildTool.java), [ServerConnections](host/src/main/java/io/github/isinghayush007/jarhound/host/ServerConnections.java) |
| Caching with `ttlMs` | Every list and resource says how long it stays fresh (`ttlMs`) and whether users may share it (`cacheScope`). The host keeps list and resource results for that long, never tool results or errors, and reads the same thing from the server only once. | [WorkspaceResourceRepository](workspace-server/src/main/java/io/github/isinghayush007/jarhound/workspace/WorkspaceResourceRepository.java), [AdvisoryResourceRepository](advisory-server/src/main/java/io/github/isinghayush007/jarhound/advisory/AdvisoryResourceRepository.java), [ResultCache](host/src/main/java/io/github/isinghayush007/jarhound/host/ResultCache.java), [ServerStreams](host/src/main/java/io/github/isinghayush007/jarhound/host/ServerStreams.java) |
| Change notices that clear the cache | The workspace server watches files, its edits switch and its prompts folder; the advisory server rechecks OSV.dev for the packages you attached. Each sends its notices over `subscriptions/listen`, and the host drops its old copy at once: a saved `pom.xml`, a new advisory or a new tool is in the next question. | [WorkspaceNotices](workspace-server/src/main/java/io/github/isinghayush007/jarhound/workspace/WorkspaceNotices.java), [AdvisoryMonitor](advisory-server/src/main/java/io/github/isinghayush007/jarhound/advisory/AdvisoryMonitor.java), [ResultCache](host/src/main/java/io/github/isinghayush007/jarhound/host/ResultCache.java), [ServerStreams](host/src/main/java/io/github/isinghayush007/jarhound/host/ServerStreams.java) |
| Tool search | `search_tools` is an in-memory Lucene index over tool names, descriptions and parameters; it returns the five best matches and adds their full definitions to the next request. `auto` turns it on when the definitions exceed 5% of the context budget. | [ToolSearch](host/src/main/java/io/github/isinghayush007/jarhound/host/ToolSearch.java), [ToolIndex](host/src/main/java/io/github/isinghayush007/jarhound/host/ToolIndex.java) |
| Generated code | `run_code` runs one Python program in a Docker container with no network and no host files; the program calls allowed read-only MCP tools as Python functions, and only what it prints reaches the LLM. | [RunCode](host/src/main/java/io/github/isinghayush007/jarhound/host/RunCode.java), [SandboxSession](host/src/main/java/io/github/isinghayush007/jarhound/host/SandboxSession.java), [runner.py](sandbox/runner.py) |

## Results

Measured on 29 and 30 December 2026 with free models. Tokens, requests and times are medians per question.

**Generated code** makes hard questions cheaper and right more often. Four audit questions, such as "how many package versions across all services have a known vulnerability?", need to check 32 to 48 package versions each. Three runs per question with `gemini-3.5-flash-lite`:

| | Solved | Tokens | LLM requests | Time |
| --- | ---: | ---: | ---: | ---: |
| Direct tool calls | 6 of 12 | 22,822 | 4 | 32.2 s |
| `run_code` | 12 of 12 | 5,137 | 2 | 17.9 s |

**Tool search** saves 82% of the tokens and costs no right answers. Fifteen questions with GitHub's server connected, 59 tools in all, three runs per question with `gemini-3.1-flash-lite`:

| | Solved | Tokens | LLM requests | Time |
| --- | ---: | ---: | ---: | ---: |
| Every tool in every request | 41 of 45 | 53,865 | 3 | 5.6 s |
| Tool search | 41 of 45 | 9,472 | 3 | 4.8 s |

**Caching and change notices**, measured with a scripted LLM so that only the servers count:

| | Without | With |
| --- | ---: | ---: |
| Server calls for 20 questions about the same three resources | 140 | 7 |
| How long an old `pom.xml` is still used after a save | 598 s | 2 s |

**Models**: on the ten easier questions, `gemini-3.5-flash-lite` solved 28 of 30 runs and `openai/gpt-oss-120b` on Groq 10 of 10.

The samples are six tiny services and the question list is short, so this shows the effect of each feature on this project, not how it would do on yours. [docs/evaluation.md](docs/evaluation.md) says how to repeat it and what the numbers leave out.

## Safety

- **What needs your yes:** before the host runs a tool from `approval-tools` (`apply_upgrade`, `check_build`, GitHub's `issue_write` and `add_issue_comment`), it shows the server, tool and arguments and waits for `y` or `yes`. A server can also ask a form question in the middle of a tool call; the host shows every answer and asks before sending it. Declining or cancelling changes nothing. Edits are off until `edits=on` is set in the config folder kept outside the workspace.
- **What the sandbox can't do:** it has no network, no host files and only a small non-executable `/tmp`; it runs as nobody with no capabilities, 256 MB of memory, one CPU, 64 processes, and the host stops it at the time and call limits. The program and runner share one process, so the runner is not a security boundary between them. Details are in [docs/sandbox.md](docs/sandbox.md).
- **Where keys go:** `GEMINI_API_KEY` stays in the environment and is redacted from the terminal and logs. `GITHUB_PERSONAL_ACCESS_TOKEN` is passed only to the GitHub container. Google's free tier uses your content to improve Google's products, so only use it with public or sample projects, never private code.
- **What to trust:** Maven can load extensions from a project (`.mvn/`, build extensions), and `check_build` runs the project's own code, so point the workspace server only at folders you trust.

## Limits

- It works on Maven services only; `apply_upgrade` edits a version in a service's own `pom.xml` and refuses forms it cannot change safely with a message to change the file by hand. See [docs/servers.md](docs/servers.md#switch-edits-on).
- Resource subscriptions and rechecking have in-process limits; see [docs/servers.md](docs/servers.md#resource-subscriptions-and-rechecking).
- Generated code needs Docker; the sandbox's limits and what it does not prevent are in [docs/sandbox.md](docs/sandbox.md#sandbox).
