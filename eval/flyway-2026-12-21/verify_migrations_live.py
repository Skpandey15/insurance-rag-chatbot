#!/usr/bin/env python3 -I
"""Flyway on the REAL jar and a REAL Postgres: fresh, existing, old, two pods at once, a held lock, an edited migration.

    ./mvnw -B -DskipTests package && python3 -I eval/flyway-2026-12-21/verify_migrations_live.py

Uses the k3d cluster's Postgres (context k3d-platform ONLY: the default kubectl context is a real EKS cluster) through its own
`kubectl port-forward pod/postgres-0 5433:5432`, and creates and drops its own scratch databases fw_fresh, fw_existing, fw_upgrade_locked,
fw_old, fw_race, fw_tamper (the cluster's own `ragchat` database is only READ: pg_dump into copies, and a catalog fingerprint).
It starts and stops only the processes it launches: the port-forward, the jars (one or two at a time, ports 18771/18772) and the
`psql` that holds a lock. Password from the cluster secret into the child's environment, never printed. Search mode, no ingestion.
"""
import base64, os, re, subprocess, sys, time, urllib.request

ROOT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
JAR = os.path.join(ROOT, "target", "insurance-rag-chatbot-0.1.0-SNAPSHOT.jar")
CTX, NS = "k3d-platform", "rag-chatbot"
results, procs = [], []
TMP = os.environ.get("TMPDIR", "/tmp")
TABLES = "('documents','chunks','conversations','messages','feedback','sessions')"


def check(name, ok, detail=""):
    results.append(ok)
    print(("PASS " if ok else "FAIL ") + name + (f"  [{detail}]" if detail else ""), flush=True)


def psql(db, sql, timeout=120):
    r = subprocess.run(["kubectl", "--context", CTX, "-n", NS, "exec", "postgres-0", "--", "psql", "-U", "rag", "-d", db, "-tA", "-v", "ON_ERROR_STOP=1", "-c", sql],
                       capture_output=True, text=True, timeout=timeout)
    if r.returncode != 0:
        raise RuntimeError(f"psql {db}: {r.stderr.strip()[:300]}")
    return r.stdout.strip()


def fingerprint(db):
    """Everything about the six tables an application can see: columns, indexes, constraints (not the data, not flyway's own table)."""
    sql = f"""select x from (
      select 'col ' || table_name || '.' || column_name || ' ' || data_type || ' ' || is_nullable || ' ' || coalesce(column_default,'') || ' ' || coalesce(generation_expression,'') as x
        from information_schema.columns where table_schema='public' and table_name in {TABLES}
      union all select 'idx ' || indexname || ' ' || indexdef from pg_indexes where schemaname='public' and tablename in {TABLES}
      union all select 'con ' || conrelid::regclass || ' ' || conname || ' ' || pg_get_constraintdef(oid) from pg_constraint where connamespace='public'::regnamespace and conrelid::regclass::text in {TABLES}
    ) s order by x"""
    return psql(db, sql)


def newdb(name, copy_of=None):
    psql("postgres", f"DROP DATABASE IF EXISTS {name} WITH (FORCE)")
    psql("postgres", f"CREATE DATABASE {name}")
    if copy_of:
        r = subprocess.run(["kubectl", "--context", CTX, "-n", NS, "exec", "postgres-0", "--", "sh", "-c",
                            f"pg_dump -U rag {copy_of} | psql -U rag -q -v ON_ERROR_STOP=1 {name} > /dev/null"], capture_output=True, text=True, timeout=300)
        if r.returncode != 0:
            raise RuntimeError("copy failed: " + r.stderr[:300])


def start_app(db, port, tag, env_extra=None):
    log = os.path.join(TMP, f"fw-{tag}-{os.getpid()}.log")
    env = {k: v for k, v in os.environ.items() if not k.startswith("ANTHROPIC") and k != "JAVA_TOOL_OPTIONS"}
    env["SPRING_DATASOURCE_PASSWORD"] = PW
    env.update(env_extra or {})
    t0 = time.monotonic()
    p = subprocess.Popen(["java", "-Xmx700m", "--enable-native-access=ALL-UNNAMED", "-jar", JAR, f"--server.port={port}",
                          f"--spring.datasource.url=jdbc:postgresql://127.0.0.1:5433/{db}", "--app.llm.provider=extractive",
                          "--app.ingest-on-startup=false"], cwd=ROOT, stdout=open(log, "w"), stderr=subprocess.STDOUT, env=env)
    procs.append(p)
    return p, log, t0


def wait_up(p, port, t0, limit=150):
    """Seconds until /healthz answers 200, or None if the process ended or the time ran out."""
    while time.monotonic() - t0 < limit:
        if p.poll() is not None:
            return None
        try:
            with urllib.request.urlopen(f"http://127.0.0.1:{port}/healthz", timeout=2) as r:
                if r.status == 200:
                    return time.monotonic() - t0
        except Exception:
            pass
        time.sleep(0.4)
    return None


def stop(p):
    if p.poll() is None:
        p.terminate()
        try:
            p.wait(timeout=20)
        except subprocess.TimeoutExpired:
            p.kill()


def errors(log):
    return [l.strip()[:200] for l in open(log, errors="replace") if " ERROR " in l]


def flyway_seconds(log_text):
    """The execution time Flyway itself reports for the migration it ran ('... (execution time 00:00.020s)'), in seconds."""
    m = re.search(r"Successfully applied \d+ migrations? to schema .*?\(execution time (\d+):(\d+\.\d+)s\)", log_text)
    return round(int(m.group(1)) * 60 + float(m.group(2)), 3) if m else None


def history(db):
    return psql(db, "select version || ':' || type || ':' || success from flyway_schema_history order by installed_rank").split("\n")


def main():
    global PW
    PW = base64.b64decode(subprocess.run(["kubectl", "--context", CTX, "-n", NS, "get", "secret", "rag-chatbot-secrets", "-o",
                                          "jsonpath={.data.db-password}"], capture_output=True, text=True).stdout).decode()
    pf = subprocess.Popen(["kubectl", "--context", CTX, "-n", NS, "port-forward", "pod/postgres-0", "5433:5432"],
                          stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    procs.append(pf)
    scratch = ["fw_fresh", "fw_existing", "fw_upgrade_locked", "fw_old", "fw_race", "fw_tamper"]
    try:
        time.sleep(3)
        reference = fingerprint("ragchat")   # the cluster's database, built by the OLD schema.sql
        check("R0 reference catalog read from the cluster's own database", len(reference.splitlines()) > 40, f"{len(reference.splitlines())} lines")

        # ---- F1: an empty database
        newdb("fw_fresh")
        p, log, t0 = start_app("fw_fresh", 18771, "fresh")
        up = wait_up(p, 18771, t0); stop(p)
        check("F1 empty database: the app starts and Flyway applies V1", up is not None and history("fw_fresh") == ["1:SQL:true"],
              f"up in {up and round(up, 1)} s, history={history('fw_fresh') if up else '-'}")
        same = fingerprint("fw_fresh") == reference
        check("F1b the catalog Flyway built is IDENTICAL to the one the old schema.sql built", same,
              "" if same else "differs: " + str(set(fingerprint("fw_fresh").splitlines()) ^ set(reference.splitlines()))[:300])
        check("F1c no ERROR in the log", not errors(log), str(errors(log)[:1]))

        # ---- F2: an existing database that has never heard of Flyway (a copy of the cluster's)
        newdb("fw_existing", copy_of="ragchat")
        before_rows = psql("fw_existing", "select (select count(*) from messages) || ',' || (select count(*) from chunks) || ',' || (select count(*) from conversations)")
        p, log, t0 = start_app("fw_existing", 18771, "existing")
        up = wait_up(p, 18771, t0); stop(p)
        h = history("fw_existing") if up else []
        check("F2 existing database: baselined at 0, then V1 applied", h == ["0:BASELINE:true", "1:SQL:true"], f"up in {up and round(up, 1)} s, history={h}")
        check("F2b nothing changed in the catalog or the data", fingerprint("fw_existing") == reference and
              psql("fw_existing", "select (select count(*) from messages) || ',' || (select count(*) from chunks) || ',' || (select count(*) from conversations)") == before_rows,
              f"rows before/after {before_rows}")
        check("F2c no ERROR in the log", not errors(log), str(errors(log)[:1]))

        # ---- F3: an old database missing columns and indexes a later build added
        newdb("fw_old", copy_of="ragchat")
        psql("fw_old", "ALTER TABLE sessions DROP COLUMN subject; ALTER TABLE sessions DROP COLUMN owner; ALTER TABLE conversations DROP COLUMN owner; "
                       "DROP INDEX messages_conv_idx; DROP INDEX sessions_updated_idx; DROP INDEX feedback_msg_idx")
        check("F3 setup: the copy really lost 3 columns and 3 indexes", fingerprint("fw_old") != reference)
        p, log, t0 = start_app("fw_old", 18771, "old")
        up = wait_up(p, 18771, t0); stop(p)
        check("F3b old database: V1 puts back every column and index that was missing", up is not None and fingerprint("fw_old") == reference,
              f"up in {up and round(up, 1)} s")

        # ---- F4: two pods on an empty database at the same moment (the failure the old advisory lock was added for)
        newdb("fw_race")
        a, la, ta = start_app("fw_race", 18771, "race-a")
        b, lb, tb = start_app("fw_race", 18772, "race-b")
        ua, ub = wait_up(a, 18771, ta), wait_up(b, 18772, tb); stop(a); stop(b)
        h = history("fw_race") if ua and ub else []
        check("F4 two pods at once on an empty database: both start, V1 is recorded exactly once", ua is not None and ub is not None and h == ["1:SQL:true"],
              f"up in {ua and round(ua, 1)} s and {ub and round(ub, 1)} s, history={h}")
        check("F4b no ERROR in either log", not errors(la) and not errors(lb), str((errors(la) + errors(lb))[:1]))
        check("F4c the catalog is the same as the reference", ua is not None and fingerprint("fw_race") == reference)

        # ---- F5: start-up while another transaction holds locks on the busy tables (the 2026-12-21 finding: 17 s behind one write)
        def hold(db, seconds):
            sql = ("BEGIN; LOCK TABLE messages, sessions, conversations, chunks, feedback IN ROW EXCLUSIVE MODE; SELECT pg_sleep(%d); ROLLBACK;" % seconds)
            h = subprocess.Popen(["kubectl", "--context", CTX, "-n", NS, "exec", "postgres-0", "--", "psql", "-U", "rag", "-d", db, "-c", sql],
                                 stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
            procs.append(h)
            time.sleep(3)
            return h
        # (a) steady state: the database is already at V1, so Flyway has nothing to run
        p, log, t0 = start_app("fw_existing", 18771, "calm"); calm = wait_up(p, 18771, t0); stop(p)
        h = hold("fw_existing", 75)
        p, log, t0 = start_app("fw_existing", 18771, "held"); held = wait_up(p, 18771, t0); stop(p); stop(h)
        check("F5 up-to-date database, a write lock held on every busy table: start-up is not delayed",
              calm is not None and held is not None and held < calm + 8, f"calm {calm and round(calm, 1)} s, with locks held {held and round(held, 1)} s")
        # (b) first start after the upgrade: V1 runs, behind the same held locks
        newdb("fw_upgrade_locked", copy_of="ragchat")
        h = hold("fw_upgrade_locked", 75)
        p, log, t0 = start_app("fw_upgrade_locked", 18771, "upgrade-held"); upl = wait_up(p, 18771, t0); stop(p); stop(h)
        ftime = flyway_seconds(open(os.path.join(TMP, f"fw-upgrade-held-{os.getpid()}.log"), errors="replace").read())
        check("F5b first start after the upgrade (V1 runs) with the same locks held: Flyway applies V1 in under 3 s (the old script waited 17 s)",
              upl is not None and ftime is not None and ftime < 3 and history("fw_upgrade_locked") == ["0:BASELINE:true", "1:SQL:true"],
              f"Flyway's own execution time {ftime} s; whole start-up {upl and round(upl, 1)} s (includes loading the tokenizer's native library "
              f"before Flyway runs, which varies by a few seconds), history={history('fw_upgrade_locked') if upl else '-'}")

        # ---- F6: a migration that was edited after it ran stops the start
        newdb("fw_tamper", copy_of="ragchat")
        p, log, t0 = start_app("fw_tamper", 18771, "tamper-1"); ok1 = wait_up(p, 18771, t0); stop(p)
        psql("fw_tamper", "UPDATE flyway_schema_history SET checksum = checksum + 1 WHERE version = '1'")
        p, log, t0 = start_app("fw_tamper", 18771, "tamper-2"); up = wait_up(p, 18771, t0, limit=90); ended = p.poll() is not None or True; stop(p)
        text = open(log, errors="replace").read()
        check("F6 a changed checksum: the app does NOT start and says why",
              ok1 is not None and up is None and re.search(r"checksum mismatch|Migrations have failed validation", text, re.I) is not None,
              "started" if up else "refused: " + (re.findall(r"Migration checksum mismatch[^\n]{0,80}", text) or ["see log"])[0])
    finally:
        for p in procs:
            stop(p)
        for db in scratch:
            try:
                psql("postgres", f"DROP DATABASE IF EXISTS {db} WITH (FORCE)")
            except Exception as e:
                print("could not drop", db, e)
    print(f"\n{sum(results)} of {len(results)} checks passed")
    sys.exit(0 if all(results) else 1)


if __name__ == "__main__":
    main()
