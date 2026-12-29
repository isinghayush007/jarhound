"""Runs the evaluation questions against the host and saves every finished run.

Each question is asked several times. Every run gets a fresh temporary working folder, runs
the host as a child process, reads the diagnostics line from jarhound.log and compares the
last ANSWER line with the task's accepted answers. Results are appended to
evals/results/<name>.jsonl as soon as a run finishes, so running the script again continues
where it stopped.
"""

import argparse
import json
import os
import re
import select
import shlex
import signal
import socket
import subprocess
import sys
import tempfile
import threading
import time
import urllib.request
from datetime import datetime, timezone
from pathlib import Path

EVALS_DIR = Path(__file__).resolve().parent
REPO_ROOT = EVALS_DIR.parent
TASKS_FILE = EVALS_DIR / "tasks.json"
RECORDED_DIR = EVALS_DIR / "recorded"
RESULTS_DIR = EVALS_DIR / "results"
HOST_JAR = REPO_ROOT / "host" / "target" / "host.jar"
ADVISORY_JAR = REPO_ROOT / "advisory-server" / "target" / "advisory-server.jar"
SAMPLES_DIR = REPO_ROOT / "samples"

MAX_CONSECUTIVE_RATE_LIMITS = 3
ANSWER_INSTRUCTION = (
    "End with one line in the form `ANSWER: ...`. If it can't be determined, write `ANSWER: unknown`."
)
ANSWER_LINE = re.compile(r"^[\s>*+_`#-]*ANSWER[\s*_`]*:[\s*_`]*(.*?)\s*$", re.IGNORECASE)
# LLMs also write a second name for the same thing in parentheses: "GHSA-... (CVE-...)".
ANSWER_SEPARATOR = re.compile(r"[,()]")
ANSWER_STRIP = "`*\"'\u201c\u201d\u2018\u2019"

DIAGNOSTIC_LINE = re.compile(r" - diagnostics(?:\s|$)")
KEY_VALUE = re.compile(r'([A-Za-z0-9_.-]+)="(.*?)"(?=\s+[A-Za-z0-9_.-]+="|$)')
RATE_LIMIT = re.compile(
    r"HTTP\s*(?:429|503|529)\b|\b(?:429|503|529)\b|rate[ _-]?limit|too many requests|"
    r"resource[_ ]?exhausted|overloaded|high demand|quota",
    re.IGNORECASE,
)


class EvalError(Exception):
    """The evaluation could not run."""


def utc_now():
    return datetime.now(timezone.utc).isoformat(timespec="milliseconds").replace("+00:00", "Z")


def host_question(task):
    """The task question with the shared answer-line instruction added."""
    return f"{task['question']} {ANSWER_INSTRUCTION}"


def normalize_answer_value(value):
    """Trims, lower-cases and removes quotes, markdown marks and a final full stop from one value."""
    text = value.strip().lower()
    for character in ANSWER_STRIP:
        text = text.replace(character, "")
    text = text.strip()
    if text.endswith("."):
        text = text[:-1].strip()
    return text


def parse_answer_line(output):
    """Returns the values on the last ANSWER line as a set, or None when there is no ANSWER line."""
    found = None
    for line in (output or "").splitlines():
        match = ANSWER_LINE.match(line)
        if match:
            found = match
    if found is None:
        return None
    values = [
        value
        for value in (normalize_answer_value(part) for part in ANSWER_SEPARATOR.split(found.group(1)))
        if value
    ]
    if not values:
        return None
    return frozenset(values)


def accepted_answers(task):
    """Returns the task's accepted answers as sets of normalised values."""
    return {
        frozenset(normalize_answer_value(value) for value in answer)
        for answer in task["answer"]
    }


def answers_match(output, task):
    """True when the last ANSWER line is one of the task's accepted answer sets."""
    parsed = parse_answer_line(output)
    return parsed is not None and parsed in accepted_answers(task)


def diagnostics_lines(log_text):
    """Returns the key="value" pairs of every diagnostics line, one dictionary per line."""
    return [
        dict(KEY_VALUE.findall(DIAGNOSTIC_LINE.split(line, maxsplit=1)[1]))
        for line in log_text.splitlines()
        if DIAGNOSTIC_LINE.search(line)
    ]


def parse_diagnostics(log_text):
    """Returns the diagnostics of the question, or None when there are none."""
    # The log also holds the lines of the workspace server; only the line of a question names a model.
    questions = [line for line in diagnostics_lines(log_text) if "model" in line]
    return questions[-1] if questions else None


def check_servers(servers, host_run):
    """Stops the evaluation when the host ran without a server: that measures the setup, not the model."""
    for line in diagnostics_lines(host_run.log_text):
        if line.get("phase") != "startup":
            continue
        for server in sorted(servers):
            if f"downstream-{server}-calls" not in line or line.get(f"downstream-{server}-failures") != "0":
                raise EvalError(f"The host ran without the {server} server:\n{host_run.stderr.strip()}")


def is_rate_limited(diagnostics, stderr_text):
    if diagnostics and diagnostics.get("status") == "Success":
        return False
    parts = []
    if diagnostics:
        parts.append(diagnostics.get("error", ""))
        parts.extend(
            value
            for key, value in diagnostics.items()
            if key.startswith("downstream-") and key.endswith("-errors")
        )
    parts.append(stderr_text or "")
    return RATE_LIMIT.search("\n".join(parts)) is not None


def kill_process_tree(process):
    if process.poll() is not None:
        return
    try:
        os.killpg(os.getpgid(process.pid), signal.SIGKILL)
    except (ProcessLookupError, PermissionError):
        try:
            process.kill()
        except ProcessLookupError:
            pass


def stop_process(process, timeout=5):
    if process.poll() is None:
        try:
            os.killpg(os.getpgid(process.pid), signal.SIGTERM)
        except (ProcessLookupError, PermissionError):
            try:
                process.terminate()
            except ProcessLookupError:
                pass
        try:
            process.wait(timeout=timeout)
        except subprocess.TimeoutExpired:
            try:
                os.killpg(os.getpgid(process.pid), signal.SIGKILL)
            except (ProcessLookupError, PermissionError):
                try:
                    process.kill()
                except ProcessLookupError:
                    pass
            try:
                process.wait(timeout=timeout)
            except subprocess.TimeoutExpired:
                pass


def free_port():
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as sock:
        sock.bind(("127.0.0.1", 0))
        return sock.getsockname()[1]


class ReplayServer:
    """Starts evals/replay.py and keeps what it prints on stderr."""

    def __init__(self, record, recorded_dir):
        command = [
            sys.executable,
            str(EVALS_DIR / "replay.py"),
            "--record" if record else "--replay",
            "--dir",
            str(recorded_dir),
        ]
        self.process = subprocess.Popen(
            command,
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            text=True,
            bufsize=1,
            start_new_session=True,
        )
        try:
            ready, _, _ = select.select([self.process.stdout], [], [], 10)
            line = self.process.stdout.readline() if ready else ""
            if not line.strip().startswith("http://"):
                stop_process(self.process)
                error = self.process.stderr.read() if self.process.stderr else ""
                raise EvalError(
                    "Replay server did not start: " + (error.strip() or "no address printed")
                )
        except BaseException:
            stop_process(self.process)
            raise
        self.url = line.strip()
        self.reader = threading.Thread(target=self._drain_stderr, daemon=True)
        self.reader.start()

    def _drain_stderr(self):
        for _ in self.process.stderr:
            pass

    def unrecorded(self):
        """Asks the replay server synchronously which requests it could not answer."""
        try:
            with urllib.request.urlopen(self.url + "/_jarhound/status", timeout=5) as response:
                return json.loads(response.read().decode("utf-8"))["unrecorded"]
        except (OSError, ValueError) as error:
            raise EvalError(f"Could not ask the replay server about unrecorded requests: {error}")

    def stop(self):
        stop_process(self.process)
        self.reader.join(timeout=1)
        for stream in (self.process.stdout, self.process.stderr):
            try:
                if stream:
                    stream.close()
            except OSError:
                pass


def advisory_environment(replay_url):
    """The advisory server's two source base addresses, both pointing at the replay server."""
    return {
        "JARHOUND_ADVISORY_OSV_URL": replay_url,
        "JARHOUND_ADVISORY_DEPS_DEV_URL": replay_url,
    }


class AdvisoryServer:
    """Starts the advisory server on a free port and points it at the replay server."""

    def __init__(self, replay_url, timeout=60):
        port = free_port()
        environment = os.environ.copy()
        environment["SERVER_PORT"] = str(port)
        environment.update(advisory_environment(replay_url))

        descriptor, log_name = tempfile.mkstemp(prefix="jarhound-advisory-", suffix=".log")
        os.close(descriptor)
        self.log_path = Path(log_name)
        self.log_file = self.log_path.open("wb")
        try:
            self.process = subprocess.Popen(
                ["java", "-jar", str(ADVISORY_JAR)],
                env=environment,
                stdout=self.log_file,
                stderr=subprocess.STDOUT,
                start_new_session=True,
            )
        except OSError as error:
            self.log_file.close()
            self.log_path.unlink(missing_ok=True)
            raise EvalError(f"Could not start the advisory server: {error}")
        deadline = time.monotonic() + timeout
        try:
            while time.monotonic() < deadline:
                if self.process.poll() is not None:
                    raise EvalError(
                        f"Advisory server exited with code {self.process.returncode}:\n{self._tail()}"
                    )
                try:
                    with socket.create_connection(("127.0.0.1", port), timeout=0.2):
                        self.url = f"http://127.0.0.1:{port}/mcp"
                        return
                except OSError:
                    time.sleep(0.1)
            raise EvalError(f"Advisory server did not start within {timeout:.0f} s:\n{self._tail()}")
        except BaseException:
            self.stop()
            raise

    def _tail(self, lines=20):
        self.log_file.flush()
        text = self.log_path.read_text(encoding="utf-8", errors="replace")
        return "\n".join(text.splitlines()[-lines:])

    def stop(self):
        stop_process(self.process)
        try:
            self.log_file.close()
        except OSError:
            pass
        try:
            self.log_path.unlink()
        except OSError:
            pass


class HostRun:
    def __init__(self, exit_code, timed_out, stdout, stderr, log_text, duration_ms):
        self.exit_code = exit_code
        self.timed_out = timed_out
        self.stdout = stdout
        self.stderr = stderr
        self.log_text = log_text
        self.duration_ms = duration_ms


def run_host(command, question, environment, timeout):
    """Runs one question in a fresh temporary folder and returns what the host produced."""
    started = time.monotonic()
    with tempfile.TemporaryDirectory(prefix="jarhound-eval-") as folder:
        # The host's configuration names these relative to the working folder.
        for name in ("workspace-server", "config"):
            (Path(folder) / name).symlink_to(REPO_ROOT / name)
        try:
            process = subprocess.Popen(
                command + [question],
                cwd=folder,
                env=environment,
                stdout=subprocess.PIPE,
                stderr=subprocess.PIPE,
                text=True,
                start_new_session=True,
            )
        except OSError as error:
            raise EvalError(f"Could not start the host command: {error}")
        timed_out = False
        try:
            stdout, stderr = process.communicate(timeout=timeout)
        except subprocess.TimeoutExpired:
            timed_out = True
            kill_process_tree(process)
            try:
                stdout, stderr = process.communicate(timeout=5)
            except subprocess.TimeoutExpired:
                stdout, stderr = "", ""
        except BaseException:
            kill_process_tree(process)
            try:
                process.communicate(timeout=5)
            except Exception:
                pass
            raise
        log_path = Path(folder) / "jarhound.log"
        log_text = log_path.read_text(encoding="utf-8", errors="replace") if log_path.exists() else ""
    duration_ms = int((time.monotonic() - started) * 1000)
    return HostRun(process.returncode, timed_out, stdout or "", stderr or "", log_text, duration_ms)


def redact_keys(text, environment):
    """Replaces API key values from the host environment so saved stderr never holds one."""
    for name, value in environment.items():
        upper = name.upper()
        if value and ("API_KEY" in upper or "APIKEY" in upper):
            text = text.replace(value, "[redacted]")
    return text


def build_record(task, run_index, attempt, host_run, args, environment=None):
    """Turns one host run into a result record: outcome, answer, metrics and error."""
    diagnostics = parse_diagnostics(host_run.log_text)
    answer = host_run.stdout.strip()
    parsed_answer = parse_answer_line(answer)
    missing_answer = parsed_answer is None
    model = None
    if diagnostics and diagnostics.get("model"):
        model = diagnostics["model"]
    elif args.model:
        model = args.model

    error = None
    if host_run.timed_out:
        outcome = "error"
        error = f"timed out after {args.timeout:g} s"
    elif host_run.exit_code != 0 or not answer:
        if is_rate_limited(diagnostics, host_run.stderr):
            outcome = "rate_limited"
            error = (diagnostics or {}).get("error") or "rate limited"
        else:
            outcome = "error"
            if host_run.exit_code != 0:
                error = (diagnostics or {}).get("error") or f"host exited with code {host_run.exit_code}"
            else:
                error = "host returned an empty answer"
    elif diagnostics is None:
        outcome = "error"
        error = "missing diagnostics line"
    else:
        outcome = "solved" if parsed_answer in accepted_answers(task) else "unsolved"

    record = {
        "name": args.name,
        "task": task["id"],
        "run": run_index,
        "attempt": attempt,
        "outcome": outcome,
        "solved": outcome == "solved",
        "answer": answer,
        "answer_value": sorted(parsed_answer) if parsed_answer is not None else None,
        "missing_answer": missing_answer,
        "model": model,
        "exit_code": host_run.exit_code,
        "timed_out": host_run.timed_out,
        "finished_at": utc_now(),
        "duration_ms": host_run.duration_ms,
        "diagnostics": diagnostics,
        "error": error,
    }
    if outcome != "solved":
        record["stderr"] = redact_keys(host_run.stderr, environment or {})[-4000:]
    return record


class ResultsLog:
    """Appends runs immediately to a JSONL file and loads earlier runs when resuming."""

    def __init__(self, path):
        self.path = Path(path)
        self.records = []
        self.needs_newline = False
        if not self.path.exists():
            return
        raw_lines = self.path.read_text(encoding="utf-8").splitlines(keepends=True)
        valid_lines = []
        for number, raw in enumerate(raw_lines, 1):
            line = raw.rstrip("\r\n")
            if not line.strip():
                valid_lines.append(raw)
                continue
            try:
                record = json.loads(line)
            except json.JSONDecodeError as error:
                if all(not rest.strip() for rest in raw_lines[number:]):
                    # A hard kill can leave a partial last line; drop it so appending stays valid.
                    self.path.write_text("".join(valid_lines), encoding="utf-8")
                    break
                raise EvalError(f"{self.path}:{number}: not valid JSON: {error}")
            self.records.append(record)
            valid_lines.append(raw)
        else:
            if raw_lines and not raw_lines[-1].endswith(("\n", "\r")):
                self.needs_newline = True

    def completed(self):
        return {
            (record.get("task"), record.get("run"))
            for record in self.records
            if record.get("outcome") != "rate_limited"
        }

    def next_attempt(self, task_id, run_index):
        return (
            sum(
                1
                for record in self.records
                if record.get("task") == task_id and record.get("run") == run_index
            )
            + 1
        )

    def append(self, record):
        self.path.parent.mkdir(parents=True, exist_ok=True)
        with self.path.open("a", encoding="utf-8") as file:
            prefix = "\n" if self.needs_newline else ""
            file.write(prefix + json.dumps(record, ensure_ascii=False) + "\n")
            file.flush()
            os.fsync(file.fileno())
        self.needs_newline = False
        self.records.append(record)


def load_tasks(path=TASKS_FILE):
    data = json.loads(Path(path).read_text(encoding="utf-8"))
    tasks = data["tasks"]
    return tasks, {task["id"]: task for task in tasks}


def select_tasks(tasks, by_id, requested, github=False):
    """Returns the requested tasks, or all; the ones about GitHub only when its server is connected."""
    if not requested:
        return [task for task in tasks if github or "github" not in task["needs"]]
    ids = [part.strip() for part in requested.split(",") if part.strip()]
    unknown = [task_id for task_id in ids if task_id not in by_id]
    if unknown:
        raise EvalError(
            f"Unknown task id(s): {', '.join(unknown)}. Known ids: {', '.join(by_id)}"
        )
    selected = [by_id[task_id] for task_id in ids]
    if not github and any("github" in task["needs"] for task in selected):
        raise EvalError("These questions need GitHub's server: add --github")
    return selected


def parse_sets(values):
    parsed = {}
    for value in values:
        if "=" not in value:
            raise EvalError("--set expects KEY=VALUE")
        key, setting = value.split("=", 1)
        if not key:
            raise EvalError("--set expects KEY=VALUE")
        parsed[key] = setting
    return parsed


def host_environment(args, advisory_url, extra):
    environment = os.environ.copy()
    environment["JARHOUND_WORKSPACE"] = str(SAMPLES_DIR)
    if advisory_url:
        environment["JARHOUND_ADVISORY_URL"] = advisory_url
    if args.github:
        environment["SPRING_PROFILES_ACTIVE"] = "github"
    environment.update(extra)
    if args.model:
        environment["JARHOUND_LLM_MODEL"] = args.model
    return environment


def parse_args(argv=None):
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--runs", type=int, default=3, help="times to run each question (default 3)")
    parser.add_argument("--tasks", help="comma-separated task ids (default all)")
    parser.add_argument("--name", default="baseline", help="name of the results file under evals/results")
    parser.add_argument(
        "--github",
        action="store_true",
        help="connect GitHub's MCP server for every question and include the questions that need it",
    )
    parser.add_argument("--model", help="model to pass to the host as JARHOUND_LLM_MODEL")
    parser.add_argument(
        "--set",
        action="append",
        default=[],
        metavar="KEY=VALUE",
        help="extra environment variable for the host (repeatable)",
    )
    parser.add_argument("--pause", type=float, default=0.0, help="seconds between runs (default 0)")
    parser.add_argument("--timeout", type=float, default=180.0, help="seconds per run (default 180)")
    parser.add_argument(
        "--host",
        default=shlex.join(["java", "-jar", str(HOST_JAR)]),
        help="host command, before the question argument",
    )
    parser.add_argument(
        "--results-dir",
        type=Path,
        default=RESULTS_DIR,
        help="folder for <name>.jsonl",
    )
    parser.add_argument(
        "--record",
        action="store_true",
        help="replay known answers and fetch and save only missing ones from OSV.dev and deps.dev",
    )
    parser.add_argument(
        "--recorded-dir",
        type=Path,
        default=RECORDED_DIR,
        help="folder holding recorded.json",
    )
    return parser.parse_args(argv)


def run_evaluation(args):
    """Starts the servers a selected task needs, runs the missing questions and saves each run."""
    if args.runs < 1:
        raise EvalError("--runs must be at least 1")
    if args.timeout <= 0:
        raise EvalError("--timeout must be positive")
    command = shlex.split(args.host)
    if not command:
        raise EvalError("--host is empty")

    tasks, by_id = load_tasks()
    selected = select_tasks(tasks, by_id, args.tasks, args.github)
    if args.github and not os.environ.get("GITHUB_PERSONAL_ACCESS_TOKEN"):
        raise EvalError("--github needs the environment variable GITHUB_PERSONAL_ACCESS_TOKEN")
    extra = parse_sets(args.set)
    results_path = args.results_dir / f"{args.name}.jsonl"
    log = ResultsLog(results_path)
    completed = log.completed()
    needed_servers = {server for task in selected for server in task.get("needs", [])}
    if args.github:
        needed_servers.add("github")

    replay = None
    advisory = None
    try:
        if "advisory" in needed_servers:
            replay = ReplayServer(args.record, args.recorded_dir)
            advisory = AdvisoryServer(replay.url)
            print(f"Replay server: {replay.url}", flush=True)
            print(f"Advisory server: {advisory.url}", flush=True)

        environment = host_environment(args, advisory.url if advisory else None, extra)
        invoked = 0
        stop_for_rate_limit = False
        for task in selected:
            if stop_for_rate_limit:
                break
            for run_index in range(1, args.runs + 1):
                if (task["id"], run_index) in completed:
                    continue
                if stop_for_rate_limit:
                    break
                consecutive_rate_limits = 0
                while True:
                    if replay is not None and replay.unrecorded():
                        raise EvalError(
                            "The replay server got a request that was not recorded:\n"
                            + "\n".join(replay.unrecorded())
                        )
                    if args.pause > 0 and invoked > 0:
                        time.sleep(args.pause)
                    host_run = run_host(command, host_question(task), environment, args.timeout)
                    invoked += 1
                    if replay is not None and replay.unrecorded():
                        raise EvalError(
                            "The replay server got a request that was not recorded:\n"
                            + "\n".join(replay.unrecorded())
                        )
                    # All needed servers, for every question: without the tools of one, the prompt is
                    # shorter and the token counts are too low, also when the question does not use it.
                    check_servers(needed_servers, host_run)
                    attempt = log.next_attempt(task["id"], run_index)
                    record = build_record(task, run_index, attempt, host_run, args, environment)
                    log.append(record)
                    if record["outcome"] == "rate_limited":
                        consecutive_rate_limits += 1
                        print(
                            f"{task['id']} run {run_index}: rate limited (attempt {attempt})",
                            file=sys.stderr,
                            flush=True,
                        )
                        if consecutive_rate_limits >= MAX_CONSECUTIVE_RATE_LIMITS:
                            print(
                                "Rate limited too many times; stopping. "
                                "Run again with the same --name to continue.",
                                file=sys.stderr,
                                flush=True,
                            )
                            stop_for_rate_limit = True
                            break
                        continue
                    detail = f" ({record['error']})" if record.get("error") else ""
                    print(f"{task['id']} run {run_index}: {record['outcome']}{detail}", flush=True)
                    break
        print(f"Saved results to {results_path}", flush=True)
        return 0
    finally:
        if advisory is not None:
            advisory.stop()
        if replay is not None:
            replay.stop()


def _stop_on_sigterm(signum, frame):
    raise KeyboardInterrupt()


def main(argv=None):
    try:
        signal.signal(signal.SIGTERM, _stop_on_sigterm)
    except (ValueError, OSError):
        pass
    try:
        return run_evaluation(parse_args(argv))
    except KeyboardInterrupt:
        print("Stopped. Run again with the same --name to continue.", file=sys.stderr)
        return 130
    except EvalError as error:
        print(f"Error: {error}", file=sys.stderr)
        return 1


if __name__ == "__main__":
    sys.exit(main())
