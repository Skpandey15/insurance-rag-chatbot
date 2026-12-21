#!/usr/bin/env python3 -I
"""Name redaction on the REAL jar, three runs: switch OFF (the default), switch ON, and switch ON with no model (must refuse to start).

    ./scripts/fetch-ner-model.sh && ./mvnw -B -DskipTests package && python3 -I eval/ner-2026-12-21/verify_ner_live.py

The jar runs from the repository root (it reads models/, data/ and eval/ from there) against a SCRATCH database `ner_live` in the k3d cluster's
Postgres (context k3d-platform ONLY, never the default context, which is a real EKS cluster), through this script's own port-forward on 5433. The
scratch database is created and dropped here; the cluster's own `ragchat` database is never touched. Search mode (extractive, no Claude calls).
The database password is read from the cluster secret into the child's environment and never printed. Every name used is invented.

What is checked, per run: what the database holds after a chat question and a feedback comment that contain names; the metrics endpoint; the golden
eval (same pass count with the switch on and off); and the time of a chat call (the golden questions, one after the other).
"""
import base64, json, os, re, statistics, subprocess, sys, time, urllib.error, urllib.request

ROOT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
JAR = next((os.path.join(ROOT, "target", f) for f in sorted(os.listdir(os.path.join(ROOT, "target"))) if f.endswith("-SNAPSHOT.jar") and not f.endswith("-plain.jar")), None)
CTX, NS, PORT, DB = "k3d-platform", "rag-chatbot", 18795, "ner_live"
BASE = f"http://127.0.0.1:{PORT}"
procs, results = [], []


def check(name, ok, detail=""):
    ok = bool(ok)
    results.append(ok)
    print(("PASS " if ok else "FAIL ") + name + (f"  [{detail}]" if detail else ""), flush=True)


def psql(sql, db="postgres"):
    r = subprocess.run(["kubectl", "--context", CTX, "-n", NS, "exec", "postgres-0", "--", "psql", "-U", "rag", "-d", db, "-tA", "-c", sql],
                       capture_output=True, text=True, timeout=60)
    if r.returncode != 0:
        raise RuntimeError(r.stderr[:300])
    return r.stdout.strip()


def http(method, path, body=None, timeout=60, raw=False):
    data = json.dumps(body).encode() if body is not None else None
    req = urllib.request.Request(BASE + path, data=data, method=method, headers={"Content-Type": "application/json"})
    try:
        with urllib.request.urlopen(req, timeout=timeout) as r:
            txt = r.read().decode()
            return r.status, txt if raw else (json.loads(txt) if txt[:1] in "{[" else txt)
    except urllib.error.HTTPError as e:
        return e.code, e.read().decode()
    except Exception as e:
        return 0, str(e)


def start(pw, tag, extra):
    log = os.path.join(os.environ.get("TMPDIR", "/tmp"), f"ner-live-{tag}-{os.getpid()}.log")
    env = {k: v for k, v in os.environ.items() if not k.startswith("ANTHROPIC") and k != "JAVA_TOOL_OPTIONS"}
    env["SPRING_DATASOURCE_PASSWORD"] = pw
    p = subprocess.Popen(["java", "-Xmx921m", "--enable-native-access=ALL-UNNAMED", "-jar", JAR, f"--server.port={PORT}",
                          f"--spring.datasource.url=jdbc:postgresql://127.0.0.1:5433/{DB}", "--app.llm.provider=extractive",
                          "--app.limits.requests-per-minute=0", "--app.limits.max-concurrent-chats=0", *extra],
                         cwd=ROOT, stdout=open(log, "w"), stderr=subprocess.STDOUT, env=env)
    procs.append(p)
    return p, log


def wait_ready(p, log, seconds=300):
    for _ in range(seconds * 2):
        if p.poll() is not None:
            return False
        if http("GET", "/readyz", timeout=2)[0] == 200:
            return True
        time.sleep(0.5)
    return False


def stop(p):
    if p.poll() is None:
        p.terminate()
        try:
            p.wait(timeout=30)
        except subprocess.TimeoutExpired:
            p.kill()


def golden_questions():
    qs = []
    for line in open(os.path.join(ROOT, "eval", "golden.tsv"), encoding="utf-8"):
        f = line.rstrip("\n").split("\t")
        if not line.startswith("#") and f[0] != "id" and len(f) >= 4:
            qs.append((f[1], f[2], f[3]))
    return qs


def timed_chat(qs):
    times = []
    for state, product, q in qs:
        ctx = {"state": None if state == "-" else state, "product": None if product == "-" else product}
        t0 = time.monotonic()
        http("POST", "/v1/chat/sync", {"message": q, "context": ctx}, timeout=60)
        times.append((time.monotonic() - t0) * 1000)
    times.sort()
    return statistics.median(times), times[int(len(times) * 0.95)], len(times)


def stored(like):
    return psql(f"SELECT content_redacted FROM messages WHERE role='user' AND content_redacted LIKE '%{like}%' ORDER BY created_at DESC LIMIT 1", DB)


def metric(text, name):
    m = re.search(r"^" + re.escape(name) + r"(?:\{[^}]*\})?\s+([0-9.eE+-]+)$", text, re.M)
    return float(m.group(1)) if m else None


def eval_summary():
    code, txt = http("GET", "/v1/admin/eval.txt", timeout=600, raw=True)
    m = re.search(r"Passed\s*:\s*(\d+)/(\d+)", txt)
    u = re.search(r"Unexpected failures:\s*(\d+)", txt)
    return (int(m.group(1)), int(m.group(2)), int(u.group(1))) if m and u else (None, None, None)


def run(pw, tag, extra, expect_names):
    print(f"\n== run {tag}: {' '.join(extra) or '(defaults)'}", flush=True)
    p, log = start(pw, tag, extra)
    if not wait_ready(p, log):
        check(f"{tag}: the app starts", False, f"see {log}")
        stop(p)
        return None
    check(f"{tag}: the app starts", True)
    # 1. a chat question with names in it, and the same with an e-mail address (always redacted)
    code, res = http("POST", "/v1/chat/sync", {"message": "Hi, my name is Priya Raghunathan and my husband Tomasz Kowalczyk drives too, "
                                                         "email priya.r@example.com. What does collision coverage pay for?"})
    check(f"{tag}: the question is answered", code == 200 and isinstance(res, dict) and res.get("messageId"), f"HTTP {code}")
    row = stored("collision coverage pay")
    check(f"{tag}: the e-mail is always redacted in the database", "priya.r@example.com" not in row and "[EMAIL]" in row, row)
    if expect_names:
        check(f"{tag}: both names are [NAME] in the database", "Priya" not in row and "Raghunathan" not in row and "Tomasz" not in row and "Kowalczyk" not in row and row.count("[NAME]") == 2, row)
    else:
        check(f"{tag}: names are NOT redacted (switch is off)", "Priya Raghunathan" in row and "Tomasz Kowalczyk" in row, row)
    # 2. lower case
    http("POST", "/v1/chat/sync", {"message": "my name is wei zhang and i want to know about hail damage"})
    row = stored("know about hail")
    if expect_names:
        check(f"{tag}: a name typed in lower case is redacted too", "wei" not in row and "zhang" not in row and "[NAME]" in row, row)
    # 3. feedback comment
    mid = res.get("messageId") if isinstance(res, dict) else None
    code, _ = http("POST", "/v1/feedback", {"messageId": mid, "rating": -1, "comment": "Nadia Hussain on the phone said the opposite, call me on 555-123-4567"})
    comment = psql(f"SELECT comment FROM feedback WHERE msg_id='{mid}'", DB)
    check(f"{tag}: the feedback comment is stored", code == 200 and comment != "", f"HTTP {code}")
    check(f"{tag}: the phone number in the comment is always redacted", "555-123-4567" not in comment and "[PHONE]" in comment, comment)
    if expect_names:
        check(f"{tag}: the name in the comment is redacted", "Nadia" not in comment and "Hussain" not in comment and "[NAME]" in comment, comment)
    else:
        check(f"{tag}: the name in the comment is NOT redacted (switch is off)", "Nadia Hussain" in comment, comment)
    # 4. metrics
    code, text = http("GET", "/v1/admin/metrics", raw=True)
    found, fails = metric(text, "rag_redaction_names_found_total"), metric(text, "rag_redaction_names_failures_total")
    if expect_names:
        check(f"{tag}: the metrics count exactly the 4 names sent (2 + 1 lower case + 1 comment)", found == 4.0, f"found={found}")
        check(f"{tag}: the metrics show no model failure", fails == 0.0, f"failures={fails}")
        check(f"{tag}: the metrics have a timer for the name step", metric(text, "rag_redaction_names_time_seconds_count") is not None)
    else:
        check(f"{tag}: no name meters exist while the switch is off", "rag_redaction_names" not in text)
    # 5. golden eval
    passed, total, unexpected = eval_summary()
    print(f"   golden eval: {passed}/{total}, unexpected failures {unexpected}", flush=True)
    check(f"{tag}: golden eval has 0 unexpected failures", unexpected == 0, f"{passed}/{total}")
    # 6. timing
    qs = golden_questions()
    timed_chat(qs[:20])                       # warm-up
    med, p95, n = timed_chat(qs)
    print(f"   chat/sync over the {n} golden questions, one after the other: median {med:.1f} ms, p95 {p95:.1f} ms", flush=True)
    rss = int(subprocess.run(["ps", "-o", "rss=", "-p", str(p.pid)], capture_output=True, text=True).stdout.strip() or 0) / 1024
    print(f"   resident memory of the java process after the run: {rss:.0f} MB", flush=True)
    stop(p)
    return {"eval": (passed, total), "median": med, "p95": p95, "rss": rss}


def main():
    if not JAR:
        sys.exit("build the jar first: ./mvnw -B -DskipTests package")
    pw = base64.b64decode(subprocess.run(["kubectl", "--context", CTX, "-n", NS, "get", "secret", "rag-chatbot-secrets", "-o",
                                          "jsonpath={.data.db-password}"], capture_output=True, text=True).stdout).decode()
    pf = subprocess.Popen(["kubectl", "--context", CTX, "-n", NS, "port-forward", "pod/postgres-0", "5433:5432"], stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    procs.append(pf)
    try:
        time.sleep(3)
        psql(f"DROP DATABASE IF EXISTS {DB} WITH (FORCE)")
        psql(f"CREATE DATABASE {DB}")
        off = run(pw, "OFF", [], expect_names=False)
        on = run(pw, "ON", ["--app.redaction.names.enabled=true"], expect_names=True)
        if off and on:
            check("the golden eval gives the same pass count with names on and off", off["eval"] == on["eval"], f"off {off['eval']}, on {on['eval']}")
            print(f"   resident memory {off['rss']:.0f} -> {on['rss']:.0f} MB (+{on['rss'] - off['rss']:.0f})")
            print(f"\n   chat/sync median {off['median']:.1f} -> {on['median']:.1f} ms (+{on['median'] - off['median']:.1f}), p95 {off['p95']:.1f} -> {on['p95']:.1f} ms (+{on['p95'] - off['p95']:.1f})")
        # switched on with a model folder that is not there: the start must fail, naming the script
        print("\n== run NO-MODEL: switch on, model folder missing", flush=True)
        p, log = start(pw, "NOMODEL", ["--app.redaction.names.enabled=true", "--app.redaction.names.model-dir=models/does-not-exist"])
        try:
            code = p.wait(timeout=180)
        except subprocess.TimeoutExpired:
            code = None
            stop(p)
        text = open(log, errors="replace").read()
        check("NO-MODEL: the app refuses to start (exit code is not 0)", code not in (None, 0), f"exit {code}")
        check("NO-MODEL: the log names the script to run", "fetch-ner-model.sh" in text)
    finally:
        for p in procs:
            stop(p)
        try:
            psql(f"DROP DATABASE IF EXISTS {DB} WITH (FORCE)")
        except Exception as e:
            print("could not drop the scratch database:", e)
    n_ok = sum(results)
    print(f"\n{n_ok}/{len(results)} checks passed")
    sys.exit(0 if n_ok == len(results) else 1)


if __name__ == "__main__":
    main()
