#!/usr/bin/env python3
"""Two things the runbooks rely on, against scratch databases in the local cluster.

    python3 -I eval/backup-2026-12-22/verify_recovery.py <new jar> <previous release's jar>

1. Switching a running app onto a restored database (scripts/switch-to-restored.sh), with the app as the restricted user.
2. Rolling back: the previous release starting on a database that the new migrations have already changed.
"""
import base64, json, os, secrets, subprocess, sys, tempfile, time, urllib.error, urllib.request

CTX, NS, DB, ROLE, DB_PORT, PORT = "k3d-platform", "rag-chatbot", "switchtest", "rag_app_scratch", 5433, 18765
ROOT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
NEW, PREVIOUS = (sys.argv[1], sys.argv[2]) if len(sys.argv) > 2 else sys.exit(__doc__)
QUESTION = {"message": "Does collision cover hail?", "context": {"state": "CA", "product": "auto"}}


def kubectl(*args, check=True):
    return subprocess.run(["kubectl", "--context", CTX, "-n", NS, *args], check=check, capture_output=True, text=True)


def pod(command):
    return kubectl("exec", "postgres-0", "-c", "postgres", "--", "sh", "-c", command).stdout.strip()


def sql(statement, db="postgres"):
    return pod(f'psql -U rag -d {db} -v ON_ERROR_STOP=1 -X -tAc "{statement}"')


def drop():
    for name in sql("SELECT datname FROM pg_database WHERE datname LIKE 'switchtest%'").split():
        sql(f"DROP DATABASE {name} WITH (FORCE)")
    sql(f"DROP ROLE IF EXISTS {ROLE}")
    pod("rm -f /tmp/switchtest.dump")


def ask():
    req = urllib.request.Request(f"http://127.0.0.1:{PORT}/v1/chat/sync", json.dumps(QUESTION).encode(),
                                 {"Content-Type": "application/json"})
    try:
        with urllib.request.urlopen(req, timeout=30) as r:
            body = json.load(r)
            return f"{body['decision']}, {len(body['citations'])} citations"
    except urllib.error.HTTPError as e:
        return f"HTTP {e.code}"


def start(jar, env, *args):
    log = tempfile.NamedTemporaryFile("w+", suffix=".log", delete=False)
    app = subprocess.Popen(["java", "-jar", jar, f"--server.port={PORT}", "--app.llm.provider=extractive",
                            "--app.session-store=postgres", *args], cwd=ROOT, env=env, stdout=log, stderr=subprocess.STDOUT)
    for _ in range(180):
        try:
            with urllib.request.urlopen(f"http://127.0.0.1:{PORT}/readyz", timeout=2) as r:
                if r.status == 200:
                    return app
        except OSError:
            pass
        if app.poll() is not None:
            break
        time.sleep(1)
    raise RuntimeError("the app did not become ready: " + open(log.name).read()[-1500:])


def stop(app):
    if app and app.poll() is None:
        app.terminate()
        app.wait(80)


def main():
    owner = base64.b64decode(kubectl("get", "secret", "rag-chatbot-secrets", "-o", "jsonpath={.data.db-password}").stdout).decode()
    password = secrets.token_hex(16)
    out, app = {}, None
    drop()
    sql(f"CREATE DATABASE {DB}")
    forward = subprocess.Popen(["kubectl", "--context", CTX, "-n", NS, "port-forward", "pod/postgres-0", f"{DB_PORT}:5432"],
                               stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    env = dict(os.environ, SPRING_DATASOURCE_URL=f"jdbc:postgresql://localhost:{DB_PORT}/{DB}")
    env.pop("ANTHROPIC_API_KEY", None)
    env.pop("ANTHROPIC_AUTH_TOKEN", None)
    try:
        time.sleep(3)
        subprocess.run(["java", "-Dloader.main=com.example.ragchat.ops.MigrateDatabase", "-cp", NEW,
                        "org.springframework.boot.loader.launch.PropertiesLauncher"], cwd=ROOT, check=True, capture_output=True,
                       env=dict(env, SPRING_DATASOURCE_USERNAME="rag", SPRING_DATASOURCE_PASSWORD=owner, APP_DB_APP_USER=ROLE,
                                APP_DB_APP_PASSWORD=password, SPRING_DATASOURCE_HIKARI_MAXIMUMPOOLSIZE="3"), timeout=180)
        app = start(NEW, dict(env, SPRING_DATASOURCE_USERNAME=ROLE, SPRING_DATASOURCE_PASSWORD=password, SPRING_FLYWAY_ENABLED="false"))
        switch = {"before": ask()}
        pod(f"pg_dump -U rag -Fc -f /tmp/switchtest.dump {DB}")
        sql(f"CREATE DATABASE {DB}_restored")
        pod(f"pg_restore -U rag --exit-on-error -d {DB}_restored /tmp/switchtest.dump")
        sql("DELETE FROM chunks", DB)                     # the damage the restore is for
        switch["after the damage"] = ask()
        script = subprocess.run(["bash", "scripts/switch-to-restored.sh", CTX], cwd=ROOT, capture_output=True, text=True,
                                env=dict(os.environ, DB=DB))
        switch["switch script exit code"] = script.returncode
        started, answer = time.time(), ""
        while time.time() - started < 60:
            answer = ask()
            if answer == switch["before"]:
                break
            time.sleep(1)
        switch["after the switch, same process"] = answer
        switch["seconds until it answered as before"] = round(time.time() - started)
        switch["databases now"] = [n.rsplit("_", 1)[0] if "replaced" in n else n
                                   for n in sql("SELECT datname FROM pg_database WHERE datname LIKE 'switchtest%' ORDER BY 1").split()]
        out["switch to a restored database"] = switch
        stop(app)

        # the previous release connects as the owner and runs Flyway itself; the database has a migration it does not know
        app = start(PREVIOUS, dict(env, SPRING_DATASOURCE_USERNAME="rag", SPRING_DATASOURCE_PASSWORD=owner))
        out["previous release on the migrated database"] = {
            "schema versions in it": sql("SELECT string_agg(version, ',' ORDER BY installed_rank) FROM flyway_schema_history", DB),
            "asked": ask()}
    finally:
        stop(app)
        forward.terminate()
        forward.wait(10)
        drop()
    print(json.dumps(out, indent=2))


if __name__ == "__main__":
    main()
