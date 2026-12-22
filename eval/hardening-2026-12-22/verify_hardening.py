#!/usr/bin/env python3
"""Proves the hardened manifests in a throwaway namespace of a local k3d cluster before they reach the real one.

    python3 -I eval/hardening-2026-12-22/verify_hardening.py probe rag-chatbot      # what can reach what (read only)
    python3 -I eval/hardening-2026-12-22/verify_hardening.py test <app image>       # upgrade and fresh install in rag-scratch

"test" creates the namespace rag-scratch, deletes it at the end and touches nothing else. It runs twice: an upgrade (the
database first initialised by the manifest on origin/main, which starts as root) and a fresh install.
"""
import json, secrets, subprocess, sys, time, urllib.error, urllib.request

CTX, SCRATCH = "k3d-platform", "rag-scratch"
WORKLOADS = ("statefulset/postgres", "deployment/rag-chatbot", "statefulset/prometheus", "deployment/grafana")


def run(args, data=None, check=True):
    r = subprocess.run(args, input=data, capture_output=True, text=True)
    if check and r.returncode:
        raise RuntimeError(f"{' '.join(args[:8])}: {r.stderr.strip()[:400]}")
    return r


def k(ns, *args, data=None, check=True):
    return run(["kubectl", "--context", CTX, "-n", ns, *args], data, check)


def tcp(ns, target, host, port, container=None):
    """Whether a pod with bash can open a TCP connection; nothing is sent."""
    extra = ["-c", container] if container else []
    r = k(ns, "exec", target, *extra, "--", "bash", "-c", f"timeout 4 bash -c 'exec 3<>/dev/tcp/{host}/{port}'", check=False)
    return "reachable" if r.returncode == 0 else "blocked"


def get(ns, target, url):
    r = k(ns, "exec", target, "--", "wget", "-q", "-T", "4", "-O", "/dev/null", url, check=False)
    return "reachable" if r.returncode == 0 else "blocked"


def probe(ns):
    app = "deploy/rag-chatbot"
    return {
        "app -> its database (needed)": tcp(ns, app, "postgres", 5432, "app"),
        "app -> api.anthropic.com:443 (needed for Claude)": tcp(ns, app, "api.anthropic.com", 443, "app"),
        "app -> Kubernetes API": tcp(ns, app, "kubernetes.default.svc", 443, "app"),
        "app -> Grafana": tcp(ns, app, "grafana", 3000, "app"),
        "app -> Argo CD": tcp(ns, app, "argocd-server.argocd.svc", 443, "app"),
        "grafana -> app": get(ns, "deploy/grafana", "http://rag-chatbot/healthz"),
        "grafana -> Prometheus (needed)": get(ns, "deploy/grafana", "http://prometheus:9090/-/ready"),
        "another namespace -> app": tcp("argocd", "deploy/argocd-repo-server", f"rag-chatbot.{ns}.svc", 80, "argocd-repo-server"),
        "another namespace -> database": tcp("argocd", "deploy/argocd-repo-server", f"postgres.{ns}.svc", 5432, "argocd-repo-server"),
    }


def through_gateway(host, method, path, body=None):
    req = urllib.request.Request(f"http://127.0.0.1:18081{path}", None if body is None else json.dumps(body).encode(),
                                 {"Host": host, "Content-Type": "application/json"}, method=method)
    for _ in range(30):     # the gateway needs a moment to learn a new route
        try:
            with urllib.request.urlopen(req, timeout=30) as r:
                return r.status, r.read().decode()
        except urllib.error.HTTPError as e:
            if e.code not in (404, 502, 503):
                return e.code, ""
        time.sleep(2)
    return 0, ""


def render(image):
    out = run(["kubectl", "kustomize", "k8s"]).stdout
    for old, new in (("namespace: rag-chatbot\n", f"namespace: {SCRATCH}\n"),
                     ("rag-chatbot-gateway-ratelimit@", f"{SCRATCH}-gateway-ratelimit@"),
                     ("rag.demo.localhost", "rag-scratch.demo.localhost"),
                     ("grafana.demo.localhost", "grafana-scratch.demo.localhost"),
                     ("image: rag-chatbot:local", f"image: {image}"),
                     ("replicas: 2\n", "replicas: 1\n")):
        assert old in out, old
        out = out.replace(old, new)
    return out


def create_namespace(level):
    run(["kubectl", "--context", CTX, "delete", "namespace", SCRATCH, "--ignore-not-found", "--wait=true"])
    run(["kubectl", "--context", CTX, "create", "namespace", SCRATCH])
    run(["kubectl", "--context", CTX, "label", "namespace", SCRATCH, f"pod-security.kubernetes.io/enforce={level}"])
    k(SCRATCH, "create", "secret", "generic", "rag-chatbot-secrets", f"--from-literal=db-password={secrets.token_hex(16)}",
      f"--from-literal=admin-token={secrets.token_hex(24)}")
    k(SCRATCH, "create", "secret", "generic", "rag-chatbot-monitoring", f"--from-literal=metrics-token={secrets.token_hex(24)}",
      f"--from-literal=grafana-admin-password={secrets.token_hex(16)}")


def wait(*workloads):
    for w in workloads:
        k(SCRATCH, "rollout", "status", w, "--timeout=420s")


def sql(statement):
    return k(SCRATCH, "exec", "postgres-0", "-c", "postgres", "--", "psql", "-U", "rag", "-d", "ragchat", "-tAc", statement).stdout.strip()


def who(target, container):
    return k(SCRATCH, "exec", target, "-c", container, "--", "id", "-u").stdout.strip()


def checks():
    status, body = through_gateway("rag-scratch.demo.localhost", "POST", "/v1/chat/sync",
                                   {"message": "Does collision cover hail?", "context": {"state": "CA", "product": "auto"}})
    time.sleep(35)   # two scrape intervals
    up = k(SCRATCH, "exec", "prometheus-0", "--", "wget", "-q", "-O", "-",
           "http://localhost:9090/api/v1/query?query=up%7Bjob%3D%22rag-chatbot%22%7D").stdout
    pods = json.loads(k(SCRATCH, "get", "pods", "-o", "json").stdout)["items"]
    return {
        "user ids (database, app, Prometheus, Grafana)": [
            who("statefulset/postgres", "postgres"), who("deployment/rag-chatbot", "app"),
            who("statefulset/prometheus", "prometheus"), who("deployment/grafana", "grafana")],
        "a question through the gateway": f"{status} {json.loads(body)['decision'] if body else ''}".strip(),
        "Prometheus sees the app as up": [r["value"][1] for r in json.loads(up)["data"]["result"]],
        "restarts": sum(c["restartCount"] for p in pods for c in p["status"]["containerStatuses"]),
        "ERROR lines in the app log": k(SCRATCH, "logs", "deploy/rag-chatbot", "-c", "app").stdout.count(" ERROR "),
        "reachability": probe(SCRATCH),
    }


def test(image):
    manifests, out = render(image), {}
    old_postgres = run(["git", "show", "origin/main:k8s/postgres.yaml"]).stdout.replace("namespace: rag-chatbot", f"namespace: {SCRATCH}")
    try:
        create_namespace("baseline")
        k(SCRATCH, "apply", "-f", "-", data=old_postgres)
        wait("statefulset/postgres")
        time.sleep(5)
        sql("CREATE TABLE upgrade_marker (v text); INSERT INTO upgrade_marker VALUES ('written before the upgrade')")
        before = who("statefulset/postgres", "postgres")
        k(SCRATCH, "apply", "-f", "-", data=manifests)
        wait(*WORKLOADS)
        labelled = run(["kubectl", "--context", CTX, "label", "--overwrite", "namespace", SCRATCH,
                        "pod-security.kubernetes.io/enforce=restricted"])
        for w in WORKLOADS:                      # recreate every pod under "restricted": admission would refuse a bad one
            k(SCRATCH, "rollout", "restart", w)
        wait(*WORKLOADS)
        out["upgrade"] = {"database user before": before, "the row written before": sql("SELECT v FROM upgrade_marker"),
                          "pod security warnings": [line for line in labelled.stderr.splitlines() if line.startswith("Warning")],
                          **checks()}
        create_namespace("restricted")
        k(SCRATCH, "apply", "-f", "-", data=manifests)
        wait(*WORKLOADS)
        out["fresh install, restricted from the start"] = checks()
    except Exception:
        print(k(SCRATCH, "get", "pods", check=False).stdout)
        print(k(SCRATCH, "get", "events", "--sort-by=.lastTimestamp", check=False).stdout[-3000:])
        raise
    finally:
        run(["kubectl", "--context", CTX, "delete", "namespace", SCRATCH, "--ignore-not-found", "--wait=true"], check=False)
    print(json.dumps(out, indent=2))


if __name__ == "__main__":
    if len(sys.argv) == 3 and sys.argv[1] == "probe":
        print(json.dumps(probe(sys.argv[2]), indent=2))
    elif len(sys.argv) == 3 and sys.argv[1] == "test":
        test(sys.argv[2])
    else:
        sys.exit(__doc__)
