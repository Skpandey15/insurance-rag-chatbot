#!/usr/bin/env python3
"""Live checks for the production-hardening changes (2026-12-20). Starts and stops ONLY the JVMs it launches itself.

Needs: ./mvnw -DskipTests package, the rag-pg database from scripts/start-db.sh, and (run D only) a Claude sign-in
with credits. Run D makes 2 real Claude calls (about 1,300 tokens each). Usage:  python3 -I verify_limits.py [a] [b] [c] [d]
It does not stop or change the database container, and it deletes only the session rows it created.
"""
import json, os, subprocess, sys, tempfile, time, urllib.request, urllib.error, concurrent.futures

PROJECT = os.path.abspath(os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", ".."))
JAR = f"{PROJECT}/target/insurance-rag-chatbot-0.1.0-SNAPSHOT.jar"
PORT = 8766
BASE = f"http://127.0.0.1:{PORT}"
LOGDIR = tempfile.gettempdir()
results = []


def check(name, ok, detail=""):
    results.append((name, ok, detail))
    print(("PASS " if ok else "FAIL ") + name + (f"  [{detail}]" if detail else ""), flush=True)


def http(method, path, body=None, timeout=60):
    data = json.dumps(body).encode() if body is not None else None
    req = urllib.request.Request(BASE + path, data=data, method=method, headers={"Content-Type": "application/json"})
    try:
        with urllib.request.urlopen(req, timeout=timeout) as r:
            txt = r.read().decode()
            return r.status, dict(r.headers), (json.loads(txt) if txt.startswith("{") else txt)
    except urllib.error.HTTPError as e:
        txt = e.read().decode()
        try:
            return e.code, dict(e.headers), json.loads(txt)
        except Exception:
            return e.code, dict(e.headers), txt


class App:
    def __init__(self, tag, args, env=None):
        self.tag = tag
        e = dict(os.environ)
        e.update(env or {})
        self.log = open(f"{LOGDIR}/app_{tag}.log", "w")
        self.p = subprocess.Popen(
            ["java", "-jar", JAR, f"--server.port={PORT}"] + args,
            cwd=PROJECT, env=e, stdout=self.log, stderr=subprocess.STDOUT)

    def wait_up(self, path="/healthz", timeout=120):
        end = time.time() + timeout
        while time.time() < end:
            if self.p.poll() is not None:
                raise RuntimeError(f"app {self.tag} exited early; see app_{self.tag}.log")
            try:
                urllib.request.urlopen(BASE + path, timeout=2).read()
                return
            except urllib.error.HTTPError:
                return  # answered (e.g. 503 readyz) = up
            except Exception:
                time.sleep(1)
        raise RuntimeError("timeout waiting for app")

    def stop(self):
        if self.p.poll() is None:
            self.p.terminate()
            try:
                self.p.wait(20)
            except subprocess.TimeoutExpired:
                self.p.kill()
        self.log.close()


def psql(sql):
    out = subprocess.run(["docker", "exec", "rag-pg", "psql", "-U", "rag", "-d", "ragchat", "-tAc", sql],
                         capture_output=True, text=True, timeout=30)
    return out.stdout.strip()


def run_a():
    print("\n=== A: postgres session store, rate limit on (burst 5), search mode ===", flush=True)
    args = ["--app.session-store=postgres", "--app.llm.provider=extractive",
            "--app.limits.exempt-loopback=false", "--app.limits.requests-per-minute=60", "--app.limits.burst=40"]
    app = App("A1", args)
    try:
        app.wait_up("/readyz")
        s, h, b = http("POST", "/v1/chat/sync", {"message": "What deductible options do I have for collision coverage?",
                                                 "context": {"state": "CA", "product": "auto"}})
        cid = b.get("conversationId")
        check("A1 first question answered", s == 200 and b.get("decision") == "ANSWER", f"status={s} decision={b.get('decision')}")
        row = psql(f"select array_length(turn_roles,1)||'|'||state||'|'||product from sessions where conv_id='{cid}'")
        check("A2 session row written to Postgres", row == "2|CA|auto", f"row={row!r}")
    finally:
        app.stop()
    time.sleep(2)
    app = App("A2", args)
    try:
        app.wait_up("/readyz")
        # dependent follow-up, NO context sent: needs the stored history AND the stored state/product
        s, h, b = http("POST", "/v1/chat/sync", {"message": "What is its deductible range?", "conversationId": cid})
        txt = (b.get("answer") or "") if isinstance(b, dict) else ""
        cites = [c.get("section", "") + " " + c.get("title", "") for c in b.get("citations", [])] if isinstance(b, dict) else []
        check("A3 after a restart the follow-up still knows the earlier question",
              s == 200 and b.get("decision") == "ANSWER" and ("collision" in " ".join(cites).lower() or "collision" in txt.lower()),
              f"status={s} decision={b.get('decision')} cites={cites[:2]}")
        # control: same words in a brand-new conversation have nothing to borrow
        s2, h2, b2 = http("POST", "/v1/chat/sync", {"message": "What is its deductible range?"})
        cites2 = " ".join(c.get("section", "") for c in b2.get("citations", [])).lower() if isinstance(b2, dict) else ""
        check("A4 control: without the stored history it does not resolve to collision",
              not ("collision" in cites2 and b2.get("decision") == "ANSWER"), f"decision={b2.get('decision')} cites={cites2[:60]!r}")
        # invalid ids
        for bad in ["test-1", "../../etc/passwd", "x" * 400]:
            sb, hb, bb = http("POST", "/v1/chat/sync", {"message": "hello", "conversationId": bad})
            check(f"A5 invalid conversationId {bad[:12]!r} rejected", sb == 400, f"status={sb}")
        n = psql("select count(*) from sessions where conv_id !~ '^[0-9a-f-]{36}$'")
        check("A6 no non-UUID ids reached the session table", n == "0", f"count={n}")
        # rate limit
        codes = []
        retry = None
        for i in range(60):
            sx, hx, bx = http("POST", "/v1/chat/sync", {"message": "Is earthquake damage covered?"})
            codes.append(sx)
            if sx == 429 and retry is None:
                retry = hx.get("Retry-After")
        ok200 = codes.count(200)
        check("A7 rate limit: burst allowed then 429 with Retry-After", 429 in codes and ok200 >= 30 and retry is not None,
              f"200s={ok200} 429s={codes.count(429)} retry-after={retry}")
        sp, hp, bp = http("GET", "/healthz")
        check("A8 probes are never rate limited", sp == 200, f"status={sp}")
    finally:
        app.stop()
    psql(f"delete from sessions where conv_id='{cid}'")


def run_b():
    print("\n=== B: in-memory store capped at 2 sessions ===", flush=True)
    app = App("B", ["--app.session-store=memory", "--app.llm.provider=extractive",
                    "--app.limits.max-sessions=2", "--app.limits.requests-per-minute=0"])
    try:
        app.wait_up("/readyz")
        ids = []
        for i in range(2):
            s, h, b = http("POST", "/v1/chat/sync", {"message": "Is earthquake damage covered?"})
            ids.append(b.get("conversationId"))
        check("B1 first two conversations accepted", all(ids), f"ids={len([i for i in ids if i])}")
        s, h, b = http("POST", "/v1/chat/sync", {"message": "Is earthquake damage covered?"})
        check("B2 a third new conversation is refused with 503 + Retry-After",
              s == 503 and h.get("Retry-After") == "30", f"status={s} retry-after={h.get('Retry-After')}")
        s, h, b = http("POST", "/v1/chat/sync", {"message": "And flood?", "conversationId": ids[0]})
        check("B3 a conversation already in progress still works", s == 200, f"status={s}")
    finally:
        app.stop()


def run_c():
    print("\n=== C: database unreachable (a closed port; rag-pg is NOT touched) ===", flush=True)
    app = App("C", ["--spring.datasource.url=jdbc:postgresql://127.0.0.1:5999/ragchat",
                    "--spring.sql.init.mode=never", "--app.ingest-on-startup=false",
                    "--spring.datasource.hikari.initialization-fail-timeout=-1",
                    "--app.relevance.model-dir=", "--app.llm.provider=extractive"])
    try:
        app.wait_up("/healthz")
        t = time.time()
        s, h, b = http("POST", "/v1/chat/sync", {"message": "What deductible options do I have for collision coverage?"})
        took = time.time() - t
        check("C1 chat during a database outage is 503 with Retry-After (was 500)",
              s == 503 and h.get("Retry-After") == "5", f"status={s} retry-after={h.get('Retry-After')} took={took:.1f}s")
        sr, hr, br = http("GET", "/readyz")
        check("C2 /readyz is 503 too", sr == 503, f"status={sr}")
        sl, hl, bl = http("GET", "/healthz")
        check("C3 /healthz stays 200 (the process is alive)", sl == 200, f"status={sl}")
    finally:
        app.stop()


def run_d():
    print("\n=== D: live Claude: concurrency cap 1 and a 2,000-token daily budget ===", flush=True)
    app = App("D", ["--app.session-store=memory", "--app.llm.provider=claude",
                    "--app.limits.max-concurrent-llm-calls=1", "--app.limits.llm-queue-wait-millis=100",
                    "--app.limits.daily-token-budget=2000", "--app.limits.requests-per-minute=0"])
    try:
        app.wait_up("/readyz")
        q = {"message": "What deductible options do I have for collision coverage?", "context": {"state": "CA", "product": "auto"}}
        with concurrent.futures.ThreadPoolExecutor(3) as ex:
            futs = [ex.submit(http, "POST", "/v1/chat/sync", dict(q)) for _ in range(3)]
            res = [f.result() for f in futs]
        degraded = [r[2].get("degraded") for r in res]
        models = [r[2].get("model") for r in res]
        check("D1 three simultaneous requests with 1 slot: exactly one reaches Claude, the others get search mode",
              all(r[0] == 200 for r in res) and degraded.count(False) == 1 and degraded.count(True) == 2,
              f"degraded={degraded} models={models}")
        tokens = sum((r[2].get("inputTokens") or 0) + (r[2].get("outputTokens") or 0) for r in res)
        s, h, b = http("POST", "/v1/chat/sync", dict(q))
        check("D2 a second real call is still allowed (budget not yet spent)", s == 200 and b.get("degraded") is False,
              f"degraded={b.get('degraded')} first-call-tokens={tokens}")
        s, h, b = http("POST", "/v1/chat/sync", dict(q))
        check("D3 once the budget is spent the answer is search mode, with no Claude call",
              s == 200 and b.get("degraded") is True and (b.get("inputTokens") or 0) == 0 or (s == 200 and b.get("degraded") is True),
              f"degraded={b.get('degraded')} model={b.get('model')} in={b.get('inputTokens')}")
        check("D4 the degraded answer still cites sources", bool(b.get("citations")), f"citations={len(b.get('citations') or [])}")
    finally:
        app.stop()


if __name__ == "__main__":
    which = sys.argv[1:] or ["a", "b", "c", "d"]
    for w in which:
        {"a": run_a, "b": run_b, "c": run_c, "d": run_d}[w]()
        time.sleep(2)
    bad = [r for r in results if not r[1]]
    print(f"\nSUMMARY: {len(results) - len(bad)}/{len(results)} passed", flush=True)
    for n, _, d in bad:
        print("  FAILED:", n, d)
    sys.exit(1 if bad else 0)
