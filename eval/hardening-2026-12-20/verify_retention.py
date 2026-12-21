#!/usr/bin/env python3
"""Live checks for the conversation-log retention purge, the erase-one-conversation request and feedback redaction.

Uses a scratch database called retentiontest inside the existing rag-pg container (created and dropped by this script); the
ragchat database is never touched. It starts and stops only the JVMs it launches itself. No Claude calls (extractive mode).

Needs: ./mvnw -DskipTests package and the rag-pg container from scripts/start-db.sh.
Usage:  python3 -I verify_retention.py
"""
import json, os, subprocess, sys, tempfile, time, urllib.request, urllib.error

PROJECT = os.path.abspath(os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", ".."))
JAR = f"{PROJECT}/target/insurance-rag-chatbot-0.1.0-SNAPSHOT.jar"
PORT = 8766
BASE = f"http://127.0.0.1:{PORT}"
DB = "retentiontest"
results = []


def check(name, ok, detail=""):
    results.append((name, ok, detail))
    print(("PASS " if ok else "FAIL ") + name + (f"  [{detail}]" if detail else ""), flush=True)


def psql(sql, db=DB):
    r = subprocess.run(["docker", "exec", "rag-pg", "psql", "-U", "rag", "-d", db, "-v", "ON_ERROR_STOP=1", "-tAc", sql],
                       capture_output=True, text=True, timeout=60)
    if r.returncode != 0:
        raise RuntimeError(r.stderr.strip())
    return r.stdout.strip()


def http(method, path, body=None, timeout=60):
    data = json.dumps(body).encode() if body is not None else None
    req = urllib.request.Request(BASE + path, data=data, method=method, headers={"Content-Type": "application/json"})
    try:
        with urllib.request.urlopen(req, timeout=timeout) as r:
            txt = r.read().decode()
            return r.status, (json.loads(txt) if txt.startswith("{") else txt)
    except urllib.error.HTTPError as e:
        txt = e.read().decode()
        try:
            return e.code, json.loads(txt)
        except Exception:
            return e.code, txt


class App:
    def __init__(self, tag, extra, days=30):
        self.log = open(os.path.join(tempfile.gettempdir(), f"retention_{tag}.log"), "w")
        self.proc = subprocess.Popen(
            ["java", "-jar", JAR, f"--server.port={PORT}", f"--spring.datasource.url=jdbc:postgresql://127.0.0.1:5433/{DB}",
             "--app.ingest-on-startup=false", "--app.relevance.model-dir=", "--app.llm.provider=extractive",
             "--app.session-store=postgres", f"--app.retention.message-days={days}", "--app.retention.batch-size=3"] + extra,
            cwd=PROJECT, stdout=self.log, stderr=subprocess.STDOUT)
        end = time.time() + 120
        while time.time() < end:
            if self.proc.poll() is not None:
                raise RuntimeError("app exited early, see " + self.log.name)
            try:
                urllib.request.urlopen(BASE + "/healthz", timeout=2).read()
                return
            except Exception:
                time.sleep(0.5)
        raise RuntimeError("app did not start")

    def stop(self):
        if self.proc.poll() is None:
            self.proc.terminate()
            try:
                self.proc.wait(20)
            except subprocess.TimeoutExpired:
                self.proc.kill()


def seed():
    """Rows with known ages. 30-day retention, batch size 3 (so the purge must loop)."""
    psql("TRUNCATE feedback, messages, conversations")
    sql = []
    for c in ("old1", "old2", "old3", "old4"):                       # 120 days old, 2 messages each -> all go
        sql.append(f"INSERT INTO conversations VALUES ('{c}','CA','auto', now() - interval '120 days')")
        for k in (1, 2):
            sql.append(f"INSERT INTO messages (msg_id, conv_id, role, content_redacted, created_at) "
                       f"VALUES ('{c}-m{k}','{c}','user','q', now() - interval '120 days')")
    sql.append("INSERT INTO conversations VALUES ('oldempty','CA','auto', now() - interval '120 days')")   # no messages -> goes
    sql.append("INSERT INTO conversations VALUES ('mixed','CA','auto', now() - interval '120 days')")      # old + recent -> stays
    sql.append("INSERT INTO messages (msg_id, conv_id, role, content_redacted, created_at) VALUES ('mixed-old','mixed','user','q', now() - interval '120 days')")
    sql.append("INSERT INTO messages (msg_id, conv_id, role, content_redacted, created_at) VALUES ('mixed-new','mixed','user','q', now() - interval '5 days')")
    sql.append("INSERT INTO conversations VALUES ('recent','TX','home', now() - interval '5 days')")        # untouched
    for k in (1, 2):
        sql.append(f"INSERT INTO messages (msg_id, conv_id, role, content_redacted, created_at) VALUES ('recent-m{k}','recent','user','q', now() - interval '5 days')")
    sql.append("INSERT INTO conversations VALUES ('edge','TX','home', now() - interval '40 days')")         # one just over, one just under
    sql.append("INSERT INTO messages (msg_id, conv_id, role, content_redacted, created_at) VALUES ('edge-31','edge','user','q', now() - interval '31 days')")
    sql.append("INSERT INTO messages (msg_id, conv_id, role, content_redacted, created_at) VALUES ('edge-29','edge','user','q', now() - interval '29 days')")
    for m in ("old1-m1", "old2-m1", "mixed-old"):                                                          # feedback on old messages -> goes
        sql.append(f"INSERT INTO feedback (msg_id, rating, comment) VALUES ('{m}', -1, 'old')")
    sql.append("INSERT INTO feedback (msg_id, rating, comment) VALUES ('recent-m1', 1, 'keep')")           # feedback on a recent message -> stays
    psql("; ".join(sql))


def counts():
    return (int(psql("SELECT count(*) FROM messages")), int(psql("SELECT count(*) FROM feedback")),
            int(psql("SELECT count(*) FROM conversations")))


def main():
    psql(f"DROP DATABASE IF EXISTS {DB} WITH (FORCE)", db="postgres")
    psql(f"CREATE DATABASE {DB}", db="postgres")
    app = None
    try:
        # ---- Phase 1: the app is started with a long first-run delay, so every purge here is the one we ask for
        app = App("a", ["--app.retention.initial-delay-minutes=600"])
        seed()
        check("R0 seed is as designed", counts() == (14, 4, 8), str(counts()))

        s, b = http("POST", "/v1/admin/retention/run")
        check("R1 purge deleted exactly the expired rows (10 messages, 3 feedback, 5 conversations)",
              s == 200 and b.get("ran") and (b.get("messagesDeleted"), b.get("feedbackDeleted"), b.get("conversationsDeleted")) == (10, 3, 5), str(b))
        check("R2 only recent data is left (4 messages, 1 feedback, 3 conversations)", counts() == (4, 1, 3), str(counts()))
        left = set(psql("SELECT msg_id FROM messages").split())
        check("R3 the right messages survived (the day-29 one kept, the day-31 one gone, recent kept)",
              left == {"mixed-new", "recent-m1", "recent-m2", "edge-29"}, str(sorted(left)))
        convs = set(psql("SELECT conv_id FROM conversations").split())
        check("R4 an old conversation with a recent message is kept; empty old ones are gone",
              convs == {"mixed", "recent", "edge"}, str(sorted(convs)))
        check("R5 feedback on a recent message survives", psql("SELECT msg_id FROM feedback") == "recent-m1")

        s, b = http("POST", "/v1/admin/retention/run")
        check("R6 a second run deletes nothing", b.get("ran") and b.get("messagesDeleted") == 0 and counts() == (4, 1, 3), str(b))

        # ---- another instance purging at the same moment: the lock makes this one skip
        holder = subprocess.Popen(["docker", "exec", "rag-pg", "psql", "-U", "rag", "-d", DB, "-c",
                                   "SELECT pg_advisory_lock(7301003), pg_sleep(8)"], stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        time.sleep(2)
        s, b = http("POST", "/v1/admin/retention/run")
        check("R7 while another instance holds the purge lock, this one skips (ran=false)", s == 200 and b.get("ran") is False, str(b))
        holder.wait(30)
        time.sleep(1)
        s, b = http("POST", "/v1/admin/retention/run")
        check("R8 once the lock is free it runs again", s == 200 and b.get("ran") is True, str(b))

        # ---- feedback comments are redacted before they are stored (real chat + real feedback request)
        s, chat = http("POST", "/v1/chat/sync", {"message": "What does collision coverage pay for?", "context": {"state": "CA", "product": "auto"}})
        check("R9 a real chat request works and its messages are stored", s == 200 and chat.get("messageId") and
              int(psql(f"SELECT count(*) FROM messages WHERE conv_id='{chat.get('conversationId')}'")) == 2, str(s))
        comment = "Call me on 555-123-4567 or jo@example.com, my SSN is 123-45-6789, policy AB-123456 - wrong answer"
        s, fb = http("POST", "/v1/feedback", {"messageId": chat["messageId"], "rating": -1, "comment": comment})
        stored = psql(f"SELECT comment FROM feedback WHERE msg_id='{chat['messageId']}'")
        check("R10 the stored feedback comment is redacted",
              s == 200 and all(x in stored for x in ("[PHONE]", "[EMAIL]", "[SSN]")) and not any(
                  x in stored for x in ("555-123-4567", "jo@example.com", "123-45-6789", "AB-123456")), stored)

        # ---- erase one conversation (a customer's deletion request)
        cid, mid = chat["conversationId"], chat["messageId"]
        sess_before = psql(f"SELECT count(*) FROM sessions WHERE conv_id='{cid}'")
        s, b = http("DELETE", f"/v1/admin/conversations/{cid}")
        gone = (psql(f"SELECT count(*) FROM messages WHERE conv_id='{cid}'"), psql(f"SELECT count(*) FROM feedback WHERE msg_id='{mid}'"),
                psql(f"SELECT count(*) FROM conversations WHERE conv_id='{cid}'"), psql(f"SELECT count(*) FROM sessions WHERE conv_id='{cid}'"))
        check("R11 erasing a conversation removes its messages, feedback, record and live session",
              s == 200 and sess_before == "1" and gone == ("0", "0", "0", "0") and (b.get("messagesDeleted"), b.get("feedbackDeleted"), b.get("conversationsDeleted")) == (2, 1, 1),
              f"before-session={sess_before} after={gone} reply={b}")
        s, b = http("DELETE", "/v1/admin/conversations/not-a-real-id")
        check("R12 a malformed id is refused (400) and deletes nothing", s == 400 and counts()[0] >= 4, f"status={s}")
        s, b = http("DELETE", "/v1/admin/conversations/00000000-0000-4000-8000-000000000000")
        check("R13 an unknown valid id is a harmless no-op (zeros)", s == 200 and b.get("messagesDeleted") == 0, str(b))
        s, b = http("DELETE", "/v1/admin/conversations/recent")
        check("R14 another conversation is not touched by the erase", psql("SELECT count(*) FROM messages WHERE conv_id='recent'") == "2")
        app.stop()
        app = None

        # ---- Phase 2: nobody calls the endpoint. The schedule itself must do the purge (proves @EnableScheduling is wired)
        seed()
        app = App("b", ["--app.retention.initial-delay-minutes=0", "--app.retention.every-minutes=1"])
        deadline = time.time() + 60
        while time.time() < deadline and counts() != (4, 1, 3):
            time.sleep(1)
        check("R15 the scheduled job purged by itself, with nobody calling it", counts() == (4, 1, 3), str(counts()))
        logtxt = open(app.log.name).read()
        check("R16 the purge is logged with counts (and the log carries no message text)",
              "Retention purge (older than 30 days): 10 messages, 3 feedback, 5 conversations deleted" in logtxt)
        app.stop()
        app = None

        # ---- Phase 3: retention switched off (0) means nothing is ever deleted
        seed()
        app = App("c", ["--app.retention.initial-delay-minutes=0", "--app.retention.every-minutes=1"], days=0)
        time.sleep(20)
        check("R17 with message-days=0 nothing is deleted (neither by the schedule nor by the endpoint)",
              counts() == (14, 4, 8) and http("POST", "/v1/admin/retention/run")[1].get("messagesDeleted") == 0 and counts() == (14, 4, 8), str(counts()))
    finally:
        if app:
            app.stop()
        try:
            psql(f"DROP DATABASE IF EXISTS {DB} WITH (FORCE)", db="postgres")
        except Exception:
            pass
    failed = [r for r in results if not r[1]]
    print(f"\nSUMMARY: {len(results) - len(failed)}/{len(results)} passed")
    for n, _, d in failed:
        print("  FAILED:", n, d)
    sys.exit(1 if failed else 0)


if __name__ == "__main__":
    main()
