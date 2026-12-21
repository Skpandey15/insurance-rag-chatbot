#!/usr/bin/env python3 -I
"""The feedback endpoint with a hostile comment, on two real jars: BEFORE the fix (main at 5f78098) and AFTER (this change).

    python3 -I eval/redactor-cost-2026-12-21/verify_feedback_cost_live.py BEFORE.jar AFTER.jar

Both jars are built by the caller (the before one from a clean checkout of main). The jars run from the repository root (they read models/, data/
and eval/ from there) against a scratch database `rx_cost` in the k3d cluster's Postgres (context k3d-platform ONLY), through the script's own
port-forward on 5433; the scratch database is created and dropped here and the cluster's own `ragchat` database is never touched. Search mode,
no ingestion. The password is read from the cluster secret into the child's environment and never printed.

What it sends: POST /v1/feedback with a rating, an unknown message id and a comment of N characters. The id is unknown on purpose: nothing is
stored (the answer is 400), but the comment is redacted BEFORE the database says so, which is exactly the work an attacker would cause.
It measures how long the answer takes. Loopback callers are exempt from the rate limit, so a handful of calls are not refused.
"""
import base64, os, subprocess, sys, time, urllib.error, urllib.request, json

ROOT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
CTX, NS, PORT = "k3d-platform", "rag-chatbot", 18781
procs = []


def psql(sql, db="postgres"):
    r = subprocess.run(["kubectl", "--context", CTX, "-n", NS, "exec", "postgres-0", "--", "psql", "-U", "rag", "-d", db, "-tA", "-c", sql],
                       capture_output=True, text=True, timeout=60)
    if r.returncode != 0:
        raise RuntimeError(r.stderr[:200])


def start(jar, pw, tag):
    log = os.path.join(os.environ.get("TMPDIR", "/tmp"), f"rx-{tag}-{os.getpid()}.log")
    env = {k: v for k, v in os.environ.items() if not k.startswith("ANTHROPIC") and k != "JAVA_TOOL_OPTIONS"}
    env["SPRING_DATASOURCE_PASSWORD"] = pw
    p = subprocess.Popen(["java", "-Xmx700m", "--enable-native-access=ALL-UNNAMED", "-jar", jar, f"--server.port={PORT}",
                          "--spring.datasource.url=jdbc:postgresql://127.0.0.1:5433/rx_cost", "--app.llm.provider=extractive",
                          "--app.ingest-on-startup=false"], cwd=ROOT, stdout=open(log, "w"), stderr=subprocess.STDOUT, env=env)
    procs.append(p)
    for _ in range(300):
        if p.poll() is not None:
            sys.exit(f"{tag} jar ended early; see {log}")
        try:
            with urllib.request.urlopen(f"http://127.0.0.1:{PORT}/healthz", timeout=2) as r:
                if r.status == 200:
                    return p
        except Exception:
            time.sleep(0.4)
    sys.exit("no start: " + log)


def stop(p):
    p.terminate()
    try:
        p.wait(timeout=20)
    except subprocess.TimeoutExpired:
        p.kill()


def feedback(comment, timeout=120):
    body = json.dumps({"messageId": "00000000-0000-0000-0000-000000000000", "rating": -1, "comment": comment}).encode()
    req = urllib.request.Request(f"http://127.0.0.1:{PORT}/v1/feedback", data=body, method="POST", headers={"Content-Type": "application/json"})
    t0 = time.monotonic()
    try:
        with urllib.request.urlopen(req, timeout=timeout) as r:
            code = r.status
    except urllib.error.HTTPError as e:
        code = e.code
    except Exception as e:
        code = type(e).__name__
    return code, time.monotonic() - t0


SHAPES = [("letters", lambda n: "a" * n), ("born + spaces", lambda n: "born" + " " * n + "x")]


def main():
    before, after = os.path.abspath(sys.argv[1]), os.path.abspath(sys.argv[2])
    pw = base64.b64decode(subprocess.run(["kubectl", "--context", CTX, "-n", NS, "get", "secret", "rag-chatbot-secrets", "-o",
                                          "jsonpath={.data.db-password}"], capture_output=True, text=True).stdout).decode()
    pf = subprocess.Popen(["kubectl", "--context", CTX, "-n", NS, "port-forward", "pod/postgres-0", "5433:5432"], stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    procs.append(pf)
    ok = True
    try:
        time.sleep(3)
        psql("DROP DATABASE IF EXISTS rx_cost WITH (FORCE)")
        psql("CREATE DATABASE rx_cost")
        for tag, jar in (("BEFORE", before), ("AFTER", after)):
            p = start(jar, pw, tag)
            print(f"== {tag}: {os.path.basename(jar)}")
            for name, gen in SHAPES:
                for n in (10_000, 20_000, 40_000, 200_000, 1_000_000):
                    if tag == "BEFORE" and n > 40_000:
                        print(f"   {name:15s} {n:>9,} characters: not sent (the quadratic cost would be minutes to hours)")
                        continue
                    code, secs = feedback(gen(n))
                    print(f"   {name:15s} {n:>9,} characters: HTTP {code} in {secs:6.2f} s", flush=True)
                    if tag == "AFTER" and (secs > 2 or code != 400):
                        ok = False
            stop(p)
    finally:
        for p in procs:
            if p.poll() is None:
                stop(p)
        try:
            psql("DROP DATABASE IF EXISTS rx_cost WITH (FORCE)")
        except Exception as e:
            print("could not drop rx_cost:", e)
    print("\nAFTER: every answer is a 400 in under 2 s" if ok else "\nAFTER: SOME CALL WAS SLOW OR NOT A 400")
    sys.exit(0 if ok else 1)


if __name__ == "__main__":
    main()
