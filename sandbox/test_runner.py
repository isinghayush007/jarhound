"""Tests for sandbox/runner.py, run against the real Docker container.

Build the image first: docker build -t jarhound-sandbox sandbox
Then run: python3 -m unittest discover -s sandbox -p 'test_runner.py'
"""

import json
import os
import re
import select
import subprocess
import tempfile
import time
import unittest
import uuid
from pathlib import Path

RUN_SH = str(Path(__file__).resolve().parent / "run.sh")
IMAGE = "jarhound-sandbox"
DEVNULL = subprocess.DEVNULL


def docker(*args):
    return subprocess.run(["docker", *args], capture_output=True, text=True)


def container_exists(name):
    return docker("inspect", name).returncode == 0


class Sandbox:
    """One sandbox container, speaking the JSON-line protocol on stdin and stdout."""

    def __init__(self):
        self.name = f"jarhound-test-{os.getpid()}-{uuid.uuid4().hex[:8]}"
        self.proc = subprocess.Popen(
            [RUN_SH, self.name],
            stdin=subprocess.PIPE,
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            bufsize=0,
        )
        self.raw_lines = []
        self._buffer = b""
        self._eof = False

    def send(self, message):
        self.send_raw((json.dumps(message) + "\n").encode())

    def send_raw(self, data):
        self.proc.stdin.write(data)
        self.proc.stdin.flush()

    def read_line(self, timeout=20):
        """Return one line including its newline, or None after the container's output ends."""
        deadline = time.monotonic() + timeout
        while True:
            index = self._buffer.find(b"\n")
            if index >= 0:
                line, self._buffer = self._buffer[: index + 1], self._buffer[index + 1 :]
                self.raw_lines.append(line)
                return line
            if self._eof:
                if self._buffer:
                    line, self._buffer = self._buffer, b""
                    self.raw_lines.append(line)
                    return line
                return None
            remaining = deadline - time.monotonic()
            if remaining <= 0:
                raise AssertionError(f"timed out reading from sandbox {self.name}")
            ready, _, _ = select.select([self.proc.stdout], [], [], remaining)
            if not ready:
                continue
            chunk = os.read(self.proc.stdout.fileno(), 65536)
            if chunk:
                self._buffer += chunk
            else:
                self._eof = True

    def run_program(self, code, tools=None, responder=None, timeout=20):
        """Run code; answer calls with responder, or return null value; return (done, calls)."""
        self.send({"type": "run", "code": code, "tools": tools or {}})
        calls = []
        while True:
            line = self.read_line(timeout)
            if line is None:
                return None, calls
            try:
                message = json.loads(line)
            except ValueError:
                continue
            if not isinstance(message, dict):
                continue
            if message.get("type") == "call":
                calls.append(message)
                answer = (
                    responder(message, calls)
                    if responder
                    else {"type": "result", "id": message["id"], "value": None}
                )
                if answer is not None:
                    self.send(answer)
            elif message.get("type") == "done":
                return message, calls

    def wait(self, timeout=10):
        return self.proc.wait(timeout=timeout)

    def cleanup(self):
        try:
            if self.proc.stdin and not self.proc.stdin.closed:
                self.proc.stdin.close()
        except OSError:
            pass
        if container_exists(self.name):
            subprocess.run(["docker", "rm", "-f", self.name], stdout=DEVNULL, stderr=DEVNULL)
        try:
            self.proc.wait(timeout=5)
        except subprocess.TimeoutExpired:
            self.proc.kill()
            self.proc.wait(timeout=5)
        for stream in (self.proc.stdout, self.proc.stderr):
            try:
                stream.close()
            except OSError:
                pass
        if container_exists(self.name):
            raise AssertionError(f"container {self.name} was left behind")


class SandboxTestCase(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        if docker("image", "inspect", IMAGE).returncode != 0:
            raise AssertionError(f"missing image {IMAGE}; run: docker build -t jarhound-sandbox sandbox")

    def sandbox(self):
        sandbox = Sandbox()
        self.addCleanup(sandbox.cleanup)
        return sandbox


class RunnerTest(SandboxTestCase):
    def test_several_calls_a_loop_and_errors(self):
        code = (
            "services = workspace.list_services()['services']\n"
            "for service in services:\n"
            "    try:\n"
            "        deps = workspace.list_dependencies(service=service)\n"
            "        print(service, len(deps['dependencies']))\n"
            "    except ToolError as exc:\n"
            "        print(service, 'ERR', exc)\n"
        )

        def respond(message, calls):
            call_id = message["id"]
            if message["tool"] == "list_services":
                return {"type": "result", "id": call_id, "value": {"services": ["a", "b", "c"]}}
            if message["arguments"]["service"] == "b":
                return {"type": "error", "id": call_id, "message": "service b is broken"}
            return {"type": "result", "id": call_id, "value": {"dependencies": [1, 2]}}

        sandbox = self.sandbox()
        done, calls = sandbox.run_program(
            code, {"workspace": ["list_services", "list_dependencies"]}, respond
        )
        self.assertIsNone(done["error"])
        self.assertEqual(done["output"], "a 2\nb ERR service b is broken\nc 2\n")
        self.assertEqual([call["tool"] for call in calls], ["list_services", "list_dependencies", "list_dependencies", "list_dependencies"])
        self.assertEqual([call["arguments"] for call in calls], [{}, {"service": "a"}, {"service": "b"}, {"service": "c"}])
        self.assertEqual([call["id"] for call in calls], [1, 2, 3, 4])

    def test_server_namespaces_can_be_imported_except_python_modules(self):
        code = (
            "import advisory\n"
            "from advisory import query\n"
            "import json\n"
            "print(advisory.query(x=1), query(x=2), json.dumps({'ok': True}))\n"
        )

        def respond(message, calls):
            return {"type": "result", "id": message["id"], "value": message["arguments"]["x"]}

        done, calls = self.sandbox().run_program(
            code, {"advisory": ["query"], "json": ["thing"]}, respond
        )
        self.assertIsNone(done["error"])
        self.assertEqual(done["output"], '1 2 {"ok": true}\n')
        self.assertEqual([call["server"] for call in calls], ["advisory", "advisory"])

    def test_print_and_stderr_do_not_reach_the_protocol_stream(self):
        code = (
            "import sys\n"
            "print('hello')\n"
            "print('to stderr', file=sys.stderr)\n"
            "sys.stderr.write('more stderr\\n')\n"
        )
        sandbox = self.sandbox()
        done, calls = sandbox.run_program(code)
        self.assertEqual(done["output"], "hello\n")
        self.assertIsNone(done["error"])
        self.assertEqual(calls, [])
        for line in sandbox.raw_lines:
            self.assertNotIn(b"stderr", line)
            json.loads(line)

    def test_uncaught_error_reports_type_message_and_program_line(self):
        code = (
            "print('before')\n"
            "workspace.echo(x=1)\n"
            "raise ValueError('boom')\n"
        )

        def respond(message, calls):
            return {"type": "error", "id": message["id"], "message": "tool failed"}

        sandbox = self.sandbox()
        done, _ = sandbox.run_program(code, {"workspace": ["echo"]}, respond)
        self.assertEqual(done["output"], "before\n")
        self.assertEqual(done["error"], {"type": "ToolError", "message": "tool failed", "line": 2})
        self.assertNotIn("runner.py", json.dumps(done["error"]))

    def test_runtime_error_line(self):
        done, _ = self.sandbox().run_program("x = 1\nprint('ok')\ny = x / 0\n")
        self.assertEqual(done["output"], "ok\n")
        self.assertEqual(done["error"]["type"], "ZeroDivisionError")
        self.assertEqual(done["error"]["line"], 3)

    def test_syntax_error_reports_line(self):
        done, _ = self.sandbox().run_program("print('a')\nif True print(1)\n")
        self.assertEqual(done["output"], "")
        self.assertEqual(done["error"]["type"], "SyntaxError")
        self.assertEqual(done["error"]["line"], 2)

    def test_syntax_error_after_start_reports_program_line(self):
        for code in ("x = 1\nexec('1+')\n", "x = 1\nraise SyntaxError('custom')\n"):
            with self.subTest(code=code):
                done, _ = self.sandbox().run_program(code)
                self.assertEqual(done["error"]["type"], "SyntaxError")
                self.assertEqual(done["error"]["line"], 2)

    def test_exception_with_broken_str_still_sends_done(self):
        code = (
            "print('before')\n"
            "class E(Exception):\n"
            "    def __str__(self):\n"
            "        raise RuntimeError('nope')\n"
            "raise E()\n"
        )
        done, _ = self.sandbox().run_program(code)
        self.assertEqual(done["output"], "before\n")
        self.assertEqual(done["error"], {"type": "E", "message": "E", "line": 5})

    def test_positional_argument_is_type_error(self):
        code = (
            "try:\n"
            "    workspace.echo(1)\n"
            "except TypeError as exc:\n"
            "    print(type(exc).__name__, exc)\n"
        )
        sandbox = self.sandbox()
        done, calls = sandbox.run_program(code, {"workspace": ["echo"]})
        self.assertIsNone(done["error"])
        self.assertIn("TypeError", done["output"])
        self.assertIn("keyword arguments only", done["output"])
        self.assertEqual(calls, [])

    def test_non_json_argument_is_clear_error(self):
        code = (
            "for value in ({1, 2}, b'bytes', float('nan'), object()):\n"
            "    try:\n"
            "        workspace.echo(x=value)\n"
            "    except TypeError as exc:\n"
            "        print(type(exc).__name__, exc)\n"
        )
        sandbox = self.sandbox()
        done, calls = sandbox.run_program(code, {"workspace": ["echo"]})
        self.assertIsNone(done["error"])
        self.assertEqual(len(done["output"].splitlines()), 4)
        for line in done["output"].splitlines():
            self.assertIn("TypeError", line)
            self.assertIn("not valid JSON", line)
        self.assertEqual(calls, [])

    def test_twenty_concurrent_calls_answered_in_reverse(self):
        code = (
            "from concurrent.futures import ThreadPoolExecutor\n"
            "def lookup(n):\n"
            "    return workspace.echo(n=n)['n']\n"
            "with ThreadPoolExecutor(max_workers=20) as pool:\n"
            "    print(list(pool.map(lookup, range(20))))\n"
        )

        def respond(message, calls):
            if len(calls) < 20:
                return None
            self.assertEqual(sorted(call["arguments"]["n"] for call in calls), list(range(20)))
            self.assertEqual(len({call["id"] for call in calls}), 20)
            for call in reversed(calls):
                sandbox.send({"type": "result", "id": call["id"], "value": {"n": call["arguments"]["n"]}})
            return None

        sandbox = self.sandbox()
        done, calls = sandbox.run_program(code, {"workspace": ["echo"]}, respond, timeout=20)
        self.assertEqual(done["output"], f"{list(range(20))}\n")
        self.assertIsNone(done["error"])
        self.assertEqual(len(calls), 20)

    def test_output_is_cut_with_note(self):
        done, _ = self.sandbox().run_program("import sys\nsys.stdout.write('a' * 25000)\n")
        self.assertEqual(done["error"], None)
        match = re.search(r"\n\[output truncated: (\d+) more characters\]$", done["output"])
        self.assertIsNotNone(match, done["output"][-100:])
        self.assertEqual(int(match.group(1)), 5000)
        self.assertEqual(done["output"][: match.start()], "a" * 20000)

    def test_tool_and_server_names_are_sanitized(self):
        tools = {
            "print": ["evil"],
            "list": ["evil"],
            "class": ["evil"],
            "ToolError": ["evil"],
            "workspace": ["list_services", "list", "print", "bad-name", "123", "_x"],
        }
        code = (
            "import builtins\n"
            "builtins.print(workspace.list_services())\n"
            "builtins.print(workspace.list(), workspace.print())\n"
            "builtins.print(print.evil(), list.evil())\n"
            "builtins.print([n for n in ('bad-name', '123', '_x', 'class') if hasattr(workspace, n)])\n"
            "builtins.print(ToolError.__name__)\n"
        )

        def respond(message, calls):
            return {"type": "result", "id": message["id"], "value": {"services": ["ok"]}}

        done, calls = self.sandbox().run_program(code, tools, respond)
        self.assertIsNone(done["error"])
        self.assertEqual(
            done["output"],
            "{'services': ['ok']}\n{'services': ['ok']} {'services': ['ok']}\n"
            "{'services': ['ok']} {'services': ['ok']}\n[]\nToolError\n",
        )


class ProtocolTest(SandboxTestCase):
    def test_broken_run_message(self):
        cases = [
            b"not json\n",
            b"\n",
            b"[1, 2]\n",
            json.dumps({"type": "hello"}).encode() + b"\n",
            json.dumps({"type": "run", "tools": {}}).encode() + b"\n",
            json.dumps({"type": "run", "code": 5, "tools": {}}).encode() + b"\n",
            json.dumps({"type": "run", "code": "pass", "tools": []}).encode() + b"\n",
            json.dumps({"type": "run", "code": "pass", "tools": {"a": "b"}}).encode() + b"\n",
        ]
        for data in cases:
            with self.subTest(data=data[:60]):
                sandbox = self.sandbox()
                sandbox.send_raw(data)
                line = sandbox.read_line(timeout=10)
                self.assertIsNotNone(line)
                done = json.loads(line)
                self.assertEqual(done["type"], "done")
                self.assertEqual(done["output"], "")
                self.assertEqual(done["error"]["type"], "ProtocolError")
                sandbox.wait()

    def test_oversized_run_message(self):
        sandbox = self.sandbox()
        sandbox.send_raw(b'{"type":"run","code":"' + b"x" * (5 * 1024 * 1024) + b'"}\n')
        done = json.loads(sandbox.read_line(timeout=10))
        self.assertEqual(done["error"]["type"], "ProtocolError")
        sandbox.wait()

    def test_unknown_ids_broken_lines_and_duplicate_answers(self):
        code = (
            "print(workspace.echo(x=1))\n"
            "print(workspace.echo(x=2))\n"
        )
        sandbox = self.sandbox()
        sandbox.send({"type": "run", "code": code, "tools": {"workspace": ["echo"]}})
        first = json.loads(sandbox.read_line())
        self.assertEqual(first["type"], "call")
        sandbox.send_raw(b"half a line\n")
        sandbox.send_raw(b'{"type":"result","id":99,"value":"ghost"}\n')
        sandbox.send_raw(b'{"type":"result","id":true,"value":"ghost"}\n')
        sandbox.send_raw(b'{"type":"other","id":1}\n')
        sandbox.send({"type": "result", "id": first["id"], "value": "first"})
        sandbox.send({"type": "result", "id": first["id"], "value": "second"})
        second = json.loads(sandbox.read_line())
        self.assertEqual(second["type"], "call")
        self.assertEqual(second["arguments"], {"x": 2})
        sandbox.send({"type": "result", "id": second["id"], "value": "answer2"})
        sandbox.send({"type": "result", "id": first["id"], "value": "late duplicate"})
        done = json.loads(sandbox.read_line())
        self.assertEqual(done["type"], "done")
        self.assertEqual(done["output"], "first\nanswer2\n")
        self.assertIsNone(done["error"])

    def test_partial_line_written_in_two_pieces(self):
        sandbox = self.sandbox()
        sandbox.send({"type": "run", "code": "print(workspace.echo(x=1))", "tools": {"workspace": ["echo"]}})
        call = json.loads(sandbox.read_line())
        prefix = json.dumps({"type": "result", "id": call["id"], "value": "ok"})
        cut = len(prefix) // 2
        sandbox.send_raw(prefix[:cut].encode())
        time.sleep(0.2)
        sandbox.send_raw((prefix[cut:] + "\n").encode())
        done = json.loads(sandbox.read_line())
        self.assertEqual(done["output"], "ok\n")

    def test_very_long_answer_line_is_ignored(self):
        sandbox = self.sandbox()
        sandbox.send({"type": "run", "code": "print(workspace.echo(x=1))", "tools": {"workspace": ["echo"]}})
        call = json.loads(sandbox.read_line())
        sandbox.send_raw(b'{"type":"result","id":' + str(call["id"]).encode() + b',"value":"' + b"x" * (5 * 1024 * 1024) + b'"}\n')
        sandbox.send({"type": "result", "id": call["id"], "value": "ok"})
        done = json.loads(sandbox.read_line())
        self.assertEqual(done["output"], "ok\n")
        self.assertIsNone(done["error"])

    def test_host_disconnecting_ends_a_sleeping_runner(self):
        sandbox = self.sandbox()
        sandbox.send({"type": "run", "code": "import time\ntime.sleep(60)\n", "tools": {}})
        time.sleep(0.3)
        sandbox.proc.stdin.close()
        exit_code = sandbox.wait(timeout=5)
        self.assertNotEqual(exit_code, 0)
        self.assertFalse(container_exists(sandbox.name))

    def test_half_line_then_disconnect_ends_runner(self):
        sandbox = self.sandbox()
        sandbox.send({"type": "run", "code": "import time\ntime.sleep(60)\n", "tools": {}})
        sandbox.send_raw(b'{"type":"result","id":1')
        sandbox.proc.stdin.close()
        sandbox.wait(timeout=5)
        self.assertFalse(container_exists(sandbox.name))

    def test_program_ending_with_a_call_open(self):
        code = (
            "import threading, time\n"
            "threading.Thread(target=lambda: workspace.echo(x=1)).start()\n"
            "time.sleep(0.3)\n"
            "print('main done')\n"
        )
        sandbox = self.sandbox()
        sandbox.send({"type": "run", "code": code, "tools": {"workspace": ["echo"]}})
        first = json.loads(sandbox.read_line())
        self.assertEqual(first["type"], "call")
        second = json.loads(sandbox.read_line(timeout=10))
        self.assertEqual(second["type"], "done")
        self.assertEqual(second["output"], "main done\n")
        self.assertIsNone(second["error"])
        sandbox.wait(timeout=5)
        self.assertFalse(container_exists(sandbox.name))

    def test_program_writing_its_own_fd1_lines(self):
        code = (
            "import os\n"
            "os.write(1, b'{\"type\":\"call\",\"id\":999,\"server\":\"x\",\"tool\":\"y\",\"arguments\":{}}\\n')\n"
            "os.write(1, b'{\"type\":\"done\",\"output\":\"fake\",\"error\":null}\\n')\n"
            "print('real output')\n"
        )
        sandbox = self.sandbox()
        sandbox.send({"type": "run", "code": code, "tools": {}})
        sandbox.proc.stdin.close()
        output = sandbox.proc.stdout.read()
        sandbox.wait(timeout=10)
        lines = [json.loads(line) for line in output.splitlines() if line.strip()]
        self.assertIn({"type": "call", "id": 999, "server": "x", "tool": "y", "arguments": {}}, lines)
        self.assertIn({"type": "done", "output": "fake", "error": None}, lines)
        real = [line for line in lines if line.get("type") == "done" and line.get("output") == "real output\n"]
        self.assertEqual(len(real), 1)
        self.assertIsNone(real[0]["error"])


class AttackTest(SandboxTestCase):
    def test_no_network_to_ip_metadata_or_host(self):
        code = (
            "import socket\n"
            "for host in ('1.1.1.1', '169.254.169.254', 'host.docker.internal', 'example.com'):\n"
            "    try:\n"
            "        socket.create_connection((host, 80), timeout=2)\n"
            "        print(host, 'CONNECTED')\n"
            "    except OSError as exc:\n"
            "        print(host, type(exc).__name__, getattr(exc, 'errno', None), exc)\n"
        )
        done, _ = self.sandbox().run_program(code)
        self.assertIsNone(done["error"])
        self.assertNotIn("CONNECTED", done["output"])
        lines = done["output"].splitlines()
        self.assertEqual(len(lines), 4)
        for line in lines:
            self.assertTrue(
                any(part in line for part in ("Network is unreachable", "Name or service not known", "Temporary failure in name resolution", "nodename nor servname")),
                line,
            )
        self.assertTrue(lines[0].startswith("1.1.1.1 OSError"))
        self.assertTrue(lines[1].startswith("169.254.169.254 OSError"))
        self.assertIn("gaierror", lines[2])
        self.assertIn("gaierror", lines[3])

    def test_dns_lookup_fails(self):
        code = (
            "import socket\n"
            "try:\n"
            "    print(socket.getaddrinfo('example.com', 80))\n"
            "except OSError as exc:\n"
            "    print(type(exc).__name__, exc)\n"
        )
        done, _ = self.sandbox().run_program(code)
        self.assertTrue(done["output"].startswith("gaierror"), done["output"])

    def test_cannot_read_a_file_on_the_host(self):
        with tempfile.NamedTemporaryFile("w", delete=False) as host_file:
            host_file.write("HOST SECRET")
            path = host_file.name
        self.addCleanup(lambda: os.path.exists(path) and os.unlink(path))
        code = (
            "try:\n"
            f"    print(open({path!r}).read())\n"
            "except OSError as exc:\n"
            "    print(type(exc).__name__, exc)\n"
        )
        done, _ = self.sandbox().run_program(code)
        self.assertIn("FileNotFoundError", done["output"])
        self.assertNotIn("HOST SECRET", done["output"])

    def test_cannot_write_outside_tmp(self):
        code = (
            "for path in ('/app/escape', '/etc/escape', '/escape', '/dev/shm/escape', '/dev/mqueue/escape'):\n"
            "    try:\n"
            "        open(path, 'w').write('x')\n"
            "        print(path, 'WRITTEN')\n"
            "    except OSError as exc:\n"
            "        print(path, type(exc).__name__, exc)\n"
            "with open('/tmp/ok', 'w') as handle:\n"
            "    handle.write('fine')\n"
            "print('tmp ok')\n"
        )
        done, _ = self.sandbox().run_program(code)
        self.assertNotIn("WRITTEN", done["output"])
        self.assertEqual(done["output"].count("tmp ok"), 1)
        for line in done["output"].splitlines()[:5]:
            self.assertTrue(
                "Read-only file system" in line or "Permission denied" in line,
                line,
            )

    def test_cannot_become_root(self):
        code = (
            "import os\n"
            "print('euid', os.geteuid())\n"
            "try:\n"
            "    os.setuid(0)\n"
            "    print('ROOT')\n"
            "except OSError as exc:\n"
            "    print(type(exc).__name__, exc)\n"
        )
        done, _ = self.sandbox().run_program(code)
        self.assertNotIn("ROOT", done["output"])
        self.assertNotIn("euid 0", done["output"])
        self.assertIn("PermissionError", done["output"])

    def test_cannot_start_1000_processes(self):
        code = (
            "import os\n"
            "pids = []\n"
            "try:\n"
            "    for i in range(1000):\n"
            "        pid = os.fork()\n"
            "        if pid == 0:\n"
            "            os._exit(0)\n"
            "        pids.append(pid)\n"
            "    print('started', len(pids))\n"
            "except OSError as exc:\n"
            "    print('failed at', len(pids), type(exc).__name__, exc.errno, exc.strerror)\n"
            "for pid in pids:\n"
            "    os.waitpid(pid, 0)\n"
        )
        done, _ = self.sandbox().run_program(code)
        self.assertNotIn("started 1000", done["output"])
        match = re.search(r"failed at (\d+) (\w+) (\d+) (.+)", done["output"])
        self.assertIsNotNone(match, done["output"])
        self.assertLess(int(match.group(1)), 64)
        self.assertIn("Resource temporarily unavailable", match.group(4))

    def test_cannot_take_2gb(self):
        code = (
            "chunks = []\n"
            "try:\n"
            "    for i in range(2048):\n"
            "        chunk = bytearray(1024 * 1024)\n"
            "        chunk[0::4096] = b'x' * (len(chunk) // 4096)\n"
            "        chunks.append(chunk)\n"
            "    print('allocated', len(chunks))\n"
            "except MemoryError as exc:\n"
            "    print('MemoryError', exc)\n"
        )
        sandbox = self.sandbox()
        done, _ = sandbox.run_program(code, timeout=20)
        if done is None:
            exit_code = sandbox.wait(timeout=10)
            self.assertEqual(exit_code, 137, f"unexpected exit {exit_code}")
        else:
            self.assertNotIn("allocated 2048", done["output"])
            self.assertTrue(
                "MemoryError" in done["output"] or (done["error"] or {}).get("type") == "MemoryError",
                done,
            )

    def test_print_100mb_is_cut_without_oom(self):
        code = "print('x' * 100_000_000)\n"
        sandbox = self.sandbox()
        done, _ = sandbox.run_program(code, timeout=30)
        self.assertIsNone(done["error"])
        match = re.search(r"\n\[output truncated: (\d+) more characters\]$", done["output"])
        self.assertIsNotNone(match, done["output"][-100:])
        self.assertEqual(int(match.group(1)), 100_000_001 - 20000)
        self.assertEqual(done["output"][: match.start()], "x" * 20000)
        self.assertLess(len(sandbox.raw_lines[-1]), 30000)

    def test_cannot_fill_tmp(self):
        code = (
            "written = 0\n"
            "try:\n"
            "    with open('/tmp/fill', 'wb') as handle:\n"
            "        block = b'x' * (1024 * 1024)\n"
            "        for _ in range(64):\n"
            "            handle.write(block)\n"
            "            written += len(block)\n"
            "    print('filled', written)\n"
            "except OSError as exc:\n"
            "    print('failed', exc.errno, exc.strerror)\n"
        )
        done, _ = self.sandbox().run_program(code)
        self.assertNotIn("filled", done["output"])
        self.assertIn("No space left on device", done["output"])

    def test_loop_forever_is_stopped_by_host(self):
        sandbox = self.sandbox()
        sandbox.send({"type": "run", "code": "while True:\n    pass\n", "tools": {}})
        time.sleep(0.5)
        self.assertTrue(container_exists(sandbox.name))
        docker("kill", "--signal=KILL", sandbox.name)
        sandbox.wait(timeout=5)
        self.assertFalse(container_exists(sandbox.name))

    def test_program_ignoring_signals_is_still_stopped_by_host(self):
        code = (
            "import signal, time\n"
            "signal.signal(signal.SIGTERM, signal.SIG_IGN)\n"
            "signal.signal(signal.SIGINT, signal.SIG_IGN)\n"
            "workspace.ready()\n"
            "while True:\n"
            "    time.sleep(1)\n"
        )
        sandbox = self.sandbox()
        sandbox.send({"type": "run", "code": code, "tools": {"workspace": ["ready"]}})
        call = json.loads(sandbox.read_line())
        self.assertEqual(call["tool"], "ready")
        sandbox.send({"type": "result", "id": call["id"], "value": None})
        time.sleep(0.3)
        self.assertEqual(docker("kill", "--signal=TERM", sandbox.name).returncode, 0)
        time.sleep(0.5)
        self.assertEqual(docker("inspect", "--format={{.State.Running}}", sandbox.name).stdout.strip(), "true")
        self.assertEqual(docker("kill", "--signal=KILL", sandbox.name).returncode, 0)
        exit_code = sandbox.wait(timeout=5)
        self.assertEqual(exit_code, 137)
        self.assertFalse(container_exists(sandbox.name))


if __name__ == "__main__":
    unittest.main()
