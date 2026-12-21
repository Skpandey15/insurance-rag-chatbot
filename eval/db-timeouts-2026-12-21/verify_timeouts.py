#!/usr/bin/env python3
"""Live check of the database timeouts and the request deadline against the real Postgres in the `rag-pg` container.

Run from anywhere:   python3 -I eval/db-timeouts-2026-12-21/verify_timeouts.py
Needs: Docker running, container `rag-pg` up, the jar built (`./mvnw -DskipTests package`), port 8765 free.

It works in a SCRATCH database (ragchat_timeouttest) that it creates and drops, so the dev data in `ragchat` is never touched.
The app runs in search mode (no Claude calls). The scenarios were written down in NOTES.md before this was run.
A stall is another session holding `LOCK TABLE chunks IN ACCESS EXCLUSIVE MODE` while requests arrive.
"""
import glob
import json
import os
import re
import statistics
import subprocess
import sys
import threading
import time
import urllib.error
import urllib.request

HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.abspath(os.path.join(HERE, "..", ".."))
LOGS = os.path.join(HERE, "logs")
os.makedirs(LOGS, exist_ok=True)
JAR = [j for j in glob.glob(os.path.join(ROOT, "target", "insurance-rag-chatbot-*.jar")) if not j.endswith(".original")][0]
PORT = 8765
BASE = f"http://127.0.0.1:{PORT}"
DB = "ragchat_timeouttest"
CONTAINER = "rag-pg"
Q = {"message": "What deductible options do I have for collision coverage?", "context": {"state": "CA", "product": "auto"}}

RESULTS = []
DETAIL = {}


class Done(Exception):
    """ONLY_EVAL=1: stop after the golden-eval check."""


def check(label, ok, detail=""):
    RESULTS.append((label, bool(ok), detail))
    print(("PASS  " if ok else "FAIL  ") + label + ("   [" + detail + "]" if detail else ""), flush=True)


def say(msg):
    print(f"\n=== {msg}", flush=True)


# ------------------------------------------------------------------ database helpers
def psql(sql, db=DB, appname=None, options=None, timeout=240):
    cmd = ["docker", "exec", "-i"]
    if appname:
        cmd += ["-e", f"PGAPPNAME={appname}"]
    if options:
        cmd += ["-e", f"PGOPTIONS={options}"]
    cmd += [CONTAINER, "psql", "-U", "rag", "-d", db, "-X", "-At", "-c", sql]
    t0 = time.time()
    r = subprocess.run(cmd, capture_output=True, text=True, timeout=timeout)
    return r.returncode, r.stdout.strip(), r.stderr.strip(), time.time() - t0


def hold_lock(table, seconds=240):
    """Holds an ACCESS EXCLUSIVE lock on `table` in a session named 'lockholder' until released (or `seconds`)."""
    sql = f"BEGIN; LOCK TABLE {table} IN ACCESS EXCLUSIVE MODE; SELECT pg_sleep({seconds}); COMMIT;"
    p = subprocess.Popen(["docker", "exec", "-e", "PGAPPNAME=lockholder", CONTAINER, "psql", "-U", "rag", "-d", DB, "-X", "-At", "-c", sql],
                         stdout=subprocess.DEVNULL, stderr=subprocess.PIPE)
    for _ in range(90):
        rc, out, _, _ = psql(
            "select count(*) from pg_locks l join pg_class c on c.oid = l.relation join pg_stat_activity a on a.pid = l.pid "
            f"where c.relname = '{table}' and l.mode = 'AccessExclusiveLock' and l.granted and a.application_name = 'lockholder'")
        if out == "1":
            return p
        time.sleep(1)
    p.kill()
    raise RuntimeError("could not take the table lock")


def release_lock(p):
    psql("select pg_terminate_backend(pid) from pg_stat_activity where application_name = 'lockholder'")
    try:
        p.wait(30)
    except subprocess.TimeoutExpired:
        p.kill()


def app_backends():
    """What the app's pooled connections are doing right now, as 'state/wait:event=count'."""
    rc, out, err, _ = psql(
        "select state || '/' || coalesce(wait_event_type, '-') || ':' || coalesce(wait_event, '-') || '=' || count(*) "
        "from pg_stat_activity where application_name like 'PostgreSQL JDBC%' and datname = '" + DB + "' group by state, wait_event_type, wait_event order by 1")
    return out.replace("\n", "  ") if rc == 0 else "query failed: " + err


def waiting_app_backends():
    rc, out, _, _ = psql(
        "select count(*) from pg_stat_activity where application_name like 'PostgreSQL JDBC%' and datname = '" + DB + "' and wait_event_type = 'Lock'")
    return int(out) if out.isdigit() else -1


# ------------------------------------------------------------------ HTTP helpers
def http(method, path, body=None, timeout=60, accept="application/json"):
    data = json.dumps(body).encode() if body is not None else None
    req = urllib.request.Request(BASE + path, data=data, method=method,
                                 headers={"Content-Type": "application/json", "Accept": accept})
    t0 = time.time()
    try:
        with urllib.request.urlopen(req, timeout=timeout) as r:
            return r.status, dict(r.headers), r.read().decode(errors="replace"), time.time() - t0
    except urllib.error.HTTPError as e:
        return e.code, dict(e.headers), e.read().decode(errors="replace"), time.time() - t0
    except Exception as e:  # timeout, refused, reset
        return None, {}, f"{type(e).__name__}: {e}", time.time() - t0


def sse(body, timeout):
    """POST /v1/chat; returns ([(event, seconds_since_start)], total_seconds). Stops after the final or error event."""
    req = urllib.request.Request(BASE + "/v1/chat", data=json.dumps(body).encode(), method="POST",
                                 headers={"Content-Type": "application/json", "Accept": "text/event-stream"})
    t0 = time.time()
    events = []
    try:
        with urllib.request.urlopen(req, timeout=timeout) as r:
            ev = None
            for raw in r:
                line = raw.decode(errors="replace").rstrip("\r\n")
                if line.startswith("event:"):
                    ev = line[6:].strip()
                    if ev in ("final", "error"):
                        events.append((ev, round(time.time() - t0, 2)))
                elif line.startswith("data:") and ev in ("final", "error"):
                    break
    except Exception as e:
        events.append((f"client:{type(e).__name__}", round(time.time() - t0, 2)))
    return events, time.time() - t0


def burst(n, fn):
    out = [None] * n

    def run(i):
        out[i] = fn()

    threads = [threading.Thread(target=run, args=(i,)) for i in range(n)]
    for t in threads:
        t.start()
    for t in threads:
        t.join()
    return out


def summarize(rs):
    statuses = sorted({r[0] for r in rs}, key=lambda s: -1 if s is None else s)
    times = [r[3] for r in rs]
    return f"statuses={statuses} elapsed min/median/max = {min(times):.1f}/{statistics.median(times):.1f}/{max(times):.1f}s"


# ------------------------------------------------------------------ the app
class App:
    def __init__(self, name, extra=()):
        self.name, self.extra, self.p = name, list(extra), None

    def start(self, ready_timeout=360):
        args = ["java", "-jar", JAR, f"--server.port={PORT}", f"--spring.datasource.url=jdbc:postgresql://localhost:5433/{DB}",
                "--app.llm.provider=extractive", *self.extra]
        self.log = open(os.path.join(LOGS, f"app_{self.name}.log"), "w")
        t0 = time.time()
        self.p = subprocess.Popen(args, cwd=ROOT, stdout=self.log, stderr=subprocess.STDOUT)
        while time.time() - t0 < ready_timeout:
            if self.p.poll() is not None:
                raise RuntimeError(f"app exited early ({self.p.returncode}); see logs/app_{self.name}.log")
            try:
                with urllib.request.urlopen(BASE + "/readyz", timeout=5) as r:
                    if r.status == 200:
                        self.boot_seconds = time.time() - t0
                        return
            except Exception:
                pass
            time.sleep(2)
        raise RuntimeError(f"not ready after {ready_timeout}s; see logs/app_{self.name}.log")

    def stop(self):
        if self.p and self.p.poll() is None:
            self.p.terminate()
            try:
                self.p.wait(40)
            except subprocess.TimeoutExpired:
                self.p.kill()
                self.p.wait()
        time.sleep(1)

    def log_text(self):
        self.log.flush()
        return open(os.path.join(LOGS, f"app_{self.name}.log"), errors="replace").read()


def long_batch(conv, label):
    """LONG_BATCH mode: a batch statement that takes 65 s (longer than a 60 s driver socketTimeout, shorter than the 120 s
    the batch work is allowed). The erase must finish, not be cut off by the driver."""
    say(f"A2. a 65 s batch statement ({label})")
    psql("CREATE OR REPLACE FUNCTION slow_fn() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN PERFORM pg_sleep(65); RETURN NULL; END $$")
    psql("DROP TRIGGER IF EXISTS slow_del ON messages")
    psql("CREATE TRIGGER slow_del BEFORE DELETE ON messages FOR EACH STATEMENT EXECUTE FUNCTION slow_fn()")
    try:
        s, _, body, el = http("DELETE", f"/v1/admin/conversations/{conv}", timeout=150)
        rc, left, _, _ = psql(f"select count(*) from messages where conv_id = '{conv}'")
        check(f"A2: erasing a conversation survives a 65 s statement ({label})", s == 200 and left == "0" and el >= 64,
              f"status={s} {el:.1f}s rows left={left} body={body[:80]}")
    finally:
        psql("DROP TRIGGER IF EXISTS slow_del ON messages")
        psql("DROP FUNCTION IF EXISTS slow_fn()")


# ------------------------------------------------------------------ scenarios
def stall(name, label, n, status_ok, lo, hi, client_timeout, retry_after=True):
    """Lock `chunks`, send n concurrent chat requests, check each ends with a 503 inside [lo, hi] seconds."""
    lock = hold_lock("chunks")
    try:
        rs = burst(n, lambda: http("POST", "/v1/chat/sync", Q, timeout=client_timeout))
        DETAIL[name + "_sync"] = [(r[0], round(r[3], 2), r[1].get("Retry-After")) for r in rs]
        print("   " + summarize(rs), flush=True)
        check(f"{label}: every one of {n} concurrent requests answered 503", all(r[0] == 503 for r in rs), summarize(rs))
        if retry_after:
            check(f"{label}: every 503 carries Retry-After: 5", all(r[1].get("Retry-After") == "5" for r in rs))
        check(f"{label}: all answered between {lo}s and {hi}s", all(lo <= r[3] <= hi for r in rs), summarize(rs))
        DETAIL[name + "_backends_during"] = app_backends()
        events, secs = sse(Q, client_timeout)
        DETAIL[name + "_sse"] = events
        print(f"   SSE events: {events}", flush=True)
        check(f"{label}: the stream ends with an error event, not a hang",
              any(e == "error" for e, _ in events) and not any(e == "final" for e, _ in events), str(events))
        return lock, rs
    except Exception:
        release_lock(lock)
        raise


def recover(name, label, lock, n=12):
    release_lock(lock)
    time.sleep(4)
    waiting = waiting_app_backends()
    DETAIL[name + "_waiting_after_release"] = waiting
    rs = burst(n, lambda: http("POST", "/v1/chat/sync", Q, timeout=90))
    print("   after release: " + summarize(rs), flush=True)
    check(f"{label}: after the lock is released {n} concurrent requests all succeed (the pool is not wedged)",
          all(r[0] == 200 and '"answer"' in r[2] for r in rs), summarize(rs))


def main():
    say("preflight")
    rc, out, err, _ = psql("select 1", db="ragchat")
    if rc != 0:
        sys.exit("cannot reach rag-pg: " + err)
    rc, dev_chunks, _, _ = psql("select count(*) from chunks", db="ragchat")
    print(f"dev database untouched; it has {dev_chunks} chunks (the scratch database should end with the same)")
    psql(f"DROP DATABASE IF EXISTS {DB} WITH (FORCE)", db="ragchat")
    rc, _, err, _ = psql(f"CREATE DATABASE {DB}", db="ragchat")
    if rc != 0:
        sys.exit("cannot create the scratch database: " + err)
    check("preflight: jar is the one just built", os.path.getmtime(JAR) > os.path.getmtime(os.path.join(ROOT, "src/main/java/com/example/ragchat/web/RequestDeadline.java")))

    app = None
    lock = None
    try:
        # ---------------------------------------------------------------- A: fresh install under the new limits
        say("A. fresh database, default settings: schema.sql + indexing under the new limits")
        app = App("A_default" if not os.environ.get("LONG_BATCH") else "A2_long_batch",
                  extra=os.environ.get("APP_EXTRA", "").split())
        app.start()
        print(f"   ready after {app.boot_seconds:.0f}s", flush=True)
        s, _, body, _ = http("GET", "/v1/admin/stats")
        DETAIL["A_stats"] = body
        chunks = json.loads(body).get("activeChunks") if s == 200 else None
        check("A: a fresh database boots, runs schema.sql and indexes every document (same chunk count as the dev database)",
              str(chunks) == dev_chunks, f"scratch={chunks} dev={dev_chunks}")
        log = app.log_text()
        check("A: no document failed to index (replaceDocument runs under SET LOCAL)", "Failed to ingest" not in log and "Ingested " in log)
        s, _, body, el = http("POST", "/v1/chat/sync", Q, timeout=90)
        check("A: a normal question is answered 200 with an answer", s == 200 and '"answer"' in body, f"{el:.2f}s")
        conv = json.loads(body).get("conversationId") if s == 200 else None

        say("A. golden eval with the new limits (must match CI: 89/106, 0 unexpected)")
        s, _, body, el = http("GET", "/v1/admin/eval.txt", timeout=600, accept="text/plain")   # eval.txt only serves text: asking for JSON is a 406
        DETAIL["A_eval_tail"] = body[-400:]
        m = re.search(r"Passed\s+:\s+(\d+)/(\d+)", body)
        u = re.search(r"Unexpected failures:\s+(\d+)", body)
        check("A: golden eval unchanged", s == 200 and m and (m.group(1), m.group(2)) == ("89", "106") and u and u.group(1) == "0",
              f"status={s}; {m.group(0) if m else 'no result'}; {u.group(0) if u else ''}; {el:.0f}s")
        if os.environ.get("ONLY_EVAL"):
            raise Done()
        if os.environ.get("LONG_BATCH"):
            long_batch(conv, os.environ["LONG_BATCH"])
            raise Done()

        say("A. batch work keeps the longer limit (a delete that takes 6 s, with statement_timeout at 5 s)")
        psql("CREATE OR REPLACE FUNCTION slow_fn() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN PERFORM pg_sleep(6); RETURN NULL; END $$")
        psql("DROP TRIGGER IF EXISTS slow_del ON messages")
        psql("CREATE TRIGGER slow_del BEFORE DELETE ON messages FOR EACH STATEMENT EXECUTE FUNCTION slow_fn()")
        try:
            rc, _, err, el = psql("delete from messages where false", options="-c statement_timeout=5000")
            check("A: control: the same slow delete under a plain 5 s limit IS cancelled", rc != 0 and "statement timeout" in err, f"{el:.1f}s; {err[:90]}")
            s, _, body, el = http("DELETE", f"/v1/admin/conversations/{conv}", timeout=120)
            rc, left, _, _ = psql(f"select count(*) from messages where conv_id = '{conv}'")
            check("A: erasing a conversation (RetentionService, SET LOCAL) survives the 6 s statement", s == 200 and left == "0" and el >= 5.5,
                  f"status={s} {el:.1f}s rows left={left}")
            s, _, body, el = http("POST", "/v1/admin/retention/run", timeout=120)
            check("A: the retention purge survives a 6 s statement", s == 200 and el >= 5.5, f"status={s} {el:.1f}s")
        finally:
            psql("DROP TRIGGER IF EXISTS slow_del ON messages")
            psql("DROP FUNCTION IF EXISTS slow_fn()")

        # ---------------------------------------------------------------- S1: default limits under a stall
        say("S1. default settings (lock_timeout 3 s, statement_timeout 5 s), table locked, 12 concurrent requests")
        lock, _ = stall("S1", "S1", 12, 503, 2.5, 20, 40)
        check("S1: nothing left waiting on the server side (Postgres ended the waits itself)", waiting_app_backends() == 0, app_backends())
        recover("S1", "S1", lock)
        lock = None

        say("S7. does `ALTER TABLE sessions ADD COLUMN IF NOT EXISTS` queue for an exclusive lock even when the column exists?")
        holder = subprocess.Popen(["docker", "exec", "-e", "PGAPPNAME=readholder", CONTAINER, "psql", "-U", "rag", "-d", DB, "-X", "-At", "-c",
                                   "BEGIN; SELECT 1 FROM sessions LIMIT 1; SELECT pg_sleep(25); COMMIT;"],
                                  stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        time.sleep(4)
        rc, out, err, el = psql("SET lock_timeout = '1s'; ALTER TABLE sessions ADD COLUMN IF NOT EXISTS subject TEXT;")
        DETAIL["S7"] = (rc, err[:200], round(el, 1))
        print(f"   rc={rc} after {el:.1f}s: {err[:120]}", flush=True)
        psql("select pg_terminate_backend(pid) from pg_stat_activity where application_name = 'readholder'")
        holder.wait(30)
        # not a pass/fail of our code: a finding about schema.sql
        print("   FINDING: " + ("YES, it waits for an exclusive lock (rolling updates on a busy database are exposed)"
                                if rc != 0 and "lock timeout" in err else "NO, it does not queue behind a reader"), flush=True)
        app.stop()

        # ---------------------------------------------------------------- S2: statement timeout alone
        say("S2. only statement_timeout=2000 (no lock timeout, no deadline effect inside 45 s)")
        app = App("S2_statement", ["--spring.datasource.hikari.data-source-properties.options=-c statement_timeout=2000 -c lock_timeout=0"])
        app.start()
        lock, _ = stall("S2", "S2", 12, 503, 1.5, 20, 40)
        check("S2: nothing left waiting on the server side", waiting_app_backends() == 0, app_backends())
        recover("S2", "S2", lock)
        lock = None
        app.stop()

        # ---------------------------------------------------------------- S0: control, everything off
        say("S0. CONTROL: no database limits, no socket timeout, no deadline (what the service did before)")
        off = ["--spring.datasource.hikari.data-source-properties.options=-c statement_timeout=0 -c lock_timeout=0",
               "--spring.datasource.hikari.data-source-properties.socketTimeout=0"]
        app = App("S0_control", off + ["--app.timeouts.request-deadline-seconds=0"])
        app.start()
        lock = hold_lock("chunks")
        rs = burst(4, lambda: http("POST", "/v1/chat/sync", Q, timeout=25))
        DETAIL["S0"] = [(r[0], round(r[3], 1), r[2][:60]) for r in rs]
        print("   " + summarize(rs), flush=True)
        check("S0 control: with the protections off, requests hang (no answer within 25 s)",
              all(r[0] is None and r[3] >= 24 for r in rs), summarize(rs))
        recover("S0", "S0 control", lock, n=4)
        lock = None
        app.stop()

        # ---------------------------------------------------------------- S3: deadline alone
        say("S3. deadline only (4 s), database limits and socket timeout off")
        app = App("S3_deadline", off + ["--app.timeouts.request-deadline-seconds=4"])
        app.start()
        s, _, body, el = http("POST", "/v1/chat/sync", Q, timeout=90)
        check("S3: a normal request is still answered under a 4 s deadline", s == 200, f"{el:.2f}s")
        lock, rs = stall("S3", "S3", 12, 503, 2.5, 20, 40)
        check("S3: at least one request was ended by the deadline itself (about 4 s)", any(3.5 <= r[3] <= 15 for r in rs), summarize(rs))
        w = waiting_app_backends()
        DETAIL["S3_waiting_while_locked"] = w
        print(f"   server-side queries still waiting after the callers were answered: {w}  ({app_backends()})", flush=True)
        print(f"   INFO (a finding, not a requirement): the deadline frees the CALLER; server-side queries still waiting = {w}", flush=True)
        recover("S3", "S3", lock)
        lock = None
        time.sleep(3)
        check("S3: once the lock is released the abandoned queries are gone", waiting_app_backends() == 0, app_backends())
        app.stop()
        app = None
    except Done:
        pass
    finally:
        if lock is not None:
            release_lock(lock)
        if app is not None:
            app.stop()
        psql(f"DROP DATABASE IF EXISTS {DB} WITH (FORCE)", db="ragchat")

    say("summary")
    failed = [r for r in RESULTS if not r[1]]
    for label, ok, detail in RESULTS:
        print(("PASS  " if ok else "FAIL  ") + label)
    print(f"\n{len(RESULTS) - len(failed)} passed, {len(failed)} failed")
    with open(os.path.join(HERE, os.environ.get("RESULTS_FILE", "results.json")), "w") as f:
        json.dump({"checks": [{"check": l, "pass": o, "detail": d} for l, o, d in RESULTS], "detail": DETAIL}, f, indent=2, default=str)
    sys.exit(1 if failed else 0)


if __name__ == "__main__":
    main()
