# JarHound

JarHound is a Java agent that finds and fixes vulnerable Maven dependencies. It is built on MCP.

Status: just started.

## Modules

- `common`: code that at least two modules need, one package per topic. Its `diagnostics` package keeps one diagnostic context per unit of work, records downstream calls and logs one structured line at the end.
- `workspace-server`: an MCP server over stdio. Its `list_services` tool lists the Maven projects under a folder, and its `list_dependencies` tool lists one service's direct and transitive dependencies by running Maven.
- `raw-client`: an MCP 2026-07-28 client written by hand, with no SDK, used as a smoke test and to show the real messages. It runs `server/discover`, `tools/list` and an optional `--call`, and can trace every message.

Warning: Maven can load extensions from a project (`.mvn/`, build extensions), so point the server only at folders you trust.

## Build

```sh
mvn --batch-mode --no-transfer-progress verify
```

## Run the workspace server

```sh
java -jar workspace-server/target/workspace-server.jar samples
```

## raw-client

```sh
java -jar raw-client/target/raw-client.jar [--trace] [--call <tool> [json arguments]] -- <server command...>
```

`--trace` prints every raw message on stderr, marked as sent or received. The exit code is non-zero on a protocol error, a tool error or a server that dies.
