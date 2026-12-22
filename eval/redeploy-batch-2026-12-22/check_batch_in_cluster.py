import base64, re, subprocess, time, urllib.request, urllib.error
CTX, NS, PORT = "k3d-platform", "rag-chatbot", 18766
def kc(*a):
    return subprocess.run(["kubectl", "--context", CTX, "-n", NS, *a], capture_output=True, text=True, timeout=90).stdout.strip()
def get(url, headers=None):
    try:
        with urllib.request.urlopen(urllib.request.Request(url, headers=headers or {}), timeout=30) as r:
            return r.status, r.read().decode()
    except urllib.error.HTTPError as e:
        return e.code, e.read().decode()
    except Exception as e:
        return 0, str(e)
ok = []
def check(name, good, detail=""):
    ok.append(bool(good)); print(("PASS " if good else "FAIL ") + name + (f"  [{detail}]" if detail else ""))
token = base64.b64decode(kc("get", "secret", "rag-chatbot-secrets", "-o", "jsonpath={.data.admin-token}")).decode()
pf = subprocess.Popen(["kubectl", "--context", CTX, "-n", NS, "port-forward", "deploy/rag-chatbot", f"{PORT}:8765"], stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
try:
    base = f"http://127.0.0.1:{PORT}"
    time.sleep(3)
    s, b = get(base + "/v1/admin/metrics", {"X-Admin-Token": token})
    names = {re.split(r"[{ ]", l)[0] for l in b.splitlines() if l and not l.startswith("#")}
    check("B1 metrics are served with the admin token", s == 200 and len(names) > 20, f"status={s}, {len(names)} metric names")
    check("B2 the app's own meters and the HTTP latency histogram are there", any(n.startswith("rag_") for n in names) and "http_server_requests_seconds_bucket" in names,
          ", ".join(sorted(n for n in names if n.startswith("rag_"))[:6]))
    check("B3 no name-redaction meters exist (switch off)", not any(n.startswith("rag_redaction_names") for n in names))
    s, _ = get(base + "/v1/admin/metrics")
    check("B4 metrics without the token are refused", s == 401, f"status={s}")
    s, b = get(base + "/actuator")
    check("B5 no actuator page is served", s == 404, f"status={s}")
    for path in ("/v1/admin/metrics", "/actuator", "/actuator/prometheus"):
        s, _ = get("http://127.0.0.1:18081" + path, {"Host": "rag.demo.localhost"})
        check(f"B6 {path} is not reachable through the ingress", s == 404, f"status={s}")
    hist = kc("exec", "postgres-0", "--", "psql", "-U", "rag", "-d", "ragchat", "-tA", "-c", "select string_agg(version||':'||type||':'||success, ',' order by installed_rank) from flyway_schema_history")
    check("B7 migration history is still exactly baseline 0 and V1 after a third pod started", hist == "0:BASELINE:true,1:SQL:true", hist)
    pods = kc("get", "pods", "-l", "app=rag-chatbot", "-o", "jsonpath={range .items[*]}{.status.containerStatuses[0].restartCount}{' '}{end}")
    pg = kc("get", "pod", "postgres-0", "-o", "jsonpath={.status.containerStatuses[0].restartCount}")
    check("B8 no container restarted (app pods and postgres)", set(pods.split()) == {"0"} and pg == "0", f"app={pods} postgres={pg}")
    errs = sum(1 for p in kc("get", "pods", "-l", "app=rag-chatbot", "-o", "name").split() for l in kc("logs", p).splitlines() if " ERROR " in l)
    check("B9 no ERROR line in the running pods' logs", errs == 0, f"{errs} lines")
finally:
    pf.terminate(); pf.wait(timeout=20)
print(f"\n{sum(ok)}/{len(ok)} checks passed")
