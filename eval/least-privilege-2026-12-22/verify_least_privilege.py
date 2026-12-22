#!/usr/bin/env python3
"""The migrate step and the restricted database user, against a scratch database in the local cluster.

    python3 -I eval/least-privilege-2026-12-22/verify_least_privilege.py <path to the jar>

Two migrate runs at once on an empty database, then the service run as the restricted user with Flyway off, every kind of
request it serves, and the things that user must not be able to do. The scratch database and user are dropped at the end.
"""
import base64, json, os, secrets, subprocess, sys, tempfile, time, urllib.error, urllib.request

CTX, NS, DB, ROLE, DB_PORT, PORT = "k3d-platform", "rag-chatbot", "leastpriv", "rag_app_scratch", 5433, 18765
ROOT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
JAR = sys.argv[1] if len(sys.argv) > 1 else sys.exit(__doc__)


def kubectl(*args):
    return subprocess.run(["kubectl", "--context", CTX, "-n", NS, *args], check=True, capture_output=True, text=True).stdout


def psql(statement, db="postgres", user="rag", password=None):
    """Runs in the database pod; returns (succeeded, output or error). A password goes over TCP, as the app connects."""
    command = ["exec", "postgres-0", "--"]
    if password:
        command += ["env", f"PGPASSWORD={password}", "psql", "-h", "127.0.0.1"]
    else:
        command += ["psql"]
    r = subprocess.run(["kubectl", "--context", CTX, "-n", NS, *command, "-U", user, "-d", db, "-v", "ON_ERROR_STOP=1", "-tAc", statement],
                       capture_output=True, text=True)
    return r.returncode == 0, (r.stdout if r.returncode == 0 else r.stderr).strip()


def drop():
    psql(f"DROP DATABASE IF EXISTS {DB} WITH (FORCE)")
    psql(f"DROP ROLE IF EXISTS {ROLE}")


def call(method, path, body=None):
    req = urllib.request.Request(f"http://127.0.0.1:{PORT}{path}", None if body is None else json.dumps(body).encode(),
                                 {"Content-Type": "application/json"}, method=method)
    try:
        with urllib.request.urlopen(req, timeout=120) as r:
            text = r.read().decode()
            return r.status, json.loads(text) if text.startswith("{") else text
    except urllib.error.HTTPError as e:
        return e.code, e.read().decode()[:200]


def main():
    owner = base64.b64decode(kubectl("get", "secret", "rag-chatbot-secrets", "-o", "jsonpath={.data.db-password}")).decode()
    app_password = secrets.token_hex(16) + "'quote"          # a quote in the password must not break the statement
    out, errors = {}, []
    drop()
    psql(f"CREATE DATABASE {DB}")
    forward = subprocess.Popen(["kubectl", "--context", CTX, "-n", NS, "port-forward", "pod/postgres-0", f"{DB_PORT}:5432"],
                               stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    env = dict(os.environ, SPRING_DATASOURCE_URL=f"jdbc:postgresql://localhost:{DB_PORT}/{DB}")
    env.pop("ANTHROPIC_API_KEY", None)
    env.pop("ANTHROPIC_AUTH_TOKEN", None)
    app = None
    try:
        time.sleep(3)
        migrate = ["java", "-Dloader.main=com.example.ragchat.ops.MigrateDatabase", "-cp", JAR,
                   "org.springframework.boot.loader.launch.PropertiesLauncher"]
        owner_env = dict(env, SPRING_DATASOURCE_USERNAME="rag", SPRING_DATASOURCE_PASSWORD=owner,
                         APP_DB_APP_USER=ROLE, APP_DB_APP_PASSWORD=app_password, SPRING_DATASOURCE_HIKARI_MAXIMUMPOOLSIZE="3")
        logs = [tempfile.TemporaryFile("w+") for _ in range(2)]
        runs = [subprocess.Popen(migrate, cwd=ROOT, env=owner_env, stdout=log, stderr=subprocess.STDOUT) for log in logs]
        out["two migrate runs at once: exit codes"] = [p.wait(180) for p in runs]
        again = subprocess.run(migrate, cwd=ROOT, env=owner_env, capture_output=True, text=True, timeout=180)
        out["a third run on the finished database"] = again.returncode
        out["schema versions applied"] = psql("SELECT string_agg(version, ',' ORDER BY installed_rank) FROM flyway_schema_history "
                                              "WHERE success", DB)[1]

        log = tempfile.NamedTemporaryFile("w+", suffix=".log", delete=False)
        app = subprocess.Popen(
            ["java", "-jar", JAR, f"--server.port={PORT}", "--app.session-store=postgres", "--app.llm.provider=extractive",
             "--app.limits.requests-per-minute=0"],
            cwd=ROOT, env=dict(env, SPRING_DATASOURCE_USERNAME=ROLE, SPRING_DATASOURCE_PASSWORD=app_password,
                               SPRING_FLYWAY_ENABLED="false"), stdout=log, stderr=subprocess.STDOUT)
        for _ in range(180):
            try:
                if call("GET", "/readyz")[0] == 200:
                    break
            except OSError:
                pass
            if app.poll() is not None:
                raise RuntimeError("the app exited: " + open(log.name).read()[-2000:])
            time.sleep(1)
        out["connected as"] = psql(f"SELECT string_agg(DISTINCT usename, ',') FROM pg_stat_activity WHERE datname = '{DB}'")[1]

        status, chat = call("POST", "/v1/chat/sync", {"message": "Does collision cover hail?"})
        cid = chat["conversationId"] if status == 200 else None
        served = {"ask": status,
                  "follow-up in the same conversation": call("POST", "/v1/chat/sync", {"conversationId": cid, "message": "And in TX?"})[0],
                  "feedback": call("POST", "/v1/feedback", {"messageId": chat.get("messageId"), "rating": 1})[0],
                  "stats": call("GET", "/v1/admin/stats")[0],
                  "re-index everything": call("POST", "/v1/admin/reindex?force=true")[0],
                  "retention purge": call("POST", "/v1/admin/retention/run")[0],
                  "switch the mode": call("PUT", "/v1/admin/mode", {"mode": "normal"})[0],
                  "erase a conversation": call("DELETE", f"/v1/admin/conversations/{cid}")[0]}
        out["requests served as the restricted user"] = served

        forbidden = {
            "create a table": "CREATE TABLE intruder (x int)",
            "drop a table": "DROP TABLE documents",
            "alter a table": "ALTER TABLE chunks ADD COLUMN x int",
            "empty a table at once (TRUNCATE)": "TRUNCATE messages",
            "read the migration history": "SELECT count(*) FROM flyway_schema_history",
            "create a user": "CREATE ROLE intruder",
            "read the password hashes": "SELECT rolpassword FROM pg_authid",
            "read a file on the server": "SELECT pg_read_file('postgresql.conf')",
            "run a program on the server": "COPY documents TO PROGRAM 'id'",
        }
        attempts = {name: psql(statement, DB, ROLE, app_password) for name, statement in forbidden.items()}
        out["the restricted user may not"] = {
            name: "ALLOWED" if ok else "refused" if ("permission denied" in text or "must be owner" in text) else text[:120]
            for name, (ok, text) in attempts.items()}
        out["but it can read its tables"] = psql("SELECT count(*) > 0 FROM documents", DB, ROLE, app_password)[1]
        errors = [line.strip()[:200] for line in open(log.name) if " ERROR " in line]
    finally:
        if app and app.poll() is None:
            app.terminate()
            app.wait(80)
        forward.terminate()
        forward.wait(10)
        drop()
    print(json.dumps(out, indent=2))
    print("ERROR log lines:", len(errors))
    for line in errors[:3]:
        print("  ", line)


if __name__ == "__main__":
    main()
