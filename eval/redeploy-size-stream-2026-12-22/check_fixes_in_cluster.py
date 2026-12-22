#!/usr/bin/env python3 -I
"""The request size limit (#28) and streams counted once (#29) on the local k3d cluster.

    python3 -I eval/redeploy-size-stream-2026-12-22/check_fixes_in_cluster.py before|after

`before` only reports what the running deployment does; `after` checks it. Context k3d-platform ONLY, never the default context (a real EKS cluster).

Sizes are sent through the ingress, as a customer would. The streamed questions go straight to ONE app pod from inside the cluster (bash in the
postgres pod), because the gateway's own limit sits in front and a port-forwarded caller is exempt from the pod's limit. They carry an
X-Forwarded-For address from the documentation range, which the pod trusts as the caller, so each run starts with a fresh allowance of 10.
"""
import base64, http.client, json, random, subprocess, sys

CTX, NS = "k3d-platform", "rag-chatbot"
MODE = sys.argv[1] if len(sys.argv) == 2 else ""
ok = []


def check(name, good, detail=""):
    if MODE == "after":
        ok.append(bool(good))
        print(("PASS " if good else "FAIL ") + name + (f"  [{detail}]" if detail else ""))


def kc(*a, **kw):
    return subprocess.run(["kubectl", "--context", CTX, "-n", NS, *a], capture_output=True, text=True, timeout=180, **kw).stdout


def ingress(path, message, chunked=False):
    body = json.dumps({"message": message}).encode()
    c = http.client.HTTPConnection("127.0.0.1", 18081, timeout=60)
    headers = {"Host": "rag.demo.localhost", "Content-Type": "application/json"}
    try:
        if chunked:
            c.request("POST", path, body=iter([body[i:i + 16384] for i in range(0, len(body), 16384)]), headers=headers, encode_chunked=True)
        else:
            c.request("POST", path, body=body, headers=headers)
    except OSError:
        pass                                                  # the server may answer before the body is all sent
    r = c.getresponse()
    out = r.status, r.read().decode(errors="replace")
    c.close()
    return out


def main():
    if MODE not in ("before", "after"):
        sys.exit(__doc__)
    q = "What does collision coverage pay for?"
    print(f"== {MODE}")
    s, b = ingress("/v1/chat/sync", q)
    print(f"   ordinary question through the ingress: HTTP {s}")
    check("A1 an ordinary question is answered", s == 200 and '"conversationId"' in b, f"HTTP {s}")
    for chunked in (False, True):
        kind = "chunked" if chunked else "declared length"
        s, b = ingress("/v1/chat/sync", q + " " + "x" * 200_000, chunked)
        print(f"   200,000-character question, {kind}: HTTP {s}")
        check(f"A2 a 200,000-character question ({kind}) is refused with 413 and the customer-safe message", s == 413 and "too large" in b, f"HTTP {s}")
    s, b = ingress("/v1/chat", q)
    check("A3 an ordinary streamed question works through the ingress", s == 200 and "event:final" in b, f"HTTP {s}")

    pod, ip = next((l.split()[0], l.split()[1]) for l in kc("get", "pods", "-l", "app=rag-chatbot", "--field-selector=status.phase=Running", "-o",
                   "jsonpath={range .items[*]}{.metadata.name}{' '}{.status.podIP}{'\\n'}{end}").splitlines() if l)
    bad = "getOutputStream() has already been called"
    before_log = kc("logs", pod)
    caller = f"198.51.100.{random.randint(1, 254)}"
    body = json.dumps({"message": q})
    request = (f"POST /v1/chat HTTP/1.1\\r\\nHost: pod\\r\\nContent-Type: application/json\\r\\nAccept: text/event-stream\\r\\n"
               f"X-Forwarded-For: {caller}\\r\\nConnection: close\\r\\nContent-Length: {len(body)}\\r\\n\\r\\n{body}")
    script = f"for i in $(seq 12); do exec 3<>/dev/tcp/{ip}/8765; printf '{request}' >&3; timeout 20 cat <&3 | base64 -w0; echo; exec 3>&-; done"
    answers = [base64.b64decode(line) for line in kc("exec", "postgres-0", "--", "bash", "-c", script).split()]
    seen = []
    for a in answers:
        status = int(a.split(b" ", 2)[1]) if a.startswith(b"HTTP/1.1 ") else 0
        complete = b"transfer-encoding: chunked" not in a.lower() or a.endswith(b"0\r\n\r\n")
        seen.append((status, complete, b"event:final" in a))
    answered = sum(1 for st, _, final in seen if st == 200 and final)
    refused = sum(1 for st, _, _ in seen if st == 429)
    cut = sum(1 for st, complete, _ in seen if st == 200 and not complete)
    log = kc("logs", pod)
    writes = log.count(bad) - before_log.count(bad)
    errors = sum(" ERROR " in l for l in log.splitlines()) - sum(" ERROR " in l for l in before_log.splitlines())
    print(f"   12 streamed questions to one pod (allowance 10): statuses {[st for st, _, _ in seen]}")
    print(f"   answered {answered}, refused {refused}, answered but cut off {cut}; new in that pod's log: {errors} ERROR lines, "
          f"'{bad}' {writes} times")
    check("A4 one pod answers its whole allowance of 10 streamed questions, then refuses", len(seen) == 12 and answered in (10, 11) and refused == 12 - answered,
          f"{answered} answered, {refused} refused")
    check("A5 no answered stream is cut off", cut == 0, f"{cut}")
    check("A6 no new ERROR line and no write into a finished stream", errors == 0 and writes == 0, f"{errors}, {writes}")
    if MODE == "after":
        print(f"\n{sum(ok)}/{len(ok)} checks passed")
        sys.exit(0 if all(ok) else 1)


main()
