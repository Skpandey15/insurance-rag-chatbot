#!/usr/bin/env python3
"""Claude mode on the real jar, against a STAND-IN for the Claude API (no credentials, no cost).

Two things only show up when answering waits on a remote model:

  1. A slow model and the admission limit. 12 questions arrive at once; the pod admits 2 (to protect its CPU) and allows 4 model
     calls. Waiting for the model is not CPU work, so nobody should be refused: 4 get the model's answer and the rest get the
     search-mode answer.
  2. A restart during a long answer. A streamed answer that takes 36 s is in progress when the process gets SIGTERM. It should
     still be delivered in full.

The database is a scratch one in the cluster's postgres-0 (created and dropped here) reached through a port-forward that this
script starts and stops. Run it from the project folder:

    python3 -I eval/claude-mode-2026-12-22/verify_claude_mode.py <path to the jar>
"""
import base64, json, os, signal, subprocess, sys, tempfile, threading, time, urllib.error, urllib.request
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

CTX, NS, DB = "k3d-platform", "rag-chatbot", "claudemode"
APP_PORT, DB_PORT = 18765, 5433
JAR = os.path.abspath(sys.argv[1])
ROOT = os.path.abspath(os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", ".."))
model_delay = [0.0]
model_calls = []


class StandIn(BaseHTTPRequestHandler):
    """The least of the streaming Messages API the SDK needs: start, one piece of text after a pause, stop."""
    protocol_version = "HTTP/1.1"

    def log_message(self, *args):
        pass

    def do_POST(self):
        self.rfile.read(int(self.headers.get("content-length", 0)))
        model_calls.append(time.time())
        self.send_response(200)
        self.send_header("content-type", "text/event-stream")
        self.send_header("connection", "close")
        self.end_headers()

        def event(kind, data):
            self.wfile.write(f"event: {kind}\ndata: {json.dumps(dict(data, type=kind))}\n\n".encode())
            self.wfile.flush()

        try:
            event("message_start", {"message": {
                "id": "msg_1", "type": "message", "role": "assistant", "model": "claude-opus-5-5", "content": [],
                "stop_reason": None, "stop_sequence": None, "usage": {"input_tokens": 100, "output_tokens": 1}}})
            event("content_block_start", {"index": 0, "content_block": {"type": "text", "text": ""}})
            time.sleep(model_delay[0])
            event("content_block_delta", {"index": 0, "delta": {"type": "text_delta", "text": "STAND-IN ANSWER [1]"}})
            event("content_block_stop", {"index": 0})
            event("message_delta", {"delta": {"stop_reason": "end_turn", "stop_sequence": None},
                                    "usage": {"output_tokens": 10}})
            event("message_stop", {})
        except OSError:
            pass   # the app went away
        self.close_connection = True


def kubectl(*args):
    r = subprocess.run(["kubectl", "--context", CTX, "-n", NS, *args], capture_output=True, text=True, timeout=60)
    if r.returncode != 0:
        raise RuntimeError(r.stderr.strip())
    return r.stdout


def psql(sql):
    return kubectl("exec", "postgres-0", "--", "psql", "-U", "rag", "-d", "ragchat", "-v", "ON_ERROR_STOP=1", "-tAc", sql)


QUESTION = {"message": "What does collision coverage pay for?", "context": {"state": "CA", "product": "auto"}}


def ask(path="/v1/chat/sync"):
    """Returns (status, body text, seconds). Never raises."""
    started = time.time()
    req = urllib.request.Request(f"http://127.0.0.1:{APP_PORT}{path}", json.dumps(QUESTION).encode(),
                                 {"Content-Type": "application/json"})
    try:
        with urllib.request.urlopen(req, timeout=80) as r:
            return r.status, r.read().decode(), time.time() - started
    except urllib.error.HTTPError as e:
        return e.code, e.read().decode(), time.time() - started
    except Exception as e:
        return -1, repr(e), time.time() - started


def ready():
    try:
        with urllib.request.urlopen(f"http://127.0.0.1:{APP_PORT}/readyz", timeout=2) as r:
            return r.status == 200
    except Exception:
        return False


def main():
    stand_in = ThreadingHTTPServer(("127.0.0.1", 0), StandIn)
    stand_in.daemon_threads = True
    threading.Thread(target=stand_in.serve_forever, daemon=True).start()

    password = base64.b64decode(kubectl("get", "secret", "rag-chatbot-secrets", "-o", "jsonpath={.data.db-password}")).decode()
    psql(f"DROP DATABASE IF EXISTS {DB} WITH (FORCE)")
    psql(f"CREATE DATABASE {DB}")
    forward = subprocess.Popen(["kubectl", "--context", CTX, "-n", NS, "port-forward", "pod/postgres-0", f"{DB_PORT}:5432"],
                               stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    app = None
    log = tempfile.NamedTemporaryFile("w+", suffix=".log", delete=False)
    results = {}
    try:
        time.sleep(3)
        env = dict(os.environ, SPRING_DATASOURCE_PASSWORD=password, ANTHROPIC_API_KEY="test-key",
                   ANTHROPIC_BASE_URL=f"http://127.0.0.1:{stand_in.server_address[1]}")
        env.pop("ANTHROPIC_AUTH_TOKEN", None)
        app = subprocess.Popen(
            ["java", "-jar", JAR, f"--server.port={APP_PORT}", "--app.llm.provider=claude", "--app.llm.timeout-seconds=40",
             "--app.session-store=postgres", f"--spring.datasource.url=jdbc:postgresql://localhost:{DB_PORT}/{DB}",
             "--app.limits.max-concurrent-chats=2", "--app.limits.max-concurrent-llm-calls=4",
             "--app.limits.requests-per-minute=0"],
            cwd=ROOT, env=env, stdout=log, stderr=subprocess.STDOUT)
        for _ in range(90):
            if ready():
                break
            if app.poll() is not None:
                raise RuntimeError("the app exited")
            time.sleep(1)
        else:
            raise RuntimeError("the app did not become ready")
        ask()   # warm-up: the first answer loads the models

        # ---- 1. a slow model and twelve callers at once
        model_delay[0] = 8.0
        before = len(model_calls)
        out = [None] * 12
        threads = [threading.Thread(target=lambda i=i: out.__setitem__(i, ask())) for i in range(12)]
        for t in threads:
            t.start()
        for t in threads:
            t.join()
        ok = [json.loads(body) for status, body, _ in out if status == 200]
        results["slow model, 12 callers at once"] = {
            "refused with 429": sum(1 for s, _, _ in out if s == 429),
            "answered by the model": sum(1 for r in ok if "STAND-IN ANSWER" in r["answer"]),
            "answered in search mode": sum(1 for r in ok if r["degraded"]),
            "other failures": sum(1 for s, _, _ in out if s not in (200, 429)),
            "model calls": len(model_calls) - before,
        }

        # ---- 2. SIGTERM while a 36 s streamed answer is in progress
        model_delay[0] = 36.0
        stream = []
        t = threading.Thread(target=lambda: stream.append(ask("/v1/chat")))
        t.start()
        time.sleep(3)
        stopped_at = time.time()
        app.send_signal(signal.SIGTERM)
        t.join(90)
        app.wait(90)
        status, body, seconds = stream[0]
        results["restart during a 36 s answer"] = {
            "stream delivered the answer": "STAND-IN ANSWER" in body and "event:final" in body.replace(" ", ""),
            "request lasted (s)": round(seconds, 1),
            "process exited after SIGTERM (s)": round(time.time() - stopped_at, 1),
        }
    finally:
        if app and app.poll() is None:
            app.kill()
        forward.terminate()
        forward.wait(10)
        psql(f"DROP DATABASE IF EXISTS {DB} WITH (FORCE)")
        stand_in.shutdown()

    print(json.dumps(results, indent=2))
    log.flush()
    errors = [l for l in open(log.name) if " ERROR " in l]
    print("ERROR log lines:", len(errors))
    for line in errors[:3]:
        print("  ", line.strip()[:200])
    os.unlink(log.name)


if __name__ == "__main__":
    main()
