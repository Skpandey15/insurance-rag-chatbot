#!/usr/bin/env python3 -I
"""Oversized request bodies on two real jars: BEFORE (main) and AFTER (this change).

    python3 -I eval/request-size-2026-12-22/verify_request_size_live.py BEFORE.jar AFTER.jar

Each jar runs with the pod's heap (-Xmx921m = 60 % of the 1,536 Mi limit) against a scratch database `reqsize_live` in the local k3d cluster's
Postgres (context k3d-platform ONLY, never the default context, which is a real EKS cluster), through this script's own port-forward. The scratch
database is created and dropped here. Search mode, no ingestion. The password is read from the cluster secret into the child's environment and
never printed. The BEFORE run only reports what happens; the AFTER run is checked.
"""
import base64, concurrent.futures as cf, json, os, re, socket, subprocess, sys, threading, time, urllib.error, urllib.request

ROOT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
CTX, NS, PORT, DB = "k3d-platform", "rag-chatbot", 18797, "reqsize_live"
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
    log = os.path.join(os.environ.get("TMPDIR", "/tmp"), f"reqsize-{tag}-{os.getpid()}.log")
    env = {k: v for k, v in os.environ.items() if not k.startswith("ANTHROPIC") and k != "JAVA_TOOL_OPTIONS"}
    env["SPRING_DATASOURCE_PASSWORD"] = pw
    p = subprocess.Popen(["java", "-Xmx921m", "--enable-native-access=ALL-UNNAMED", "-jar", jar, f"--server.port={PORT}",
                          f"--spring.datasource.url=jdbc:postgresql://127.0.0.1:5433/{DB}", "--app.llm.provider=extractive",
                          "--app.ingest-on-startup=false", "--app.limits.requests-per-minute=0"],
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


def post(path, parts, length, chunked=False, timeout=90):
    """Sends a POST on a raw socket and returns (status, body, seconds). `parts` yields the body in pieces; if the server answers and closes while
    the body is still being sent, the send stops and the answer is read, which is what a well-behaved client can still see."""
    t0 = time.monotonic()
    s = socket.create_connection(("127.0.0.1", PORT), timeout=timeout)
    head = f"POST {path} HTTP/1.1\r\nHost: 127.0.0.1\r\nContent-Type: application/json\r\nConnection: close\r\n"
    head += "Transfer-Encoding: chunked\r\n\r\n" if chunked else f"Content-Length: {length}\r\n\r\n"
    try:
        s.sendall(head.encode())
        for piece in parts:
            s.sendall(b"%x\r\n%s\r\n" % (len(piece), piece) if chunked else piece)
        if chunked:
            s.sendall(b"0\r\n\r\n")
    except OSError:
        pass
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
    status = int(m.group(1)) if m else 0
    body = data.split(b"\r\n\r\n", 1)[1] if b"\r\n\r\n" in data else b""
    return status, body.decode(errors="replace")[:300], time.monotonic() - t0


def message_parts(field, prefix, megabytes, suffix):
    """A JSON body with one very long string, yielded in 64 KiB pieces so the client never holds it whole. Returns (generator factory, length)."""
    block = b"a" * 65536
    count = megabytes * 16

    def gen():
        yield prefix
        for _ in range(count):
            yield block
        yield suffix

    return gen, len(prefix) + count * len(block) + len(suffix)


CHAT = (b'{"message":"', b'"}')
FEEDBACK = (b'{"messageId":"00000000-0000-0000-0000-000000000000","rating":-1,"comment":"', b'"}')


def big(path, shape, megabytes, chunked=False):
    gen, length = message_parts("x", shape[0], megabytes, shape[1])
    return post(path, gen(), length, chunked)


def small(path, obj, chunked=False):
    b = json.dumps(obj).encode()
    return post(path, [b], len(b), chunked)


def rss_mb(p):
    return int(subprocess.run(["ps", "-o", "rss=", "-p", str(p.pid)], capture_output=True, text=True).stdout.strip() or 0) / 1024


def peak_during(p, fn):
    """Runs fn while sampling the java process's resident memory; returns (result, peak MB)."""
    peak, done = [rss_mb(p)], threading.Event()

    def sample():
        while not done.wait(0.05):
            peak[0] = max(peak[0], rss_mb(p))

    t = threading.Thread(target=sample)
    t.start()
    try:
        return fn(), peak[0]
    finally:
        done.set()
        t.join()


def run(jar, pw, tag):
    print(f"\n== {tag}: {os.path.basename(jar)}", flush=True)
    p, log = start(jar, pw, tag)
    after = tag == "AFTER"
    s, _, _ = small("/v1/chat/sync", {"message": "What does collision coverage pay for?"})
    print(f"   an ordinary question: HTTP {s}", flush=True)
    idle = rss_mb(p)
    for name, path, shape in (("chat/sync", "/v1/chat/sync", CHAT), ("feedback", "/v1/feedback", FEEDBACK)):
        for chunked in (False, True):
            (status, body, secs), peak = peak_during(p, lambda: big(path, shape, 40, chunked))
            kind = "chunked" if chunked else "declared length"
            print(f"   one 40 MB body to {name} ({kind}): HTTP {status} in {secs:.2f} s, peak resident memory {peak:.0f} MB (idle {idle:.0f})", flush=True)
            if after:
                check(f"AFTER {name} {kind}: refused with 413 and the customer-safe message", status == 413 and "too large" in body, f"{status} {body[:90]}")
    # many at once, on the endpoint that the admission limit does not cover
    with cf.ThreadPoolExecutor(max_workers=16) as pool:
        statuses, peak = peak_during(p, lambda: [f.result()[0] for f in [pool.submit(big, "/v1/feedback", FEEDBACK, 40) for _ in range(16)]])
    oom = open(log, errors="replace").read().count("OutOfMemoryError")
    tally = {c: statuses.count(c) for c in sorted(set(statuses))}
    print(f"   sixteen 40 MB feedback bodies at once: answers {tally}, peak resident memory {peak:.0f} MB, 'OutOfMemoryError' lines in the log: {oom}", flush=True)
    s, _, _ = small("/v1/chat/sync", {"message": "What does collision coverage pay for?"})
    print(f"   an ordinary question afterwards: HTTP {s or 'no answer'}", flush=True)
    if after:
        check("AFTER all sixteen are refused with 413", statuses == [413] * 16, str(tally))
        check("AFTER no OutOfMemoryError", oom == 0)
        check("AFTER the service still answers", s == 200, f"HTTP {s}")
        # under the limit nothing changes
        s, b, _ = small("/v1/chat/sync", {"message": "What does collision coverage pay for? " + "x" * 60_000})
        check("AFTER a 60,000-character question (under 64 KiB) is still answered, cut to 1,000 as before", s == 200, f"HTTP {s}")
        for chunked in (False, True):
            s, b, _ = small("/v1/chat/sync", {"message": "What does collision coverage pay for?"}, chunked)
            check(f"AFTER an ordinary question, {'chunked' if chunked else 'declared length'}, is answered", s == 200 and '"conversationId"' in b, f"HTTP {s}")
        s, b, _ = small("/v1/chat", {"message": "What does collision coverage pay for?"}, chunked=True)
        check("AFTER the streaming endpoint still streams with a chunked request", s == 200 and "event:" in b, f"HTTP {s}")
        req = urllib.request.Request(f"http://127.0.0.1:{PORT}/v1/admin/metrics")
        text = urllib.request.urlopen(req, timeout=20).read().decode()
        counted = sum(float(l.rsplit(" ", 1)[1]) for l in text.splitlines() if l.startswith("http_server_requests_seconds_count") and 'status="413"' in l)
        check("AFTER the refusals are counted in the request metrics (status 413)", counted >= 20, f"{counted:.0f}")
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
