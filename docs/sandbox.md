# Sandbox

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
echo '{"type":"run","code":"print(1)","tools":{}}' | sandbox/run.sh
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

`run_code`'s description lists only the signatures of the always-loaded tools that do not need approval, such as the workspace and advisory read-only tools, so it stays small and does not change during a conversation. The servers are ready to use as objects, and importing them by name also works. A program can still call every allowed read-only tool, loaded or not, through the same checks; with tool search on, tools found with `search_tools` are called the same way, as `server.tool(...)`, for example `github.get_commit(...)`.
