# Playbook

How to run JarHound: the first question, the demo from the recording, every switch, and what to do when something goes wrong.

- [What you need](#what-you-need)
- [First question](#first-question)
- [Repeat the recorded demo](#repeat-the-recorded-demo)
- [Use a session](#use-a-session)
- [When JarHound asks you](#when-jarhound-asks-you)
- [Switch things on](#switch-things-on)
- [Use your own projects](#use-your-own-projects)
- [Use another model](#use-another-model)
- [Configuration](#configuration)
- [Stay safe](#stay-safe)
- [Limits](#limits)
- [When something goes wrong](#when-something-goes-wrong)

## What you need

| | Needed for |
| --- | --- |
| Java 21 or later, and Maven | Everything |
| A free Gemini key from [Google AI Studio](https://aistudio.google.com/apikey) | Everything, unless you [use another model](#use-another-model) |
| Docker | Only for [generated programs](#generated-programs) and [GitHub](#github) |
| A GitHub token | Only for [GitHub](#github) |

## First question

```sh
git clone https://github.com/isinghayush007/jarhound.git && cd jarhound
export GEMINI_API_KEY=your-key
export JARHOUND_LLM_MODEL=gemini-3.5-flash-lite
./jarhound "What does orders-service depend on?"
```

The first run builds the jars, so it takes longer than the next ones. The questions are about six small sample services in `samples/`, some of them vulnerable on purpose.

The second `export` is optional but useful. Google limits free requests per model and day: in December 2026 it was 20 for the default model, `gemini-3.8-flash`, and 500 for `gemini-3.5-flash-lite`. One question takes about three requests.

Three more questions to try:

- `Which services in the workspace are affected by Log4Shell (CVE-2021-44228)? List their names as a comma-separated list.`
- `What is the closest version of org.apache.logging.log4j:log4j-core newer than 2.14.1 that has no known vulnerabilities? Answer as one version number.`
- `Which direct dependency of notifications-service brings in log4j-core? Answer with its artifactId.`

## Repeat the recorded demo

![A session with JarHound: it finds two services affected by Log4Shell with a generated program, upgrades one of them after approval, checks the build and writes an upgrade plan](demo.gif)

A real session with a free Gemini model, 47 seconds; waiting times are shortened. To do the same yourself, with Docker running:

1. In `config/workspace/workspace.properties`, change `edits=off` to `edits=on`.
2. Start a session that can run generated programs: `./jarhound --code`
3. Ask `Which of my services are affected by Log4Shell (CVE-2021-44228)?` The LLM writes a program, which checks every service in the sandbox.
4. Ask `Upgrade log4j-core in orders-service to a safe version, then check that it still builds.` Answer `y` to run `apply_upgrade`, `1` for the version, `y` to send it, and `y` to run `check_build`.
5. Type `/plan_up`, press Tab, type `pay`, press Tab and then Enter. This runs the prompt `/plan_upgrades payments-service`.
6. Leave with `/exit`.
7. Undo the changes: `git restore samples config/workspace/workspace.properties`

The LLM decides its own steps, so yours may differ a little from the recording.

## Use a session

`./jarhound "a question"` answers one question and ends. `./jarhound` without a question opens a session that keeps the conversation.

| Type | What happens |
| --- | --- |
| Any text | It is a question. |
| `/plan_upgrades orders-service` | Runs a prompt of a server. |
| `Is @repo://orders-service/pom.xml up to date?` | Attaches a resource to the question, at most 10. |
| `/help` | Lists every server's prompts, resources and templates. |
| `/exit` or `exit` | Ends the session. |
| Tab | Completes prompt names, their arguments, and `@` resources with their variables. |
| Up and Down | Recall earlier lines of this session. |
| Ctrl-C | Clears the line, or stops the running question. |
| Ctrl-D | Ends the session. |

When two servers use the same prompt or resource name, name the server first: `/workspace:plan_upgrades orders-service` or `@workspace:repo://orders-service/pom.xml`. An argument with spaces goes in double quotes, and the last argument takes the rest of the line.

When a server says that something changed, a line such as `workspace: orders-service/pom.xml changed` appears above the prompt line, and your next question uses the new content. Several changes within a second share one line, and nothing is printed while JarHound waits for an answer from you.

Answers go to stdout and status lines to stderr. Logs go to `jarhound.log`, and those of the advisory server to `advisory.log`.

## When JarHound asks you

You see two kinds of question.

**May this tool run?** The host asks this before every tool that can change something. It shows the server, the tool and the exact arguments:

```
workspace wants to run apply_upgrade with arguments:
{
  "service": "orders-service",
  "package": "org.apache.logging.log4j:log4j-core",
  "options": [ "2.25.4", "3.0.0" ]
}
Allow this? [y/N]
```

Only `y` or `yes` allows it. Anything else refuses, also an empty line. Arguments longer than 2,000 characters are refused without asking. Characters that could mislead you, such as right-to-left marks, are shown as escapes.

**What should the server do?** A server can ask something in the middle of a tool call, as a form:

```
workspace asks: Which version of org.apache.logging.log4j:log4j-core should I upgrade to from 2.14.1?
workspace: Version (required) - one choice (1-2)
workspace:   1) 2.25.4 (from 2.14.1)
workspace:   2) 3.0.0 (from 2.14.1), new major version
```

You see all your answers once more before they are sent: `y` sends them, `e` lets you change them, and `/decline` or `/cancel` works at every step. A form that asks only for a yes shows this last question alone. A form with a field the host can't show is declined.

## Switch things on

### Edits

By default JarHound only reads. To let it change a `pom.xml` and run builds, set `edits=on` in `config/workspace/workspace.properties`. You can do this while a session is running. The file is outside the workspace folder, so a project you cloned can't switch edits on by itself.

### Generated programs

```sh
./jarhound --code
```

This builds the `jarhound-sandbox` Docker image and starts JarHound. Once the image exists, plain `./jarhound` can run generated programs too. The program is shown before it runs. More in [Sandbox](sandbox.md).

### GitHub

```sh
export GITHUB_PERSONAL_ACCESS_TOKEN=your-fine-grained-token
./jarhound --github "What issues are open in my repository?"
```

Use a fine-grained token for one repository, with read and write access to issues. JarHound can then read from GitHub, and after your yes it can open and comment on issues. `--github` and `--code` can be used together. More in [Servers](servers.md#github-server).

## Use your own projects

```sh
JARHOUND_WORKSPACE=/path/to/your/services ./jarhound
```

The folder can hold one Maven project or many. The script also works from another folder, as `/path/to/jarhound/jarhound`. Please read [Stay safe](#stay-safe) first.

## Use another model

JarHound speaks the OpenAI chat format, so another provider is only a setting.

**Another Gemini model**

```sh
export JARHOUND_LLM_MODEL=gemini-3.5-flash-lite
```

**Groq**

```sh
export JARHOUND_LLM_BASE_URL=https://api.groq.com/openai/v1
export JARHOUND_LLM_API_KEY=your-groq-key
export JARHOUND_LLM_MODEL=openai/gpt-oss-120b
```

**Ollama, on your own machine**

```sh
export JARHOUND_LLM_BASE_URL=http://localhost:11434/v1
export JARHOUND_LLM_MODEL=llama3.2
```

An address on localhost needs no key.

## Configuration

The settings are in `host/src/main/resources/application.yaml`, all under `jarhound`. An environment variable overrides each of them: `jarhound.llm.base-url` becomes `JARHOUND_LLM_BASE_URL`, and `jarhound.tool-search` becomes `JARHOUND_TOOLSEARCH` (dashes are left out). All times are in milliseconds.

| Setting | Default | What it does |
| --- | --- | --- |
| `llm.base-url`, `llm.api-key`, `llm.model`, `llm.timeout` | Gemini, `GEMINI_API_KEY` | Which LLM to ask, in the OpenAI chat format. |
| `servers.<name>` | `workspace`, `advisory` | One MCP server, see below. Names match `[a-z0-9-]{1,20}`. |
| `tool-timeout` | `120000` | How long one round of a tool call may take. The time you take to answer doesn't count. |
| `max-rounds` | `20` | LLM requests per question; enough to check about ten packages one by one. |
| `max-tokens-per-question` | `200000` | Stops a question that uses too many tokens. |
| `run-code` | `auto` | Generated programs: `auto`, `on` or `off`, see [Run code](sandbox.md#run-code). |
| `tool-search` | `auto` | `auto`, `on` or `off`, see [Find a tool with tool search](architecture.md#find-a-tool-with-tool-search). |
| `context-budget` | `128000` | Tokens the 5% rule of tool search is worked out from. |
| `cache`, `notices` | `true` | `false` switches one off, to measure what it saves. Without `cache` every read goes to the server; without `notices` the host opens no listen stream. How they work: [Attach a resource](architecture.md#attach-a-resource). |

Each server has either a `command` (stdio) or a `url` (Streamable HTTP), and:

| Setting | What it does |
| --- | --- |
| `read-only-tools` | Tools that run without asking. |
| `approval-tools` | Tools that ask you first, even when `read-only-tools` matches them too. |
| `tool-timeouts` | A longer or shorter time for one tool, such as `check_build: 660000`. |
| `env` | Names of environment variables this server may see besides the harmless ones. |
| `always-loaded` | `true` sends the tools with every request even when tool search is on. |

An entry in the two tool lists is an exact name or a pattern where `*` stands for any characters, such as `get_*`. An entry starting with `!` leaves out a tool that another entry matched. The `github` profile is a second YAML document in the same file and only adds the GitHub server.

Two more variables are read by the script and the default configuration: `JARHOUND_WORKSPACE` (the folder with your projects, `samples` by default) and `JARHOUND_ADVISORY_URL` (`http://127.0.0.1:8090/mcp` by default).

## Stay safe

- **Use only public or sample projects with a free key.** Google uses the content of its free tier to improve its products, so never send private code there.
- **Keys stay on your machine.** `GEMINI_API_KEY` is only sent to the LLM provider, and it is removed from the terminal and the logs. `GITHUB_PERSONAL_ACCESS_TOKEN` is given only to the GitHub container.
- **Point it only at projects you trust.** Maven can load extensions from a project (`.mvn/` or build extensions), and `check_build` runs the project's own code.
- **Nothing changes without your yes.** `apply_upgrade`, `check_build` and GitHub's `issue_write` and `add_issue_comment` ask first, every time. Declining or cancelling changes nothing.
- **Generated programs are locked in.** No network, none of your files, 256 MB of memory, one CPU and a time limit. What this doesn't prevent is in [Sandbox](sandbox.md).

## Limits

- Only Maven projects. `apply_upgrade` edits a version in a service's own `pom.xml`. A form it can't change safely is refused with a message that says to change it by hand, see [Switch edits on](servers.md#switch-edits-on).
- New advisories are looked for every 15 minutes, only for packages you attached, see [Resource subscriptions and rechecking](servers.md#resource-subscriptions-and-rechecking).
- The free LLM tiers have daily limits that change over time.

## When something goes wrong

| What you see | What to do |
| --- | --- |
| `GEMINI_API_KEY is not set` | Export the key in the same terminal, or [use another model](#use-another-model). |
| `Waiting 16s before retrying: HTTP 429` | Nothing. JarHound waits as long as the provider asks. |
| `LLM request failed`, with `HTTP 429` | The free limit is used up. Wait until it resets, or choose another model. |
| `JarHound needs Java 21 or later` | Install a JDK 21, or point `JAVA_HOME` at one. |
| `The advisory server did not answer ... within 20 s` | It started too slowly. Read `advisory.log`, then try again. |
| `Server advisory did not answer` | Another program may be using port 8090. Choose a free port: `export JARHOUND_ADVISORY_URL=http://127.0.0.1:8091/mcp` |
| `Server workspace did not answer` | The rest of the line says why. A missing jar means that the build is not complete: run `mvn --batch-mode package`. |
| No `run_code` in a session | Start Docker. If the image is missing, run `./jarhound --code` once. |
| `./jarhound --github needs ...` | Start Docker and export `GITHUB_PERSONAL_ACCESS_TOKEN`. |
| A certificate error from the GitHub server | A web filter on your network replaces certificates. Put its root certificate as a `.pem` file in `config/certificates/`, see [GitHub server](servers.md#github-server). |
| An answer looks wrong | Find the question's `diagnostics` line at the end of `jarhound.log`: it shows how many tools ran and which calls failed. |
