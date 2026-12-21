#!/usr/bin/env python3 -I
"""A closed-loop burst against ONE pod of the k3d cluster, to see the admission limit (PR #18) work in a real pod.

    python3 -I eval/redeploy-overload-2026-12-21/burst.py [callers=256] [seconds=20] [pod=<first rag-chatbot pod>]

What it does, and only this: it starts its own `kubectl port-forward` to the pod's app port (8765), reads the admin token from the
cluster secret, reads /v1/admin/stats, lets `callers` threads each ask the next of four questions with no pause for `seconds`
seconds (POST /v1/chat/sync, search mode), reads /v1/admin/stats again, stops its own port-forward, and compares the two views:
the status codes the callers saw against the server's own `admitted` and `shed429` counters.

It uses the context `k3d-platform` and the namespace `rag-chatbot` ONLY (the default kubectl context on this machine is a real
EKS cluster: never change CTX to it). Questions are stored in `messages`, redacted, as any chat is. The load generator runs on
the same machine as the port-forward, so read the result as "the gate behaves in a pod", not as a capacity figure.

This file is a rewrite. The first recorded run (NOTES.md) used an ad hoc script that was not kept. Same method, not the same file, and
NOT the same result: 256 callers refused 50.5 % there and 0.2 % here (see NOTES.md for why that is not a contradiction). The refused
share depends on how long an answer takes against the 1 s queue wait, so do not quote one number as 'what the gate does'.
"""
import base64, collections, json, subprocess, sys, threading, time, urllib.error, urllib.request

CTX, NS, PORT = "k3d-platform", "rag-chatbot", 18765
QUESTIONS = ["Is earthquake damage covered?", "How long does it take to file a claim?",
             "What does a homeowners policy not cover?", "Do I need flood insurance?"]


def kc(*a):
    return subprocess.run(["kubectl", "--context", CTX, "-n", NS, *a], capture_output=True, text=True, timeout=60).stdout.strip()


def call(method, path, body=None, headers=None, timeout=30):
    data = json.dumps(body).encode() if body is not None else None
    req = urllib.request.Request(f"http://127.0.0.1:{PORT}{path}", data=data, method=method,
                                 headers={"Content-Type": "application/json", **(headers or {})})
    t0 = time.monotonic()
    try:
        with urllib.request.urlopen(req, timeout=timeout) as r:
            return r.status, dict(r.headers), r.read().decode(), time.monotonic() - t0
    except urllib.error.HTTPError as e:
        return e.code, dict(e.headers), e.read().decode(), time.monotonic() - t0
    except Exception as e:
        return 0, {}, str(e), time.monotonic() - t0


def pct(xs, p):
    xs = sorted(xs)
    return xs[min(len(xs) - 1, int(len(xs) * p))] if xs else float("nan")


def main():
    callers = int(sys.argv[1]) if len(sys.argv) > 1 else 256
    seconds = float(sys.argv[2]) if len(sys.argv) > 2 else 20
    pod = sys.argv[3] if len(sys.argv) > 3 else kc("get", "pods", "-l", "app=rag-chatbot", "-o", "jsonpath={.items[0].metadata.name}")
    if not pod:
        sys.exit("no rag-chatbot pod found in " + CTX)
    token = base64.b64decode(kc("get", "secret", "rag-chatbot-secrets", "-o", "jsonpath={.data.admin-token}")).decode()
    pf = subprocess.Popen(["kubectl", "--context", CTX, "-n", NS, "port-forward", pod, f"{PORT}:8765"],
                          stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    try:
        for _ in range(40):
            if call("GET", "/readyz", timeout=2)[0] == 200:
                break
            time.sleep(0.5)
        else:
            sys.exit("pod did not answer /readyz through the port-forward")
        adm = {"X-Admin-Token": token}
        before = json.loads(call("GET", "/v1/admin/stats", headers=adm)[2])

        seen = collections.Counter()
        lat = {200: [], 429: []}
        retry_after, bodies = set(), set()
        lock, stop_at = threading.Lock(), time.monotonic() + seconds

        def worker(i):
            n = i
            while time.monotonic() < stop_at:
                s, h, b, dt = call("POST", "/v1/chat/sync", {"message": QUESTIONS[n % len(QUESTIONS)]}, timeout=60)
                n += 1
                with lock:
                    seen[s] += 1
                    if s in lat:
                        lat[s].append(dt)
                    if s == 429:
                        retry_after.add(h.get("Retry-After"))
                        bodies.add(b[:120])

        ts = [threading.Thread(target=worker, args=(i,)) for i in range(callers)]
        t0 = time.monotonic()
        [t.start() for t in ts]
        [t.join() for t in ts]
        wall = time.monotonic() - t0
        time.sleep(3)
        s_next = call("POST", "/v1/chat/sync", {"message": QUESTIONS[0]})[0]
        after = json.loads(call("GET", "/v1/admin/stats", headers=adm)[2])

        total = sum(seen.values())
        print(f"pod={pod} callers={callers} seconds={seconds} wall={wall:.1f}s")
        print("statuses:", dict(seen), f"| refused share {seen[429] / total:.1%}" if total else "")
        print(f"answered {seen[200]} = {seen[200] / wall:.0f}/s, p50 {pct(lat[200], .5) * 1000:.0f} ms, p95 {pct(lat[200], .95) * 1000:.0f} ms,"
              f" max {max(lat[200], default=0) * 1000:.0f} ms")
        if lat[429]:
            print(f"refused median {pct(lat[429], .5) * 1000:.0f} ms, Retry-After {sorted(map(str, retry_after))}, body {sorted(bodies)}")
        da = after["admission"]["admitted"] - before["admission"]["admitted"]
        ds = after["admission"]["shed429"] - before["admission"]["shed429"]
        print(f"server counters: admitted +{da} (callers saw {seen[200]} answers), shed429 +{ds} (callers saw {seen[429]} refusals)")
        print(f"after: inFlight {after['admission']['inFlight']}, waiting {after['admission']['waiting']}, dbPool {after['dbPool']},"
              f" turnsNotStored {before['turnsNotStored']} -> {after['turnsNotStored']}, next request {s_next}")
        # +1 admitted for the final probe request, which is made after the callers stop and counted by the server
        ok = da - 1 == seen[200] and ds == seen[429] and not (set(seen) - {200, 429})
        print("COUNTERS MATCH THE CALLERS" if ok else "COUNTERS DO NOT MATCH (or a status other than 200/429 was seen)")
    finally:
        pf.terminate()
        try:
            pf.wait(timeout=10)
        except subprocess.TimeoutExpired:
            pf.kill()


if __name__ == "__main__":
    main()
