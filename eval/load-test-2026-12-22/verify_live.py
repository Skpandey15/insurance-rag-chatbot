#!/usr/bin/env python3
"""Live check (2026-12-22) of the two behaviours the load test could not show by itself, against the real jar and a real Postgres:

  A. a saturated service answers 429 + Retry-After with the honest message, while /healthz, /readyz and the admin stats stay
     open, no slot leaks afterwards, and a refused request is refused quickly (it did no retrieval work);
  B. a turn that cannot be stored is still answered, says so (`stored: false`) in both the synchronous and the streaming
     response, is logged at ERROR and is counted, for a failed session save and for a failed conversation-log write, and
     returns to `stored: true` as soon as the cause is removed.

The failures are made by database triggers that raise an error on write only, so reads (and so the start of the request) keep
working, which is the case the first load test hit: everything worked until the save.

Needs what loadtest.py needs: the built jar in target/, models/, Java, and (when LOADTEST_K3D_CONTEXT is set) a port-forward to
postgres-0 on 5433 and SPRING_DATASOURCE_PASSWORD in the environment. It creates and drops its own scratch database `storefail`.

    python3 -I eval/load-test-2026-12-22/verify_live.py
"""
import http.client, json, os, re, subprocess, sys, tempfile, threading, time

ROOT = os.path.abspath(os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", ".."))
JAR = os.path.join(ROOT, "target", "insurance-rag-chatbot-0.1.0-SNAPSHOT.jar")
DB, PORT = "storefail", 18766
K3D = os.environ.get("LOADTEST_K3D_CONTEXT")
QUESTION = {"message": "What does comprehensive auto coverage pay for?", "context": {"state": "TX", "product": "auto"}}
checks = []


def psql(sql, db=DB):
    cmd = (["kubectl", "--context", K3D, "-n", "rag-chatbot", "exec", "postgres-0", "--"] if K3D else ["docker", "exec", "rag-pg"]) + \
          ["psql", "-U", "rag", "-d", db, "-v", "ON_ERROR_STOP=1", "-tAc", sql]
    r = subprocess.run(cmd, capture_output=True, text=True, timeout=60)
    if r.returncode != 0:
        raise RuntimeError(r.stderr.strip())
    return r.stdout.strip()


def check(name, ok, detail=""):
    checks.append(ok)
    print(("PASS  " if ok else "FAIL  ") + name + (("   " + detail) if detail else ""), flush=True)


def call(method, path, body=None, accept=None):
    t0 = time.perf_counter()
    c = http.client.HTTPConnection("127.0.0.1", PORT, timeout=30)
    headers = {"Content-Type": "application/json"}
    if accept:
        headers["Accept"] = accept
    c.request(method, path, json.dumps(body) if body is not None else None, headers)
    r = c.getresponse()
    text = r.read().decode("utf-8", "replace")
    out = (r.status, dict((k.lower(), v) for k, v in r.getheaders()), text, (time.perf_counter() - t0) * 1000)
    c.close()
    return out


def start_app(extra):
    work = tempfile.mkdtemp(prefix="verify-live-")
    logpath = os.path.join(work, "app.log")
    env = {k: v for k, v in os.environ.items() if not k.startswith("ANTHROPIC") and k != "JAVA_TOOL_OPTIONS"}
    proc = subprocess.Popen(
        ["java", "-Xmx921m", "-XX:ActiveProcessorCount=4", "--enable-native-access=ALL-UNNAMED", "-jar", JAR, f"--server.port={PORT}",
         f"--spring.datasource.url=jdbc:postgresql://127.0.0.1:5433/{DB}", "--app.llm.provider=extractive",
         "--app.session-store=postgres"] + extra, cwd=ROOT, stdout=open(logpath, "w"), stderr=subprocess.STDOUT, env=env)
    t0 = time.time()
    while time.time() - t0 < 180:
        if proc.poll() is not None:
            raise RuntimeError("the application exited during startup, see " + logpath)
        try:
            if call("GET", "/readyz")[0] == 200:
                return proc, logpath
        except Exception:
            pass
        time.sleep(1)
    raise RuntimeError("not ready in time")


def stop_app(proc):
    proc.terminate()
    try:
        proc.wait(timeout=40)
    except subprocess.TimeoutExpired:
        proc.kill()


def stats():
    return json.loads(call("GET", "/v1/admin/stats")[2])


def part_a():
    print("--- A. saturation: limit 1, no waiting (so a second request in flight is refused at once)", flush=True)
    proc, log = start_app(["--app.limits.max-concurrent-chats=1", "--app.limits.chat-queue-wait-millis=0",
                           "--app.limits.chat-retry-after-seconds=2"])
    try:
        for _ in range(20):       # warm up the models, one at a time
            call("POST", "/v1/chat/sync", QUESTION)
        results, probes = [], []
        stop = threading.Event()

        def hammer():
            for _ in range(40):
                results.append(call("POST", "/v1/chat/sync", QUESTION))

        def watch():              # the page, the probes and the admin stats must answer while the chat is saturated
            while not stop.is_set():
                for p in ("/", "/healthz", "/readyz", "/v1/admin/stats"):
                    probes.append((p, call("GET", p)[0]))
                time.sleep(0.05)

        ths = [threading.Thread(target=hammer) for _ in range(12)]
        w = threading.Thread(target=watch)
        w.start()
        for t in ths:
            t.start()
        for t in ths:
            t.join()
        stop.set()
        w.join()
        ok = [r for r in results if r[0] == 200]
        shed = [r for r in results if r[0] == 429]
        other = [r for r in results if r[0] not in (200, 429)]
        check("12 callers against 1 slot: some answered, some refused, nothing else", ok and shed and not other,
              f"{len(ok)} x 200, {len(shed)} x 429, {len(other)} other")
        check("every 429 carries Retry-After: 2 (the configured value)", all(r[1].get("retry-after") == "2" for r in shed))
        body = json.loads(shed[0][2]) if shed else {}
        msg = body.get("error", "")
        check("the 429 body says the service is busy and the question was not processed, and does not blame the database",
              "busy" in msg and "not processed" in msg and "database" not in msg.lower(), msg)
        check("a 429 is a JSON response", all(r[1].get("content-type", "").startswith("application/json") for r in shed))
        lat_ok = sorted(r[3] for r in ok)[len(ok) // 2]
        lat_shed = sorted(r[3] for r in shed)[len(shed) // 2]
        check("a refused request is refused fast (it did none of the work an answer does)", lat_shed < lat_ok,
              f"median refused {lat_shed:.1f} ms, median answered {lat_ok:.1f} ms (the answered ones queue for the CPU)")
        bad = [p for p in probes if p[1] != 200]
        check("the chat page, /healthz, /readyz and /v1/admin/stats answered 200 every time while the chat was saturated", probes and not bad,
              f"{len(probes)} probe calls, {len(bad)} not 200")
        s = stats()
        check("no slot leaked: nothing in flight afterwards, counters add up",
              s["admission"]["inFlight"] == 0 and s["admission"]["shed429"] == len(shed),
              json.dumps(s["admission"]))
        # the streaming endpoint, saturated by a held-open request is covered by the unit tests; here: it is refused the same way
        r = call("POST", "/v1/chat/sync", QUESTION)
        check("after the burst the service answers normally again", r[0] == 200 and '"stored":true' in r[2].replace(" ", ""))
    finally:
        stop_app(proc)
        errs = [l for l in open(log, errors="replace") if re.search(r"\bERROR\b", l)]
        check("no ERROR line in the application log during A", not errs, f"{len(errs)} lines")
        print("   shedding report line(s) in the log:", flush=True)
        for l in open(log, errors="replace"):
            if "Chat is at its limit" in l:
                print("     " + l.strip()[:300], flush=True)


def final_event(text):
    """The JSON of the stream's `final` event (SSE blocks are separated by a blank line)."""
    for block in text.replace("\r\n", "\n").split("\n\n"):
        lines = block.split("\n")
        if any(l.strip() in ("event:final", "event: final") for l in lines):
            return json.loads("".join(l[5:].lstrip(" ") for l in lines if l.startswith("data:")))
    return None


def part_b():
    print("--- B. a turn that cannot be stored (database triggers make the write fail, reads keep working)", flush=True)
    proc, log = start_app([])
    try:
        for _ in range(5):
            call("POST", "/v1/chat/sync", QUESTION)
        s0 = stats()["turnsNotStored"]
        r = call("POST", "/v1/chat/sync", QUESTION)
        check("baseline: stored", r[0] == 200 and json.loads(r[2])["stored"] is True and stats()["turnsNotStored"] == s0)

        psql("CREATE FUNCTION fail_write() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN RAISE EXCEPTION 'simulated write failure'; END $$")
        psql("CREATE TRIGGER no_session_writes BEFORE INSERT OR UPDATE ON sessions FOR EACH ROW EXECUTE FUNCTION fail_write()")
        r = call("POST", "/v1/chat/sync", QUESTION)
        j = json.loads(r[2]) if r[0] == 200 else {}
        check("session save fails: still HTTP 200 with the answer", r[0] == 200 and len(j.get("answer", "")) > 20, f"status {r[0]}")
        check("... and the response says stored=false", j.get("stored") is False)
        r2 = call("POST", "/v1/chat", QUESTION, accept="text/event-stream")
        fe = final_event(r2[2]) or {}
        check("same on the streaming endpoint: the final event has stored=false", r2[0] == 200 and fe.get("stored") is False,
              f"status {r2[0]}")
        if fe.get("stored") is not False:
            print("   raw end of the stream:", repr(r2[2][-500:]), flush=True)
        check("the operator's counter counted both", stats()["turnsNotStored"] == s0 + 2, f"turnsNotStored={stats()['turnsNotStored']}")
        psql("DROP TRIGGER no_session_writes ON sessions")

        psql("CREATE TRIGGER no_message_writes BEFORE INSERT ON messages FOR EACH ROW EXECUTE FUNCTION fail_write()")
        r = call("POST", "/v1/chat/sync", QUESTION)
        j = json.loads(r[2]) if r[0] == 200 else {}
        check("conversation-log write fails: still HTTP 200, stored=false", r[0] == 200 and j.get("stored") is False, f"status {r[0]}")
        check("the counter is at +3", stats()["turnsNotStored"] == s0 + 3)
        psql("DROP TRIGGER no_message_writes ON messages")

        r = call("POST", "/v1/chat/sync", QUESTION)
        check("cause removed: stored=true again", r[0] == 200 and json.loads(r[2])["stored"] is True)
        check("the counter did not move", stats()["turnsNotStored"] == s0 + 3)
    finally:
        stop_app(proc)
        lines = [l.strip() for l in open(log, errors="replace") if "Turn NOT stored" in l]
        check("the application log has an ERROR line for each unstored turn (3), with the cause",
              len(lines) == 3 and all(" ERROR " in l and "simulated write failure" in l for l in lines), f"{len(lines)} lines")
        for l in lines:
            print("     " + re.sub(r"[0-9a-f]{8}-[0-9a-f-]{27}", "<uuid>", l)[:330], flush=True)


def main():
    psql("DROP DATABASE IF EXISTS " + DB, db="postgres")
    psql("CREATE DATABASE " + DB, db="postgres")
    try:
        part_a()
        part_b()
    finally:
        try:
            psql("DROP DATABASE IF EXISTS " + DB, db="postgres")
        except Exception as e:
            print("could not drop the scratch database:", e)
    print("\n%d of %d checks passed" % (sum(checks), len(checks)))
    return 0 if all(checks) else 1


if __name__ == "__main__":
    sys.exit(main())
