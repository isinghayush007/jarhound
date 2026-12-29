# JarHound

JarHound is a Java agent that finds and fixes vulnerable Maven dependencies. It is built on MCP.

Status: just started.

## Modules

- `diagnostics`: one diagnostic context per unit of work. It records downstream calls and logs one structured line at the end.

## Build

```sh
mvn --batch-mode --no-transfer-progress verify
```