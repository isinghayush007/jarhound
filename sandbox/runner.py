"""Runs one untrusted Python program for the JarHound sandbox."""

import json
import keyword
import os
import sys
import threading
from concurrent.futures import Future
from types import SimpleNamespace

OUTPUT_LIMIT = 20000
MAX_LINE = 4 * 1024 * 1024
OVERSIZED = object()
PROGRAM = "<program>"
RESERVED_SERVERS = {"ToolError"}


class ToolError(Exception):
    """An MCP tool call failed."""


class ProtocolError(Exception):
    """The host sent a message the runner cannot use."""


class Output:
    """Program stdout: keeps the first OUTPUT_LIMIT characters and counts the rest."""

    encoding = "utf-8"
    errors = "strict"

    def __init__(self):
        self._lock = threading.Lock()
        self._parts = []
        self._length = 0
        self.missing = 0

    def write(self, text):
        if not isinstance(text, str):
            raise TypeError(f"write() argument must be str, not {type(text).__name__}")
        size = len(text)
        with self._lock:
            room = OUTPUT_LIMIT - self._length
            if room > 0:
                kept = text[:room]
                self._parts.append(kept)
                self._length += len(kept)
                self.missing += size - len(kept)
            else:
                self.missing += size
        return size

    def flush(self):
        pass

    def isatty(self):
        return False

    def writable(self):
        return True

    def text(self):
        with self._lock:
            out, missing = "".join(self._parts), self.missing
        return out + (f"\n[output truncated: {missing} more characters]" if missing else "")


def _readline(stream):
    """Read one bounded line; return None on EOF and OVERSIZED for a line over MAX_LINE."""
    line = stream.readline(MAX_LINE + 1)
    if not line:
        return None
    if line.endswith(b"\n"):
        return line if len(line) <= MAX_LINE else OVERSIZED
    if len(line) <= MAX_LINE:
        return line
    while (chunk := stream.readline(65536)):
        if chunk.endswith(b"\n"):
            return OVERSIZED
    return None


class Runner:
    def __init__(self, proto_in, proto_out):
        self._in = proto_in
        self._out = proto_out
        self._lock = threading.Lock()
        self._pending = {}
        self._next_id = 1
        self._finished = False
        self.output = Output()

    def start(self):
        threading.Thread(target=self._read_loop, daemon=True).start()

    def _read_loop(self):
        while (line := _readline(self._in)) is not None:
            if line is OVERSIZED:
                continue
            try:
                msg = json.loads(line)
            except (ValueError, UnicodeDecodeError):
                continue
            if not isinstance(msg, dict) or msg.get("type") not in ("result", "error"):
                continue
            call_id = msg.get("id")
            if type(call_id) is not int:
                continue
            with self._lock:
                future = self._pending.pop(call_id, None)
            if future is None or future.done():
                continue
            if msg["type"] == "result":
                future.set_result(msg.get("value"))
            else:
                message = msg.get("message")
                future.set_exception(ToolError(message if isinstance(message, str) else str(message)))
        self._connection_lost()

    def _connection_lost(self):
        with self._lock:
            pending = list(self._pending.values())
            self._pending.clear()
            if self._finished:
                return
        for future in pending:
            if not future.done():
                future.set_exception(ToolError("the host disconnected"))
        # Give a program with no calls a moment to finish and send done, then stop it.
        timer = threading.Timer(1.0, lambda: os._exit(1))
        timer.daemon = True
        timer.start()

    def call(self, server, tool, arguments):
        try:
            json.dumps(arguments, allow_nan=False)
        except (TypeError, ValueError) as exc:
            raise TypeError(f"arguments to {server}.{tool} are not valid JSON: {exc}") from None
        with self._lock:
            if self._finished:
                raise ToolError("the program has finished")
            call_id = self._next_id
            self._next_id += 1
            future = Future()
            self._pending[call_id] = future
            message = {"type": "call", "id": call_id, "server": server, "tool": tool, "arguments": arguments}
            line = json.dumps(message, separators=(",", ":"), allow_nan=False)
            try:
                self._out.write(line + "\n")
                self._out.flush()
            except (BrokenPipeError, OSError):
                self._pending.pop(call_id, None)
                raise ToolError("the host connection is closed") from None
        try:
            return future.result()
        finally:
            with self._lock:
                self._pending.pop(call_id, None)

    def finish(self, error):
        line = json.dumps({"type": "done", "output": self.output.text(), "error": error}, separators=(",", ":"))
        with self._lock:
            self._finished = True
            try:
                self._out.write(line + "\n")
                self._out.flush()
            except (BrokenPipeError, OSError):
                pass
        os._exit(0)


def _valid_name(name):
    return (
        isinstance(name, str)
        and name.isidentifier()
        and not name.startswith("_")
        and not keyword.iskeyword(name)
    )


def _tool_function(runner, server, tool):
    def call(*args, **kwargs):
        if args:
            raise TypeError(f"{server}.{tool}() takes keyword arguments only")
        return runner.call(server, tool, kwargs)

    call.__name__ = tool
    call.__qualname__ = f"{server}.{tool}"
    return call


def _parse_run(msg):
    if not isinstance(msg, dict) or msg.get("type") != "run":
        raise ProtocolError("first message must be an object with type 'run'")
    code, tools = msg.get("code"), msg.get("tools")
    if not isinstance(code, str):
        raise ProtocolError("'code' must be a string")
    if not isinstance(tools, dict):
        raise ProtocolError("'tools' must be an object")
    for server, names in tools.items():
        if not isinstance(names, list) or not all(isinstance(name, str) for name in names):
            raise ProtocolError(f"'tools.{server}' must be a list of strings")
    return code, tools


def _namespaces(runner, tools):
    namespaces = {}
    for server, names in tools.items():
        if not _valid_name(server) or server in RESERVED_SERVERS:
            continue
        namespace = SimpleNamespace()
        for tool in names:
            if _valid_name(tool):
                setattr(namespace, tool, _tool_function(runner, server, tool))
        namespaces[server] = namespace
        if server not in sys.stdlib_module_names:
            sys.modules[server] = namespace
    return namespaces


def _program_line(tb):
    line = None
    while tb is not None:
        if tb.tb_frame.f_code.co_filename == PROGRAM:
            line = tb.tb_lineno
        tb = tb.tb_next
    return line


def _error(exc, line=None):
    """Build the done.error object; never let the exception's own methods escape."""
    name = type(exc).__name__
    nested_line = None
    message = ""
    try:
        if isinstance(exc, SyntaxError):
            nested_line = exc.lineno
            message = exc.msg or str(exc)
        else:
            message = str(exc)
    except Exception:
        message = ""
    if line is None:
        line = nested_line
    if not isinstance(message, str) or not message:
        message = name
    return {"type": name, "message": message, "line": line if isinstance(line, int) else None}


def _run_program(runner, code, namespaces):
    sys.stdin = sys.__stdin__ = open(os.devnull)
    sys.stdout = sys.__stdout__ = runner.output
    sys.stderr = sys.__stderr__ = open(os.devnull, "w")
    env = {"__name__": "__main__", "ToolError": ToolError, **namespaces}
    error = None
    try:
        exec(compile(code, PROGRAM, "exec"), env)
    except BaseException as exc:
        error = _error(exc, _program_line(exc.__traceback__))
    runner.finish(error)


def _main():
    proto_in = os.fdopen(os.dup(0), "rb")
    proto_out = os.fdopen(os.dup(1), "w", encoding="utf-8", buffering=1)
    devnull = os.open(os.devnull, os.O_RDWR)
    os.dup2(devnull, 0)
    os.dup2(devnull, 2)
    os.close(devnull)
    try:
        line = _readline(proto_in)
        if line is None or line is OVERSIZED:
            raise ProtocolError("missing or oversized run message")
        try:
            msg = json.loads(line)
        except (ValueError, UnicodeDecodeError) as exc:
            raise ProtocolError(f"run message is not valid JSON: {exc}") from None
        code, tools = _parse_run(msg)
    except ProtocolError as exc:
        error = json.dumps({"type": "done", "output": "", "error": _error(exc)}, separators=(",", ":"))
        proto_out.write(error + "\n")
        proto_out.flush()
        os._exit(1)
    runner = Runner(proto_in, proto_out)
    runner.start()
    _run_program(runner, code, _namespaces(runner, tools))


if __name__ == "__main__":
    _main()
