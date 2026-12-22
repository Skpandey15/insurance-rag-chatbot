#!/usr/bin/env python3
"""The backup job and the restore script, run for real in a throwaway namespace of the local cluster.

    python3 -I eval/backup-2026-12-22/verify_backup.py <path to the jar>

Creates rag-scratch with a database, lets the jar migrate and index it and answer one question (so there is personal data),
then: a backup job, a restore, and backup jobs with exclusions of personal tables removed, which must fail. Deletes the namespace.
"""
import base64, json, os, secrets, subprocess, sys, tempfile, time, urllib.request

CTX, NS, DB_PORT, PORT = "k3d-platform", "rag-scratch", 5433, 18765
ROOT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
JAR = sys.argv[1] if len(sys.argv) > 1 else sys.exit(__doc__)


def run(args, data=None, check=True, env=None):
    r = subprocess.run(args, input=data, capture_output=True, text=True, cwd=ROOT, env=env)
    if check and r.returncode:
        raise RuntimeError(f"{' '.join(args[:8])}: {(r.stderr or r.stdout).strip()[:500]}")
    return r


def k(*args, data=None, check=True):
    return run(["kubectl", "--context", CTX, "-n", NS, *args], data, check)


def sql(statement, db="ragchat"):
    return k("exec", "postgres-0", "-c", "postgres", "--", "psql", "-U", "rag", "-d", db, "-tAc", statement).stdout.strip()


def manifest(name):
    return open(os.path.join(ROOT, "k8s", name)).read().replace("namespace: rag-chatbot", f"namespace: {NS}")


def job(name):
    """Runs the backup CronJob now; returns (succeeded, its log)."""
    k("create", "job", name, "--from=cronjob/postgres-backup")
    for _ in range(300):
        status = json.loads(k("get", "job", name, "-o", "json").stdout)["status"]
        done = {c["type"] for c in status.get("conditions", []) if c["status"] == "True"}
        if done & {"Complete", "Failed"}:
            break
        time.sleep(2)
    return "Complete" in done, k("logs", f"job/{name}", check=False).stdout.strip().splitlines()


def main():
    out = {}
    run(["kubectl", "--context", CTX, "delete", "namespace", NS, "--ignore-not-found", "--wait=true"])
    run(["kubectl", "--context", CTX, "create", "namespace", NS])
    run(["kubectl", "--context", CTX, "label", "namespace", NS, "pod-security.kubernetes.io/enforce=restricted"])
    forward = app = None
    try:
        k("create", "secret", "generic", "rag-chatbot-secrets", f"--from-literal=db-password={secrets.token_hex(16)}")
        for name in ("postgres.yaml", "backup.yaml", "networkpolicy.yaml"):
            k("apply", "-f", "-", data=manifest(name))
        k("rollout", "status", "statefulset/postgres", "--timeout=300s")
        password = base64.b64decode(k("get", "secret", "rag-chatbot-secrets", "-o", "jsonpath={.data.db-password}").stdout).decode()
        forward = subprocess.Popen(["kubectl", "--context", CTX, "-n", NS, "port-forward", "pod/postgres-0", f"{DB_PORT}:5432"],
                                   stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        time.sleep(3)
        env = dict(os.environ, SPRING_DATASOURCE_URL=f"jdbc:postgresql://localhost:{DB_PORT}/ragchat",
                   SPRING_DATASOURCE_PASSWORD=password)
        log = tempfile.NamedTemporaryFile("w+", suffix=".log", delete=False)
        app = subprocess.Popen(["java", "-jar", JAR, f"--server.port={PORT}", "--app.llm.provider=extractive",
                                "--app.session-store=postgres"], cwd=ROOT, env=env, stdout=log, stderr=subprocess.STDOUT)
        for _ in range(180):
            try:
                with urllib.request.urlopen(f"http://127.0.0.1:{PORT}/readyz", timeout=2) as r:
                    if r.status == 200:
                        break
            except OSError:
                pass
            time.sleep(1)
        req = urllib.request.Request(f"http://127.0.0.1:{PORT}/v1/chat/sync", json.dumps({"message": "Does collision cover hail?"}).encode(),
                                     {"Content-Type": "application/json"})
        urllib.request.urlopen(req, timeout=60).read()
        app.terminate()
        app.wait(80)
        out["live rows (documents, chunks, messages)"] = [int(sql(f"SELECT count(*) FROM {t}")) for t in ("documents", "chunks", "messages")]

        ok, lines = job("backup-now")
        out["backup job"] = {"succeeded": ok, "log": lines}
        out["time of the last backup is recorded"] = sql("SELECT value FROM service_setting WHERE name = 'last_backup'")

        restore = run(["bash", "scripts/restore-backup.sh", CTX], env=dict(os.environ, NAMESPACE=NS), check=False)
        out["restore script"] = {"exit": restore.returncode, "says": (restore.stdout or restore.stderr).strip().splitlines()[-1:],
                                 "rows in the restored copy (documents, chunks, messages)":
                                     [int(sql(f"SELECT count(*) FROM {t}", "ragchat_restored")) for t in ("documents", "chunks", "messages")]}
        again = run(["bash", "scripts/restore-backup.sh", CTX], env=dict(os.environ, NAMESPACE=NS), check=False)
        out["restoring again over that copy"] = {"exit": again.returncode, "says": again.stderr.strip().splitlines()[-1:]}

        broken = manifest("backup.yaml").replace("--exclude-table-data=public.messages ", "")
        assert broken != manifest("backup.yaml")
        k("apply", "-f", "-", data=broken)
        before = sql("SELECT value FROM service_setting WHERE name = 'last_backup'")
        ok, lines = job("backup-with-messages")
        out["backup job that would include messages"] = {
            "succeeded": ok, "log ends": lines[-1:], "heartbeat unchanged": before == sql(
                "SELECT value FROM service_setting WHERE name = 'last_backup'")}
        # Leaving every exclusion out restores cleanly, so only the job's own check can stop it.
        everything = manifest("backup.yaml")
        for table in ("conversations", "messages", "feedback", "sessions"):
            everything = everything.replace(f"--exclude-table-data=public.{table} ", "")
            everything = everything.replace(f"--exclude-table-data=public.{table}\n", "\n")
        assert "--exclude-table-data" not in everything.split("args:")[1].split("pg_restore")[0]
        k("apply", "-f", "-", data=everything)
        ok, lines = job("backup-with-everything")
        out["backup job that would include all personal tables"] = {
            "succeeded": ok, "log ends": lines[-1:], "heartbeat unchanged": before == sql(
                "SELECT value FROM service_setting WHERE name = 'last_backup'")}
    except Exception:
        print(k("get", "pods", check=False).stdout)
        raise
    finally:
        if app and app.poll() is None:
            app.terminate()
            app.wait(80)
        if forward:
            forward.terminate()
            forward.wait(10)
        run(["kubectl", "--context", CTX, "delete", "namespace", NS, "--ignore-not-found", "--wait=true"], check=False)
    print(json.dumps(out, indent=2))


if __name__ == "__main__":
    main()
