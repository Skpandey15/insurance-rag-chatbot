#!/usr/bin/env python3
"""Two instances of the real jar, one scratch database, a stand-in for Claude (no credentials, no cost).

  1. The daily token budget is shared: what one instance spends, the other sees, and a restarted instance does not forget it.
  2. The kill switch, set through one instance, is followed by the other: search only, then hand-off only, then normal again.

    python3 -I eval/shared-state-2026-12-22/verify_shared_state.py <path to the jar> [--budget-only]

--budget-only is for a build without the kill switch (the "before" run).
"""
import base64, importlib.util, json, os, subprocess, sys, tempfile, threading, time, urllib.request
from http.server import ThreadingHTTPServer

HERE = os.path.dirname(os.path.abspath(__file__))
spec = importlib.util.spec_from_file_location("claude_mode", os.path.join(HERE, "..", "claude-mode-2026-12-22", "verify_claude_mode.py"))
base = importlib.util.module_from_spec(spec)
spec.loader.exec_module(base)   # the stand-in and the kubectl helpers

DB, DB_PORT, PORTS = "sharedstate", 5433, (18765, 18766)
JAR, ROOT = base.JAR, base.ROOT


def call(port, method, path, body=None):
    req = urllib.request.Request(f"http://127.0.0.1:{port}{path}", None if body is None else json.dumps(body).encode(),
                                 {"Content-Type": "application/json"}, method=method)
    with urllib.request.urlopen(req, timeout=30) as r:
        text = r.read().decode()
    return json.loads(text) if text.startswith("{") else text


def ask(port):
    r = call(port, "POST", "/v1/chat/sync", base.QUESTION)
    if "STAND-IN ANSWER" in r["answer"]:
        return "model"
    return "search mode" if r["decision"] == "ANSWER" else r["decision"]


def used_tokens(port):
    for line in call(port, "GET", "/v1/admin/metrics").splitlines():
        if line.startswith("rag_llm_daily_tokens_used"):
            return int(float(line.rsplit(" ", 1)[1]))
    return None


class Instance:
    def __init__(self, port, env, budget):
        self.port = port
        self.log = tempfile.NamedTemporaryFile("w+", suffix=".log", delete=False)
        self.proc = subprocess.Popen(
            ["java", "-jar", JAR, f"--server.port={port}", "--app.llm.provider=claude", "--app.session-store=postgres",
             f"--spring.datasource.url=jdbc:postgresql://localhost:{DB_PORT}/{DB}", "--app.limits.requests-per-minute=0",
             f"--app.limits.daily-token-budget={budget}"],
            cwd=ROOT, env=env, stdout=self.log, stderr=subprocess.STDOUT)
        for _ in range(90):
            try:
                with urllib.request.urlopen(f"http://127.0.0.1:{port}/readyz", timeout=2) as r:
                    if r.status == 200:
                        return
            except Exception:
                pass
            if self.proc.poll() is not None:
                raise RuntimeError("an instance exited")
            time.sleep(1)
        raise RuntimeError("an instance did not become ready")

    def stop(self):
        if self.proc.poll() is None:
            self.proc.terminate()
            self.proc.wait(80)

    def errors(self):
        self.log.flush()
        return [line.strip()[:200] for line in open(self.log.name) if " ERROR " in line]


def main():
    budget_only = "--budget-only" in sys.argv
    stand_in = ThreadingHTTPServer(("127.0.0.1", 0), base.StandIn)
    stand_in.daemon_threads = True
    threading.Thread(target=stand_in.serve_forever, daemon=True).start()
    password = base64.b64decode(base.kubectl("get", "secret", "rag-chatbot-secrets", "-o", "jsonpath={.data.db-password}")).decode()
    base.psql(f"DROP DATABASE IF EXISTS {DB} WITH (FORCE)")
    base.psql(f"CREATE DATABASE {DB}")
    forward = subprocess.Popen(["kubectl", "--context", base.CTX, "-n", base.NS, "port-forward", "pod/postgres-0", f"{DB_PORT}:5432"],
                               stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    env = dict(os.environ, SPRING_DATASOURCE_PASSWORD=password, ANTHROPIC_API_KEY="test-key",
               ANTHROPIC_BASE_URL=f"http://127.0.0.1:{stand_in.server_address[1]}")
    env.pop("ANTHROPIC_AUTH_TOKEN", None)
    running, errors, out = [], [], {}
    try:
        time.sleep(3)
        a, b = PORTS
        if not budget_only:
            running = [Instance(a, env, 100000), Instance(b, env, 100000)]
            steps = [("normal", "start")]
            out["kill switch"] = {"before: asked on B": ask(b)}
            for mode in ("search_only", "handoff_only", "normal"):
                call(a, "PUT", "/v1/admin/mode", {"mode": mode})
                time.sleep(6)   # the other instance re-reads within 5 s
                before = len(base.model_calls)
                out["kill switch"][f"{mode} set on A, asked on B"] = ask(b)
                out["kill switch"][f"{mode}: model calls"] = len(base.model_calls) - before
            try:
                call(a, "PUT", "/v1/admin/mode", {"mode": "off"})
                out["kill switch"]["an unknown mode"] = "accepted"
            except urllib.error.HTTPError as e:
                out["kill switch"]["an unknown mode"] = e.code
            for i in running:
                errors += i.errors()
                i.stop()
            base.psql(f"SELECT 1")
            subprocess.run(["kubectl", "--context", base.CTX, "-n", base.NS, "exec", "postgres-0", "--",
                            "psql", "-U", "rag", "-d", DB, "-c", "DELETE FROM token_usage"], check=True, capture_output=True)

        # budget of 250 tokens, every model answer costs 110 (100 in + 10 out): the fourth question is over it
        running = [Instance(a, env, 250), Instance(b, env, 250)]
        answers = [ask(port) for port in (a, a, b, b)]
        out["shared budget of 250, 110 a call"] = {
            "asked on A, A, B, B": answers,
            "tokens A reports": used_tokens(a),
            "tokens B reports": used_tokens(b),
        }
        running[1].stop()
        errors += running[1].errors()
        running[1] = Instance(b, env, 250)
        out["shared budget of 250, 110 a call"]["B restarted, asked again"] = ask(b)
    finally:
        for i in running:
            errors += i.errors()
            i.stop()
        forward.terminate()
        forward.wait(10)
        base.psql(f"DROP DATABASE IF EXISTS {DB} WITH (FORCE)")
        stand_in.shutdown()
    print(json.dumps(out, indent=2))
    print("ERROR log lines:", len(errors))
    for line in errors[:3]:
        print("  ", line)


if __name__ == "__main__":
    main()
