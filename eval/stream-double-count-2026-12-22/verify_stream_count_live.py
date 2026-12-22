#!/usr/bin/env python3 -I
"""Streamed questions against the per-client rate limit, on two real jars: BEFORE (main) and AFTER (this change).

    python3 -I eval/stream-double-count-2026-12-22/verify_stream_count_live.py BEFORE.jar AFTER.jar

Each jar runs with a burst of 3, one request a minute after that and no loopback exemption, against a scratch database `stream_live` in the local k3d
cluster's Postgres (context k3d-platform ONLY, never the default context, which is a real EKS cluster), through this script's own port-forward. The
scratch database is created and dropped here. Search mode, no ingestion. The password is read from the cluster secret into the child's environment and
never printed. Responses are read from a raw socket, so that what follows the stream, and whether it ended properly, can be seen.
"""
import base64, json, os, re, socket, subprocess, sys, time, urllib.request

ROOT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
CTX, NS, PORT, DB = "k3d-platform", "rag-chatbot", 18798, "stream_live"
procs, results = [], []


def check(name, ok, detail=""):
    results.append(bool(ok))
    print(("PASS " if ok else "FAIL ") + name + (f"  [{detail}]" if detail else ""), flush=True)


def psql(sql):
    r = subprocess.run(["kubectl", "--context", CTX, "-n", NS, "exec", "postgres-0", "--", "psql", "-U", "rag", "-d", "postgres", "-tA", "-c", sql],
                       capture_output=True, text=True, timeout=60)
    if r.returncode != 0:
        raise RuntimeError(r.stderr[:300])


def start(jar, pw, tag):
    log = os.path.join(os.environ.get("TMPDIR", "/tmp"), f"stream-{tag}-{os.getpid()}.log")
    env = {k: v for k, v in os.environ.items() if not k.startswith("ANTHROPIC") and k != "JAVA_TOOL_OPTIONS"}
    env["SPRING_DATASOURCE_PASSWORD"] = pw
    p = subprocess.Popen(["java", "-Xmx700m", "--enable-native-access=ALL-UNNAMED", "-jar", jar, f"--server.port={PORT}",
                          f"--spring.datasource.url=jdbc:postgresql://127.0.0.1:5433/{DB}", "--app.llm.provider=extractive", "--app.ingest-on-startup=false",
                          "--app.limits.burst=3", "--app.limits.requests-per-minute=1", "--app.limits.exempt-loopback=false"],
                         cwd=ROOT, stdout=open(log, "w"), stderr=subprocess.STDOUT, env=env)
    procs.append(p)
    for _ in range(600):
        if p.poll() is not None:
            sys.exit(f"{tag} jar ended early; see {log}")
        try:
            with urllib.request.urlopen(f"http://127.0.0.1:{PORT}/healthz", timeout=2) as r:
                if r.status == 200:
                    return p, log
        except Exception:
            time.sleep(0.4)
    sys.exit("no start: " + log)


def stop(p):
    if p.poll() is None:
        p.terminate()
        try:
            p.wait(timeout=30)
        except subprocess.TimeoutExpired:
            p.kill()


def stream():
    """One streamed question. Returns (status, everything received, whether the chunked body ended with its final chunk)."""
    body = json.dumps({"message": "What does collision coverage pay for?"}).encode()
    s = socket.create_connection(("127.0.0.1", PORT), timeout=30)
    s.sendall((f"POST /v1/chat HTTP/1.1\r\nHost: 127.0.0.1\r\nContent-Type: application/json\r\nAccept: text/event-stream\r\n"
               f"Connection: close\r\nContent-Length: {len(body)}\r\n\r\n").encode() + body)
    data = b""
    try:
        while True:
            got = s.recv(65536)
            if not got:
                break
            data += got
    except OSError:
        pass
    s.close()
    m = re.match(rb"HTTP/1\.1 (\d{3})", data)
    text = data.decode(errors="replace")
    chunked = "transfer-encoding: chunked" in text.lower()
    return int(m.group(1)) if m else 0, text, (not chunked) or data.endswith(b"0\r\n\r\n")


def run(jar, pw, tag):
    print(f"\n== {tag}: {os.path.basename(jar)} (burst 3)", flush=True)
    p, log = start(jar, pw, tag)
    seen = []
    for i in range(1, 5):
        status, text, ended = stream()
        seen.append((status, text, ended))
        print(f"   streamed question {i}: HTTP {status}, 'final' event {'yes' if 'event:final' in text else 'no'}, "
              f"stream ended properly {'yes' if ended else 'NO'}, refusal text in the response {'YES' if 'Too many requests' in text else 'no'}", flush=True)
        time.sleep(0.5)
    time.sleep(1)
    logged = open(log, errors="replace").read()
    errors = sum(1 for l in logged.splitlines() if " ERROR " in l)
    illegal = logged.count("getOutputStream() has already been called")
    print(f"   server log: {errors} ERROR lines, 'getOutputStream() has already been called' {illegal} times", flush=True)
    if tag == "AFTER":
        for i in range(3):
            status, text, ended = seen[i]
            check(f"AFTER question {i + 1} of the burst is answered, completely", status == 200 and "event:final" in text and ended and "Too many requests" not in text,
                  f"HTTP {status}")
        check("AFTER the fourth is refused with 429", seen[3][0] == 429, f"HTTP {seen[3][0]}")
        check("AFTER no ERROR line and no write into a finished stream", errors == 0 and illegal == 0, f"{errors} errors, {illegal}")
    stop(p)


def main():
    if len(sys.argv) != 3:
        sys.exit(__doc__)
    before, after = os.path.abspath(sys.argv[1]), os.path.abspath(sys.argv[2])
    pw = base64.b64decode(subprocess.run(["kubectl", "--context", CTX, "-n", NS, "get", "secret", "rag-chatbot-secrets", "-o",
                                          "jsonpath={.data.db-password}"], capture_output=True, text=True).stdout).decode()
    pf = subprocess.Popen(["kubectl", "--context", CTX, "-n", NS, "port-forward", "pod/postgres-0", "5433:5432"], stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    procs.append(pf)
    try:
        time.sleep(3)
        psql(f"DROP DATABASE IF EXISTS {DB} WITH (FORCE)")
        psql(f"CREATE DATABASE {DB}")
        run(before, pw, "BEFORE")
        run(after, pw, "AFTER")
    finally:
        for p in procs:
            stop(p)
        try:
            psql(f"DROP DATABASE IF EXISTS {DB} WITH (FORCE)")
        except Exception as e:
            print("could not drop the scratch database:", e)
    print(f"\n{sum(results)}/{len(results)} checks passed (AFTER)")
    sys.exit(0 if results and all(results) else 1)


if __name__ == "__main__":
    main()
