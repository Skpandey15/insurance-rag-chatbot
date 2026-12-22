#!/usr/bin/env python3 -I
"""Restarts the app N times on the local k3d cluster while requests keep arriving through the ingress, and counts what failed.

    python3 -I eval/redeploy-size-stream-2026-12-22/measure_rollouts.py N

Two probes, neither waiting for its previous request: the chat page (GET /, 10 a second; the one path with no gateway rate limit, and the same
route to the pods as a question) and a question (POST /v1/chat/sync, every 2.5 s, under the gateway's 30 a minute). Context k3d-platform ONLY.
It restarts the deployment's pods; it changes no manifest.
"""
import collections, http.client, json, subprocess, sys, threading, time

CTX, NS = "k3d-platform", "rag-chatbot"
stop, lock = threading.Event(), threading.Lock()
sent, failed, slow, threads = collections.Counter(), [], [], []


def utc():
    return time.strftime("%H:%M:%S", time.gmtime())


def one(kind):
    at, t0 = utc(), time.monotonic()
    try:
        c = http.client.HTTPConnection("127.0.0.1", 18081, timeout=40)
        if kind == "page":
            c.request("GET", "/", headers={"Host": "rag.demo.localhost"})
        else:
            c.request("POST", "/v1/chat/sync", body=json.dumps({"message": "What does collision coverage pay for?"}),
                      headers={"Host": "rag.demo.localhost", "Content-Type": "application/json"})
        r = c.getresponse()
        r.read()
        c.close()
        out = str(r.status)
    except Exception as e:
        out = type(e).__name__
    took = time.monotonic() - t0
    with lock:
        sent[kind] += 1
        if out != "200":
            failed.append(f"{at}Z {kind}: {out} after {took:.2f}s")
        elif took > 2:
            slow.append(f"{at}Z {kind}: 200 after {took:.2f}s")


def probe(kind, every):
    while not stop.is_set():
        t = threading.Thread(target=one, args=(kind,))
        t.start()
        threads.append(t)
        stop.wait(every)


def kc(*a):
    return subprocess.run(["kubectl", "--context", CTX, "-n", NS, *a], capture_output=True, text=True, timeout=300)


def pods():
    return set(kc("get", "pods", "-l", "app=rag-chatbot", "-o", "name").stdout.split())


def main():
    n = int(sys.argv[1])
    hook = kc("get", "deploy", "rag-chatbot", "-o", "jsonpath={.spec.template.spec.containers[0].lifecycle}").stdout
    print(f"{utc()}Z preStop on the live deployment: {hook or 'none'}", flush=True)
    probes = [threading.Thread(target=probe, args=("page", 0.1)), threading.Thread(target=probe, args=("question", 2.5))]
    for p in probes:
        p.start()
    done = 0
    try:
        for i in range(n):
            time.sleep(5)
            old = pods()
            r = kc("rollout", "restart", "deploy/rag-chatbot")
            if r.returncode:
                print("restart refused:", r.stderr.strip()[:200])
                break
            s = kc("rollout", "status", "deploy/rag-chatbot", "--timeout=240s")
            time.sleep(20)
            replaced = not (old & pods())
            done += s.returncode == 0 and replaced
            print(f"{utc()}Z restart {i + 1}: {'rolled out' if s.returncode == 0 else 'NOT rolled out'}, "
                  f"{'every pod replaced' if replaced else 'NOT every pod replaced'}", flush=True)
    finally:
        stop.set()
        for p in probes:
            p.join()
        for t in threads:
            t.join()
    for kind in ("page", "question"):
        bad = sum(f" {kind}: " in f for f in failed)
        print(f"{kind}: {sent[kind]} sent, {bad} failed")
    print(f"restarts completed: {done} of {n}")
    for line in sorted(failed):
        print("  failed", line)
    for line in sorted(slow)[:10]:
        print("  slow  ", line)


main()
