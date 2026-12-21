#!/usr/bin/env python3
"""Does /readyz mean "the index is complete"?  (found 2026-12-20 through a failed CI run)

The defect: /readyz said ready as soon as ONE document was stored, but the application stores its nine documents one at a time
after the web server is already up. CI starts the app, polls /readyz, then runs the golden eval; on a fast runner the eval ran
against a half-built index (81/106 passed with 8 unexpected failures, against 89/106 and 0 on a slower run of the same code).
A real pod starting on an empty or changed index would take traffic in the same state.

This script replays the CI sequence on a scratch database `readytest` (in the rag-pg container), polling /readyz every 10 ms
from the moment the process starts, and the moment it answers 200 it reads the number of indexed documents and runs the eval.

  A  CONTROL  (--old-jar, a build from before the fix), up to 3 starts on an empty database: documents at the first "ready" and
              the eval result. The race is timing, so a start may get lucky; the control passes if at least one start shows it.
  B  FIXED    3 starts on an empty database: every one must have all documents at its first "ready", and 89/106 with 0 unexpected.
  C  TWO REPLICAS starting together on an empty database: both must be complete at their first "ready"; the one that finds the
              other indexing must answer 503 "indexing" meanwhile.
  D  RESTART  on the now-populated database: ready again, complete, and quickly.

Usage: python3 -I verify_readiness.py --old-jar PATH [--jar PATH]
"""
import argparse, glob, http.client, json, os, re, subprocess, sys, tempfile, time

HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.abspath(os.path.join(HERE, "..", ".."))
DB, PORT = "readytest", 18770
results = []


def check(name, ok, detail=""):
    results.append((name, ok, detail))
    print(("PASS " if ok else "FAIL ") + name + (f"  [{detail}]" if detail else ""), flush=True)


def psql(sql, db=DB):
    r = subprocess.run(["docker", "exec", "rag-pg", "psql", "-U", "rag", "-d", db, "-v", "ON_ERROR_STOP=1", "-tAc", sql],
                       capture_output=True, text=True, timeout=240)
    if r.returncode != 0:
        raise RuntimeError(r.stderr.strip())
    return r.stdout.strip()


def fresh_db():
    psql("DROP DATABASE IF EXISTS " + DB, db="postgres")
    psql("CREATE DATABASE " + DB, db="postgres")


def get(port, path, timeout=3):
    try:
        c = http.client.HTTPConnection("127.0.0.1", port, timeout=timeout)
        c.request("GET", path)
        r = c.getresponse()
        body = r.read().decode("utf-8", "replace")
        c.close()
        return r.status, body
    except Exception as e:
        return 0, str(e)


def start(jar, tag, work, port):
    log = os.path.join(work, f"{tag}.log")
    env = {k: v for k, v in os.environ.items() if not k.startswith("ANTHROPIC") and k != "JAVA_TOOL_OPTIONS"}
    proc = subprocess.Popen(
        ["java", "-Xmx700m", "--enable-native-access=ALL-UNNAMED", "-jar", jar, f"--server.port={port}",
         f"--spring.datasource.url=jdbc:postgresql://127.0.0.1:5433/{DB}", "--app.llm.provider=extractive"],
        cwd=ROOT, stdout=open(log, "w"), stderr=subprocess.STDOUT, env=env)
    return proc, log, time.time()


def stop(proc):
    if proc and proc.poll() is None:
        proc.terminate()
        try:
            proc.wait(timeout=40)
        except subprocess.TimeoutExpired:
            proc.kill()


def first_ready(proc, port, t0, limit=240, saw_503=None):
    """Polls /readyz every 10 ms until it answers 200. Returns (seconds, stats at that moment) or (None, reason)."""
    while time.time() - t0 < limit:
        if proc.poll() is not None:
            return None, f"the application exited with {proc.returncode}"
        s, body = get(port, "/readyz", timeout=2)
        if s == 200:
            took = time.time() - t0
            st, sb = get(port, "/v1/admin/stats")
            try:
                stats = json.loads(sb)
            except ValueError:
                stats = {"error": sb[:100]}
            return took, stats
        if s == 503 and saw_503 is not None:
            saw_503.append(body)
        time.sleep(0.01)
    return None, "no 200 within the limit"


def eval_now(port):
    s, text = get(port, "/v1/admin/eval.txt", timeout=180)
    m = re.search(r"Passed\s*:\s*(\d+)/(\d+)", text)
    u = re.search(r"Unexpected failures:\s*(\d+)", text)
    return (int(m.group(1)), int(m.group(2)), int(u.group(1))) if m and u else (None, None, None), s


def settled_docs(port):
    time.sleep(6)   # whatever indexing is still going on has finished by now
    s, b = get(port, "/v1/admin/stats")
    return json.loads(b) if s == 200 else {}


def one_start(jar, tag, work, with_eval=True):
    fresh_db()
    proc, log, t0 = start(jar, tag, work, PORT)
    try:
        took, stats = first_ready(proc, PORT, t0)
        if took is None:
            return {"error": stats}
        ev = eval_now(PORT)[0] if with_eval else (None, None, None)
        final = settled_docs(PORT)
        return {"seconds": round(took, 1), "docs_at_ready": stats.get("activeDocuments"), "chunks_at_ready": stats.get("activeChunks"),
                "docs_final": final.get("activeDocuments"), "chunks_final": final.get("activeChunks"), "eval": ev}
    finally:
        stop(proc)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--jar", default=os.path.join(ROOT, "target", "insurance-rag-chatbot-0.1.0-SNAPSHOT.jar"))
    ap.add_argument("--old-jar", required=True)
    a = ap.parse_args()
    total_docs = len(glob.glob(os.path.join(ROOT, "data", "docs", "*.md")))
    work = tempfile.mkdtemp(prefix="readytest-")
    try:
        # ---------------------------------------------------------------- A: control
        ctl = []
        for i in range(3):
            r = one_start(a.old_jar, f"control{i}", work)
            ctl.append(r)
            print("   control start", i + 1, r, flush=True)
            if "error" not in r and r["docs_at_ready"] is not None and r["docs_at_ready"] < total_docs:
                break      # the race is shown; no need for more
        shown = [r for r in ctl if "error" not in r and r["docs_at_ready"] is not None and r["docs_at_ready"] < total_docs]
        check(f"A CONTROL (before the fix): /readyz answered 200 with fewer than all {total_docs} documents indexed",
              bool(shown), f"{len(shown)} of {len(ctl)} starts; first ready with " + ", ".join(f"{r.get('docs_at_ready')}/{total_docs} docs" for r in ctl))
        bad_eval = [r for r in ctl if "error" not in r and r["eval"][2]]
        check("A2 CONTROL: running the eval at that moment gave unexpected failures (what CI saw)", bool(bad_eval) or not shown,
              "; ".join(f"{r['eval'][0]}/{r['eval'][1]} passed, {r['eval'][2]} unexpected" for r in ctl if "error" not in r))

        # ---------------------------------------------------------------- B: fixed
        fixed = []
        for i in range(3):
            r = one_start(a.jar, f"fixed{i}", work)
            fixed.append(r)
            print("   fixed start", i + 1, r, flush=True)
        ok = all("error" not in r and r["docs_at_ready"] == total_docs == r["docs_final"] and r["chunks_at_ready"] == r["chunks_final"] for r in fixed)
        check(f"B1 FIXED: at its first 200 every start already had all {total_docs} documents and all its chunks (3 starts)", ok,
              "; ".join(f"{r.get('docs_at_ready')}/{total_docs} docs, {r.get('chunks_at_ready')}/{r.get('chunks_final')} chunks, ready after {r.get('seconds')} s" for r in fixed))
        ok = all("error" not in r and r["eval"][2] == 0 and r["eval"][0] == 89 for r in fixed)
        check("B2 FIXED: the eval run the moment it was ready scored 89/106 with 0 unexpected failures, every time", ok,
              "; ".join(f"{r['eval'][0]}/{r['eval'][1]}, {r['eval'][2]} unexpected" for r in fixed if "error" not in r))

        # ---------------------------------------------------------------- C: two replicas together
        fresh_db()
        pa, la, ta = start(a.jar, "replicaA", work, PORT)
        pb, lb, tb = start(a.jar, "replicaB", work, PORT + 1)
        try:
            import threading
            out, seen = {}, {"A": [], "B": []}

            def watch(name, proc, port, t0):
                out[name] = first_ready(proc, port, t0, saw_503=seen[name])
            th = [threading.Thread(target=watch, args=("A", pa, PORT, ta)), threading.Thread(target=watch, args=("B", pb, PORT + 1, tb))]
            [t.start() for t in th]
            [t.join() for t in th]
            fin = settled_docs(PORT)
            detail = []
            ok = True
            for n in ("A", "B"):
                took, stats = out[n]
                good = took is not None and stats.get("activeDocuments") == total_docs == fin.get("activeDocuments") and stats.get("activeChunks") == fin.get("activeChunks")
                ok = ok and good
                detail.append(f"{n}: ready after {None if took is None else round(took, 1)} s with {stats.get('activeDocuments') if took else stats}/{total_docs} docs")
            check("C1 TWO REPLICAS starting together on an empty database: each was complete at its own first 200", ok, "; ".join(detail))
            both = open(la, errors="replace").read() + open(lb, errors="replace").read()
            waited = "Another instance is indexing the documents; staying not ready" in both
            only_indexing = all('"status":"indexing"' in b.replace(" ", "") for n in seen for b in seen[n])
            check("C2 the replica that found the other indexing said so and answered 503 'indexing' until it was done", waited and only_indexing,
                  f"waiting message in a log: {waited}; every 503 body was 'indexing': {only_indexing} ({sum(len(v) for v in seen.values())} polls)")
        finally:
            stop(pa)
            stop(pb)

        # ---------------------------------------------------------------- D: restart on a populated database
        proc, log, t0 = start(a.jar, "restart", work, PORT)
        try:
            took, stats = first_ready(proc, PORT, t0)
            check("D RESTART on the populated database: ready again, complete, and within a normal start time",
                  took is not None and stats.get("activeDocuments") == total_docs and took < 90,
                  f"ready after {None if took is None else round(took, 1)} s, {stats.get('activeDocuments')}/{total_docs} docs")
        finally:
            stop(proc)
    finally:
        try:
            psql("DROP DATABASE IF EXISTS " + DB, db="postgres")
        except Exception as e:
            print("could not drop the scratch database:", e)
        print("logs (scratch only) in", work, flush=True)
    failed = [r for r in results if not r[1]]
    print(f"\nSUMMARY: {len(results) - len(failed)}/{len(results)} passed")
    for n, _, d in failed:
        print("  FAILED:", n, d)
    sys.exit(1 if failed else 0)


if __name__ == "__main__":
    main()
