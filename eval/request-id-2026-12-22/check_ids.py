"""Sends requests to one app pod of a namespace and checks that each one's id is on its log lines. usage: check_ids.py <namespace>"""
import json, re, subprocess, sys, time, urllib.request, urllib.error
NS = sys.argv[1]
def kc(*a): return subprocess.run(["kubectl", "--context", "k3d-platform", "-n", NS, *a], capture_output=True, text=True, timeout=60).stdout
pod = kc("get", "pods", "-l", "app=rag-chatbot", "-o", "name").split()[0]
pf = subprocess.Popen(["kubectl", "--context", "k3d-platform", "-n", NS, "port-forward", pod, "18781:8765"], stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
def post(path, body, request_id=None):
    headers = {"Content-Type": "application/json"}
    if request_id: headers["X-Request-Id"] = request_id
    req = urllib.request.Request("http://127.0.0.1:18781" + path, data=body if isinstance(body, bytes) else json.dumps(body).encode(), headers=headers)
    try:
        with urllib.request.urlopen(req, timeout=30) as r: return r.status, r.headers.get("X-Request-Id"), r.read().decode()
    except urllib.error.HTTPError as e: return e.code, e.headers.get("X-Request-Id"), e.read().decode()
ok = []
def check(name, passed, detail=""):
    ok.append(passed); print(f"  {'PASS' if passed else 'FAIL'}  {name}  {detail}")
try:
    time.sleep(3)
    q = {"message": "What does collision coverage pay for?"}
    s1, id1, b1 = post("/v1/chat/sync", q)
    s2, id2, b2 = post("/v1/chat", q)
    s3, id3, _ = post("/v1/chat/sync", q, "gateway-abc.123456")
    s4, id4, _ = post("/v1/chat/sync", q, "evil id; INFO forged line")
    s5, id5, _ = post("/v1/chat/sync", {"message": "x" * 200000})
    time.sleep(2)
    log = kc("logs", pod, "-c", "app", "--tail=-1").splitlines()
    def lines(i): return [l for l in log if f"[req={i}]" in l]
    d1 = json.loads(b1)
    check("a normal answer", s1 == 200 and re.fullmatch("[0-9a-f]{16}", id1 or "") is not None, f"id={id1}")
    a = [l for l in lines(id1) if "chat decision=" in l]
    check("its line names conversation and message", len(a) == 1 and a[0].endswith(f"conversation={d1['conversationId']} message={d1['messageId']}"))
    final = json.loads(re.search(r"event:final\ndata:(.*)", b2).group(1))
    a = [l for l in lines(id2) if "chat decision=" in l]
    check("a streamed answer, logged on a worker thread", s2 == 200 and len(a) == 1 and final["messageId"] in a[0] and "chat-" in a[0], f"id={id2}")
    check("a gateway's id is kept", id3 == "gateway-abc.123456" and len(lines(id3)) == 1)
    check("a forged id is replaced and never logged", re.fullmatch("[0-9a-f]{16}", id4 or "") is not None and not any("forged" in l for l in log))
    check("a refused request still has an id", s5 == 413 and bool(id5), f"status={s5} id={id5}")
    check("lines outside a request say so", any("[req=-]" in l for l in log))
    check("no ERROR lines", not any(" ERROR " in l for l in log))
    print("  example:", next(l for l in lines(id1) if "chat decision=" in l))
finally:
    pf.terminate(); pf.wait(timeout=20)
print(f"{sum(ok)}/{len(ok)} passed")
