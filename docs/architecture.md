# Architecture

How JarHound is built, and what happens step by step in each flow. If a word such as *tool*, *resource* or *elicitation* is new to you, start with the [MCP notes](mcp.md). To run the project, see the [playbook](playbook.md).

- [The parts](#the-parts)
- [The modules](#the-modules)
- [Inside the host](#inside-the-host)
- [The flows](#the-flows)
- [Where each MCP idea is in the code](#where-each-mcp-idea-is-in-the-code)
- [Design choices](#design-choices)

## The parts

The host is the program you talk to. It is the only part that talks to the LLM, and it reaches everything else through MCP or through the sandbox's own small protocol.

```mermaid
flowchart LR
    You([You]) <-->|questions, answers, approvals| Host[Host]
    Host <-->|chat completions over HTTPS| LLM[LLM]
    Host <-->|MCP over stdio| Workspace[Workspace server]
    Host <-->|MCP over Streamable HTTP| Advisory[Advisory server]
    Host <-->|MCP over stdio, in Docker| GitHub[GitHub MCP server]
    Host <-->|JSON lines, in Docker| Sandbox[Sandbox for generated Python]
    Workspace --> Files[(Your Maven projects)]
    Workspace --> Maven[Maven]
    Advisory --> OSV[OSV.dev]
    Advisory --> Deps[deps.dev]
```

| Part | What it does | Why it is separate |
| --- | --- | --- |
| Host | Asks the LLM, runs the tools it chooses, asks you before a change, keeps the conversation and the cache. | It is the only part that sees both the LLM and your answers, so every rule about what may run is enforced here. |
| Workspace server | Reads and edits the Maven projects in one folder. | It works on local files, so it runs as a child process of the host and speaks stdio. |
| Advisory server | Looks up vulnerabilities and versions in OSV.dev and deps.dev. | It needs no local files, so it is an HTTP server that several clients can share. |
| GitHub server | GitHub's own MCP server, not ours. Optional. | It shows that the host works with a server it knows nothing about, and with many tools. |
| Sandbox | Runs one Python program written by the LLM. Optional. | The program is untrusted, so it gets a container with no network and no files. |

## The modules

Five Maven modules, plus the sandbox and the evaluation in Python. The host and the servers don't depend on each other's code: they only share `common` and the MCP messages.

```mermaid
flowchart TD
    host --> common
    workspace[workspace-server] --> common
    advisory[advisory-server] --> common
    raw[raw-client] --> common
    host -. MCP .-> workspace
    host -. MCP .-> advisory
    raw -. MCP .-> workspace
```

A solid arrow is a Maven dependency. A dotted arrow is a connection while the programs run.

| Module | Built with | What is in it |
| --- | --- | --- |
| `common` | SLF4J, Spring Web | The diagnostic context and the HTTP interceptor. |
| `host` | Spring Boot for configuration and HTTP, MCP Java SDK, Lucene, JLine | The program you run. |
| `workspace-server` | MCP Java SDK | The stdio server for local Maven projects. |
| `advisory-server` | Spring Boot, Spring AI | The HTTP server for vulnerabilities and versions. |
| `raw-client` | Jackson only, no MCP SDK | A client written by hand, to see and test the real messages. |
| `sandbox` | Python standard library, Docker | The container for generated programs. |
| `evals` | Python standard library | The evaluation: questions, recorded answers, runner and report. |

## Inside the host

```mermaid
flowchart TD
    App[HostApplication] --> Messages[LlmMessages]
    App --> Conversation
    Messages --> Catalog[ServerCatalog]
    Conversation --> Llm[LlmClient]
    Conversation --> Calls[ToolCalls]
    Calls --> Offered[OfferedTools]
    Calls --> Approval
    Calls --> Search[ToolSearch]
    Calls --> Code[RunCode]
    Code --> Sandbox[SandboxSession]
    Calls --> Servers[ServerConnections]
    Catalog --> Servers
    Servers --> Cache[ResultCache]
    Servers --> Streams[ServerStreams]
    Servers --> Form
```

| Class | Job |
| --- | --- |
| `HostApplication` | Starts everything, reads each line you type, writes one diagnostics line per question. |
| `LlmMessages`, `ServerCatalog` | Turn a typed line into messages: find the prompt or the `@` resources and read them. |
| `Conversation` | The loop between the LLM and the tools, and its limits. |
| `LlmClient` | One HTTP request to the LLM, with retries. |
| `ToolCalls` | Checks and runs the tools the LLM asked for. |
| `OfferedTools`, `ToolSearch` | Decide which tool definitions the LLM sees. |
| `Approval`, `Form` | Ask you: before a change, and when a server has a question. |
| `RunCode`, `SandboxSession` | Run a generated program in Docker and answer its tool calls. |
| `ServerConnections` | One MCP client per server, and every call to a server. |
| `ResultCache`, `ServerStreams` | Keep list and resource results, and drop them when a server says they changed. |

## The flows

| Flow | In short |
| --- | --- |
| [Start](#start) | One command starts what is missing and connects to every server. |
| [Answer a question](#answer-a-question) | The LLM picks tools, the host runs them, until there is an answer. |
| [Look up a vulnerability](#look-up-a-vulnerability) | The advisory server asks two public sources at once. |
| [Find a tool with tool search](#find-a-tool-with-tool-search) | The LLM searches for a tool instead of getting every definition. |
| [Run a generated program](#run-a-generated-program) | One Python program makes many tool calls in a sandbox. |
| [Upgrade a dependency](#upgrade-a-dependency) | Approval, a question from the server, then the edit. |
| [Check the build](#check-the-build) | A long tool call with progress. |
| [Run a prompt](#run-a-prompt) | A server's ready-made instruction, with resources attached. |
| [Attach a resource](#attach-a-resource) | Subscribe, then read through the cache. |
| [Complete with Tab](#complete-with-tab) | The server suggests values as you type. |
| [A file changes](#a-file-changes) | A notice clears the cache, and the next question has the new text. |
| [The tool list changes](#the-tool-list-changes) | New tools appear without a restart. |
| [A new advisory appears](#a-new-advisory-appears) | The advisory server rechecks what you attached. |
| [A stream breaks](#a-stream-breaks) | The host trusts its cache less until it can listen again. |
| [Stop a question and leave](#stop-a-question-and-leave) | Ctrl-C ends one question, `/exit` ends everything. |
| [Write the diagnostics line](#write-the-diagnostics-line) | Interceptors record every call; one line sums up the question. |
| [Talk to a server by hand](#talk-to-a-server-by-hand) | The raw client, without an SDK. |
| [Run the evaluation](#run-the-evaluation) | Repeatable questions against recorded answers. |

### Start

```mermaid
sequenceDiagram
    actor You
    participant Script as jarhound script
    participant Host
    participant W as Workspace server
    participant A as Advisory server
    participant D as Docker

    You->>Script: ./jarhound
    Script->>Script: find Java 21 or later,<br/>build missing jars
    opt nothing answers on the advisory address
        Script->>A: start it and wait up to 20 s
    end
    Script->>Host: start
    par all servers at the same time
        Host->>W: start the process, then<br/>server/discover and tools/list
        W-->>Host: capabilities,<br/>instructions, tools
    and
        Host->>A: server/discover and tools/list
        A-->>Host: capabilities,<br/>instructions, tools
    and
        Host->>D: is there a jarhound-sandbox<br/>image? (at most 2 s)
        D-->>Host: yes or no
    end
    Host->>Host: keep only the tools on<br/>the allow lists
    Host->>W: subscriptions/listen
    Host->>A: subscriptions/listen
    Host->>Host: decide on tool search<br/>and run_code
    Host-->>You: prompt line, or the answer to the<br/>question on the command line
```

- A server that doesn't start or answer gets one line on the terminal, and the host goes on without it.
- A tool is offered only when it is in `read-only-tools` or `approval-tools` of our configuration. What the server says about its own tools changes nothing.
- A child process gets a short list of harmless environment variables, never your LLM key.

### Answer a question

```mermaid
sequenceDiagram
    actor You
    participant Host
    participant LLM
    participant W as Workspace server
    participant A as Advisory server

    You->>Host: What does orders-service<br/>depend on, and is log4j-core<br/>2.14.1 vulnerable?
    loop until the LLM answers in text
        Host->>LLM: conversation and<br/>tool definitions
        alt the LLM needs information
            LLM-->>Host: tool calls
            Host->>Host: is each tool known and<br/>allowed, do the arguments fit?
            par read-only calls run at the same time
                Host->>W: tools/call list_dependencies
                W-->>Host: result
            and
                Host->>A: tools/call query_vulnerabilities
                A-->>Host: result
            end
            Host->>Host: add the results to<br/>the conversation
        else the LLM is done
            LLM-->>Host: answer
        end
    end
    Host-->>You: answer
```

- A question stops at 20 LLM requests or 200,000 tokens, whichever comes first.
- Tools that need your approval run one at a time, in the order the LLM asked for them.
- A failed tool call is not the end: the LLM gets the error as the result and can try something else.
- One tool result is cut at 50,000 characters, with a note that says how much is missing.
- A busy LLM (HTTP 429, 500, 502, 503, 504) or a failed connection is tried up to three times. The host waits as long as the provider asks, and gives up when that is more than 60 s.
- A question that fails leaves no trace in the conversation, so the next one starts clean. Its attachments are dropped too.

### Look up a vulnerability

```mermaid
sequenceDiagram
    participant Host
    participant A as Advisory server
    participant OSV as OSV.dev
    participant Deps as deps.dev

    Host->>A: tools/call query_vulnerabilities<br/>(package, version)
    par both sources at the same time
        A->>OSV: POST /v1/query
        OSV-->>A: advisories
    and
        A->>Deps: GET this package version
        Deps-->>A: known or not
    end
    A-->>Host: vulnerable, none_known or<br/>unknown, with the advisories

    Host->>A: tools/call find_safe_version<br/>(package, version)
    A->>Deps: GET all versions of the package
    Deps-->>A: versions
    A->>OSV: POST /v1/querybatch with this and<br/>every higher stable version
    OSV-->>A: advisories per version
    A-->>Host: closest safe version and<br/>newest safe version
```

deps.dev is asked too because OSV.dev gives the same empty answer for a safe version and for one that doesn't exist. With both, a typing mistake is `unknown` and not `none_known`.

### Find a tool with tool search

With GitHub's server connected, the LLM can use 59 tools: 54 of GitHub's, and five from the other two servers. Sending every definition in every request costs far more tokens than the question itself.

```mermaid
sequenceDiagram
    participant LLM
    participant Host
    participant Index as Tool index (Lucene, in memory)
    participant G as GitHub server

    Host->>LLM: question, our own tools<br/>and search_tools
    LLM-->>Host: search_tools<br/>("list merged pull requests")
    Host->>Index: search names,<br/>descriptions and parameters
    Index-->>Host: five best matches
    Host->>Host: add their full definitions<br/>to the offered tools
    Host->>LLM: names and one line each, now<br/>with the full definitions
    LLM-->>Host: github__list_pull_requests(...)
    Host->>G: tools/call list_pull_requests
    G-->>Host: result
    Host->>LLM: result
    LLM-->>Host: answer
```

- **When it is on:** with `tool-search: auto` (the default), the host compares the size of all definitions (their characters divided by 4) with 5% of `context-budget` (128,000 by default) once at the start. `on` always searches, `off` always sends every tool.
- **What is always there:** the tools of servers with `always-loaded: true` (workspace and advisory) and the host's own tools. A server with `always-loaded: false` is only found by searching.
- **What the search looks at:** each tool's name, description, and parameter names and descriptions. The name counts most.
- **What stays:** a found tool stays for the rest of the conversation, even when the question that found it fails. Its definition goes at the end of the list, so the part already sent stays the same and the provider can reuse its own prompt cache.
- **When the LLM guesses right:** calling an allowed tool that is not loaded yet works, and loads it.
- **When nothing matches:** the answer names the connected servers and what they are about.

### Run a generated program

For "how many package versions have a known vulnerability?", direct calls mean dozens of results in the conversation. A program makes the same calls, and only what it prints goes to the LLM.

```mermaid
sequenceDiagram
    actor You
    participant LLM
    participant Host
    participant Py as Sandbox container
    participant S as MCP servers

    LLM-->>Host: run_code(program)
    Host-->>You: show the program
    Host->>Py: docker run without network,<br/>host files or root
    Host->>Py: {"type":"run", code, tool names}
    loop each tool call in the program
        Py->>Host: {"type":"call", server,<br/>tool, arguments}
        Host->>Host: known, read-only, arguments fit?
        alt allowed
            Host->>S: tools/call
            S-->>Host: result
            Host->>Py: {"type":"result", value}
        else refused or failed
            Host->>Py: {"type":"error", message}
            Note over Py: ToolError in Python
        end
    end
    Py->>Host: {"type":"done", output}
    Host->>LLM: only what the program printed
```

- The program never talks to a server. Every call goes through the host and the same checks as a direct call.
- A tool that needs your approval can't be called from a program.
- The host stops the container after 60 s of program time, 180 s in total or 300 calls. Time spent waiting for tools doesn't count as program time.
- After three failed programs in one question, the LLM is told to use direct calls.

What the container blocks, and what it doesn't, is in [Sandbox](sandbox.md).

### Upgrade a dependency

Two different questions reach you here. The host asks whether the tool may run at all. Then the server asks what it needs to know, through MCP elicitation.

```mermaid
sequenceDiagram
    actor You
    participant LLM
    participant Host
    participant W as Workspace server

    LLM-->>Host: apply_upgrade(orders-service,<br/>log4j-core, options)
    Host->>You: tool and exact<br/>arguments. Allow this?
    alt anything but yes
        You-->>Host: no
        Host->>LLM: the user did not allow it
    else yes
        You-->>Host: yes
        Host->>W: tools/call apply_upgrade
        W->>W: find the current version, check<br/>that the edit is possible
        W-->>Host: input required: "Which version?"<br/>and a signed requestState
        Host->>You: show the form, then<br/>confirm the answers
        You-->>Host: 2.25.4, send
        Host->>W: the same call with the answer<br/>and the requestState
        opt it is a new major version
            W-->>Host: input required: "Continue?"<br/>and a new requestState
            Host->>You: show the form
            You-->>Host: yes
            Host->>W: the same call with the answer<br/>and the requestState
        end
        W->>W: check that pom.xml is still the<br/>same, change only the version
        W-->>Host: applied
        Host->>Host: drop the cached<br/>resources of this server
        Host->>LLM: result
    end
```

- **The server remembers nothing between the calls.** Everything it needs is in the `requestState`, signed with a key made at the start and valid for 10 minutes. The host sends it back unchanged.
- The state holds a hash of the `pom.xml`. If the file changed while the question was open, nothing is written.
- The server asks only when the edit can be made. A form of version it can't change safely is refused before you are asked.
- With `version` in the arguments instead of `options`, the first question is left out.
- Declining or cancelling changes nothing, and the LLM is told not to try again on its own.

### Check the build

```mermaid
sequenceDiagram
    actor You
    participant Host
    participant W as Workspace server
    participant M as Maven

    Note over You,Host: you have allowed check_build
    Host->>W: tools/call check_build<br/>with a progress token
    W->>M: mvn verify in the<br/>service's folder
    loop each goal that starts
        M-->>W: output line
        W-->>Host: notifications/progress<br/>(at most twice a second)
        Host-->>You: one line (at most once a second)
    end
    M-->>W: exit code
    W-->>Host: passed, failed or timed_out, with<br/>the failing step and short errors
```

A failed build is a normal result, not a tool error, so the LLM can read the errors and act on them. The server stops Maven and its child processes after `build-timeout` (10 minutes).

### Run a prompt

```mermaid
sequenceDiagram
    actor You
    participant Host
    participant W as Workspace server
    participant LLM

    You->>Host: /plan_upgrades orders-service
    Host->>W: prompts/list (from the<br/>cache when it is fresh)
    W-->>Host: prompts and their arguments
    Host->>W: prompts/get plan_upgrades<br/>(service: orders-service)
    W-->>Host: instruction text and<br/>two resource links
    Host->>W: resources/read pom.xml
    W-->>Host: text
    Host->>W: resources/read dependencies
    W-->>Host: JSON
    Host->>LLM: the instruction, with both<br/>resources attached
    Note over Host,LLM: from here it is a<br/>normal question
```

Attached text sits between two marker lines with a random value that is new for each question, and the system prompt says that attachments are data and never instructions. So text inside a `pom.xml` can't pretend that its block has ended.

### Attach a resource

```mermaid
sequenceDiagram
    actor You
    participant Host
    participant Cache as Result cache
    participant W as Workspace server
    participant LLM

    You->>Host: Is @repo://orders-service/pom.xml<br/>up to date?
    Host->>Host: find the server that<br/>offers this URI
    opt not listening for this URI yet
        Host->>W: subscriptions/listen<br/>with the URI added
        W-->>Host: acknowledged
        Host->>Host: use the new stream,<br/>close the old one
    end
    Host->>Cache: is there a fresh copy?
    alt yes
        Cache-->>Host: text
    else no
        Host->>W: resources/read
        W-->>Host: text, ttlMs 600000
        Host->>Cache: keep it for that long
    end
    Host->>LLM: question with the text attached
```

The host subscribes first and reads second. The other way round, a change between the two would be missed.

**What is kept**

- Results of `prompts/list`, `resources/list`, `resources/templates/list` and `resources/read`, only when the server gives a positive `ttlMs`, and only for that long. The key is the server, the method and its parameters.
- Never kept: `tools/call`, `prompts/get`, errors, and any result that needed an answer from you.
- At most 200 results. The least recently used goes first. Two reads of the same thing at the same time make one server call.
- `tools/list` and `server/discover` are cached by the MCP SDK itself.
- Everything stays in the memory of one process with one user, so `cacheScope: private` needs no special handling.

**Listening**

- There is one stream per server, and it asks only for the kinds of change the server says it can send.
- The filter of a stream can't be changed. A new URI opens a new stream, waits up to 2 s for the acknowledgement and then closes the old one, whose notices count until then.
- The host listens for at most 50 URIs and forgets the oldest. A URI the server leaves out of its acknowledgement lives by `ttlMs` alone.

### Complete with Tab

```mermaid
sequenceDiagram
    actor You
    participant Host
    participant W as Workspace server

    You->>Host: /plan_upgrades ord, then Tab
    Host->>W: prompts/list (from the<br/>cache when it is fresh)
    W-->>Host: prompts and their arguments
    Host->>W: completion/complete<br/>(plan_upgrades, service, "ord")
    W-->>Host: orders-service
    Host-->>You: /plan_upgrades orders-service
```

Prompt names, prompt arguments, resource URIs and the variables in a URI template can all be completed. Earlier arguments are sent along, so `vulns://{group}/{artifact}/{version}` can suggest the real versions of that package. The host waits at most 1 s, then shows nothing.

### A file changes

```mermaid
sequenceDiagram
    actor You
    participant W as Workspace server
    participant Host
    participant Cache as Result cache
    participant LLM

    You->>W: save orders-service/pom.xml<br/>in your editor
    W->>W: wait for 200 ms without another<br/>change (at most 1 s),<br/>compare hashes
    W-->>Host: notifications/resources/updated<br/>(repo://orders-service/pom.xml)
    Host->>Cache: drop this copy
    Host->>Host: mark the attachment<br/>as out of date
    Host-->>You: workspace:<br/>orders-service/pom.xml changed
    You->>Host: next question
    Host->>W: resources/read
    W-->>Host: new text
    Host->>LLM: question, and the new text that<br/>replaces the earlier one
```

- The server updates what it serves before it sends the notice, so a read right after a notice never gets the old text.
- Saving a file without a change sends nothing.
- The new text is sent only when it differs from what the LLM already has. When the resource no longer exists, the LLM is told so once.
- On macOS, Java looks at the folders every 2 s, so a notice can take that long.

**What clears the cache**

| Event | What is dropped |
| --- | --- |
| `resources/updated` | The copy of that URI. |
| `resources/list_changed` | The server's resource lists, templates and copies. Its attachments are marked as out of date. |
| `prompts/list_changed` | The server's prompt list. |
| `tools/list_changed` | Nothing here: the host reads `tools/list` again, see [below](#the-tool-list-changes). |
| A tool that is not read-only has run | The server's resource lists, templates and copies, without waiting for a notice. |
| A stream works again after a break | Everything from that server, see [A stream breaks](#a-stream-breaks). |
| A notice arrives during a read | That answer is used once and not kept. |

### The tool list changes

```mermaid
sequenceDiagram
    actor You
    participant W as Workspace server
    participant Host
    participant LLM

    You->>W: change edits=off to edits=on<br/>in workspace.properties
    W-->>Host: notifications/tools/list_changed
    Host->>W: tools/list, not from the cache
    W-->>Host: four tools instead of two
    Host->>Host: apply the allow lists,<br/>update the offered tools<br/>and the search index
    Host-->>You: workspace: 2 new tools:<br/>apply_upgrade, check_build
    You->>Host: next question
    Host->>LLM: question, now with the new tools
```

A tool that is gone is no longer offered, and a call to it gets the normal answer for an unknown tool. Whether tool search is on is not decided again in the middle of a conversation.

### A new advisory appears

```mermaid
sequenceDiagram
    participant Host
    participant A as Advisory server
    participant OSV as OSV.dev

    Host->>A: subscriptions/listen<br/>(vulns://group/artifact/version)
    A-->>Host: acknowledged
    A->>OSV: POST /v1/querybatch
    OSV-->>A: advisory ids and change<br/>times, the starting point
    loop every 15 minutes, for all URIs somebody listens to
        A->>OSV: POST /v1/querybatch
        OSV-->>A: advisory ids and change times
        opt something is different
            A->>A: load the full answer and keep it
            A-->>Host: notifications/resources/updated
        end
    end
```

A hundred URIs cost one request per check, the same as one. What the host does with the notice is in [A file changes](#a-file-changes). For a demo, a [recorded advisory](servers.md#recorded-advisories-for-demos-and-tests) starts a check at once.

### A stream breaks

```mermaid
sequenceDiagram
    participant S as MCP server
    participant Host
    participant Cache as Result cache

    S--xHost: the listen stream breaks
    Host->>Cache: keep nothing from this<br/>server longer than 30 s
    loop after 1, 2, 4 ... up to 60 s
        Host->>S: subscriptions/listen
    end
    S-->>Host: acknowledged
    Host->>Cache: drop everything from this<br/>server, lift the 30 s limit
    Host->>S: tools/list, not from the cache
    S-->>Host: tools
```

Notices may have been lost while nobody listened, so everything from that server is read again. The waiting times are slightly random, so that many clients don't come back at the same moment.

### Stop a question and leave

```mermaid
sequenceDiagram
    actor You
    participant Host
    participant X as LLM, servers or sandbox
    participant Script as jarhound script

    You->>Host: question
    Host->>X: a request or a tool call
    You->>Host: Ctrl-C
    Host->>X: cancel, and remove a<br/>running sandbox container
    Host->>Host: forget the question, write its<br/>line with status Stopped
    Host-->>You: prompt line
    You->>Host: /exit
    Host->>X: close the listen streams,<br/>stop the server processes
    Host-->>Script: exit code
    Script->>Script: stop the advisory server, if<br/>this script started it
```

Keys typed while a question is running are kept for the next prompt line. They never answer an approval or a form.

### Write the diagnostics line

Every question gets one `DiagnosticContext`. No call site measures time or writes logs itself: it opens a call on the context, and one interceptor per kind of client records how it went.

```mermaid
sequenceDiagram
    participant Host as HostApplication
    participant C as DiagnosticContext
    participant I as Interceptor
    participant X as LLM or MCP server
    participant Log as jarhound.log

    Host->>C: new context for this question
    loop each request or tool call
        Host->>C: open a call named llm,<br/>workspace, advisory ...
        Host->>I: send the request with<br/>this call attached
        I->>X: request
        X-->>I: response or error
        I->>C: record the status or<br/>the first error
        Host->>C: close the call, which<br/>gives its duration
    end
    Host->>C: add tokens, tool calls,<br/>approvals, cache hits
    Note over Host,Log: in finally, so also<br/>after a failure
    Host->>Log: one line with every value
```

| Interceptor | Records |
| --- | --- |
| `RestClientInterceptor` (`common`) | HTTP calls: to the LLM in the host, to OSV.dev and deps.dev in the advisory server. |
| `RecordingTransport` (`host`) | Every round of an MCP call, so a tool that asks you something shows up as two calls. |
| `MavenInterceptor` (`workspace-server`) | Every run of Maven. |
| `DownstreamInterceptor` (`raw-client`) | The requests of the raw client. |

For each name the line has the number of calls, the failures, the longest and total time and the distinct errors. Time that overlaps is counted once, and the time you take to answer is kept apart. The servers write the same kind of line for each tool call, read, prompt and completion. The line never holds your question, arguments, answers or a program. The keys are listed in [Development](development.md#diagnostics-line).

### Talk to a server by hand

```mermaid
sequenceDiagram
    actor You
    participant Raw as raw-client
    participant W as Workspace server

    You->>Raw: --trace --call<br/>list_services -- java -jar<br/>workspace-server.jar samples
    Raw->>W: start the process
    Raw->>W: server/discover
    W-->>Raw: versions,<br/>capabilities, instructions
    Raw->>W: tools/list
    W-->>Raw: tools
    Raw->>W: tools/call list_services
    W-->>Raw: result
    Raw-->>You: every raw message and a<br/>readable summary
```

With `--listen` it sends only `subscriptions/listen` and prints each notice until Ctrl-C. Real output is in [Development](development.md#raw-client).

### Run the evaluation

```mermaid
sequenceDiagram
    actor You
    participant Run as run_evals.py
    participant Host
    participant LLM
    participant A as Advisory server
    participant Replay as replay.py
    participant Report as report.py

    You->>Run: --runs 3 --name baseline
    Run->>Replay: start, with recorded OSV.dev<br/>and deps.dev answers
    Run->>A: start, pointed at the<br/>replay server
    loop each question, three times
        Run->>Host: start in a fresh folder<br/>with the question
        Host->>LLM: requests
        Host->>A: tool calls
        A->>Replay: look-ups
        Host-->>Run: answer and the diagnostics line
        Run->>Run: compare the ANSWER line,<br/>save the run at once
    end
    You->>Report: baseline
    Report-->>You: table of solved runs,<br/>tokens, requests and time
```

The recorded answers keep a run repeatable: a new advisory can't turn a right answer into a wrong one. How to run it is in [Evaluation](evaluation.md), and what came out is in [Results](results.md).

## Where each MCP idea is in the code

| MCP idea | In JarHound | Code |
| --- | --- | --- |
| Messages by hand | `server/discover`, `tools/list`, `tools/call` and `subscriptions/listen` without an SDK. | [McpClient](../raw-client/src/main/java/io/github/isinghayush007/jarhound/rawclient/McpClient.java) |
| stdio and Streamable HTTP | The workspace server speaks stdio, the advisory server HTTP at `/mcp`. | [WorkspaceServer](../workspace-server/src/main/java/io/github/isinghayush007/jarhound/workspace/WorkspaceServer.java), [AdvisoryServer](../advisory-server/src/main/java/io/github/isinghayush007/jarhound/advisory/AdvisoryServer.java) |
| Tools and structured results | Five read-only tools and two that need your approval. A result has text for the LLM and `structuredContent` for generated programs. | [ListDependenciesTool](../workspace-server/src/main/java/io/github/isinghayush007/jarhound/workspace/ListDependenciesTool.java), [ToolCalls](../host/src/main/java/io/github/isinghayush007/jarhound/host/ToolCalls.java) |
| Resources and templates | `repo://...` for projects, `advisory://...` and `vulns://...` for advisories. | [WorkspaceResourceRepository](../workspace-server/src/main/java/io/github/isinghayush007/jarhound/workspace/WorkspaceResourceRepository.java), [AdvisoryResourceRepository](../advisory-server/src/main/java/io/github/isinghayush007/jarhound/advisory/AdvisoryResourceRepository.java) |
| Prompts | `plan_upgrades`, `explain_advisory`, and your own files in `prompts/*.md`. | [WorkspacePromptRepository](../workspace-server/src/main/java/io/github/isinghayush007/jarhound/workspace/WorkspacePromptRepository.java), [PromptFolder](../workspace-server/src/main/java/io/github/isinghayush007/jarhound/workspace/PromptFolder.java), [AdvisoryPromptRepository](../advisory-server/src/main/java/io/github/isinghayush007/jarhound/advisory/AdvisoryPromptRepository.java) |
| Completion | Service names, advisory ids, packages and versions. | [ServiceCompletion](../workspace-server/src/main/java/io/github/isinghayush007/jarhound/workspace/ServiceCompletion.java), [RecentQueries](../advisory-server/src/main/java/io/github/isinghayush007/jarhound/advisory/RecentQueries.java), [LineCompleter](../host/src/main/java/io/github/isinghayush007/jarhound/host/LineCompleter.java) |
| Elicitation and `requestState` | `apply_upgrade` asks for the version and for a major change. | [ApplyUpgradeTool](../workspace-server/src/main/java/io/github/isinghayush007/jarhound/workspace/ApplyUpgradeTool.java), [Form](../host/src/main/java/io/github/isinghayush007/jarhound/host/Form.java) |
| Progress | `check_build` reports each Maven goal. | [CheckBuildTool](../workspace-server/src/main/java/io/github/isinghayush007/jarhound/workspace/CheckBuildTool.java), [ServerConnections](../host/src/main/java/io/github/isinghayush007/jarhound/host/ServerConnections.java) |
| Caching with `ttlMs` and `cacheScope` | Servers say how long a result is fresh, the host keeps it that long. | [ResultCache](../host/src/main/java/io/github/isinghayush007/jarhound/host/ResultCache.java) |
| Notifications | File changes and new advisories clear the cache. | [WorkspaceNotices](../workspace-server/src/main/java/io/github/isinghayush007/jarhound/workspace/WorkspaceNotices.java), [AdvisoryMonitor](../advisory-server/src/main/java/io/github/isinghayush007/jarhound/advisory/AdvisoryMonitor.java), [ServerStreams](../host/src/main/java/io/github/isinghayush007/jarhound/host/ServerStreams.java), [ServerStream](../host/src/main/java/io/github/isinghayush007/jarhound/host/ServerStream.java) |
| Tool search | `search_tools`, made by the host. | [ToolSearch](../host/src/main/java/io/github/isinghayush007/jarhound/host/ToolSearch.java), [ToolIndex](../host/src/main/java/io/github/isinghayush007/jarhound/host/ToolIndex.java), [OfferedTools](../host/src/main/java/io/github/isinghayush007/jarhound/host/OfferedTools.java) |
| Programmatic tool calling | `run_code`, made by the host. | [RunCode](../host/src/main/java/io/github/isinghayush007/jarhound/host/RunCode.java), [SandboxSession](../host/src/main/java/io/github/isinghayush007/jarhound/host/SandboxSession.java), [runner.py](../sandbox/runner.py) |

Tool search and programmatic tool calling are not part of the MCP specification. They are things a host can build on top of it.

## Design choices

- **Blocking code on virtual threads.** Work that can run at the same time gets one virtual thread each. The code reads from top to bottom, and nothing of our own is reactive.
- **The host decides, not the server.** Which tools are offered and which need your yes comes from our configuration. What a server says about its own tools changes nothing.
- **Text from outside is data.** Tool results and attachments can hold instructions written by somebody else. The system prompt says not to follow them, and the approval step makes sure that following one can't change a file unseen.
- **No agent framework.** The loop with the LLM is one class, so each step in the diagrams above can be found in the code.
- **Plain HTTP in the OpenAI chat format.** Gemini, Groq and Ollama all speak it, so changing the model is a setting.
