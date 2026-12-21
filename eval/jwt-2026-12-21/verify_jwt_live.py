#!/usr/bin/env python3 -I
"""Checks the JWT verification on the REAL jar with the identity provider's key set read from a URL.

    ./mvnw -B -DskipTests package && python3 -I eval/jwt-2026-12-21/verify_jwt_live.py

Everything stays on this machine. The tokens are signed with the `openssl` command line tool (so the signer is neither the JDK nor the
library under test), with RSA keys generated into a temporary directory that is deleted at the end. The "identity provider" is a tiny HTTP
server in this script on 127.0.0.1:18791 serving a key set that the script changes; a second server on 18792 plays an attacker and must
never be contacted. No real identity provider was involved. The app runs the real jar on port 18793 in search mode against a scratch
database `jwt_live` in the k3d cluster's Postgres (context k3d-platform ONLY, never the default context, which is real EKS) through this
script's own port-forward on 5433; the database is created and dropped here and the cluster's own `ragchat` database is not touched. The
password is read from the cluster secret into the child's environment and never printed. Cache time 6 s and re-read limit 2 s are set only
so rotation can be seen in seconds (the defaults are 900 s and 30 s).
"""
import base64, http.server, json, os, re, shutil, subprocess, sys, tempfile, threading, time, urllib.error, urllib.request

ROOT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
JAR = os.path.join(ROOT, "target", "insurance-rag-chatbot-0.1.0-SNAPSHOT.jar")
CTX, NS = "k3d-platform", "rag-chatbot"
IDP_PORT, EVIL_PORT, APP_PORT = 18791, 18792, 18793
ISS, AUD = "https://idp.test", "rag-chat"
results, procs, tmp = [], [], tempfile.mkdtemp(prefix="jwt-live-")


def check(name, ok, detail=""):
    results.append(bool(ok))
    print(("PASS " if ok else "FAIL ") + name + (f"  [{detail}]" if detail else ""), flush=True)


def b64(b):
    return base64.urlsafe_b64encode(b).rstrip(b"=").decode()


class Idp(http.server.BaseHTTPRequestHandler):
    keys, status, hits = [], 200, 0

    def do_GET(self):
        type(self).hits += 1
        body = json.dumps({"keys": type(self).keys}).encode()
        self.send_response(type(self).status)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def log_message(self, *a):
        pass


class Evil(Idp):
    keys, status, hits = [], 200, 0


def serve(handler, port):
    srv = http.server.ThreadingHTTPServer(("127.0.0.1", port), handler)
    threading.Thread(target=srv.serve_forever, daemon=True).start()
    return srv


class Key:
    count = 0

    def __init__(self, kid):
        Key.count += 1   # one file per key, even when two keys claim the same kid (the attacker's does)
        self.kid, self.path = kid, os.path.join(tmp, f"key-{Key.count}.pem")
        subprocess.run(["openssl", "genrsa", "-out", self.path, "2048"], check=True, capture_output=True)
        mod = subprocess.run(["openssl", "rsa", "-in", self.path, "-noout", "-modulus"], check=True, capture_output=True, text=True).stdout
        self.jwk = {"kty": "RSA", "kid": kid, "use": "sig", "alg": "RS256", "e": "AQAB",
                    "n": b64(bytes.fromhex(re.search(r"Modulus=([0-9A-Fa-f]+)", mod).group(1)))}

    def token(self, kid=None, exp_in=600, extra_header=None):
        header = {"alg": "RS256", "typ": "JWT", "kid": kid or self.kid}
        header.update(extra_header or {})
        payload = {"sub": "user-42", "iss": ISS, "aud": AUD, "exp": int(time.time()) + exp_in}
        signing_input = b64(json.dumps(header).encode()) + "." + b64(json.dumps(payload).encode())
        sig = subprocess.run(["openssl", "dgst", "-sha256", "-sign", self.path], input=signing_input.encode(), check=True, capture_output=True).stdout
        return signing_input + "." + b64(sig)


def call(token=None, timeout=60):
    headers = {"Content-Type": "application/json"}
    if token is not None:
        headers["Authorization"] = "Bearer " + token
    req = urllib.request.Request(f"http://127.0.0.1:{APP_PORT}/v1/chat/sync", data=json.dumps({"message": "How do I file a claim?"}).encode(),
                                 headers=headers, method="POST")
    try:
        with urllib.request.urlopen(req, timeout=timeout) as r:
            return r.status, dict(r.headers)
    except urllib.error.HTTPError as e:
        return e.code, dict(e.headers)


def psql(sql):
    r = subprocess.run(["kubectl", "--context", CTX, "-n", NS, "exec", "postgres-0", "--", "psql", "-U", "rag", "-d", "postgres", "-tA", "-c", sql],
                       capture_output=True, text=True, timeout=60)
    if r.returncode != 0:
        raise RuntimeError(r.stderr[:200])


def start_app(pw, tag):
    log = os.path.join(tmp, f"app-{tag}.log")
    env = {k: v for k, v in os.environ.items() if not k.startswith("ANTHROPIC") and k != "JAVA_TOOL_OPTIONS"}
    env["SPRING_DATASOURCE_PASSWORD"] = pw
    p = subprocess.Popen(["java", "-Xmx700m", "--enable-native-access=ALL-UNNAMED", "-jar", JAR, f"--server.port={APP_PORT}",
                          "--spring.datasource.url=jdbc:postgresql://127.0.0.1:5433/jwt_live", "--app.llm.provider=extractive",
                          "--app.ingest-on-startup=false", "--app.auth.mode=jwt", "--app.auth.jwt.algorithm=RS256",
                          f"--app.auth.jwt.jwks-url=http://127.0.0.1:{IDP_PORT}/jwks.json", f"--app.auth.jwt.issuer={ISS}", f"--app.auth.jwt.audience={AUD}",
                          "--app.auth.jwt.jwks-cache-seconds=6", "--app.auth.jwt.jwks-min-refresh-seconds=2",
                          "--app.limits.requests-per-minute=0"],   # the per-caller rate limit (30/min, burst 10 per token subject) is not under test
                         cwd=ROOT, stdout=open(log, "w"), stderr=subprocess.STDOUT, env=env)
    procs.append(p)
    for _ in range(300):
        if p.poll() is not None:
            sys.exit(f"{tag}: the jar ended early:\n" + "".join(open(log, errors="replace").readlines()[-15:]))
        try:
            with urllib.request.urlopen(f"http://127.0.0.1:{APP_PORT}/healthz", timeout=2) as r:   # not /readyz: the scratch database has no documents
                if r.status == 200:
                    return p, log
        except Exception:
            time.sleep(0.4)
    sys.exit("no start; log tail:\n" + "".join(open(log, errors="replace").readlines()[-15:]))


def stop(p):
    if p.poll() is None:
        p.terminate()
        try:
            p.wait(timeout=20)
        except subprocess.TimeoutExpired:
            p.kill()


def main():
    pw = base64.b64decode(subprocess.run(["kubectl", "--context", CTX, "-n", NS, "get", "secret", "rag-chatbot-secrets", "-o",
                                          "jsonpath={.data.db-password}"], capture_output=True, text=True).stdout).decode()
    pf = subprocess.Popen(["kubectl", "--context", CTX, "-n", NS, "port-forward", "pod/postgres-0", "5433:5432"], stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    procs.append(pf)
    servers = [serve(Idp, IDP_PORT), serve(Evil, EVIL_PORT)]
    try:
        k1, k2, attacker = Key("key-1"), Key("key-2"), Key("key-1")   # the attacker's key even claims the kid "key-1"
        Evil.keys = [attacker.jwk]
        time.sleep(3)
        psql("DROP DATABASE IF EXISTS jwt_live WITH (FORCE)")
        psql("CREATE DATABASE jwt_live")

        # ---- first run: the provider is up
        Idp.keys, Idp.status, Idp.hits = [k1.jwk], 200, 0
        app, log1 = start_app(pw, "run1")
        check("J0 nothing was read from the provider when the app started", Idp.hits == 0, f"reads={Idp.hits}")
        s_none, h_none = call()
        s_junk, _ = call("not.a.token")
        check("J1 no token -> 401 with a challenge; garbage token -> 401", (s_none, s_junk) == (401, 401) and "Bearer" in h_none.get("WWW-Authenticate", ""), f"{s_none},{s_junk}")

        s, _ = call(k1.token())
        reads_after_first = Idp.hits
        for _ in range(10):
            call(k1.token())
        check("J2 a token signed (by openssl) with key-1 of the key set -> 200; the set was read once for 11 tokens", s == 200 and reads_after_first == 1 and Idp.hits == 1,
              f"status={s} reads={Idp.hits}")
        check("J3 a token that names key-1 but is signed by another key -> 401", call(attacker.token())[0] == 401)
        s_jku, _ = call(attacker.token(extra_header={"jku": f"http://127.0.0.1:{EVIL_PORT}/jwks.json", "x5u": f"http://127.0.0.1:{EVIL_PORT}/c.pem"}))
        s_jwk, _ = call(attacker.token(extra_header={"jwk": attacker.jwk}))
        check("J4 tokens carrying their own jku / x5u / jwk (signed by the attacker) -> 401, and the attacker's server was never contacted",
              (s_jku, s_jwk) == (401, 401) and Evil.hits == 0, f"{s_jku},{s_jwk} attacker_hits={Evil.hits}")
        check("J5 an expired token -> 401", call(k1.token(exp_in=-3600))[0] == 401)

        # ---- rotation
        Idp.keys = [k1.jwk, k2.jwk]
        time.sleep(2.5)
        s2, _ = call(k2.token())
        s1, _ = call(k1.token())
        check("J6 the provider publishes key-2 next to key-1: a key-2 token is accepted (an unknown key id triggers a re-read) and key-1 still works", (s2, s1) == (200, 200), f"{s2},{s1}")
        Idp.keys = [k2.jwk]
        time.sleep(7)
        s2, _ = call(k2.token())
        s1, _ = call(k1.token())
        check("J7 key-1 is retired: after the cache time key-2 works and key-1 is refused", (s2, s1) == (200, 401), f"key-2={s2} key-1={s1}")

        # ---- unknown key ids must not make the service hammer the provider
        time.sleep(2.5)
        before = Idp.hits
        codes = [call(k2.token(kid=f"unknown-{i}"))[0] for i in range(30)]
        check("J8 30 tokens naming unknown key ids -> all 401, and at most 2 reads of the provider", set(codes) == {401} and Idp.hits - before <= 2,
              f"codes={set(codes)} reads={Idp.hits - before}")

        # ---- provider outage with a warm cache
        Idp.status = 500
        time.sleep(7)
        s2, _ = call(k2.token())
        check("J9 provider answering 500 and the cache time over: key-2 tokens still work (last key set kept)", s2 == 200, f"status={s2}")
        stop(app)
        logtext = open(log1, errors="replace").read()
        check("J10 the log holds no token text and no ERROR line", k2.token().split(".")[0] not in logtext and not re.search(r" ERROR ", logtext),
              f"error_lines={len(re.findall(r' ERROR ', logtext))}")

        # ---- second run: the provider is down and nothing was ever cached
        Idp.status = 500
        app, log2 = start_app(pw, "run2")
        t0 = time.time()
        s503, h503 = call(k2.token())
        check("J11 fresh start with the provider down: a valid token gets 503 + Retry-After (not 401), in a few seconds", s503 == 503 and h503.get("Retry-After") == "5" and time.time() - t0 < 15,
              f"status={s503} retry_after={h503.get('Retry-After')} took={time.time() - t0:.1f}s")
        Idp.status, Idp.keys = 200, [k2.jwk]
        time.sleep(2.5)
        s_back, _ = call(k2.token())
        check("J12 the provider comes back: the same token is accepted without restarting the app", s_back == 200, f"status={s_back}")
        stop(app)
        errs = [l for l in open(log2, errors="replace") if " ERROR " in l]
        check("J13 no ERROR line in the second run's log", not errs, f"{len(errs)}")
    finally:
        for p in procs:
            stop(p)
        for srv in servers:
            srv.shutdown()
        try:
            psql("DROP DATABASE IF EXISTS jwt_live WITH (FORCE)")
        except Exception as e:
            print("could not drop jwt_live:", e)
        shutil.rmtree(tmp, ignore_errors=True)
    print(f"\n{sum(results)} of {len(results)} checks passed")
    sys.exit(0 if all(results) else 1)


if __name__ == "__main__":
    main()
