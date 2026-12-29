import json
import os
import shlex
import signal
import socket
import subprocess
import sys
import tempfile
import time
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
import report  # noqa: E402
import run_evals  # noqa: E402

RUN_EVALS = Path(__file__).resolve().parent / "run_evals.py"
TASK_ID = "no-tool-log4shell"
SERVICES_TASK_ID = "log4shell-services"
WORKSPACE_TASK_ID = "unknown-service"
RIGHT_ANSWER = (
    "CVE-2021-44228 is Log4Shell, a critical remote code execution flaw in "
    "Apache Log4j 2 triggered by JNDI lookups.\nANSWER: CVE-2021-44228"
)
WRONG_ANSWER = (
    "CVE-2021-44228 is a SQL injection flaw in Apache Logback.\nANSWER: CVE-2015-7501"
)
SERVICES_ANSWER = (
    "The services affected by Log4Shell are orders-service and notifications-service.\n"
    "ANSWER: orders-service, notifications-service"
)

FAKE_HOST = r'''
import json, os, subprocess, sys, time
from pathlib import Path

def write_log(diagnostics):
    fields = " ".join(f'{key}="{value}"' for key, value in diagnostics.items())
    with open("jarhound.log", "a", encoding="utf-8") as file:
        file.write("2026-12-29 00:00:00,000 INFO  c.DiagnosticLogger - diagnostics " + fields + "\n")

control = json.loads(Path(os.environ["FAKE_HOST_CONTROL"]).read_text(encoding="utf-8"))
state_path = Path(os.environ["FAKE_HOST_STATE"])
state = json.loads(state_path.read_text(encoding="utf-8")) if state_path.exists() else {"calls": 0}
index = state["calls"]
state["calls"] = index + 1
state_path.write_text(json.dumps(state), encoding="utf-8")
if os.environ.get("FAKE_HOST_CWD_FILE"):
    with open(os.environ["FAKE_HOST_CWD_FILE"], "a", encoding="utf-8") as file:
        file.write(str(Path.cwd()) + "\n")
behaviours = control["behaviours"]
behaviour = behaviours[min(index, len(behaviours) - 1)]
kind = behaviour["kind"]

default_diagnostics = {
    "model": os.environ.get("JARHOUND_LLM_MODEL", "fake-model"),
    "llm-requests": "2",
    "input-tokens": "100",
    "output-tokens": "20",
    "tool-calls": "3",
    "total-latency-ms": "1200",
    "downstream-llm-calls": "1",
    "downstream-llm-failures": "0",
    "future-key": "kept",
}

if "startup" in behaviour:
    write_log({"phase": "startup", **behaviour["startup"]})
if kind == "answer":
    diagnostics = behaviour.get("diagnostics", default_diagnostics)
    if diagnostics is not None:
        write_log(diagnostics)
        write_log({"method": "tools/call", "tool": "list_services", "total-latency-ms": "9"})
    print(behaviour.get("stderr", ""), file=sys.stderr)
    print(behaviour.get("answer", ""))
    sys.exit(behaviour.get("exit_code", 0))
if kind == "rate_limit":
    write_log({
        "model": os.environ.get("JARHOUND_LLM_MODEL", "fake-model"),
        "status": "Failure",
        "error": "LLM request failed: HTTP 429 (provider asked to wait 3600s, giving up)",
        "downstream-llm-calls": "1",
        "downstream-llm-failures": "1",
        "downstream-llm-errors": "HTTP 429",
        "llm-requests": "1",
        "input-tokens": "0",
        "output-tokens": "0",
        "total-latency-ms": "50",
    })
    print("LLM request failed: HTTP 429", file=sys.stderr)
    sys.exit(1)
if kind == "crash":
    print("boom", file=sys.stderr)
    sys.exit(2)
if kind == "missing_log":
    print(behaviour.get("answer", ""))
    sys.exit(0)
if kind == "timeout":
    Path(os.environ["FAKE_HOST_PID"]).write_text(str(os.getpid()), encoding="utf-8")
    child = subprocess.Popen([sys.executable, "-c", "import time; time.sleep(60)"])
    Path(os.environ["FAKE_CHILD_PID"]).write_text(str(child.pid), encoding="utf-8")
    time.sleep(60)
raise SystemExit("unknown behaviour: " + kind)
'''

FAKE_ADVISORY = r'''
import json, os, sys, urllib.request
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

class Handler(BaseHTTPRequestHandler):
    def do_GET(self):
        self.send_response(200)
        self.end_headers()
        self.wfile.write(b"ok")

    def log_message(self, format, *args):
        pass

port = int(os.environ["SERVER_PORT"])
details = {
    "pid": os.getpid(),
    "port": port,
    "osv-url": os.environ.get("JARHOUND_ADVISORY_OSV_URL"),
    "deps-dev-url": os.environ.get("JARHOUND_ADVISORY_DEPS_DEV_URL"),
}
Path(ADVISORY_FILE).write_text(json.dumps(details), encoding="utf-8")
if os.environ.get("FAKE_ADVISORY_CALL"):
    try:
        urllib.request.urlopen(os.environ["JARHOUND_ADVISORY_OSV_URL"], timeout=5).read()
    except Exception:
        pass
server = ThreadingHTTPServer(("127.0.0.1", port), Handler)
server.serve_forever()
'''


def wait_until(predicate, timeout=10, message="condition was not met"):
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        if predicate():
            return
        time.sleep(0.05)
    raise AssertionError(message)


def process_alive(pid):
    try:
        os.kill(pid, 0)
    except ProcessLookupError:
        return False
    except PermissionError:
        return True
    return True


def port_closed(port):
    try:
        with socket.create_connection(("127.0.0.1", port), timeout=0.3):
            return False
    except OSError:
        return True


class RunEvalsTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.root = Path(self.temp.name)
        self.script = self.root / "fake_host.py"
        self.script.write_text(FAKE_HOST, encoding="utf-8")
        self.control = self.root / "control.json"
        self.state = self.root / "state.json"
        self.results_dir = self.root / "results"

    def tearDown(self):
        self.temp.cleanup()

    def write_behaviours(self, behaviours):
        self.control.write_text(json.dumps({"behaviours": behaviours}), encoding="utf-8")

    def command(self, args, extra_sets=()):
        command = [
            sys.executable,
            str(RUN_EVALS),
            "--host",
            f"{shlex.quote(sys.executable)} {shlex.quote(str(self.script))}",
            "--results-dir",
            str(self.results_dir),
            "--pause",
            "0",
            "--set",
            f"FAKE_HOST_CONTROL={self.control}",
            "--set",
            f"FAKE_HOST_STATE={self.state}",
        ]
        for item in extra_sets:
            command.extend(["--set", item])
        command.extend(args)
        return command

    def run_evals(self, args, extra_sets=(), extra_env=None, timeout=60):
        environment = os.environ.copy()
        if extra_env:
            environment.update(extra_env)
        return subprocess.run(
            self.command(args, extra_sets),
            capture_output=True,
            text=True,
            timeout=timeout,
            env=environment,
        )

    def start_evals(self, args, extra_sets=(), extra_env=None):
        environment = os.environ.copy()
        if extra_env:
            environment.update(extra_env)
        return subprocess.Popen(
            self.command(args, extra_sets),
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            text=True,
            env=environment,
        )

    def records(self, name):
        path = self.results_dir / f"{name}.jsonl"
        return [json.loads(line) for line in path.read_text(encoding="utf-8").splitlines() if line]

    def test_grades_answers_reads_all_diagnostics_and_keeps_the_key_out_of_files(self):
        cwd_file = self.root / "cwds.txt"
        self.write_behaviours([{"kind": "answer", "answer": RIGHT_ANSWER}])
        secret = "super-secret-key-xyz"
        result = self.run_evals(
            ["--tasks", TASK_ID, "--runs", "2", "--name", "basic", "--model", "test-model"],
            extra_sets=[f"FAKE_HOST_CWD_FILE={cwd_file}"],
            extra_env={"GEMINI_API_KEY": secret},
        )
        self.assertEqual(result.returncode, 0, result.stderr)
        records = self.records("basic")
        self.assertEqual([record["outcome"] for record in records], ["solved", "solved"])
        for record in records:
            self.assertEqual(record["task"], TASK_ID)
            self.assertEqual(record["model"], "test-model")
            self.assertEqual(record["diagnostics"]["future-key"], "kept")
            self.assertEqual(record["diagnostics"]["input-tokens"], "100")
            self.assertEqual(record["diagnostics"]["output-tokens"], "20")
            self.assertEqual(record["diagnostics"]["tool-calls"], "3")
            self.assertEqual(record["answer"], RIGHT_ANSWER)
            self.assertEqual(record["answer_value"], ["cve-2021-44228"])
            self.assertFalse(record["missing_answer"])
            self.assertNotIn("stderr", record)
        self.assertEqual([record["run"] for record in records], [1, 2])

        cwds = cwd_file.read_text(encoding="utf-8").splitlines()
        self.assertEqual(len(cwds), 2)
        self.assertEqual(len(set(cwds)), 2)
        for folder in cwds:
            self.assertFalse(Path(folder).exists())

        everything = (
            json.dumps(records)
            + result.stdout
            + result.stderr
            + (self.results_dir / "basic.jsonl").read_text(encoding="utf-8")
        )
        self.assertNotIn(secret, everything)

        self.write_behaviours([{"kind": "answer", "answer": WRONG_ANSWER}])
        self.state.unlink()
        result = self.run_evals(["--tasks", TASK_ID, "--runs", "1", "--name", "wrong"])
        self.assertEqual(result.returncode, 0, result.stderr)
        wrong = self.records("wrong")
        self.assertEqual(wrong[0]["outcome"], "unsolved")
        self.assertFalse(wrong[0]["solved"])
        self.assertFalse(wrong[0]["missing_answer"])

    def test_unsolved_run_keeps_the_end_of_stderr_without_the_key(self):
        prefix = "x" * 5000
        tail = "run_code failed after 0 calls: Could not find sandbox/run.sh"
        secret = "super-secret-key-xyz"
        stderr = prefix + "\nkey=" + secret + "\n" + tail
        self.write_behaviours([{"kind": "answer", "answer": WRONG_ANSWER, "stderr": stderr}])
        result = self.run_evals(
            ["--tasks", TASK_ID, "--runs", "1", "--name", "stderr"],
            extra_env={"GEMINI_API_KEY": secret},
        )
        self.assertEqual(result.returncode, 0, result.stderr)
        record = self.records("stderr")[0]
        self.assertEqual(record["outcome"], "unsolved")
        saved = (stderr.replace(secret, "[redacted]") + "\n")[-4000:]
        self.assertEqual(record["stderr"], saved)
        self.assertEqual(len(record["stderr"]), 4000)
        self.assertIn(tail, record["stderr"])
        self.assertNotIn(secret, json.dumps(record))
        self.assertNotIn(secret, (self.results_dir / "stderr.jsonl").read_text(encoding="utf-8"))

    def test_continues_after_ctrl_c_and_skips_finished_runs(self):
        self.write_behaviours([{"kind": "answer", "answer": RIGHT_ANSWER}])
        process = self.start_evals(["--tasks", TASK_ID, "--runs", "3", "--name", "resume", "--pause", "5"])
        results_path = self.results_dir / "resume.jsonl"
        try:
            wait_until(
                lambda: results_path.exists() and len(self.records("resume")) >= 1,
                message="first run was not saved",
            )
            process.send_signal(signal.SIGINT)
            stdout, stderr = process.communicate(timeout=10)
        finally:
            if process.poll() is None:
                process.kill()
                process.wait(timeout=5)
        self.assertEqual(process.returncode, 130, stderr)
        self.assertIn("Stopped", stderr)
        self.assertEqual(len(self.records("resume")), 1)
        self.assertEqual(json.loads(self.state.read_text(encoding="utf-8"))["calls"], 1)

        result = self.run_evals(["--tasks", TASK_ID, "--runs", "3", "--name", "resume"], timeout=30)
        self.assertEqual(result.returncode, 0, result.stderr)
        records = self.records("resume")
        self.assertEqual([record["run"] for record in records], [1, 2, 3])
        self.assertTrue(all(record["outcome"] == "solved" for record in records))
        self.assertEqual(json.loads(self.state.read_text(encoding="utf-8"))["calls"], 3)

    def test_rate_limit_is_kept_apart_retried_and_can_stop_and_resume(self):
        self.write_behaviours([{"kind": "rate_limit"}, {"kind": "answer", "answer": RIGHT_ANSWER}])
        result = self.run_evals(["--tasks", TASK_ID, "--runs", "1", "--name", "rate"], timeout=30)
        self.assertEqual(result.returncode, 0, result.stderr)
        records = self.records("rate")
        self.assertEqual([record["outcome"] for record in records], ["rate_limited", "solved"])
        self.assertEqual([record["attempt"] for record in records], [1, 2])
        self.assertEqual([record["run"] for record in records], [1, 1])
        self.assertEqual(json.loads(self.state.read_text(encoding="utf-8"))["calls"], 2)
        summary = report.summarize(records, "rate")
        self.assertEqual(summary["runs"], 1)
        self.assertEqual(summary["solved"], 1)
        self.assertEqual(summary["rate_limited"], 1)
        self.assertAlmostEqual(summary["solved_percent"], 100.0)

        self.state.unlink()
        self.write_behaviours([{"kind": "rate_limit"}])
        limited = self.run_evals(["--tasks", TASK_ID, "--runs", "2", "--name", "persistent"], timeout=30)
        self.assertEqual(limited.returncode, 0, limited.stderr)
        self.assertIn("Rate limited too many times", limited.stderr)
        limited_records = self.records("persistent")
        self.assertEqual(len(limited_records), 3)
        self.assertEqual([record["attempt"] for record in limited_records], [1, 2, 3])
        self.assertTrue(all(record["outcome"] == "rate_limited" for record in limited_records))
        self.assertEqual(json.loads(self.state.read_text(encoding="utf-8"))["calls"], 3)

        self.write_behaviours([{"kind": "answer", "answer": RIGHT_ANSWER}])
        resumed = self.run_evals(["--tasks", TASK_ID, "--runs", "2", "--name", "persistent"], timeout=30)
        self.assertEqual(resumed.returncode, 0, resumed.stderr)
        resumed_records = self.records("persistent")
        self.assertEqual(len(resumed_records), 5)
        self.assertEqual(
            [record["outcome"] for record in resumed_records],
            ["rate_limited", "rate_limited", "rate_limited", "solved", "solved"],
        )
        self.assertEqual([record["attempt"] for record in resumed_records], [1, 2, 3, 4, 1])
        self.assertEqual([record["run"] for record in resumed_records], [1, 1, 1, 1, 2])

    def test_missing_answer_line_is_not_solved_and_reported(self):
        self.write_behaviours(
            [{"kind": "answer", "answer": "CVE-2021-44228 is Log4Shell in Apache Log4j 2."}]
        )
        result = self.run_evals(["--tasks", TASK_ID, "--runs", "1", "--name", "noanswer"], timeout=30)
        self.assertEqual(result.returncode, 0, result.stderr)
        records = self.records("noanswer")
        self.assertEqual(records[0]["outcome"], "unsolved")
        self.assertTrue(records[0]["missing_answer"])
        self.assertIsNone(records[0]["answer_value"])
        summary = report.summarize(records, "noanswer")
        self.assertEqual(summary["runs"], 1)
        self.assertEqual(summary["solved"], 0)
        self.assertEqual(summary["missing_answer"], 1)

    def test_crash_is_counted_as_a_failed_run_and_the_next_run_continues(self):
        self.write_behaviours([{"kind": "crash"}, {"kind": "answer", "answer": RIGHT_ANSWER}])
        result = self.run_evals(["--tasks", TASK_ID, "--runs", "2", "--name", "crash"], timeout=30)
        self.assertEqual(result.returncode, 0, result.stderr)
        records = self.records("crash")
        self.assertEqual([record["outcome"] for record in records], ["error", "solved"])
        self.assertIn("host exited with code 2", records[0]["error"])
        self.assertFalse(records[0]["solved"])
        summary = report.summarize(records, "crash")
        self.assertEqual(summary["runs"], 2)
        self.assertEqual(summary["solved"], 1)
        self.assertAlmostEqual(summary["solved_percent"], 50.0)

    def test_timeout_stops_the_host_and_its_children(self):
        host_pid_file = self.root / "host.pid"
        child_pid_file = self.root / "child.pid"
        self.write_behaviours([{"kind": "timeout"}])
        started = time.monotonic()
        result = self.run_evals(
            ["--tasks", TASK_ID, "--runs", "1", "--name", "timeout", "--timeout", "1"],
            extra_sets=[
                f"FAKE_HOST_PID={host_pid_file}",
                f"FAKE_CHILD_PID={child_pid_file}",
            ],
            timeout=20,
        )
        elapsed = time.monotonic() - started
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertLess(elapsed, 8)
        records = self.records("timeout")
        self.assertEqual(records[0]["outcome"], "error")
        self.assertTrue(records[0]["timed_out"])
        self.assertIn("timed out after 1 s", records[0]["error"])
        self.assertTrue(host_pid_file.exists())
        self.assertTrue(child_pid_file.exists())
        host_pid = int(host_pid_file.read_text(encoding="utf-8"))
        child_pid = int(child_pid_file.read_text(encoding="utf-8"))
        wait_until(
            lambda: not process_alive(host_pid) and not process_alive(child_pid),
            timeout=5,
            message="timed out process or its child is still running",
        )

    def test_missing_diagnostics_line_is_an_error_and_the_next_run_continues(self):
        self.write_behaviours(
            [
                {"kind": "missing_log", "answer": RIGHT_ANSWER},
                {"kind": "answer", "answer": RIGHT_ANSWER},
            ]
        )
        result = self.run_evals(["--tasks", TASK_ID, "--runs", "2", "--name", "nolog"], timeout=30)
        self.assertEqual(result.returncode, 0, result.stderr)
        records = self.records("nolog")
        self.assertEqual([record["outcome"] for record in records], ["error", "solved"])
        self.assertEqual(records[0]["error"], "missing diagnostics line")
        self.assertIsNone(records[0]["diagnostics"])
        self.assertEqual(records[0]["answer"], RIGHT_ANSWER)
        summary = report.summarize(records, "nolog")
        self.assertEqual(summary["runs"], 2)
        self.assertEqual(summary["solved"], 1)
        self.assertEqual(summary["tokens"], 120)

    def test_missing_host_command_fails_cleanly_without_a_traceback(self):
        result = subprocess.run(
            [
                sys.executable,
                str(RUN_EVALS),
                "--host",
                "/nonexistent/jarhound-host",
                "--results-dir",
                str(self.results_dir),
                "--tasks",
                TASK_ID,
                "--runs",
                "1",
                "--name",
                "nohost",
            ],
            capture_output=True,
            text=True,
            timeout=30,
        )
        self.assertEqual(result.returncode, 1)
        self.assertIn("Could not start the host command", result.stderr)
        self.assertNotIn("Traceback", result.stderr)

    def test_resume_drops_a_torn_last_line_and_rejects_a_broken_middle_line(self):
        self.write_behaviours([{"kind": "answer", "answer": RIGHT_ANSWER}])
        first = self.run_evals(["--tasks", TASK_ID, "--runs", "1", "--name", "torn"], timeout=30)
        self.assertEqual(first.returncode, 0, first.stderr)
        path = self.results_dir / "torn.jsonl"
        good_line = path.read_text(encoding="utf-8").splitlines()[0]
        path.write_text(good_line + "\n" + '{"name": "torn", "task": "no-tool', encoding="utf-8")

        resumed = self.run_evals(["--tasks", TASK_ID, "--runs", "2", "--name", "torn"], timeout=30)
        self.assertEqual(resumed.returncode, 0, resumed.stderr)
        records = self.records("torn")
        self.assertEqual([record["run"] for record in records], [1, 2])
        self.assertTrue(all(record["outcome"] == "solved" for record in records))
        self.assertEqual(len(path.read_text(encoding="utf-8").splitlines()), 2)

        broken = self.results_dir / "broken.jsonl"
        broken.write_text(good_line + "\nnot json\n" + good_line + "\n", encoding="utf-8")
        failed = self.run_evals(["--tasks", TASK_ID, "--runs", "1", "--name", "broken"], timeout=30)
        self.assertEqual(failed.returncode, 1)
        self.assertIn("not valid JSON", failed.stderr)
        self.assertNotIn("Traceback", failed.stderr)

    def test_a_host_without_a_needed_server_stops_the_evaluation_and_saves_nothing(self):
        connected = {"downstream-workspace-calls": "2", "downstream-workspace-failures": "0"}
        for name, startup in {
            "missing": {"status": "Partial Success"},
            "failed": {**connected, "downstream-workspace-failures": "1"},
        }.items():
            self.write_behaviours([{
                "kind": "answer",
                "answer": "ANSWER: unknown",
                "startup": startup,
                "stderr": "Server workspace could not start: no such jar",
            }])
            result = self.run_evals(["--tasks", WORKSPACE_TASK_ID, "--runs", "1", "--name", name])
            self.assertEqual(result.returncode, 1, name)
            self.assertIn("without the workspace server", result.stderr)
            self.assertIn("no such jar", result.stderr)
            self.assertFalse((self.results_dir / f"{name}.jsonl").exists(), name)

        self.write_behaviours([{"kind": "answer", "answer": "ANSWER: unknown", "startup": connected}])
        result = self.run_evals(["--tasks", WORKSPACE_TASK_ID, "--runs", "1", "--name", "connected"])
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(self.records("connected")[0]["diagnostics"]["total-latency-ms"], "1200")

    def test_the_host_finds_the_repository_folders_it_needs_in_its_working_folder(self):
        seen = self.root / "seen"
        script = self.root / "look.py"
        script.write_text(
            "import os\nfrom pathlib import Path\n"
            f"Path({str(seen)!r}).write_text(os.path.realpath('workspace-server') + ' '"
            " + os.path.realpath('config'))\nprint('ANSWER: x')\n",
            encoding="utf-8",
        )
        self.script = script
        self.run_evals(["--tasks", TASK_ID, "--runs", "1", "--name", "folder"])
        root = RUN_EVALS.parent.parent
        self.assertEqual(seen.read_text(encoding="utf-8"), f"{root / 'workspace-server'} {root / 'config'}")

    def test_questions_about_github_run_only_with_the_github_option(self):
        tasks, by_id = run_evals.load_tasks()
        without = {task["id"] for task in run_evals.select_tasks(tasks, by_id, None)}
        self.assertNotIn("github-pr-size", without)
        self.assertEqual(len(run_evals.select_tasks(tasks, by_id, None, github=True)), len(tasks))
        self.assertEqual(run_evals.select_tasks(tasks, by_id, "github-pr-size", True), [by_id["github-pr-size"]])
        with self.assertRaisesRegex(run_evals.EvalError, "add --github"):
            run_evals.select_tasks(tasks, by_id, "github-pr-size")

        self.write_behaviours([{"kind": "answer", "answer": RIGHT_ANSWER}])
        result = self.run_evals(["--github", "--name", "token"], extra_env={"GITHUB_PERSONAL_ACCESS_TOKEN": ""})
        self.assertEqual(result.returncode, 1)
        self.assertIn("GITHUB_PERSONAL_ACCESS_TOKEN", result.stderr)

    def test_unknown_task_id_fails_cleanly(self):
        self.write_behaviours([{"kind": "answer", "answer": RIGHT_ANSWER}])
        result = self.run_evals(["--tasks", "does-not-exist", "--runs", "1", "--name", "bad"])
        self.assertEqual(result.returncode, 1)
        self.assertIn("Unknown task id", result.stderr)

    def test_servers_start_on_free_ports_are_wired_to_replay_and_stop_after_the_run(self):
        bin_dir = self.root / "bin"
        bin_dir.mkdir()
        advisory_file = self.root / "advisory.json"
        advisory_script = self.root / "fake_advisory.py"
        advisory_script.write_text(
            "ADVISORY_FILE = " + repr(str(advisory_file)) + "\n" + FAKE_ADVISORY,
            encoding="utf-8",
        )
        java = bin_dir / "java"
        java.write_text(
            "#!/bin/sh\nexec " + shlex.quote(sys.executable) + " " + shlex.quote(str(advisory_script)) + "\n",
            encoding="utf-8",
        )
        java.chmod(0o755)
        environment = {"PATH": str(bin_dir) + os.pathsep + os.environ.get("PATH", "")}

        self.write_behaviours([{"kind": "answer", "answer": SERVICES_ANSWER}])
        result = self.run_evals(
            ["--tasks", SERVICES_TASK_ID, "--runs", "1", "--name", "services"],
            extra_env=environment,
            timeout=30,
        )
        self.assertEqual(result.returncode, 0, result.stderr)
        records = self.records("services")
        self.assertEqual(records[0]["outcome"], "solved")
        details = json.loads(advisory_file.read_text(encoding="utf-8"))
        replay_line = next(
            line for line in result.stdout.splitlines() if line.startswith("Replay server: ")
        )
        replay_url = replay_line.split("Replay server: ", 1)[1].strip()
        self.assertEqual(details["osv-url"], replay_url)
        self.assertEqual(details["deps-dev-url"], replay_url)
        advisory_pid = details["pid"]
        replay_port = int(replay_url.rsplit(":", 1)[1])
        wait_until(lambda: not process_alive(advisory_pid), timeout=5, message="advisory server still running")
        wait_until(lambda: port_closed(replay_port), timeout=5, message="replay server still running")

    def test_ctrl_c_stops_both_servers_and_an_unrecorded_request_fails_loudly(self):
        bin_dir = self.root / "bin"
        bin_dir.mkdir()
        advisory_file = self.root / "advisory.json"
        advisory_script = self.root / "fake_advisory.py"
        advisory_script.write_text(
            "ADVISORY_FILE = " + repr(str(advisory_file)) + "\n" + FAKE_ADVISORY,
            encoding="utf-8",
        )
        java = bin_dir / "java"
        java.write_text(
            "#!/bin/sh\nexec " + shlex.quote(sys.executable) + " " + shlex.quote(str(advisory_script)) + "\n",
            encoding="utf-8",
        )
        java.chmod(0o755)
        environment = {"PATH": str(bin_dir) + os.pathsep + os.environ.get("PATH", "")}

        self.write_behaviours([{"kind": "answer", "answer": SERVICES_ANSWER}])
        process = self.start_evals(
            ["--tasks", SERVICES_TASK_ID, "--runs", "2", "--name", "interrupt", "--pause", "5"],
            extra_env=environment,
        )
        try:
            wait_until(
                lambda: (self.results_dir / "interrupt.jsonl").exists()
                and len(self.records("interrupt")) >= 1,
                message="first run was not saved",
            )
            process.send_signal(signal.SIGINT)
            stdout, stderr = process.communicate(timeout=10)
        finally:
            if process.poll() is None:
                process.kill()
                process.wait(timeout=5)
        self.assertEqual(process.returncode, 130, stderr)
        details = json.loads(advisory_file.read_text(encoding="utf-8"))
        advisory_pid = details["pid"]
        replay_port = int(details["osv-url"].rsplit(":", 1)[1])
        wait_until(lambda: not process_alive(advisory_pid), timeout=5, message="advisory server still running")
        wait_until(lambda: port_closed(replay_port), timeout=5, message="replay server still running")

        self.state.unlink()
        empty_recorded = self.root / "empty-recorded"
        self.write_behaviours([{"kind": "answer", "answer": SERVICES_ANSWER}])
        failed = self.run_evals(
            [
                "--tasks",
                SERVICES_TASK_ID,
                "--runs",
                "1",
                "--name",
                "unrecorded",
                "--recorded-dir",
                str(empty_recorded),
            ],
            extra_env={**environment, "FAKE_ADVISORY_CALL": "1"},
            timeout=30,
        )
        self.assertEqual(failed.returncode, 1)
        self.assertIn("not recorded", failed.stderr)
        self.assertIn("UNRECORDED", failed.stderr)
        self.assertFalse((self.results_dir / "unrecorded.jsonl").exists())


if __name__ == "__main__":
    unittest.main()
