#!/usr/bin/env python3
"""Measures what the host's cache and the servers' change notices save.

No LLM is needed: a small scripted one answers with "NEW" when a question carries the
changed file and with "OLD" otherwise, so the numbers don't depend on a model.
"""

import argparse
import http.server
import json
import os
import re
import shutil
import statistics
import subprocess
import tempfile
import threading
import time
from pathlib import Path

from run_evals import (
    EVALS_DIR, HOST_JAR, REPO_ROOT, SAMPLES_DIR, AdvisoryServer, EvalError, ReplayServer,
    diagnostics_lines, stop_process)

ATTACHED = [
    "@repo://storefront-service/pom.xml",
    "@repo://storefront-service/dependencies",
    "@vulns://org.apache.logging.log4j/log4j-core/2.14.1",
]
OLD_VERSION, NEW_VERSION = "2.14.1", "2.25.4"


class ScriptedLlm(http.server.BaseHTTPRequestHandler):
    def log_message(self, *_):
        pass

    def do_POST(self):
        request = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
        question = request["messages"][-1]["content"]
        answer = "NEW" if f"<version>{NEW_VERSION}</version>" in question else "OLD"
        body = json.dumps({
            "choices": [{"index": 0, "finish_reason": "stop",
                         "message": {"role": "assistant", "content": answer}}],
            "usage": {"prompt_tokens": 1, "completion_tokens": 1, "total_tokens": 2},
        }).encode()
        self.send_response(200)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)


class Session:
    """One interactive host with its own copy of the samples."""

    def __init__(self, llm_url, advisory_url, cache, notices):
        self.folder = Path(tempfile.mkdtemp(prefix="jarhound-cache-"))
        self.workspace = self.folder / "samples"
        shutil.copytree(SAMPLES_DIR, self.workspace)
        for name in ("workspace-server", "config"):
            (self.folder / name).symlink_to(REPO_ROOT / name)
        environment = dict(
            os.environ, JARHOUND_WORKSPACE=str(self.workspace), JARHOUND_ADVISORY_URL=advisory_url,
            JARHOUND_LLM_BASE_URL=llm_url, JARHOUND_LLM_API_KEY="not-a-real-key",
            JARHOUND_CACHE=str(cache).lower(), JARHOUND_NOTICES=str(notices).lower())
        self.process = subprocess.Popen(
            ["java", "-jar", str(HOST_JAR)], cwd=self.folder, env=environment, text=True, bufsize=1,
            stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, start_new_session=True)

    def ask(self, question):
        self.process.stdin.write(question + "\n")
        self.process.stdin.flush()
        for line in self.process.stdout:
            if line.strip() in ("OLD", "NEW"):
                return line.strip()
        raise EvalError("The host ended before it answered")

    def close(self):
        """Ends the host and returns the diagnostics of every question."""
        self.process.stdin.close()
        try:
            self.process.wait(timeout=20)
        except subprocess.TimeoutExpired:
            stop_process(self.process)
        log = (self.folder / "jarhound.log").read_text(encoding="utf-8")
        shutil.rmtree(self.folder)
        return [line for line in diagnostics_lines(log) if "llm-requests" in line]


def repeated_reads(llm_url, advisory_url, questions, cache):
    """Asks questions that attach the same three resources; returns server calls and time in ms."""
    session = Session(llm_url, advisory_url, cache, notices=cache)
    try:
        for _ in range(questions):
            session.ask("Is this safe? " + " ".join(ATTACHED))
    finally:
        lines = session.close()
    calls = sum(int(value) for line in lines for key, value in line.items()
                if re.fullmatch(r"downstream-(workspace|advisory)-calls", key))
    return calls, sum(int(line["total-latency-ms"]) for line in lines)


def old_data_ms(llm_url, advisory_url, notices, limit_s):
    """Saves a changed pom.xml and asks twice a second until the LLM gets the new text."""
    session = Session(llm_url, advisory_url, cache=True, notices=notices)
    question = "Which version? @repo://orders-service/pom.xml"
    try:
        session.ask(question)
        pom = session.workspace / "orders-service" / "pom.xml"
        text = pom.read_text(encoding="utf-8")
        if OLD_VERSION not in text:
            raise EvalError(f"{pom} has no version {OLD_VERSION}")
        time.sleep(2)
        pom.write_text(text.replace(OLD_VERSION, NEW_VERSION), encoding="utf-8")
        saved = time.monotonic()
        while session.ask(question) != "NEW":
            if time.monotonic() - saved > limit_s:
                raise EvalError(f"Still old after {limit_s} s")
            time.sleep(0.05 if notices else 0.5)
        return round((time.monotonic() - saved) * 1000)
    finally:
        session.close()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--questions", type=int, default=20, help="questions in one session")
    parser.add_argument("--runs", type=int, default=5)
    parser.add_argument(
        "--time-limit-alone", action="store_true",
        help="also measure one change without notices; waits for the pom.xml time limit, 10 minutes")
    args = parser.parse_args()

    llm = http.server.ThreadingHTTPServer(("127.0.0.1", 0), ScriptedLlm)
    threading.Thread(target=llm.serve_forever, daemon=True).start()
    llm_url = f"http://127.0.0.1:{llm.server_port}"
    replay = ReplayServer(False, EVALS_DIR / "recorded")
    advisory = None
    try:
        advisory = AdvisoryServer(replay.url)
        print(f"| {args.questions} questions about the same three resources | Server calls | Total time |")
        print("| --- | ---: | ---: |")
        for cache in (False, True):
            runs = [repeated_reads(llm_url, advisory.url, args.questions, cache) for _ in range(args.runs)]
            calls, millis = (statistics.median(column) for column in zip(*runs))
            print(f"| Cache {'on' if cache else 'off'} | {calls:.0f} | {millis / 1000:.1f} s |", flush=True)
        print("\n| After saving a pom.xml | Old text used for |\n| --- | ---: |")
        runs = [old_data_ms(llm_url, advisory.url, True, 60) for _ in range(args.runs)]
        print(f"| With change notices | {statistics.median(runs) / 1000:.1f} s |", flush=True)
        if args.time_limit_alone:
            millis = old_data_ms(llm_url, advisory.url, False, 700)
            print(f"| Time limit alone | {millis / 1000:.0f} s |")
    finally:
        if advisory:
            advisory.stop()
        replay.stop()
        llm.shutdown()


if __name__ == "__main__":
    main()
