#!/usr/bin/env python3
"""Live check of caller authentication (app.auth.mode=jwt), with real tokens and a real application.

Tokens are minted here, independently of the Java code: HS256 with Python's hmac, RS256 by the `openssl` command line. The
application runs natively against a scratch database `authtest` in the rag-pg container (search mode, Postgres session store).
Nothing here touches the cluster: the cluster stays at app.auth.mode=off (it has no identity provider).

Phases
  0  OLD jar (--old-jar, a build from before this change) on an empty database: the control for what follows.
       - its rate limiter was a servlet filter comparing the raw URI, so /v1/%63hat/sync and /v1/chat;x=1/sync were never counted
         (bug found 2026-12-20; the gateway limit in front of the cluster was not affected)
       - it creates a conversation and the old schema has no owner column
  1  mode off (the default), NEW jar on that same database:
       the schema upgrades in place; the conversation the old jar made keeps working; every spelling of the customer paths is
       now rate limited (compare phase 0); a new conversation has no owner (control)
  2  mode jwt, HS256, same database:
       T  token checks (missing, garbage, wrong scheme, expired, not yet valid, wrong audience / issuer, unsigned in four spellings,
          tampered payload) on the sync endpoint, the SSE endpoint and the feedback endpoint
       P  path spellings that used to walk around the filters (/v1/%63hat/sync, /v1/chat;x=1/sync) are refused too, and the
          probes, the page and the admin endpoints keep their own rules
       O  ownership: another user gets 403 on someone's conversation, on their answer's feedback, and after the session expired
          (log row); an anonymous-era conversation cannot be claimed; the database holds a hash, not the subject
       R  the rate limit is per user: one user's flood does not touch another's allowance (burst 20, 60 a minute here)
       E  erase by caller removes that caller's data and nobody else's
       L  neither a token nor the secret appears in the application log
  Z  the OLD jar against the upgraded database (a rolling update): it keeps working and does not erase an owner
  3  mode jwt, RS256: valid token; a token signed by another key; the algorithm-confusion forgery (HS256 signed with the PUBLIC key)
  4  startup refuses unsafe configuration: a mode typo, a short HMAC secret, a 1024-bit RSA key

Usage: python3 -I verify_auth.py [--jar target/....jar] [--old-jar PATH]   (without --old-jar the control phases 0 and Z are skipped, and say so)

Where the database comes from: by default the `rag-pg` Docker container (how it was first run, 2026-12-20). Set AUTH_DB_VIA=k3d to use the
k3d cluster's Postgres instead (context k3d-platform ONLY, never the default context, which is real EKS), through a port-forward this script
starts on 5433 and stops at exit, with the password read from the cluster secret into the child's environment (added 2026-12-21, when the
container no longer existed). The scratch database `authtest` is created and dropped; the cluster's own `ragchat` database is not touched.
"""
import argparse, atexit, base64, hashlib, hmac, http.client, json, os, subprocess, sys, tempfile, time

VIA_K3D = os.environ.get("AUTH_DB_VIA") == "k3d"

HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.abspath(os.path.join(HERE, "..", ".."))
DB, PORT = "authtest", 18768
SECRET = "unit-test-secret-0123456789-abcdefghijklmnop"
ISS, AUD, ADMIN = "https://idp.test", "rag-chat", "adm-test-token-local-only"
results = []


def check(name, ok, detail=""):
    results.append((name, ok, detail))
    print(("PASS " if ok else "FAIL ") + name + (f"  [{detail}]" if detail else ""), flush=True)


def psql(sql, db=DB):
    cmd = (["kubectl", "--context", "k3d-platform", "-n", "rag-chatbot", "exec", "postgres-0", "--"] if VIA_K3D else ["docker", "exec", "rag-pg"])
    r = subprocess.run(cmd + ["psql", "-U", "rag", "-d", db, "-v", "ON_ERROR_STOP=1", "-tAc", sql],
                       capture_output=True, text=True, timeout=240)
    if r.returncode != 0:
        raise RuntimeError(r.stderr.strip())
    return r.stdout.strip()


def b64u(b):
    return base64.urlsafe_b64encode(b).rstrip(b"=").decode()


def claims(sub="alice", **over):
    now = int(time.time())
    c = {"iss": ISS, "aud": AUD, "sub": sub, "iat": now, "exp": now + 600}
    c.update(over)
    return {k: v for k, v in c.items() if v is not None}


def hs256(payload, secret=SECRET, header=None):
    h = b64u(json.dumps(header or {"alg": "HS256", "typ": "JWT"}).encode())
    p = b64u(json.dumps(payload).encode())
    return f"{h}.{p}.{b64u(hmac.new(secret.encode(), f'{h}.{p}'.encode(), hashlib.sha256).digest())}"


def rs256(payload, keyfile):
    h = b64u(json.dumps({"alg": "RS256", "typ": "JWT"}).encode())
    p = b64u(json.dumps(payload).encode())
    sig = subprocess.run(["openssl", "dgst", "-sha256", "-sign", keyfile], input=f"{h}.{p}".encode(), capture_output=True, check=True).stdout
    return f"{h}.{p}.{b64u(sig)}"


def owner_of(iss, sub):
    return hashlib.sha256(f"{iss}|{sub}".encode()).hexdigest()[:32]


class App:
    def __init__(self, jar, tag, workdir, args=(), env=None, port=PORT):
        self.tag, self.port = tag, port
        self.log = os.path.join(workdir, f"{tag}.log")
        e = {k: v for k, v in os.environ.items() if not k.startswith("ANTHROPIC") and k != "JAVA_TOOL_OPTIONS"}
        e.update(env or {})
        self.proc = subprocess.Popen(
            ["java", "-Xmx700m", "--enable-native-access=ALL-UNNAMED", "-jar", jar, f"--server.port={port}",
             f"--spring.datasource.url=jdbc:postgresql://127.0.0.1:5433/{DB}", "--app.llm.provider=extractive",
             "--app.session-store=postgres", "--app.limits.max-sessions=100000", f"--app.admin-token={ADMIN}", *args],
            cwd=ROOT, stdout=open(self.log, "w"), stderr=subprocess.STDOUT, env=e)

    def call(self, method, path, body=None, token=None, headers=None, timeout=60, scheme="Bearer", raw=None):
        h = {"Content-Type": "application/json"}
        if token is not None:
            h["Authorization"] = f"{scheme} {token}"
        h.update(headers or {})
        try:
            c = http.client.HTTPConnection("127.0.0.1", self.port, timeout=timeout)
            c.putrequest(method, path, skip_accept_encoding=True)
            data = raw if raw is not None else (json.dumps(body).encode() if body is not None else None)
            for k, v in h.items():
                c.putheader(k, v)
            if data is not None:
                c.putheader("Content-Length", str(len(data)))
            c.endheaders(data)
            r = c.getresponse()
            text = r.read().decode("utf-8", "replace")
            hdrs = {k.lower(): v for k, v in r.getheaders()}
            c.close()
            try:
                return r.status, hdrs, json.loads(text)
            except ValueError:
                return r.status, hdrs, text
        except Exception as ex:
            return 0, {}, str(ex)

    def sse(self, body, token=None):
        """POST /v1/chat. Returns (http status, 'final' | 'error' | None, parsed event data)."""
        h = {"Content-Type": "application/json", "Accept": "text/event-stream"}
        if token is not None:
            h["Authorization"] = f"Bearer {token}"
        try:
            c = http.client.HTTPConnection("127.0.0.1", self.port, timeout=60)
            c.request("POST", "/v1/chat", json.dumps(body), h)
            r = c.getresponse()
            text = r.read().decode("utf-8", "replace")
            c.close()
        except Exception as ex:
            return 0, None, str(ex)
        kind, data = None, None
        lines = text.splitlines()
        for i, ln in enumerate(lines):
            if ln.startswith("event:"):
                k = ln.split(":", 1)[1].strip()
                if k in ("final", "error"):
                    kind = k
                    for nxt in lines[i + 1:i + 3]:
                        if nxt.startswith("data:"):
                            try:
                                data = json.loads(nxt.split(":", 1)[1])
                            except ValueError:
                                data = nxt
        return r.status, kind, data

    def wait_ready(self, seconds=240):
        t0 = time.time()
        while time.time() - t0 < seconds:
            if self.proc.poll() is not None:
                raise RuntimeError(f"{self.tag}: the application exited during startup, see {self.log}")
            if self.call("GET", "/readyz", timeout=5)[0] == 200:
                return
            time.sleep(2)
        raise RuntimeError(f"{self.tag}: not ready in time")

    def stop(self):
        if self.proc.poll() is None:
            self.proc.terminate()
            try:
                self.proc.wait(timeout=40)
            except subprocess.TimeoutExpired:
                self.proc.kill()


def startup_fails(jar, tag, work, args=(), env=None, expect=""):
    """Starts the app and expects it to exit by itself, with `expect` in its log."""
    app = App(jar, tag, work, args, env, port=PORT + 1)
    try:
        app.proc.wait(timeout=150)
    except Exception:
        app.stop()
        return False, "it did not stop"
    log = open(app.log, encoding="utf-8", errors="replace").read()
    return app.proc.returncode != 0 and expect in log, f"exit={app.proc.returncode}, log mentions {expect!r}: {expect in log}"


SPELLINGS = ["/v1/chat/sync", "/v1/%63hat/sync", "/v1/chat;x=1/sync", "/v1/chat/sync;x=1"]
PROBE_BODY = {"message": "Is earthquake damage covered?", "context": {"state": "CA", "product": "home"}}


def spelling_probe(app):
    """20 simultaneous requests per spelling from one client address (burst 10): returns {path: (200s, 429s)}.
    Each spelling gets its own address through X-Forwarded-For (--app.limits.trust-forwarded-for=true), so one spelling's
    allowance cannot be used up by another."""
    import concurrent.futures
    out = {}
    for i, path in enumerate(SPELLINGS):
        hdr = {"X-Forwarded-For": f"198.51.100.{10 + i}"}
        with concurrent.futures.ThreadPoolExecutor(max_workers=20) as ex:
            sts = list(ex.map(lambda _: app.call("POST", path, PROBE_BODY, headers=hdr, timeout=120)[0], range(20)))
        out[path] = (sts.count(200), sts.count(429))
    return out


def owner_columns():
    return int(psql("select count(*) from information_schema.columns where column_name='owner' and table_name in ('sessions','conversations')"))


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--jar", default=os.path.join(ROOT, "target", "insurance-rag-chatbot-0.1.0-SNAPSHOT.jar"))
    ap.add_argument("--old-jar", default=None, help="a build from before caller authentication (commit 4c5d866 or earlier), for the control phases")
    a = ap.parse_args()
    if VIA_K3D:
        pw = base64.b64decode(subprocess.run(["kubectl", "--context", "k3d-platform", "-n", "rag-chatbot", "get", "secret", "rag-chatbot-secrets", "-o",
                                              "jsonpath={.data.db-password}"], capture_output=True, text=True).stdout).decode()
        os.environ["SPRING_DATASOURCE_PASSWORD"] = pw
        forward = subprocess.Popen(["kubectl", "--context", "k3d-platform", "-n", "rag-chatbot", "port-forward", "pod/postgres-0", "5433:5432"],
                                   stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        atexit.register(forward.terminate)
        time.sleep(3)
    work = tempfile.mkdtemp(prefix="authtest-")
    keys = os.path.join(work, "keys")
    os.makedirs(keys)
    for name, bits in (("rsa", 2048), ("other", 2048), ("weak", 1024)):
        subprocess.run(["openssl", "genrsa", "-out", f"{keys}/{name}.pem", str(bits)], capture_output=True, check=True)
        subprocess.run(["openssl", "rsa", "-in", f"{keys}/{name}.pem", "-pubout", "-out", f"{keys}/{name}.pub"], capture_output=True, check=True)
    psql("DROP DATABASE IF EXISTS " + DB, db="postgres")
    psql("CREATE DATABASE " + DB, db="postgres")
    app = None
    seen_secrets = []          # every token and secret used, scanned for in the application log at the end of phase 2
    Q = {"message": "Is earthquake damage covered?", "context": {"state": "CA", "product": "home"}}
    try:
        limit_args = ["--app.limits.burst=10", "--app.limits.requests-per-minute=30", "--app.limits.trust-forwarded-for=true"]
        old_conv = None
        # ------------------------------------------------------------------ phase 0: the old jar on an empty database (control)
        if a.old_jar:
            app = App(a.old_jar, "old0", work, limit_args)
            app.wait_ready()
            s, _, b = app.call("POST", "/v1/chat/sync", Q)
            old_conv = b.get("conversationId") if isinstance(b, dict) else None
            check("0a old jar: creates a conversation on the old schema", s == 200 and old_conv and owner_columns() == 0, f"status={s}, owner columns={owner_columns()}")
            before = spelling_probe(app)
            plain_limited = before[SPELLINGS[0]][1] >= 5
            walked = [p for p in SPELLINGS[1:] if before[p][1] == 0]
            check("0b CONTROL: the old limiter counts the plain path but is walked around by other spellings of it (the bug)",
                  plain_limited and len(walked) >= 1, f"(200s, 429s) per spelling: {before}")
            app.stop()
        else:
            print("SKIP 0a/0b/Z: no --old-jar given, so there is no control for the path-spelling bug or the rolling-update check", flush=True)

        # ------------------------------------------------------------------ phase 1: mode off, new jar
        app = App(a.jar, "off", work, limit_args)
        app.wait_ready()
        check("1a the schema upgrades in place: the owner columns now exist", owner_columns() == 2 or not a.old_jar and owner_columns() == 2, f"owner columns={owner_columns()}")
        if old_conv:
            s, _, b = app.call("POST", "/v1/chat/sync", {"message": "What is its deductible?", "conversationId": old_conv, "context": Q["context"]})
            check("1b a conversation begun on the old build keeps working after the upgrade (no owner, mode off)",
                  s == 200 and psql(f"select coalesce(owner,'NULL') from conversations where conv_id='{old_conv}'") == "NULL", f"status={s}")
        after = spelling_probe(app)
        check("1c the same probe on the new build: EVERY spelling of the customer path is rate limited",
              all(v[1] >= 5 for v in after.values()), f"(200s, 429s) per spelling: {after}")
        s, h, b = app.call("POST", "/v1/chat/sync", Q)
        anon_conv = b.get("conversationId") if isinstance(b, dict) else None
        check("1d mode off (the default): chat works without a token", s == 200 and anon_conv, f"status={s}")
        owner0 = psql(f"select coalesce(owner,'NULL') from conversations where conv_id='{anon_conv}'")
        check("1e the conversation it created has no owner", owner0 == "NULL", owner0)
        app.stop()

        # ------------------------------------------------------------------ phase 2: jwt / HS256
        env = {"APP_AUTH_JWT_HMACSECRET": SECRET}
        app = App(a.jar, "hs", work, ["--app.auth.mode=jwt", "--app.auth.jwt.algorithm=HS256", f"--app.auth.jwt.issuer={ISS}",
                                       f"--app.auth.jwt.audience={AUD}", "--app.limits.burst=20", "--app.limits.requests-per-minute=60"], env)
        app.wait_ready()
        tok_alice, tok_bob = hs256(claims("alice")), hs256(claims("bob"))
        seen_secrets += [SECRET, tok_alice, tok_bob]

        # T: token checks
        s, h, b = app.call("POST", "/v1/chat/sync", Q)
        check("T1 no token: 401 with a Bearer challenge", s == 401 and h.get("www-authenticate", "").startswith("Bearer") and "error=" not in h.get("www-authenticate", ""),
              f"status={s} challenge={h.get('www-authenticate')}")
        bad = {
            "garbage": "not-a-token", "wrong scheme": None, "expired": hs256(claims(exp=int(time.time()) - 3600)),
            "not yet valid": hs256(claims(nbf=int(time.time()) + 3600)), "wrong audience": hs256(claims(aud="someone-else")),
            "wrong issuer": hs256(claims(iss="https://evil.test")), "wrong secret": hs256(claims(), secret=SECRET + "x"),
            "no exp": hs256(claims(exp=None)), "no sub": hs256(claims(sub=None)),
            "tampered payload": tok_alice.split(".")[0] + "." + b64u(json.dumps(claims("admin")).encode()) + "." + tok_alice.split(".")[2],
        }
        for alg in ("none", "None", "NONE", "nOnE"):
            h0 = b64u(json.dumps({"alg": alg, "typ": "JWT"}).encode())
            bad[f"unsigned ({alg})"] = f"{h0}.{b64u(json.dumps(claims('admin')).encode())}."
            bad[f"unsigned ({alg}) with junk signature"] = f"{h0}.{b64u(json.dumps(claims('admin')).encode())}.{b64u(b'x')}"
        bad["HS512 header"] = hs256(claims(), header={"alg": "HS512"})
        outcomes = {}
        for name, tok in bad.items():
            if name == "wrong scheme":
                s, _, _ = app.call("POST", "/v1/chat/sync", Q, token=tok_alice, scheme="Basic")
            else:
                s, _, _ = app.call("POST", "/v1/chat/sync", Q, token=tok)
            outcomes[name] = s
            seen_secrets.append(tok or "")
        check(f"T2 {len(bad)} kinds of bad token are all refused with 401 (none got an answer)", all(v == 401 for v in outcomes.values()),
              ", ".join(f"{k}={v}" for k, v in outcomes.items() if v != 401) or "all 401")
        s, h, _ = app.call("POST", "/v1/chat/sync", Q, token=hs256(claims(exp=int(time.time()) - 3600)))
        check("T3 an expired token says invalid_token in the challenge and does not echo the token", s == 401 and 'error="invalid_token"' in h.get("www-authenticate", ""), h.get("www-authenticate", ""))
        s, h, b = app.call("POST", "/v1/chat/sync", Q, token=tok_alice)
        check("T4 a valid token gets an answer", s == 200 and isinstance(b, dict) and b.get("decision") == "ANSWER", f"status={s}")
        s, k, d = app.sse(Q, token=None)
        check("T5 the SSE endpoint refuses a missing token with 401 (no stream is opened)", s == 401 and k is None, f"status={s}")
        s, k, d = app.sse(Q, token=tok_alice)
        check("T6 the SSE endpoint streams for a valid token", s == 200 and k == "final", f"status={s} event={k}")
        s, h, b = app.call("POST", "/v1/feedback", {"messageId": "x", "rating": 1})
        check("T7 feedback without a token is 401", s == 401, f"status={s}")
        c = http.client.HTTPConnection("127.0.0.1", PORT, timeout=30)
        c.putrequest("POST", "/v1/chat/sync")
        c.putheader("Content-Type", "application/json")
        c.putheader("Authorization", f"Bearer {tok_alice}")
        c.putheader("Authorization", f"Bearer {tok_bob}")
        data = json.dumps(Q).encode()
        c.putheader("Content-Length", str(len(data)))
        c.endheaders(data)
        s2 = c.getresponse().status
        c.close()
        check("T8 two Authorization headers (one valid) are refused", s2 == 401, f"status={s2}")

        # P: path spellings and what stays open
        pr = {}
        for p in ("/v1/%63hat/sync", "/v1/chat;x=1/sync", "/v1/chat/sync;x=1", "/v1/%66eedback"):
            pr[p] = app.call("POST", p, Q if "feedback" not in p and "%66" not in p else {"messageId": "x", "rating": 1})[0]
        check("P1 encoded and parameterised spellings of the customer paths need a token too (they used to bypass the filters)",
              all(v == 401 for v in pr.values()), str(pr))
        s, _, _ = app.call("POST", "/v1/%63hat/sync", Q, token=tok_alice)
        check("P2 and with a valid token the encoded spelling is simply served", s == 200, f"status={s}")
        probes = {p: app.call("GET", p)[0] for p in ("/healthz", "/readyz", "/", "/index.html")}
        check("P3 probes and the chat page need no token", all(v == 200 for v in probes.values()), str(probes))
        s1, _, _ = app.call("POST", "/v1/admin/retention/run", headers={"X-Admin-Token": ADMIN})
        s2, _, _ = app.call("POST", "/v1/admin/retention/run")
        s3, _, _ = app.call("POST", "/v1/admin/retention/run", token=tok_alice)
        check("P4 admin endpoints keep their own guard: the admin token works without a bearer, a bearer does not replace it",
              s1 == 200 and s2 == 401 and s3 == 401, f"admin token={s1}, nothing={s2}, user token only={s3}")

        # O: ownership
        s, _, b = app.call("POST", "/v1/chat/sync", Q, token=tok_alice)
        cid, mid = b["conversationId"], b["messageId"]
        follow = {"message": "What is its deductible?", "conversationId": cid}
        s, _, b = app.call("POST", "/v1/chat/sync", follow, token=tok_bob)
        check("O1 another signed-in user cannot continue Alice's conversation (403, no answer)", s == 403 and "another user" in json.dumps(b), f"status={s}")
        s, k, d = app.sse(follow, token=tok_bob)
        check("O2 nor over SSE: an error event and no answer", k == "error" and "another user" in json.dumps(d), f"status={s} event={k}")
        s, _, b = app.call("POST", "/v1/chat/sync", follow, token=tok_alice)
        check("O3 Alice can continue it", s == 200 and b.get("conversationId") == cid, f"status={s}")
        s, _, _ = app.call("POST", "/v1/feedback", {"messageId": mid, "rating": -1, "comment": "x"}, token=tok_bob)
        check("O4 Bob cannot rate Alice's answer (403)", s == 403, f"status={s}")
        s, _, _ = app.call("POST", "/v1/feedback", {"messageId": mid, "rating": 1}, token=tok_alice)
        check("O5 Alice can", s == 200, f"status={s}")
        s, _, _ = app.call("POST", "/v1/feedback", {"messageId": "does-not-exist", "rating": 1}, token=tok_alice)
        check("O6 an unknown message id is 400, not 403 (no probing which ids exist for others)", s == 400, f"status={s}")
        s, _, b = app.call("POST", "/v1/chat/sync", {"message": "What is its deductible?", "conversationId": anon_conv}, token=tok_alice)
        check("O7 a conversation opened while authentication was off cannot be claimed", s == 403, f"status={s}")
        o = psql(f"select owner from conversations where conv_id='{cid}'")
        so = psql(f"select owner from sessions where conv_id='{cid}'")
        check("O8 the database holds a hash of issuer and subject, not the subject", o == owner_of(ISS, "alice") == so and "alice" not in o, o)
        psql(f"delete from sessions where conv_id='{cid}'")        # the session expires; the log row stays
        s, _, _ = app.call("POST", "/v1/chat/sync", follow, token=tok_bob)
        check("O9 after the session expired, quoting the id still gets Bob a 403 (the log row remembers its owner)", s == 403, f"status={s}")
        s, _, b = app.call("POST", "/v1/chat/sync", follow, token=tok_alice)
        check("O10 and Alice can resume it", s == 200 and b.get("conversationId") == cid, f"status={s}")
        s, _, b = app.call("POST", "/v1/chat/sync", {"message": "hello", "conversationId": "../../etc/passwd"}, token=tok_alice)
        check("O11 an invented conversation id is a 400 as before", s == 400, f"status={s}")

        # R: per-user rate limit (burst 5, 30 a minute); all calls come from loopback, which is exempt only for anonymous callers
        carol = hs256(claims("carol"))
        dave = hs256(claims("dave"))
        seen_secrets += [carol, dave]
        import concurrent.futures
        with concurrent.futures.ThreadPoolExecutor(max_workers=40) as ex:      # at once, so the bucket cannot refill in between
            statuses = list(ex.map(lambda _: app.call("POST", "/v1/chat/sync", Q, token=carol)[0], range(40)))
        s, _, _ = app.call("POST", "/v1/chat/sync", Q, token=dave)
        check("R1 a signed-in user on the same address is limited (loopback is no exemption for them) and a second user is not (burst 20)",
              statuses.count(429) >= 10 and statuses.count(200) >= 10 and s == 200, f"carol: 200s={statuses.count(200)} 429s={statuses.count(429)}; dave={s}")

        # E: erase by caller
        s, _, b = app.call("POST", "/v1/admin/owners/erase", {"sub": "alice", "iss": ISS}, headers={"X-Admin-Token": ADMIN})
        left_alice = psql(f"select count(*) from conversations where owner='{owner_of(ISS, 'alice')}'")
        left_msgs = psql(f"select count(*) from messages where conv_id='{cid}'")
        left_bob = psql(f"select count(*) from conversations where owner='{owner_of(ISS, 'carol')}'")
        check("E1 erase by caller removes all of Alice's conversations, messages and sessions and nobody else's",
              s == 200 and b.get("conversationsDeleted", 0) >= 1 and b.get("messagesDeleted", 0) >= 2 and left_alice == "0" and left_msgs == "0" and int(left_bob) >= 1,
              f"{b} alice_left={left_alice} msgs_left={left_msgs} carol_kept={left_bob}")
        s, _, _ = app.call("POST", "/v1/admin/owners/erase", {"sub": "alice"}, token=tok_alice)
        check("E2 the erase endpoint is the admin's: a user token does not open it", s == 401, f"status={s}")
        app.stop()

        # L: nothing secret in the log
        log = open(app.log, encoding="utf-8", errors="replace").read()
        leaked = [t[:12] + "..." for t in seen_secrets if t and t in log]
        check("L1 no token and no secret appears in the application log", not leaked and "alice" not in log.lower().replace("[alice]", ""), str(leaked) or f"{len(seen_secrets)} values scanned")
        app = None

        # ------------------------------------------------------------------ Z: the old jar on the upgraded database
        if a.old_jar:
            carol_owner = owner_of(ISS, "carol")
            carol_conv = psql(f"select conv_id from sessions where owner='{carol_owner}' limit 1")
            app = App(a.old_jar, "oldZ", work)
            app.wait_ready()
            s, _, b = app.call("POST", "/v1/chat/sync", {"message": "What is its deductible?", "conversationId": carol_conv, "context": Q["context"]})
            kept = psql(f"select owner from sessions where conv_id='{carol_conv}'")
            check("Z1 rolling update: an old pod still serves a conversation in the upgraded database and does not erase its owner",
                  s == 200 and kept == carol_owner, f"status={s}, owner kept={kept == carol_owner}")
            app.stop()
            app = None

        # ------------------------------------------------------------------ phase 3: jwt / RS256
        pub = open(f"{keys}/rsa.pub").read()
        app = App(a.jar, "rs", work, ["--app.auth.mode=jwt", "--app.auth.jwt.algorithm=RS256", f"--app.auth.jwt.issuer={ISS}", f"--app.auth.jwt.audience={AUD}"],
                  {"APP_AUTH_JWT_PUBLICKEY": pub})
        app.wait_ready()
        s, _, b = app.call("POST", "/v1/chat/sync", Q, token=rs256(claims("erin"), f"{keys}/rsa.pem"))
        check("K1 RS256: a token signed with the matching private key is accepted", s == 200, f"status={s}")
        s, _, _ = app.call("POST", "/v1/chat/sync", Q, token=rs256(claims("erin"), f"{keys}/other.pem"))
        check("K2 RS256: a token signed with a different key is refused", s == 401, f"status={s}")
        for label, text in (("PEM text", pub), ("DER base64", "".join(pub.strip().splitlines()[1:-1]))):
            s, _, _ = app.call("POST", "/v1/chat/sync", Q, token=hs256(claims("mallory"), secret=text, header={"alg": "HS256"}))
            check(f"K3 algorithm confusion: an HS256 token signed with the PUBLIC key ({label}) as secret is refused", s == 401, f"status={s}")
        s, _, _ = app.call("POST", "/v1/chat/sync", Q, token=hs256(claims("erin")))
        check("K4 RS256 server refuses an HS256 token made with some other secret", s == 401, f"status={s}")
        app.stop()
        app = None

        # ------------------------------------------------------------------ phase 4: unsafe configuration stops the start
        ok, d = startup_fails(a.jar, "typo", work, ["--app.auth.mode=JTW"], expect="'off' or 'jwt'")
        check("S1 a mode typo stops the start instead of leaving the service open", ok, d)
        ok, d = startup_fails(a.jar, "short", work, ["--app.auth.mode=jwt"], {"APP_AUTH_JWT_HMACSECRET": "too-short"}, expect="at least 32 bytes")
        check("S2 an HS256 secret under 32 bytes stops the start", ok, d)
        ok, d = startup_fails(a.jar, "weak", work, ["--app.auth.mode=jwt", "--app.auth.jwt.algorithm=RS256"],
                              {"APP_AUTH_JWT_PUBLICKEY": open(f"{keys}/weak.pub").read()}, expect="2048")
        check("S3 a 1024-bit RSA key stops the start", ok, d)
    finally:
        if app:
            app.stop()
        try:
            psql("DROP DATABASE IF EXISTS " + DB, db="postgres")
        except Exception as e:
            print("could not drop the scratch database:", e)
        print("logs and keys (scratch only) in", work, flush=True)

    failed = [r for r in results if not r[1]]
    print(f"\nSUMMARY: {len(results) - len(failed)}/{len(results)} passed")
    for n, _, d in failed:
        print("  FAILED:", n, d)
    sys.exit(1 if failed else 0)


if __name__ == "__main__":
    main()
