#!/usr/bin/env python3 -I
"""Checks the metrics on the REAL jar, against the k3d cluster's Postgres (through its own port-forward), in search mode.

    ./mvnw -B -DskipTests package && python3 -I eval/metrics-2026-12-21/verify_metrics_live.py

It starts, and at the end stops, only two processes of its own: `kubectl port-forward pod/postgres-0 5433:5432` (context
k3d-platform ONLY, never the default context, which is a real EKS cluster) and the jar on port 18766 with the admission limit set to
ONE slot and no waiting, so a burst of parallel requests is refused and the server's counters can be compared with what the callers
saw. The database password is read from the cluster secret into the child's environment and never printed. The questions it asks
are stored (redacted) in the cluster's `messages` table, as any chat is: about 25 rows per run.
"""
import base64, collections, json, os, re, secrets, subprocess, sys, threading, time, urllib.error, urllib.request

ROOT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
JAR = os.path.join(ROOT, "target", "insurance-rag-chatbot-0.1.0-SNAPSHOT.jar")
CTX, NS, PORT = "k3d-platform", "rag-chatbot", 18766
BASE = f"http://127.0.0.1:{PORT}"
TOKEN = secrets.token_hex(12)
results = []


def check(name, ok, detail=""):
    results.append(ok)
    print(("PASS " if ok else "FAIL ") + name + (f"  [{detail}]" if detail else ""), flush=True)


def http(method, path, body=None, headers=None, timeout=60, raw=False):
    data = json.dumps(body).encode() if body is not None else None
    req = urllib.request.Request(BASE + path, data=data, method=method, headers={"Content-Type": "application/json", **(headers or {})})
    try:
        with urllib.request.urlopen(req, timeout=timeout) as r:
            txt = r.read().decode()
            return r.status, dict(r.headers), txt if raw else (json.loads(txt) if txt[:1] in "{[" else txt)
    except urllib.error.HTTPError as e:
        txt = e.read().decode()
        try:
            return e.code, dict(e.headers), json.loads(txt)
        except Exception:
            return e.code, dict(e.headers), txt
    except Exception as e:
        return 0, {}, str(e)


def scrape():
    s, h, b = http("GET", "/v1/admin/metrics", headers={"X-Admin-Token": TOKEN}, raw=True)
    return b if s == 200 else ""


def val(text, name, **labels):
    """Sum of the samples called `name` whose labels include all of `labels`."""
    total, found = 0.0, False
    for line in text.splitlines():
        m = re.match(r"^" + re.escape(name) + r"(\{[^}]*\})?\s+([0-9.eE+-]+|NaN)$", line)
        if not m:
            continue
        got = dict(re.findall(r'(\w+)="([^"]*)"', m.group(1) or ""))
        if all(got.get(k) == v for k, v in labels.items()):
            total += float(m.group(2)); found = True
    return total if found else None


def main():
    pw = base64.b64decode(subprocess.run(["kubectl", "--context", CTX, "-n", NS, "get", "secret", "rag-chatbot-secrets", "-o",
                                          "jsonpath={.data.db-password}"], capture_output=True, text=True).stdout).decode()
    pf = subprocess.Popen(["kubectl", "--context", CTX, "-n", NS, "port-forward", "pod/postgres-0", "5433:5432"],
                          stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    logpath = os.path.join(os.environ.get("TMPDIR", "/tmp"), f"metrics-live-{os.getpid()}.log")
    env = {k: v for k, v in os.environ.items() if not k.startswith("ANTHROPIC") and k != "JAVA_TOOL_OPTIONS"}
    env.update({"SPRING_DATASOURCE_PASSWORD": pw, "APP_ADMIN_TOKEN": TOKEN})
    app = None
    try:
        time.sleep(3)
        app = subprocess.Popen(
            ["java", "-Xmx921m", "--enable-native-access=ALL-UNNAMED", "-jar", JAR, f"--server.port={PORT}",
             "--spring.datasource.url=jdbc:postgresql://127.0.0.1:5433/ragchat", "--app.llm.provider=extractive",
             "--app.session-store=postgres", "--app.limits.max-concurrent-chats=1", "--app.limits.chat-queue-wait-millis=0"],
            cwd=ROOT, stdout=open(logpath, "w"), stderr=subprocess.STDOUT, env=env)
        for _ in range(240):
            if http("GET", "/readyz", timeout=2)[0] == 200:
                break
            time.sleep(0.5)
        else:
            sys.exit("app did not become ready; see " + logpath)

        # ---- M1: the route is guarded like the other admin routes
        s1, _, _ = http("GET", "/v1/admin/metrics")
        s2, _, _ = http("GET", "/v1/admin/metrics", headers={"X-Admin-Token": "wrong"})
        s3, h3, _ = http("GET", "/v1/admin/metrics", headers={"X-Admin-Token": TOKEN}, raw=True)
        check("M1 /v1/admin/metrics: no token 401, wrong token 401, right token 200 text/plain",
              (s1, s2, s3) == (401, 401, 200) and h3.get("Content-Type", "").startswith("text/plain"), f"{s1},{s2},{s3} {h3.get('Content-Type')}")

        # ---- M2: no actuator endpoint is served at all
        codes = {p: http("GET", p, headers={"X-Admin-Token": TOKEN})[0] for p in
                 ["/actuator", "/actuator/health", "/actuator/prometheus", "/actuator/metrics", "/actuator/env", "/v1/admin/actuator"]}
        check("M2 no actuator endpoint exists (all 404)", set(codes.values()) == {404}, str(codes))

        # ---- M3: the meters that should exist on a fresh start (search mode: no Claude breaker or budget meters)
        t0 = scrape()
        want = ["jvm_memory_used_bytes", "hikaricp_connections_active", "rag_admission_limit", "rag_admission_in_flight",
                "rag_admission_waiting", "rag_admission_admitted_total", "rag_admission_shed_total", "rag_chat_turns_not_stored_total"]
        missing = [w for w in want if val(t0, w) is None]
        check("M3 JVM, connection-pool, admission and unstored-turn meters are present", not missing, f"missing={missing}")
        check("M3b every sample carries application=insurance-rag-chatbot", 'application="insurance-rag-chatbot"' in t0 and
              all('application="insurance-rag-chatbot"' in l for l in t0.splitlines() if l and not l.startswith("#")))
        check("M3c the admission limit meter reads the configured 1", val(t0, "rag_admission_limit") == 1.0)
        check("M3d no Claude breaker or budget meters in search mode", val(t0, "rag_llm_breaker_open") is None)

        # ---- M4: sequential chats are counted once each, with a latency histogram
        qs = ["What deductible options do I have for collision coverage?", "Is earthquake damage covered?",
              "How do I file a claim?", "Do I need flood insurance?"]
        ids = []
        for q in qs:
            s, _, b = http("POST", "/v1/chat/sync", {"message": q, "context": {"state": "CA", "product": "auto"}})
            assert s == 200, (s, b)
            ids.append(b["messageId"])
        t1 = scrape()
        n_ans = val(t1, "rag_chat_answers_total")
        n_lat = val(t1, "rag_chat_latency_seconds_count")
        check("M4 four chats -> rag_chat_answers_total == 4 and latency count == 4", n_ans == 4 and n_lat == 4, f"answers={n_ans} latency_count={n_lat}")
        check("M4b latency has histogram buckets (p95 can be computed by the monitoring system)",
              val(t1, "rag_chat_latency_seconds_bucket", le="+Inf") == 4.0)
        check("M4c question text never appears in the metrics (the whole questions, and their distinctive words)",
              not any(q.lower() in t1.lower() for q in qs) and not re.search(r"earthquake|deductible|flood|collision|file a claim", t1, re.I))

        # ---- M5: one streamed chat records a time to first token; sync chats do not
        s, _, sse = http("POST", "/v1/chat", {"message": "What does comprehensive cover?", "context": {"state": "CA", "product": "auto"}},
                         headers={"Accept": "text/event-stream"}, raw=True)
        t2 = scrape()
        check("M5 one streamed chat -> first_token count == 1 (sync chats are not in it)",
              s == 200 and "event:token" in sse.replace(" ", "") and val(t2, "rag_chat_first_token_seconds_count") == 1.0,
              f"status={s} count={val(t2, 'rag_chat_first_token_seconds_count')}")

        # ---- M6: ratings
        s_up, _, _ = http("POST", "/v1/feedback", {"messageId": ids[0], "rating": 1})
        s_dn, _, _ = http("POST", "/v1/feedback", {"messageId": ids[1], "rating": -1, "comment": "not helpful"})
        s_bad, _, _ = http("POST", "/v1/feedback", {"messageId": ids[2], "rating": 5})
        s_unk, _, _ = http("POST", "/v1/feedback", {"messageId": "00000000-0000-0000-0000-000000000000", "rating": 1})
        t3 = scrape()
        check("M6 thumbs up and down are counted; a bad rating or unknown message is not",
              (s_up, s_dn, s_bad, s_unk) == (200, 200, 400, 400) and val(t3, "rag_feedback_total", rating="up") == 1.0
              and val(t3, "rag_feedback_total", rating="down") == 1.0, f"{(s_up, s_dn, s_bad, s_unk)}")

        # ---- M7: a parallel burst against ONE slot with no waiting: the server's counters equal what the callers saw
        seen, lock = collections.Counter(), threading.Lock()
        a0, s0 = val(t3, "rag_admission_admitted_total"), val(t3, "rag_admission_shed_total")

        def one(i):
            s, _, b = http("POST", "/v1/chat/sync", {"message": qs[i % 4], "context": {"state": "CA", "product": "auto"}})
            with lock:
                seen[s] += 1
        ts = [threading.Thread(target=one, args=(i,)) for i in range(16)]
        [t.start() for t in ts]
        [t.join() for t in ts]
        time.sleep(1)
        t4 = scrape()
        da, ds = val(t4, "rag_admission_admitted_total") - a0, val(t4, "rag_admission_shed_total") - s0
        check("M7 burst of 16 on one slot: some refused, only 200/429 seen, server counters == callers' counts",
              set(seen) <= {200, 429} and seen[429] > 0 and da == seen[200] and ds == seen[429],
              f"callers={dict(seen)} admitted+{da:.0f} shed+{ds:.0f}")
        check("M7b nothing in flight or waiting afterwards", val(t4, "rag_admission_in_flight") == 0 and val(t4, "rag_admission_waiting") == 0)
        check("M7c answers counted == 4 + 1 + admitted burst answers (a 429 is not an answer)",
              val(t4, "rag_chat_answers_total") == 5 + seen[200], f"answers={val(t4, 'rag_chat_answers_total')} expected={5 + seen[200]}")
        # ---- M10: Boot's request timer is what a CALLER waited, refusals included; it has the histogram buckets the chat timer cannot give
        sync200 = val(t4, "http_server_requests_seconds_count", uri="/v1/chat/sync", status="200")
        sync429 = val(t4, "http_server_requests_seconds_count", uri="/v1/chat/sync", status="429") or 0
        check("M10 http_server_requests counts every sync chat the callers made, by status (200 = 4 + admitted burst, 429 = refused burst)",
              sync200 == 4 + seen[200] and sync429 == seen[429], f"200: {sync200} (callers {4 + seen[200]}), 429: {sync429} (callers {seen[429]})")
        check("M10b the streamed chat is in it too, under /v1/chat",
              val(t4, "http_server_requests_seconds_count", uri="/v1/chat", status="200") == 1.0)
        check("M10c it has histogram buckets (le=0.5 and +Inf) so a percentile can be computed",
              val(t4, "http_server_requests_seconds_bucket", uri="/v1/chat/sync", status="200", le="0.5") is not None
              and val(t4, "http_server_requests_seconds_bucket", uri="/v1/chat/sync", status="200", le="+Inf") == sync200)
        check("M10d the route label never holds what a caller typed (unknown paths collapse to one value)",
              (http("GET", "/v1/no-such-path-" + secrets.token_hex(6))[0] == 404)
              and not re.search(r'uri="[^"]*no-such-path', scrape()))
        check("M10e no deadline stops were counted in a healthy run",
              val(scrape(), "rag_chat_deadline_exceeded_total") in (None, 0.0))
        series = sum(1 for l in t4.splitlines() if l and not l.startswith("#"))
        check("M8 the whole scrape is small (series count below 800)", series < 800, f"{series} samples, {len(t4)} bytes")
        errs = [l for l in open(logpath, errors="replace") if " ERROR " in l]
        check("M9 no ERROR line in the application log", not errs, f"{len(errs)} error lines" + (": " + errs[0][:160] if errs else ""))
    finally:
        for p in (app, pf):
            if p is not None:
                p.terminate()
                try:
                    p.wait(timeout=15)
                except subprocess.TimeoutExpired:
                    p.kill()
    print(f"\n{sum(results)} of {len(results)} checks passed")
    sys.exit(0 if all(results) else 1)


if __name__ == "__main__":
    main()
