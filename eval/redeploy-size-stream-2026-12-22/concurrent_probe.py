#!/usr/bin/env python3 -I
"""Sends a question through the ingress every 2.5 seconds WITHOUT waiting for the one before, so one stuck request does not stop the probing.
Prints when each was sent (UTC, to compare with cluster events), what came back and how long it took. 2.5 s stays under the gateway's 30 a minute.

    python3 -I eval/redeploy-size-stream-2026-12-22/concurrent_probe.py SECONDS
"""
import http.client, json, sys, threading, time

lock = threading.Lock()


def ask():
    sent, t0 = time.strftime("%H:%M:%S", time.gmtime()), time.monotonic()
    try:
        c = http.client.HTTPConnection("127.0.0.1", 18081, timeout=40)
        c.request("POST", "/v1/chat/sync", body=json.dumps({"message": "What does collision coverage pay for?"}),
                  headers={"Host": "rag.demo.localhost", "Content-Type": "application/json"})
        r = c.getresponse()
        r.read()
        out = str(r.status)
    except Exception as e:
        out = type(e).__name__
    with lock:
        print(f"sent {sent}Z -> {out} after {time.monotonic() - t0:.2f}s", flush=True)


threads, end = [], time.monotonic() + float(sys.argv[1])
while time.monotonic() < end:
    threads.append(threading.Thread(target=ask))
    threads[-1].start()
    time.sleep(2.5)
for t in threads:
    t.join()
