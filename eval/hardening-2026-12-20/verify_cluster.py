#!/usr/bin/env python3
"""Checks the local k3d deployment (context k3d-platform, namespace rag-chatbot) after the hardening changes.

Run:  python3 -I verify_cluster.py
It talks to the cluster ONLY through the explicit context below, deletes exactly one rag-chatbot pod (the deployment
replaces it), and starts and stops only the port-forward and psql processes it launches itself. The admin token is read
from the cluster Secret into memory and is never printed.
"""
import base64, json, subprocess, sys, time, urllib.request, urllib.error

CTX, NS = "k3d-platform", "rag-chatbot"
INGRESS = "http://127.0.0.1:18081"   # k3d maps this host port to the cluster's Traefik; Host header selects the app
HOST = "rag.demo.localhost"
PF_PORT = 18765
results = []


def check(name, ok, detail=""):
    results.append((name, ok, detail))
    print(("PASS " if ok else "FAIL ") + name + (f"  [{detail}]" if detail else ""), flush=True)


def kc(*args, timeout=90):
    r = subprocess.run(["kubectl", "--context", CTX, "-n", NS, *args], capture_output=True, text=True, timeout=timeout)
    return r.stdout.strip()


def http(method, url, body=None, headers=None, timeout=60):
    h = {"Content-Type": "application/json"}
    h.update(headers or {})
    data = json.dumps(body).encode() if body is not None else None
    req = urllib.request.Request(url, data=data, method=method, headers=h)
    try:
        with urllib.request.urlopen(req, timeout=timeout) as r:
            txt = r.read().decode()
            try:
                return r.status, dict(r.headers), json.loads(txt)
            except Exception:
                return r.status, dict(r.headers), txt
    except urllib.error.HTTPError as e:
        txt = e.read().decode()
        try:
            return e.code, dict(e.headers), json.loads(txt)
        except Exception:
            return e.code, dict(e.headers), txt
    except Exception as e:  # connection reset, timeout
        return 0, {}, str(e)


def ing(method, path, body=None, extra=None):
    return http(method, INGRESS + path, body, {"Host": HOST, **(extra or {})})


def wait_for_ingress(max_seconds=420):
    """The shared platform cluster's Traefik is restarted by the kubelet every few minutes when the VM stalls (seen
    2026-12-20: 150+ restarts). That is not the app, so the ingress sections wait for it to be up first. The wait is
    printed, so a run that needed it says so."""
    t0 = time.time()
    while time.time() - t0 < max_seconds:
        if ing("GET", "/")[0] == 200:
            if time.time() - t0 > 3:
                print(f"(ingress was down; waited {time.time() - t0:.0f} s for it)", flush=True)
            return True
        time.sleep(5)
    print("(ingress did not come up within the wait; the next checks will fail for that reason)", flush=True)
    return False


def pods():
    out = kc("get", "pods", "-l", "app=rag-chatbot", "-o",
             "jsonpath={range .items[*]}{.metadata.name}{' '}{.status.phase}{' '}{.status.containerStatuses[0].ready}{'\\n'}{end}")
    return [l.split() for l in out.splitlines() if l.strip()]


def cites(b):
    return " ".join(c.get("section", "") for c in b.get("citations", [])).lower() if isinstance(b, dict) else ""


Q1 = {"message": "What deductible options do I have for collision coverage?", "context": {"state": "CA", "product": "auto"}}
FOLLOW = "What is its deductible range?"


def main():
    # ---- C1 pods and disruption budget
    ps = []
    for _ in range(12):   # an empty answer means the shared cluster's API server stalled, not that there are no pods
        ps = pods()
        if len(ps) == 2 and all(p[1] == "Running" and p[2] == "true" for p in ps):
            break
        time.sleep(5)
    check("C1 two pods Running and Ready", len(ps) == 2 and all(p[1] == "Running" and p[2] == "true" for p in ps), str(ps))
    # The budget counts pods that are Ready at this instant, and a readiness probe can blip on the shared VM, so give it a minute.
    pdb = ""
    for _ in range(12):
        pdb = kc("get", "pdb", "rag-chatbot", "-o", "jsonpath={.spec.minAvailable} {.status.disruptionsAllowed}")
        if pdb.split() == ["1", "1"]:
            break
        time.sleep(5)
    check("C2 PodDisruptionBudget present (minAvailable 1, one disruption allowed)", pdb.split() == ["1", "1"], pdb)

    wait_for_ingress()
    # ---- C3 what the ingress exposes
    s, h, b = ing("GET", "/")
    check("C3 the chat UI is served through the ingress", s == 200 and "<html" in str(b).lower(), f"status={s}")
    for path in ["/v1/admin/stats", "/v1/admin/eval.txt", "/healthz", "/readyz"]:
        s, h, b = ing("GET", path)
        check(f"C4 {path} is NOT reachable through the ingress", s == 404, f"status={s}")
    s, h, b = ing("POST", "/v1/admin/reindex")
    check("C5 POST /v1/admin/reindex is NOT reachable through the ingress", s == 404, f"status={s}")

    # ---- C6 admin still works for the operator, through a port-forward, with the token
    token = base64.b64decode(kc("get", "secret", "rag-chatbot-secrets", "-o", "jsonpath={.data.admin-token}")).decode()
    pf = subprocess.Popen(["kubectl", "--context", CTX, "-n", NS, "port-forward", "deploy/rag-chatbot", f"{PF_PORT}:8765"],
                          stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    try:
        for _ in range(30):
            if http("GET", f"http://127.0.0.1:{PF_PORT}/healthz")[0] == 200:
                break
            time.sleep(1)
        adm = f"http://127.0.0.1:{PF_PORT}"
        s, h, b = http("GET", adm + "/v1/admin/stats")
        check("C6a admin without the token is refused (401)", s == 401, f"status={s}")
        s, h, b = http("GET", adm + "/v1/admin/eval.txt", headers={"X-Admin-Token": token}, timeout=180)
        txt = b if isinstance(b, str) else ""
        line = next((l for l in txt.splitlines() if l.startswith("Unexpected failures")), "")
        passed = next((l for l in txt.splitlines() if l.startswith("Passed")), "")
        check("C6b golden eval run inside the cluster image: 0 unexpected failures", s == 200 and line.startswith("Unexpected failures: 0"),
              f"{passed.strip()} | {line.strip()}")

        # ---- C7 sessions are shared: a follow-up resolves from stored history on a DIFFERENT pod than the first question.
        # Each trial uses its own conversation and talks to a chosen pod through its own port-forward (loopback callers are
        # not rate limited), so the pod pairing is deterministic instead of depending on the load balancer.
        names = [p[0] for p in pods()]
        fwd = []
        for i, name in enumerate(names):
            fwd.append(subprocess.Popen(["kubectl", "--context", CTX, "-n", NS, "port-forward", name, f"{PF_PORT + 1 + i}:8765"],
                                        stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL))
        try:
            for _ in range(30):
                if all(http("GET", f"http://127.0.0.1:{PF_PORT + 1 + i}/healthz")[0] == 200 for i in range(len(names))):
                    break
                time.sleep(1)
            direct = [f"http://127.0.0.1:{PF_PORT + 1 + i}" for i in range(len(names))]
            good = 0
            for trial, (a, b2) in enumerate([(0, 1), (1, 0), (0, 1), (1, 0)]):
                s1, h1, r1 = http("POST", direct[a] + "/v1/chat/sync", Q1)
                cid = r1.get("conversationId") if isinstance(r1, dict) else None
                s2, h2, r2 = http("POST", direct[b2] + "/v1/chat/sync", {"message": FOLLOW, "conversationId": cid})
                if s1 == 200 and s2 == 200 and isinstance(r2, dict) and r2.get("decision") == "ANSWER" and "collision" in cites(r2):
                    good += 1
            check("C7a a follow-up on the OTHER pod resolves from stored history (4 trials, both directions)", good == 4, f"{good}/4")

            # chained pointers: question -> pointer on pod B -> second pointer on pod A must still reach the ORIGINAL subject
            s1, h1, r1 = http("POST", direct[0] + "/v1/chat/sync", Q1)
            cid = r1.get("conversationId")
            http("POST", direct[1] + "/v1/chat/sync", {"message": FOLLOW, "conversationId": cid})
            s3, h3, r3 = http("POST", direct[0] + "/v1/chat/sync", {"message": "How long does it take?", "conversationId": cid})
            check("C7b a second pointer in the same conversation still finds the original question (chained follow-up)",
                  s3 == 200 and isinstance(r3, dict) and "collision" in cites(r3), f"status={s3} cites={cites(r3)[:80]!r}")
            row = kc("exec", "postgres-0", "--", "psql", "-U", "rag", "-d", "ragchat", "-tAc",
                     f"select state||'|'||product||'|'||array_length(turn_roles,1) from sessions where conv_id='{cid}'")
            check("C7c the shared session row holds state, product and all turns", row == "CA|auto|6", row)
        finally:
            for f in fwd:
                f.terminate()

        wait_for_ingress()
        # ---- C8 lose a pod in the middle of a conversation
        names = [p[0] for p in pods()]
        victim = names[0]
        vport = PF_PORT + 5
        vpf = subprocess.Popen(["kubectl", "--context", CTX, "-n", NS, "port-forward", victim, f"{vport}:8765"],
                               stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        try:
            for _ in range(30):
                if http("GET", f"http://127.0.0.1:{vport}/healthz")[0] == 200:
                    break
                time.sleep(1)
            s1, h1, r1 = http("POST", f"http://127.0.0.1:{vport}/v1/chat/sync", Q1)   # first question lands on the victim
            cid = r1.get("conversationId") if isinstance(r1, dict) else None
        finally:
            pass
        kc("delete", "pod", victim, "--wait=false")
        vpf.terminate()
        t0 = time.time()
        # Two kinds of request while the pod is gone:
        #  * the first FOLLOWUPS_IN_WINDOW pointer follow-ups on the original conversation (they must still resolve from stored
        #    history; the app keeps the last 6 exchanges, so more pointers than that would legitimately push the original
        #    question out of the window - found on 2026-12-20, see README "Known limits"), and
        #  * after that, a fresh standalone question each round, which only checks that the service keeps answering.
        FOLLOWUPS_IN_WINDOW = 5
        statuses, follow_results = [], []
        while time.time() - t0 < 420:   # a replacement pod can take minutes when the shared VM stalls (init container waits for DNS)
            if len(follow_results) < FOLLOWUPS_IN_WINDOW:
                s, h, b = ing("POST", "/v1/chat/sync", {"message": FOLLOW, "conversationId": cid})
                if s == 200:
                    follow_results.append(isinstance(b, dict) and b.get("decision") == "ANSWER" and "collision" in cites(b))
            else:
                s, h, b = ing("POST", "/v1/chat/sync", Q1)
            statuses.append(s)
            ready = [p for p in pods() if p[1] == "Running" and p[2] == "true"]
            if len(ready) == 2 and victim not in [p[0] for p in ready] and time.time() - t0 > 12:
                break
            time.sleep(2.5)
        check("C8a the conversation survived losing the pod that held its first question",
              len(follow_results) == FOLLOWUPS_IN_WINDOW and all(follow_results),
              f"{sum(follow_results)} of {len(follow_results)} follow-ups resolved from stored history")
        bad = [x for x in statuses if x != 200]
        check("C8b no request failed while one pod was gone (the other pod served)", not bad,
              f"statuses other than 200: {bad}" if bad else f"{len(statuses)} requests, all 200; replacement ready after {time.time() - t0:.0f}s")
        check("C8c the deployment replaced it (2 pods Ready)", len([p for p in pods() if p[1] == "Running" and p[2] == "true"]) == 2, str([p[0][-5:] for p in pods()]))

        # The admin port-forward (C6) is bound to ONE pod. C8 deletes names[0]; when that is the pod the forward is bound to (it
        # depends on how Kubernetes happens to order the two pods after a rollout) the forward dies and every later admin call fails
        # with "connection refused". Found 2026-12-21: C9a, C9b and C12 failed for exactly that reason on a fresh rollout and had
        # passed on earlier runs only by luck of the ordering. Re-open it.
        if pf.poll() is not None or http("GET", f"http://127.0.0.1:{PF_PORT}/healthz")[0] != 200:
            pf.kill()
            pf = subprocess.Popen(["kubectl", "--context", CTX, "-n", NS, "port-forward", "deploy/rag-chatbot", f"{PF_PORT}:8765"],
                                  stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
            for _ in range(30):
                if http("GET", f"http://127.0.0.1:{PF_PORT}/healthz")[0] == 200:
                    break
                time.sleep(1)

        # ---- C9 two replicas must not index at the same time
        lock = subprocess.Popen(["kubectl", "--context", CTX, "-n", NS, "exec", "postgres-0", "--", "psql", "-U", "rag", "-d", "ragchat",
                                 "-c", "select pg_advisory_lock(7301001); select pg_sleep(40);"],
                                stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        try:
            time.sleep(4)
            for _ in range(30):
                if http("GET", adm + "/healthz")[0] == 200:
                    break
                time.sleep(1)
            s, h, b = http("POST", adm + "/v1/admin/reindex", headers={"X-Admin-Token": token}, timeout=120)
            errs = b.get("errors", []) if isinstance(b, dict) else []
            check("C9a while another session holds the indexing lock, reindex is skipped", s == 200 and any("another instance" in e for e in errs),
                  f"status={s} errors={errs}")
        finally:
            lock.terminate()
            try:
                lock.wait(10)
            except subprocess.TimeoutExpired:
                lock.kill()
        # killing the kubectl client does not stop the SQL it started inside the pod, so the lock is released when that
        # statement ends (up to 40 s), or by Postgres when its connection closes. Poll until reindex runs again.
        t0 = time.time()
        b = {}
        while time.time() - t0 < 90:
            s, h, b = http("POST", adm + "/v1/admin/reindex", headers={"X-Admin-Token": token}, timeout=120)
            if isinstance(b, dict) and not b.get("errors"):
                break
            time.sleep(5)
        check("C9b once the lock holder is gone, reindex runs again (documents unchanged)",
              isinstance(b, dict) and not b.get("errors") and b.get("unchanged", 0) > 0,
              f"after {time.time() - t0:.0f}s report={ {k: b[k] for k in ('documentsSeen', 'ingested', 'unchanged', 'errors')} if isinstance(b, dict) else b}")
        wait_for_ingress()
        # ---- C11-C13 data retention (added 2026-12-20): the schema upgrade on the POPULATED cluster database, the purge
        # endpoint, and PII in a feedback comment sent through the ingress.
        psql = lambda sql: kc("exec", "postgres-0", "--", "psql", "-U", "rag", "-d", "ragchat", "-tAc", sql)
        idx = psql("select count(*) from pg_indexes where indexname in ('messages_created_idx','messages_conv_idx','feedback_msg_idx','conversations_created_idx')")
        msgs = int(psql("select count(*) from messages") or 0)
        check("C11 the upgrade added the 4 retention indexes to the populated database and kept its rows", idx == "4" and msgs >= 186,
              f"indexes={idx} messages={msgs}")
        before = msgs
        s, h, b = http("POST", adm + "/v1/admin/retention/run", headers={"X-Admin-Token": token}, timeout=120)
        after = int(psql("select count(*) from messages") or 0)
        check("C12 the purge endpoint works in the cluster and deletes nothing that is younger than the period",
              s == 200 and isinstance(b, dict) and "ran" in b and b.get("messagesDeleted", 0) == 0 and after >= before, f"status={s} reply={b} messages {before}->{after}")
        s1, h1, r1 = ing("POST", "/v1/chat/sync", Q1)
        mid = r1.get("messageId") if isinstance(r1, dict) else None
        comment = "Call me on 555-123-4567 or jo@example.com, my SSN is 123-45-6789, policy AB-123456 - wrong answer"
        s2, h2, r2 = ing("POST", "/v1/feedback", {"messageId": mid, "rating": -1, "comment": comment})
        stored = psql(f"select comment from feedback where msg_id='{mid}'")
        check("C13 a feedback comment sent through the ingress is stored redacted",
              s1 == 200 and s2 == 200 and "[PHONE]" in stored and "[SSN]" in stored and "[EMAIL]" in stored and not any(
                  x in stored for x in ("555-123-4567", "jo@example.com", "123-45-6789", "AB-123456")), stored)
    finally:
        pf.terminate()
        try:
            pf.wait(10)
        except subprocess.TimeoutExpired:
            pf.kill()

    # ---- C10 rate limit behind Traefik (do this last: it uses up the client's allowance)
    print("(waiting 70 s so the earlier requests are forgiven before the rate-limit test)", flush=True)
    time.sleep(70)
    wait_for_ingress()   # after the pause, not before: the shared Traefik can restart during it
    codes, retry = [], None
    for i in range(80):
        s, h, b = ing("POST", "/v1/chat/sync", {"message": "Is earthquake damage covered?"})
        codes.append(s)
        if s == 429 and retry is None:
            retry = h.get("Retry-After")
    # The gateway (Traefik) now refuses first: burst 10 plus a trickle, then 429 with Retry-After (see verify_gateway_limit.py).
    check("C10a burst through the ingress: some answered, then 429 with Retry-After", 429 in codes and codes.count(200) >= 8 and retry is not None,
          f"200s={codes.count(200)} 429s={codes.count(429)} retry-after={retry}")
    # one request can get in when a token refills, so send eight forged ones at once: a trusted header would let all eight through
    import concurrent.futures
    with concurrent.futures.ThreadPoolExecutor(max_workers=8) as ex:
        forged = list(ex.map(lambda _: ing("POST", "/v1/chat/sync", {"message": "Is earthquake damage covered?"}, extra={"X-Forwarded-For": "9.9.9.9"})[0], range(8)))
    check("C10b forging X-Forwarded-For does not buy a fresh allowance (at least 6 of 8 refused)", forged.count(429) >= 6, f"statuses={sorted(forged)}")
    s, h, b = ing("GET", "/")
    check("C10c the UI page itself is never rate limited", s == 200, f"status={s}")

    bad = [r for r in results if not r[1]]
    print(f"\nSUMMARY: {len(results) - len(bad)}/{len(results)} passed", flush=True)
    for n, _, d in bad:
        print("  FAILED:", n, d)
    return 1 if bad else 0


if __name__ == "__main__":
    sys.exit(main())
