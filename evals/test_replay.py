from http.client import HTTPConnection
import json
import subprocess
import sys
import tempfile
import threading
import unittest
import urllib.error
import urllib.request
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
import replay  # noqa: E402

REPLAY = Path(__file__).resolve().parent / "replay.py"


class UpstreamHandler(BaseHTTPRequestHandler):
    def do_GET(self):
        self.handle_any()

    def do_POST(self):
        self.handle_any()

    def handle_any(self):
        length = int(self.headers.get("Content-Length") or 0)
        body = self.rfile.read(length) if length > 0 else b""
        self.server.requests.append((self.command, self.path, body))
        if "missing" in self.path:
            status = 404
            payload = {"error": "not found"}
        elif self.path.startswith("/v1/querybatch"):
            status = 200
            payload = {"results": [{"vulns": [{"id": "OSV-2"}]}]}
        elif self.path.startswith("/v1/query"):
            status = 200
            payload = {"vulns": [{"id": "OSV-1", "echo": body.decode("utf-8")}]}
        elif self.path.startswith("/v1/vulns/"):
            status = 200
            payload = {"id": self.path.rsplit("/", 1)[-1]}
        else:
            status = 200
            payload = {"path": self.path, "method": self.command}
        data = json.dumps(payload).encode("utf-8")
        self.send_response(status)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    def log_message(self, format, *args):
        pass


def http(method, url, body=None):
    request = urllib.request.Request(
        url,
        data=body,
        method=method,
        headers={"Content-Type": "application/json"} if body is not None else {},
    )
    try:
        with urllib.request.urlopen(request, timeout=10) as response:
            return response.status, response.read()
    except urllib.error.HTTPError as error:
        body = error.read()
        error.close()
        return error.code, body


def start_replay(args):
    process = subprocess.Popen(
        [sys.executable, str(REPLAY), *args],
        stdout=subprocess.PIPE,
        stderr=subprocess.PIPE,
        text=True,
        bufsize=1,
    )
    line = process.stdout.readline().strip()
    if not line.startswith("http://"):
        process.kill()
        raise AssertionError(f"replay server did not start: {process.stderr.read()}")
    return process, line


def stop_process(process):
    if process.poll() is None:
        process.terminate()
        try:
            process.wait(timeout=5)
        except subprocess.TimeoutExpired:
            process.kill()
            process.wait(timeout=5)
    for stream in (process.stdout, process.stderr):
        if stream:
            stream.close()


class ReplayTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.dir = Path(self.temp.name) / "recorded"
        self.upstream = ThreadingHTTPServer(("127.0.0.1", 0), UpstreamHandler)
        self.upstream.daemon_threads = True
        self.upstream.requests = []
        self.upstream_url = f"http://127.0.0.1:{self.upstream.server_address[1]}"
        self.upstream_thread = threading.Thread(target=self.upstream.serve_forever, daemon=True)
        self.upstream_thread.start()
        self.processes = []

    def tearDown(self):
        for process in self.processes:
            stop_process(process)
        self.upstream.shutdown()
        self.upstream.server_close()
        self.temp.cleanup()

    def test_record_saves_requests_and_answers_and_replay_serves_them(self):
        recorder, record_url = start_replay(
            [
                "--record",
                "--dir",
                str(self.dir),
                "--osv-url",
                self.upstream_url,
                "--deps-dev-url",
                self.upstream_url,
            ]
        )
        self.processes.append(recorder)

        query = json.dumps(
            {
                "version": "2.14.1",
                "package": {"name": "org.apache.logging.log4j:log4j-core", "ecosystem": "Maven"},
            }
        ).encode("utf-8")
        status, body = http("POST", record_url + "/v1/query", query)
        self.assertEqual(status, 200)
        self.assertIn(b"OSV-1", body)

        forwarded = len(self.upstream.requests)
        reordered_same = json.dumps(
            {
                "package": {"ecosystem": "Maven", "name": "org.apache.logging.log4j:log4j-core"},
                "version": "2.14.1",
            }
        ).encode("utf-8")
        status, body = http("POST", record_url + "/v1/query", reordered_same)
        self.assertEqual(status, 200)
        self.assertIn(b"OSV-1", body)
        self.assertEqual(len(self.upstream.requests), forwarded)

        status, body = http(
            "GET",
            record_url + "/v3/systems/maven/packages/org.apache.logging.log4j%3Alog4j-core/versions/2.14.1",
        )
        self.assertEqual(status, 200)
        self.assertIn(b"/v3/systems/maven/packages", body)

        status, body = http(
            "GET", record_url + "/v3/systems/maven/packages/org.example%3Amissing/versions/1.0.0"
        )
        self.assertEqual(status, 404)
        self.assertEqual(json.loads(body), {"error": "not found"})

        status, body = http("POST", record_url + "/v1/querybatch", b'{"queries": []}')
        self.assertEqual(status, 200)
        self.assertIn(b"OSV-2", body)

        status, body = http("GET", record_url + "/v1/vulns/OSV-1")
        self.assertEqual(status, 200)
        self.assertEqual(json.loads(body), {"id": "OSV-1"})

        stop_process(recorder)
        self.processes.remove(recorder)

        recorded_file = self.dir / replay.FILE_NAME
        self.assertTrue(recorded_file.exists())
        saved = json.loads(recorded_file.read_text(encoding="utf-8"))["records"]
        self.assertGreaterEqual(len(saved), 5)
        recorded_paths = {record["request"]["path"] for record in saved.values()}
        self.assertIn("/v1/query", recorded_paths)
        self.assertIn("/v1/querybatch", recorded_paths)
        self.assertIn("/v1/vulns/OSV-1", recorded_paths)
        query_record = next(
            record for record in saved.values() if record["request"]["path"] == "/v1/query"
        )
        self.assertEqual(query_record["request"]["method"], "POST")
        self.assertEqual(query_record["response"]["status"], 200)
        self.assertIn("OSV-1", query_record["response"]["body"])

        replayer, replay_url = start_replay(["--replay", "--dir", str(self.dir)])
        self.processes.append(replayer)

        reordered = json.dumps(
            {
                "package": {"ecosystem": "Maven", "name": "org.apache.logging.log4j:log4j-core"},
                "version": "2.14.1",
            }
        ).encode("utf-8")
        status, body = http("POST", replay_url + "/v1/query", reordered)
        self.assertEqual(status, 200)
        self.assertIn(b"OSV-1", body)

        status, body = http(
            "GET",
            replay_url + "/v3/systems/maven/packages/org.apache.logging.log4j%3Alog4j-core/versions/2.14.1",
        )
        self.assertEqual(status, 200)

        status, body = http(
            "GET", replay_url + "/v3/systems/maven/packages/org.example%3Amissing/versions/1.0.0"
        )
        self.assertEqual(status, 404)
        self.assertEqual(json.loads(body), {"error": "not found"})

        status, body = http("POST", replay_url + "/v1/querybatch", b'{"queries": []}')
        self.assertEqual(status, 200)
        self.assertIn(b"OSV-2", body)

        status, body = http("GET", replay_url + "/v1/vulns/OSV-1")
        self.assertEqual(status, 200)
        self.assertEqual(json.loads(body), {"id": "OSV-1"})

        status, body = http("GET", replay_url + "/v1/vulns/OSV-UNKNOWN")
        self.assertEqual(status, 501)
        self.assertIn(b"UNRECORDED", body)
        line = replayer.stderr.readline()
        self.assertIn("UNRECORDED GET /v1/vulns/OSV-UNKNOWN", line)
        status, body = http("GET", replay_url + "/_jarhound/status")
        self.assertEqual(status, 200)
        unrecorded = json.loads(body)["unrecorded"]
        self.assertEqual(len(unrecorded), 1)
        self.assertIn("UNRECORDED GET /v1/vulns/OSV-UNKNOWN", unrecorded[0])

    def test_chunked_request_bodies_are_read_and_matched(self):
        recorder, record_url = start_replay(
            [
                "--record",
                "--dir",
                str(self.dir),
                "--osv-url",
                self.upstream_url,
                "--deps-dev-url",
                self.upstream_url,
            ]
        )
        self.processes.append(recorder)
        connection = HTTPConnection("127.0.0.1", int(record_url.rsplit(":", 1)[1]))
        body = json.dumps(
            {"package": {"ecosystem": "Maven", "name": "g:a"}, "version": "1.0"}
        ).encode("utf-8")
        connection.request(
            "POST",
            "/v1/query",
            body=iter([body[:10], body[10:]]),
            headers={"Content-Type": "application/json"},
            encode_chunked=True,
        )
        response = connection.getresponse()
        self.assertEqual(response.status, 200)
        self.assertIn(b"OSV-1", response.read())
        connection.close()
        stop_process(recorder)
        self.processes.remove(recorder)

        replayer, replay_url = start_replay(["--replay", "--dir", str(self.dir)])
        self.processes.append(replayer)
        status, response_body = http("POST", replay_url + "/v1/query", body)
        self.assertEqual(status, 200)
        self.assertIn(b"OSV-1", response_body)

    def test_request_key_ignores_json_key_order_and_spaces(self):
        first = replay.request_key(
            "POST", "/v1/query", b'{"version":"2.14.1","package":{"name":"g:a"}}'
        )
        second = replay.request_key(
            "POST", "/v1/query", b'{\n  "package": {"name": "g:a"},\n  "version": "2.14.1"\n}'
        )
        self.assertEqual(first, second)
        self.assertNotEqual(
            first, replay.request_key("POST", "/v1/query", b'{"version":"2.15.0"}')
        )

    def test_replay_with_a_missing_recorded_file_answers_501(self):
        replayer, replay_url = start_replay(["--replay", "--dir", str(self.dir)])
        self.processes.append(replayer)
        status, body = http("POST", replay_url + "/v1/query", b"{}")
        self.assertEqual(status, 501)
        self.assertIn(b"UNRECORDED", body)


if __name__ == "__main__":
    unittest.main()
