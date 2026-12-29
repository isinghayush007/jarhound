"""Stands in for OSV.dev and deps.dev during the evaluation.

With --replay, answers come only from evals/recorded/ and an unknown request gets 501 and is
printed to stderr. With --record, known requests are replayed too, and only missing requests are
passed to the real sources and saved under evals/recorded/.
"""

import argparse
import base64
import hashlib
import json
import os
import sys
import threading
import urllib.error
import urllib.request
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

DEFAULT_DIR = Path(__file__).resolve().parent / "recorded"
FILE_NAME = "recorded.json"
DEFAULT_OSV_URL = "https://api.osv.dev"
DEFAULT_DEPS_DEV_URL = "https://api.deps.dev"


def canonical_body(body):
    """Normalises a JSON body so key order and whitespace do not change the recorded key."""
    if not body:
        return ""
    try:
        return json.dumps(json.loads(body.decode("utf-8")), sort_keys=True, separators=(",", ":"))
    except (UnicodeDecodeError, json.JSONDecodeError):
        return base64.b64encode(body).decode("ascii")


def request_key(method, path, body):
    return f"{method.upper()} {path} {hashlib.sha256(canonical_body(body).encode('utf-8')).hexdigest()}"


def is_osv_path(path):
    return path == "/v1" or path.startswith("/v1/")


class RecordedStore:
    """The recorded responses in one JSON file, safe to use from several request threads."""

    def __init__(self, directory):
        self.path = Path(directory) / FILE_NAME
        self.lock = threading.Lock()
        self.records = {}
        if self.path.exists():
            data = json.loads(self.path.read_text(encoding="utf-8"))
            self.records = data.get("records", {})

    def get(self, key):
        with self.lock:
            return self.records.get(key)

    def put(self, key, record):
        with self.lock:
            self.records[key] = record
            self._save()

    def _save(self):
        self.path.parent.mkdir(parents=True, exist_ok=True)
        temporary = self.path.with_suffix(".tmp")
        text = json.dumps({"records": self.records}, indent=2, sort_keys=True, ensure_ascii=False)
        temporary.write_text(text + "\n", encoding="utf-8")
        os.replace(temporary, self.path)


def encode_body(data):
    try:
        return {"body": data.decode("utf-8")}
    except UnicodeDecodeError:
        return {"body_base64": base64.b64encode(data).decode("ascii")}


def decode_body(saved):
    if "body_base64" in saved:
        return base64.b64decode(saved["body_base64"])
    return saved.get("body", "").encode("utf-8")


def forward(method, path, headers, body, base_url):
    url = base_url.rstrip("/") + path
    request = urllib.request.Request(
        url,
        data=body if body else None,
        method=method,
    )
    for header in ("Content-Type", "Accept"):
        if headers.get(header):
            request.add_header(header, headers.get(header))
    try:
        with urllib.request.urlopen(request, timeout=60) as response:
            return response.status, response.headers.get("Content-Type", ""), response.read()
    except urllib.error.HTTPError as error:
        return error.code, error.headers.get("Content-Type", ""), error.read()


class ReplayHandler(BaseHTTPRequestHandler):
    server_version = "jarhound-replay"

    # Any method is handled the same way, so new endpoints need no changes here.
    def __getattr__(self, name):
        if name.startswith("do_"):
            return self.handle_any_request
        raise AttributeError(name)

    def log_message(self, format, *args):
        pass

    def read_body(self):
        """Reads a request body, including one sent with chunked transfer encoding."""
        if "chunked" in (self.headers.get("Transfer-Encoding") or "").lower():
            chunks = []
            while True:
                line = self.rfile.readline().strip()
                size = int(line.split(b";", 1)[0], 16)
                if size == 0:
                    while True:
                        trailer = self.rfile.readline()
                        if trailer in (b"\r\n", b"\n", b""):
                            break
                    break
                chunks.append(self.rfile.read(size))
                self.rfile.read(2)
            return b"".join(chunks)
        length = int(self.headers.get("Content-Length") or 0)
        return self.rfile.read(length) if length > 0 else b""

    def handle_any_request(self):
        """Answers from the recorded file in --replay, or forwards and records in --record."""
        body = self.read_body()
        method = self.command.upper()
        path = self.path
        key = request_key(method, path, body)

        if method == "GET" and path == "/_jarhound/status":
            with self.server.unrecorded_lock:
                unrecorded = list(self.server.unrecorded)
            self.respond(
                200,
                "application/json",
                json.dumps({"unrecorded": unrecorded}).encode("utf-8"),
            )
            return

        record = self.server.store.get(key)
        if record is not None:
            response = record["response"]
            content_type = response.get("headers", {}).get("Content-Type", "application/json")
            self.respond(response["status"], content_type, decode_body(response))
            return

        if self.server.mode == "replay":
            message = f"UNRECORDED {method} {path} {body.decode('utf-8', 'replace')}"
            with self.server.unrecorded_lock:
                self.server.unrecorded.append(message)
            print(message, file=sys.stderr, flush=True)
            self.respond(501, "text/plain; charset=utf-8", (message + "\n").encode("utf-8"))
            return

        base_url = self.server.osv_url if is_osv_path(path) else self.server.deps_dev_url
        try:
            status, content_type, data = forward(method, path, self.headers, body, base_url)
        except Exception as error:
            print(f"RECORD FAILED {method} {path}: {error}", file=sys.stderr, flush=True)
            self.respond(502, "text/plain; charset=utf-8", f"upstream failed: {error}\n".encode("utf-8"))
            return

        saved_response = {"status": status, "headers": {}, **encode_body(data)}
        if content_type:
            saved_response["headers"]["Content-Type"] = content_type
        saved_request = {"method": method, "path": path, "body": body.decode("utf-8", "replace")}
        self.server.store.put(key, {"request": saved_request, "response": saved_response})
        self.respond(status, content_type or "application/json", data)

    def respond(self, status, content_type, data):
        """Writes one HTTP response with its status, content type and body."""
        self.send_response(status)
        self.send_header("Content-Type", content_type)
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)


def parse_args(argv):
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    mode = parser.add_mutually_exclusive_group(required=True)
    mode.add_argument(
        "--record",
        action="store_true",
        help="replay known requests and fetch and save the answers of missing ones",
    )
    mode.add_argument("--replay", action="store_true", help="answer only from the recorded files")
    parser.add_argument("--port", type=int, default=0, help="port to listen on (0 picks a free port)")
    parser.add_argument("--dir", type=Path, default=DEFAULT_DIR, help="folder holding recorded.json")
    parser.add_argument("--osv-url", default=DEFAULT_OSV_URL, help="real OSV.dev base URL for --record")
    parser.add_argument("--deps-dev-url", default=DEFAULT_DEPS_DEV_URL, help="real deps.dev base URL for --record")
    return parser.parse_args(argv)


def main(argv=None):
    args = parse_args(argv)
    server = ThreadingHTTPServer(("127.0.0.1", args.port), ReplayHandler)
    server.daemon_threads = True
    server.mode = "record" if args.record else "replay"
    server.store = RecordedStore(args.dir)
    server.osv_url = args.osv_url
    server.deps_dev_url = args.deps_dev_url
    server.unrecorded = []
    server.unrecorded_lock = threading.Lock()
    print(f"http://127.0.0.1:{server.server_address[1]}", flush=True)
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        pass
    finally:
        server.server_close()
    return 0


if __name__ == "__main__":
    sys.exit(main())
