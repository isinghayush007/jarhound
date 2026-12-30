# Servers

JarHound's workspace server and advisory server, and the GitHub server it can connect to.

## Workspace server

Run it with the workspace folder to scan, and optionally a config folder:

```sh
java -jar workspace-server/target/workspace-server.jar samples
```

### What the workspace server offers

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

### Notices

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

### Switch edits on

`apply_upgrade` changes a file and `check_build` runs the project's code, so both are off by default. To switch them on, start the server with a second argument: a config folder whose `workspace.properties` contains `edits=on`. Change `edits=off` to `edits=on` in `config/workspace/workspace.properties` (or copy the folder, change the copy, and pass it as the second argument), then run:

```sh
java -jar workspace-server/target/workspace-server.jar samples config/workspace
```

The repository's `config/workspace/workspace.properties` has `edits=off` and a comment. The config folder is kept outside the workspace folder on purpose, so a cloned project cannot switch edits on. Without the config folder, the file, or the line, edits are off: `apply_upgrade` and `check_build` are not listed and calling them is answered like an unknown tool. The file is read again every time tools are listed or looked up. `build-timeout` in the same file sets how many milliseconds a `check_build` build may run before it and its child processes are stopped (`600000` by default).

Warning: `check_build` runs the project's own code, including its tests and build plugins, so only build folders you trust.

`apply_upgrade` has the arguments `service`, `package` (`groupId:artifactId`), and either `version` or `options` (versions the user may choose from, for example from `find_safe_version` of the advisory server). It asks the user at most two questions, as MCP form elicitation requests:

- *Which version?* when only `options` was given. Each option shows its version and the current one, and marks a new major version.
- *Continue?* when the chosen version's first number differs from the current one, because a major version may break the code. Answering "no" is the same as declining.

The server keeps no state between requests; the signed `requestState` carries what it needs and expires after 10 minutes. If a client cannot ask, the tool returns a clear error instead: it lists the options so the LLM can ask in chat, or says that a major change needs a client that can ask. A declined or cancelled question changes nothing. The edit changes only the version text (a direct version, a property, or a new `dependencyManagement` entry for a transitive package) and leaves comments, formatting, line endings and encoding as they were. Uncommon forms are refused with a message that says to change the file by hand, such as a version range, a property from another file, a profile, a version set in a module's own `pom.xml`, or a self-closing `dependencyManagement`.

## Advisory server

```sh
java -jar advisory-server/target/advisory-server.jar
```

It listens on `127.0.0.1:8090` only, with the MCP endpoint at `http://127.0.0.1:8090/mcp`. Requests that send an `Origin` header, or a foreign `Host` header, are refused.

### What the advisory server offers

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

## GitHub server

JarHound can also connect to GitHub's own MCP server in Docker. It has 97 tools, and JarHound offers the LLM 54 of them. That is still a lot to send with every request, so search is usually on and the LLM finds the few tools it needs with `search_tools`.

```sh
export GITHUB_PERSONAL_ACCESS_TOKEN=your-fine-grained-token
./jarhound --github "What issues are open in my repository?"
```

`--github` activates the `github` Spring profile and checks Docker and `GITHUB_PERSONAL_ACCESS_TOKEN` first, saying which one is missing. Create a fine-grained personal access token for one repository with read and write access to issues. The profile runs `docker run -i --rm --name jarhound-github-<unique> -v ./config/certificates:/etc/jarhound-certificates:ro -e SSL_CERT_DIR=/etc/ssl/certs:/etc/jarhound-certificates -e GITHUB_PERSONAL_ACCESS_TOKEN -e GITHUB_TOOLSETS=all ghcr.io/github/github-mcp-server:v2.4.2 stdio`.

If a web filter on your network replaces TLS certificates, put the filter's root certificate as a `.pem` file in `config/certificates/`; the folder is mounted read-only into the GitHub container and added to `SSL_CERT_DIR`. Its `.gitignore` keeps every file in it out of git, and certificate checking is never switched off.

A server process gets only a short list of harmless environment variables (`PATH`, `HOME`, `USER`, `LANG`, `LC_*`, `TMPDIR`, `JAVA_HOME`, `MAVEN_*`, `DOCKER_*` and proxy settings) plus the names in its own `env` list. Only `github` lists `GITHUB_PERSONAL_ACCESS_TOKEN`, so the token does not reach the workspace server or the advisory server. The container is removed when the host closes the server, even if the Docker command was killed.

Only tools matching `get_*`, `list_*`, `search_*`, the four read-only tools `issue_read`, `pull_request_read`, `custom_properties_read` and `repository_ruleset_read`, and the two approval tools `issue_write` and `add_issue_comment` are offered, 54 tools in all. The two approval tools ask the user before they run. `get_secret_scanning_alert` and `list_secret_scanning_alerts` are left out: they return found secrets in plain text, which would be sent to the LLM provider. The container gets `GITHUB_EXCLUDE_TOOLS` so GitHub's server leaves them out too, and `!` entries in `read-only-tools` make the host exclude them even if the server still lists them. `mark_all_notifications_read` is left out on purpose because `*_read` would match it and it changes notifications.
