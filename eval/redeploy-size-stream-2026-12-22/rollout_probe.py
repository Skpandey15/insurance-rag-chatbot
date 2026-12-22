#!/usr/bin/env python3 -I
"""Asks one question every 3 seconds through the ingress and prints what came back, until it is terminated or 10 minutes pass.

    python3 -I eval/redeploy-size-stream-2026-12-22/rollout_probe.py
"""
import http.client, json, time

end = time.monotonic() + 600
while time.monotonic() < end:
    t0, line = time.monotonic(), ""
    try:
        c = http.client.HTTPConnection("127.0.0.1", 18081, timeout=30)
        c.request("POST", "/v1/chat/sync", body=json.dumps({"message": "What does collision coverage pay for?"}),
                  headers={"Host": "rag.demo.localhost", "Content-Type": "application/json"})
        r = c.getresponse()
        text = r.read().decode(errors="replace")
        line = f"{r.status}"
        if r.status == 200:
            a = json.loads(text)
            line += f" stored={a.get('stored')} cites={len(a.get('citations', []))}"
        c.close()
    except Exception as e:
        line = f"ERROR {type(e).__name__}: {e}"
    print(f"{time.strftime('%H:%M:%S')} {line} {time.monotonic() - t0:.2f}s", flush=True)
    time.sleep(3)
