#!/usr/bin/env python3
"""Checks the gateway-level (Traefik) rate limit on the k3d-platform cluster, through the real ingress.

Why: the app's own limit counts per pod, so with 2 replicas one client could send up to twice the setting. The gateway limit
counts per client across all pods. Proof shape: over one minute a client sending 4 requests per second gets about 40 through
(burst 10 + 30 per minute) from ONE shared bucket; per-pod buckets would allow about 80.

Needs: the cluster up, `kubectl apply -f k8s/ingress.yaml` done, Traefik answering on host port 18081. Uses chat requests that
do not call Claude (the cluster has no credentials). Usage:  python3 -I verify_gateway_limit.py
"""
import concurrent.futures, json, subprocess, sys, time, urllib.error, urllib.request

CTX, NS = "k3d-platform", "rag-chatbot"
INGRESS, HOST = "http://127.0.0.1:18081", "rag.demo.localhost"
results = []


def check(name, ok, detail=""):
    results.append((name, ok, detail))
    print(("PASS " if ok else "FAIL ") + name + (f"  [{detail}]" if detail else ""), flush=True)


def kc(*args):
    r = subprocess.run(["kubectl", "--context", CTX, "-n", NS, "--request-timeout=30s", *args], capture_output=True, text=True, timeout=90)
    return r.stdout.strip()


def call(method, path, body=None, headers=None):
    h = {"Host": HOST, "Content-Type": "application/json", **(headers or {})}
    data = json.dumps(body).encode() if body is not None else None
    req = urllib.request.Request(INGRESS + path, data=data, method=method, headers=h)
    try:
        with urllib.request.urlopen(req, timeout=60) as r:
            return r.status, dict(r.headers), r.read().decode()
    except urllib.error.HTTPError as e:
        return e.code, dict(e.headers), e.read().decode()
    except Exception as e:
        return 0, {}, str(e)


def wait_for_ingress(max_seconds=420):
    t0 = time.time()
    while time.time() - t0 < max_seconds:
        if call("GET", "/")[0] == 200:
            if time.time() - t0 > 3:
                print(f"(ingress was down; waited {time.time() - t0:.0f} s for it)", flush=True)
            return True
        time.sleep(5)
    return False


def burst(path, n, body, headers=None):
    with concurrent.futures.ThreadPoolExecutor(max_workers=n) as ex:
        return list(ex.map(lambda _: call("POST", path, body, headers), range(n)))


def gateway_429(r):
    """The gateway answers 429 in plain text; the app answers 429 as JSON with Retry-After."""
    return r[0] == 429 and not r[2].lstrip().startswith("{")


def main():
    avg = kc("get", "middleware", "gateway-ratelimit", "-o", "jsonpath={.spec.rateLimit.average}")
    burst_cfg = kc("get", "middleware", "gateway-ratelimit", "-o", "jsonpath={.spec.rateLimit.burst}")
    key = r"{.metadata.annotations.traefik\.ingress\.kubernetes\.io/router\.middlewares}"
    api_ann = kc("get", "ingress", "rag-chatbot-api", "-o", f"jsonpath={key}")
    ui_ann = kc("get", "ingress", "rag-chatbot", "-o", f"jsonpath={key}")
    check("G1 the rate-limit middleware exists (30 per minute, burst 10)", avg == "30" and burst_cfg == "10", f"average={avg} burst={burst_cfg}")
    check("G2 only the API ingress uses it, the page does not", api_ann == "rag-chatbot-gateway-ratelimit@kubernetescrd" and ui_ann == "", f"api={api_ann!r} ui={ui_ann!r}")

    wait_for_ingress()
    print("(waiting 30 s so the client's bucket is full again)", flush=True)
    time.sleep(30)
    wait_for_ingress()

    q = {"message": "Is earthquake damage covered?"}
    # SUSTAINED rate is the real proof. A client sending about 4 requests per second for 60 s is allowed the burst (10) plus
    # 30 per minute = about 40 by ONE shared bucket. Two per-pod buckets would allow about 80. (Short bursts are less exact:
    # through Traefik 11 to 20 of 30 simultaneous requests got through in my runs, so the burst size is only recorded.)
    end_at = time.time() + 60

    def worker(_):
        out = []
        while time.time() < end_at:
            out.append(call("POST", "/v1/chat/sync", q))
            time.sleep(1.0)
        return out

    with concurrent.futures.ThreadPoolExecutor(max_workers=4) as ex:
        res = [r for lst in ex.map(worker, range(4)) for r in lst]
    allowed = sum(1 for r in res if r[0] == 200)
    gw = sum(1 for r in res if gateway_429(r))
    app429 = sum(1 for r in res if r[0] == 429 and not gateway_429(r))
    errors = sum(1 for r in res if r[0] == 0)
    check("G3 over one minute a client gets about 40 requests through (burst 10 + 30/min), not about 80 (two per-pod buckets)",
          25 <= allowed <= 55 and gw >= len(res) - allowed - errors - 5 and gw >= 30,
          f"sent={len(res)} allowed={allowed} gateway-refused={gw} connection-errors={errors}")
    check("G4 the limiting is done by the gateway: no pod's own limiter ever had to answer 429", app429 == 0, f"app-429s={app429}")
    refused = next((r for r in res if gateway_429(r)), None)
    if refused:
        print(f"     a gateway refusal looks like: status 429, headers {sorted(k for k in refused[1])}, body {refused[2][:80]!r}", flush=True)

    # The bucket is empty here and refills one token every 2 s, so ONE request can legitimately get in. Send eight at once with
    # a forged address: if the gateway trusted the header they would share a fresh bucket of 10 and all pass; if it ignores the
    # header, nearly all are refused.
    forged = burst("/v1/chat/sync", 8, q, {"X-Forwarded-For": "9.9.9.9"})
    refused_forged = sum(1 for r in forged if gateway_429(r))
    check("G5 forging X-Forwarded-For does not buy a fresh allowance (8 forged requests, at least 6 refused)", refused_forged >= 6,
          f"refused={refused_forged} of 8, statuses={sorted(r[0] for r in forged)}")

    ui = []
    with concurrent.futures.ThreadPoolExecutor(max_workers=20) as ex:
        ui = list(ex.map(lambda _: call("GET", "/")[0], range(40)))
    check("G6 the chat page itself is never limited, even while the API bucket is empty", ui.count(200) == 40, f"200s={ui.count(200)}/40")

    fb = burst("/v1/feedback", 40, {"messageId": "does-not-exist", "rating": 1})
    # Only "limited at all": a short burst through Traefik is not exact (bursts of 11 to 36 got through in my runs, most likely
    # because Traefik starts fresh buckets whenever it reloads its configuration, which happens often on this flapping cluster).
    check("G7 /v1/feedback is limited too (its own bucket): the gateway refuses some of a burst of 40", sum(1 for r in fb if gateway_429(r)) >= 1,
          f"gateway-429s={sum(1 for r in fb if gateway_429(r))} statuses={sorted(set(r[0] for r in fb))}")

    time.sleep(12)   # refill is 0.5 per second, so about 6 requests are allowed again
    wait_for_ingress()
    r = call("POST", "/v1/chat/sync", q)
    check("G8 after a pause the same client can chat again", r[0] == 200, f"status={r[0]}")

    failed = [x for x in results if not x[1]]
    print(f"\nSUMMARY: {len(results) - len(failed)}/{len(results)} passed")
    for n, _, d in failed:
        print("  FAILED:", n, d)
    sys.exit(1 if failed else 0)


if __name__ == "__main__":
    main()
