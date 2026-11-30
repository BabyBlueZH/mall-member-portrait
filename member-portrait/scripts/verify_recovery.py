"""Exercise JVM crash recovery and OpenAI-compatible HTTP behavior using an isolated file DB."""
import argparse
from concurrent.futures import ThreadPoolExecutor
from datetime import datetime, timezone
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import os
from pathlib import Path
import socket
import subprocess
import tempfile
import threading
import time
from urllib.error import URLError
from urllib.request import Request, urlopen


class ModelStub(BaseHTTPRequestHandler):
    def do_POST(self):
        payload = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
        assert self.path == "/v1/chat/completions"
        assert self.headers["Authorization"] == "Bearer verify-local"
        prompts = json.loads(payload["messages"][1]["content"])
        assert payload["max_tokens"] == 200 * len(prompts)
        self.server.calls.append(payload)
        status = self.server.model_status
        self.send_response(status)
        self.send_header("Content-Type", "application/json")
        self.end_headers()
        if status == 200:
            content = json.dumps({"summaries": [{"id": item["id"], "text": f"Profile {item['id']}"}
                                                for item in reversed(prompts)]})
            self.wfile.write(json.dumps({"choices": [{"message": {"content": content}}]}).encode())

    def log_message(self, fmt, *args):
        pass


def wait_for(check, description, timeout=45):
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        value = check()
        if value:
            return value
        time.sleep(0.10)
    raise AssertionError(f"Timed out waiting for {description}")


def verify(jar, folder, model):
    with socket.socket() as sock:
        sock.bind(("127.0.0.1", 0))
        port = sock.getsockname()[1]
    url = f"http://127.0.0.1:{port}/api/portrait"
    env = {**os.environ, "PORTRAIT_MODEL_API_KEY": "verify-local",
           "PORTRAIT_MODEL_BASE_URL": f"http://127.0.0.1:{model.server_port}/v1",
           "PORTRAIT_MODEL_NAME": "test-model"}
    process = None

    def api(path, data=None):
        body = json.dumps(data).encode("utf-8") if data is not None else None
        req = Request(url + path, data=body, headers={"Content-Type": "application/json"})
        with urlopen(req, timeout=10) as response:
            return json.load(response)

    def ready():
        if process.poll() is not None:
            raise AssertionError(f"Java exited with {process.returncode}")
        try:
            api("/members")
            return True
        except URLError:
            return False

    def start(log):
        nonlocal process
        process = subprocess.Popen([
            "java", "-jar", str(jar), f"--server.port={port}", "--server.address=127.0.0.1",
            f"--spring.datasource.url=jdbc:h2:file:{(folder / 'state').as_posix()};WRITE_DELAY=0",
            "--portrait.worker.page-size=1", "--portrait.worker.delay-ms=400"
        ], cwd=folder, env=env, stdout=log, stderr=subprocess.STDOUT,
           creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0))
        wait_for(ready, "service startup")

    def stop():
        if process is not None and process.poll() is None:
            process.kill()
            process.wait(timeout=15)

    def submit():
        return api("/jobs", {"memberId": "M001"})["id"]

    def finished(job_id, member="M001"):
        def check():
            result = api(f"/jobs/{job_id}")
            if result["status"] == "FAILED":
                raise AssertionError(result)
            return result["status"] == "SUCCEEDED"
        wait_for(check, f"job {job_id}")
        snapshot = api(f"/members/{member}")
        assert snapshot["jobId"] == job_id
        return snapshot

    try:
        with (folder / "java.log").open("wb") as log:
            start(log)
            assert api("/demo", {})["inserted"] == 4
            with ThreadPoolExecutor(max_workers=6) as pool:
                ids = list(pool.map(lambda _: submit(), range(6)))
            assert len(set(ids)) == 1, ids
            first = ids[0]
            checkpoint = wait_for(
                lambda: (s if (s := api(f"/jobs/{first}"))["status"] == "RUNNING"
                         and 0 < s["progress"] < 100 else None), "committed checkpoint")
            stop()
            assert len(model.calls) == 0
            start(log)
            result = finished(first)
            assert (result["views"], result["payments"], result["summaryMode"]) == (3, 1, "MODEL")
            assert len(model.calls) == 1
            print(f"Crash at {checkpoint['progress']}%, resume same job #{first}: 3 views / 1 payment; "
                  f"6 submissions coalesced, provider calls={len(model.calls)}.")

            assert api("/demo", {})["duplicates"] == 4
            cached = finished(submit())
            assert cached["summaryCached"] and len(model.calls) == 1
            print("Replay: four duplicates. Identical aggregate served from cache, zero additional HTTP calls.")

            event = {"source": "demo-order", "eventId": "P-retry", "externalId": "BUY-42",
                     "type": "PAY", "category": "test", "product": "stub product",
                     "occurredAt": datetime.now(timezone.utc).isoformat()}
            assert api("/import", {"members": [], "events": [event]})["inserted"] == 1
            model.model_status = 503
            fallback = finished(submit())
            assert (fallback["payments"], fallback["summaryMode"], fallback["summaryCached"]) == (2, "FALLBACK", False)
            assert len(model.calls) == 2
            model.model_status = 200
            retry = finished(submit())
            assert (retry["summaryMode"], retry["summaryCached"]) == ("MODEL", False)
            assert len(model.calls) == 3
            print("Provider returned 503: deterministic fallback published. Next submission retried once successfully.")

            members = [{"source": "batch-test", "externalId": m, "memberId": m}
                       for m in ("B1", "B2", "B3", "B0")]
            events = [dict(event, source="batch-test", eventId=m, externalId=m, category=category)
                      for m, category in (("B1", "outdoor"), ("B2", "computer"), ("B3", "outdoor"))]
            before = len(model.calls)
            assert api("/import", {"members": members, "events": events})["inserted"] == 3
            jobs = api("/jobs/batch", {"memberIds": ["B1", "B2", "B3", "B0"]})
            snapshots = [finished(job["id"], job["memberId"]) for job in jobs]
            assert len(model.calls) == before + 1
            assert model.calls[-1]["max_tokens"] == 400
            assert [s["summary"] for s in snapshots[:3]] == ["Profile 0", "Profile 1", "Profile 0"]
            assert snapshots[2]["summaryCached"] and snapshots[-1]["summaryMode"] == "LOCAL"
            for job in api("/jobs/batch", {"memberIds": ["B1", "B2", "B3", "B0"]}):
                finished(job["id"], job["memberId"])
            assert len(model.calls) == before + 1
            print("4 profiles -> 2 unique nonempty inputs -> 1 HTTP request, capped at 400 output tokens. "
                  "The second batch generated zero HTTP requests.")
    except Exception:
        stop()
        if (folder / "java.log").exists():
            print((folder / "java.log").read_text(encoding="utf-8", errors="replace")[-5000:])
        raise
    finally:
        stop()


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--jar", type=Path, default=Path(__file__).resolve().parents[1] / "target/member-portrait-1.0.0.jar")
    jar = parser.parse_args().jar.resolve(strict=True)
    with ThreadingHTTPServer(("127.0.0.1", 0), ModelStub) as model, tempfile.TemporaryDirectory() as temp:
        model.calls = []
        model.model_status = 200
        threading.Thread(target=model.serve_forever, daemon=True).start()
        try:
            verify(jar, Path(temp), model)
        finally:
            model.shutdown()


if __name__ == "__main__":
    main()
