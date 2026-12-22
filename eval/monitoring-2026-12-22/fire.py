# In the throw-away namespace only: take one copy away, then both, and watch which alerts really fire.
import json, subprocess, time, urllib.request, urllib.parse
def scale(n): print(subprocess.run(["kubectl", "--context", "k3d-platform", "-n", "rag-montest", "scale", "deploy/rag-chatbot", f"--replicas={n}"],
                                   capture_output=True, text=True, timeout=60).stdout.strip(), flush=True)
def q(expr):
    u = "http://127.0.0.1:13001/api/datasources/proxy/uid/prometheus/api/v1/query?" + urllib.parse.urlencode({"query": expr})
    return json.load(urllib.request.urlopen(u, timeout=20))["data"]["result"]
def show(minute):
    alerts = sorted(f'{r["metric"]["alertname"]}={r["metric"]["alertstate"]}' for r in q("ALERTS"))
    up = q('count(up{job="rag-chatbot"} == 1) or vector(0)')[0]["value"][1]
    print(f"  +{minute:>2} min  copies up {up}  alerts {alerts or 'none'}", flush=True)
start = time.time(); show(0)
for replicas, minutes in ((1, 7), (0, 4), (2, 3)):
    scale(replicas)
    for _ in range(minutes):
        time.sleep(60); show(round((time.time() - start) / 60))
