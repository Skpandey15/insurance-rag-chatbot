#!/usr/bin/env python3
"""Load test for the RAG chatbot in SEARCH MODE (provider=extractive): the whole pipeline except the Claude call, so it costs
nothing and measures OUR code: redaction, intent guard, hybrid retrieval, cross-encoder, answer gate, Postgres session store.

What it does
  * creates a scratch database `loadtest` in the `rag-pg` container, or in the cluster's postgres-0 pod when LOADTEST_K3D_CONTEXT
    is set (and drops it at the end), starts the jar natively on port
    18765 with the same heap the pod gets (-Xmx921m = 60% of the 1536Mi limit), indexes the synthetic documents,
  * runs a CLOSED LOOP: N workers each send a request, wait for the answer, send the next (no think time). N is raised step by
    step, so the run shows where throughput stops growing and what happens past that point,
  * every worker asks the answerable questions of the golden set (57 of them: the heaviest path), in conversations of 1 to 4
    turns, so the session store is read and written like real use,
  * measures per level: requests per second, p50/p95/p99 latency of the 200 answers, error mix, JVM CPU and peak memory,
  * ends with a recovery check (is the service healthy and as fast as before?), the database connection count, GC totals and a
    scan of the application log for errors.

What it does NOT measure (the README says so too)
  * Claude calls. The cluster has no key and each real call costs about 1 cent.
  * The pod's CPU. This runs on the laptop (see the machine block in the output), not in the 4-CPU Docker VM, because that VM
    is shared with other k3d clusters and a saturation test there would knock them over. ONNX Runtime also picks its own thread
    count from the laptop's cores. Treat absolute numbers as an upper bound; the shape (where it saturates, how it fails) is the
    result.
  * An open-loop arrival process (users who keep arriving whatever the latency). Closed loop slows the senders down as the
    server slows, so it hides some of the queueing a real traffic spike causes.

Added 2026-12-22 (all additive, the load itself is unchanged): the output splits 200 / 429 (refused on purpose by the admission
limit) / other failures, samples /v1/admin/stats twice a second for the PEAK of the connection pool and of the admission gate,
counts answers whose turn was not stored, and prints the gate's state after the run (a leaked slot would show as inFlight > 0).
LOADTEST_APP_ARGS adds arguments to the jar's command line, e.g. "--app.limits.chat-queue-wait-millis=1000".

Usage:  python3 -I eval/load-test-2026-12-20/loadtest.py [--secs 30] [--levels 1,2,4,8,16,32,64,128,256] [--sse-levels 8,32]
Needs: Docker with the `rag-pg` container (or LOADTEST_K3D_CONTEXT plus a port-forward to postgres-0 on 5433), the built jar in target/, models/ in the project folder, port 18765 free.
"""
import argparse, http.client, json, os, platform, random, re, subprocess, sys, tempfile, threading, time

HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.abspath(os.path.join(HERE, "..", ".."))
JAR = os.path.join(ROOT, "target", "insurance-rag-chatbot-0.1.0-SNAPSHOT.jar")
DB, PORT = "loadtest", 18765
SPECIAL = {"HANDOFF", "QUOTE", "INJECTION", "NO_ANSWER"}


# Where the database lives. Default: the `rag-pg` Docker container. If LOADTEST_K3D_CONTEXT is set (added 2026-12-21, after the
# Docker wipe removed rag-pg), the scratch database is created inside the cluster's own `postgres-0` pod instead and the caller
# provides a port-forward on 5433 (see eval/load-test-2026-12-21/NOTES.md); the password for the JVM comes from the environment
# (SPRING_DATASOURCE_PASSWORD), never from this file.
K3D_CONTEXT = os.environ.get("LOADTEST_K3D_CONTEXT")


def psql(sql, db=DB):
    if K3D_CONTEXT:
        cmd = ["kubectl", "--context", K3D_CONTEXT, "-n", "rag-chatbot", "exec", "postgres-0", "--",
               "psql", "-U", "rag", "-d", db, "-v", "ON_ERROR_STOP=1", "-tAc", sql]
    else:
        cmd = ["docker", "exec", "rag-pg", "psql", "-U", "rag", "-d", db, "-v", "ON_ERROR_STOP=1", "-tAc", sql]
    r = subprocess.run(cmd, capture_output=True, text=True, timeout=60)
    if r.returncode != 0:
        raise RuntimeError(r.stderr.strip())
    return r.stdout.strip()


def golden_questions():
    qs = []
    with open(os.path.join(ROOT, "eval", "golden.tsv"), encoding="utf-8") as f:
        for line in f:
            if not line.strip() or line.startswith("#"):
                continue
            p = line.rstrip("\n").split("\t")
            if len(p) < 5 or p[0] == "id" or p[4] in SPECIAL:
                continue
            ctx = {}
            if p[1] != "-":
                ctx["state"] = p[1]
            if p[2] != "-":
                ctx["product"] = p[2]
            qs.append({"message": p[3], **({"context": ctx} if ctx else {})})
    return qs


def cputime(pid):
    """CPU seconds and resident MB of a process, from ps (macOS and Linux both print [[dd-]hh:]mm:ss.cc)."""
    r = subprocess.run(["ps", "-o", "rss=,time=", "-p", str(pid)], capture_output=True, text=True)
    parts = r.stdout.split()
    if len(parts) < 2:
        return None, None
    t = 0.0
    for piece in parts[1].replace("-", ":").split(":"):
        t = t * 60 + float(piece)
    return t, int(parts[0]) / 1024.0


def vm_pids():
    """The Docker/Colima virtual machine process(es): it runs Postgres AND the user's other k3d clusters, so its CPU use is the
    interference the test has to be read against."""
    r = subprocess.run(["pgrep", "-f", "com.apple.Virtualization.VirtualMachine"], capture_output=True, text=True)
    return [int(x) for x in r.stdout.split()]


def vm_cpu():
    return sum((cputime(p)[0] or 0.0) for p in vm_pids())


def median(xs):
    xs = sorted(xs)
    return xs[len(xs) // 2] if xs else float("nan")


def calm(app, max_wait=20):
    """Wait for a quiet moment: the VM below 2 busy cores and the app's database round trip (the /readyz call runs a query)
    under 60 ms. Returns (was_calm, vm_cores, db_probe_ms). Past max_wait it gives up and the level is marked noisy."""
    t0 = time.time()
    while True:
        v0 = vm_cpu()
        time.sleep(5)
        cores = (vm_cpu() - v0) / 5.0
        probes = []
        for _ in range(5):
            t = time.perf_counter()
            app.get("/readyz")
            probes.append((time.perf_counter() - t) * 1000)
        probe = median(probes)
        if cores < 2.0 and probe < 60:
            return True, round(cores, 2), round(probe)
        if time.time() - t0 > max_wait:
            return False, round(cores, 2), round(probe)


class Sampler(threading.Thread):
    def __init__(self, pid):
        super().__init__(daemon=True)
        self.pid, self.peak, self.stop_flag = pid, 0.0, threading.Event()

    def run(self):
        while not self.stop_flag.is_set():
            _, rss = cputime(self.pid)
            if rss:
                self.peak = max(self.peak, rss)
            self.stop_flag.wait(0.5)


class StatsSampler(threading.Thread):
    """Added 2026-12-22. Polls the operator endpoint /v1/admin/stats twice a second and keeps the PEAK of the connection pool and
    of the admission gate, so 'the pool is big enough' is a measurement and not an argument. One request at a time, so it adds
    about two cheap queries a second."""
    def __init__(self, app):
        super().__init__(daemon=True)
        self.app, self.stop_flag = app, threading.Event()
        self.peak = {"pool_active": 0, "pool_waiting": 0, "admission_in_flight": 0, "admission_waiting": 0}
        self.polls = self.failed_polls = 0
        self.first = self.last = None

    def run(self):
        while not self.stop_flag.is_set():
            st = self.app.get_json("/v1/admin/stats")
            self.polls += 1
            if st is None:
                self.failed_polls += 1
            else:
                pool, adm = st.get("dbPool", {}), st.get("admission", {})
                self.peak["pool_active"] = max(self.peak["pool_active"], pool.get("active", 0))
                self.peak["pool_waiting"] = max(self.peak["pool_waiting"], pool.get("waitingForAConnection", 0))
                self.peak["admission_in_flight"] = max(self.peak["admission_in_flight"], adm.get("inFlight", 0))
                self.peak["admission_waiting"] = max(self.peak["admission_waiting"], adm.get("waiting", 0))
                self.first = self.first or st
                self.last = st
            self.stop_flag.wait(0.5)


class Client:
    def __init__(self):
        self.conn = None

    def post(self, path, body, sse=False):
        t0 = time.perf_counter()
        status, ttfb, text = 0, None, ""
        try:
            if self.conn is None:
                self.conn = http.client.HTTPConnection("127.0.0.1", PORT, timeout=45)
            headers = {"Content-Type": "application/json"}
            if sse:
                headers["Accept"] = "text/event-stream"
            self.conn.request("POST", path, json.dumps(body), headers)
            r = self.conn.getresponse()
            status = r.status
            if sse and status == 200:
                chunks = []
                while True:
                    c = r.read1(65536)
                    if ttfb is None:
                        ttfb = (time.perf_counter() - t0) * 1000
                    if not c:
                        break
                    chunks.append(c)
                text = b"".join(chunks).decode("utf-8", "replace")
                if "event:final" not in text and "event: final" not in text:
                    status = 599          # the stream ended without its final event: count it as a failure
            else:
                text = r.read().decode("utf-8", "replace")
        except Exception:
            status = 0
            text = ""
            try:
                self.conn.close()
            except Exception:
                pass
            self.conn = None
        return status, (time.perf_counter() - t0) * 1000, ttfb, text


def worker(sse, stop_at, qs, seed, out):
    rng, cl, conv, left = random.Random(seed), Client(), None, 0
    path = "/v1/chat" if sse else "/v1/chat/sync"
    while time.time() < stop_at:
        if left <= 0:
            conv, left = None, rng.randint(1, 4)
        body = dict(rng.choice(qs))
        if conv:
            body["conversationId"] = conv
        status, ms, ttfb, text = cl.post(path, body, sse)
        if status == 0:
            time.sleep(0.05)      # refused or timed out: do not spin
        dm = re.search(r'"decision"\s*:\s*"(\w+)"', text)
        sm = re.search(r'"stored"\s*:\s*(true|false)', text)      # added 2026-12-22: the answer says whether its turn was stored
        out.append((status, ms, ttfb, dm.group(1) if dm else None, sm.group(1) if sm else None))
        left -= 1
        if status == 200:
            m = re.search(r'"conversationId"\s*:\s*"([^"]+)"', text)
            if m:
                conv = m.group(1)
        else:
            conv = None


def pct(sorted_vals, p):
    if not sorted_vals:
        return float("nan")
    return sorted_vals[min(len(sorted_vals) - 1, int(round(p / 100.0 * (len(sorted_vals) - 1))))]


def run_level(app, label, sse, n, secs, qs, seed0, quiet_first=True):
    if app.proc.poll() is not None:
        raise RuntimeError("the application is not running any more (exit code %s): see %s" % (app.proc.returncode, app.logpath))
    was_calm, vm_idle, probe = calm(app) if quiet_first else (True, None, None)
    outs = [[] for _ in range(n)]
    stop_at = time.time() + secs
    samp = Sampler(app.pid)
    samp.start()
    stats = StatsSampler(app)
    stats.start()
    cpu0, _ = cputime(app.pid)
    vm0 = vm_cpu()
    t0 = time.perf_counter()
    ths = [threading.Thread(target=worker, args=(sse, stop_at, qs, seed0 + i, outs[i]), daemon=True) for i in range(n)]
    for t in ths:
        t.start()
    for t in ths:
        t.join()
    wall = time.perf_counter() - t0
    cpu1, _ = cputime(app.pid)
    vm_during = (vm_cpu() - vm0) / wall
    samp.stop_flag.set()
    stats.stop_flag.set()
    if app.proc.poll() is not None:
        raise RuntimeError("the application died during the %s N=%d level (exit code %s): see %s" % (label, n, app.proc.returncode, app.logpath))
    allr = [r for o in outs for r in o]
    ok = sorted(r[1] for r in allr if r[0] == 200)
    ttfbs = sorted(r[2] for r in allr if r[0] == 200 and r[2] is not None)
    codes = {}
    for r in allr:
        codes[r[0]] = codes.get(r[0], 0) + 1
    decisions = {}
    for r in allr:
        if r[0] == 200:
            decisions[r[3]] = decisions.get(r[3], 0) + 1
    mean_all = sum(r[1] for r in allr) / max(1, len(allr)) / 1000.0
    shed = codes.get(429, 0)                                   # refused on purpose by the admission limit (2026-12-22)
    failed = sum(n for c, n in codes.items() if c not in (200, 429))   # everything else: a real failure
    not_stored = sum(1 for r in allr if r[0] == 200 and r[4] == "false")
    adm0, adm1 = (stats.first or {}).get("admission", {}), (stats.last or {}).get("admission", {})
    row = {
        "level": label, "workers": n, "seconds": round(wall, 1), "requests": len(allr),
        "req_per_s": round(len(allr) / wall, 1), "ok_per_s": round(len(ok) / wall, 1),
        "ok_pct": round(100.0 * len(ok) / max(1, len(allr)), 1),
        "shed_429": shed, "shed_pct": round(100.0 * shed / max(1, len(allr)), 1),
        "failed_other": failed, "failed_pct": round(100.0 * failed / max(1, len(allr)), 1), "answered_not_stored": not_stored,
        "peaks_sampled": stats.peak, "stats_polls": stats.polls, "stats_polls_failed": stats.failed_polls,
        "admission_in_flight_at_end": adm1.get("inFlight"),
        "p50_ms": round(pct(ok, 50)), "p95_ms": round(pct(ok, 95)), "p99_ms": round(pct(ok, 99)), "max_ms": round(ok[-1]) if ok else None,
        "ttfb_p50_ms": round(pct(ttfbs, 50)) if ttfbs else None,
        "jvm_cores": round((cpu1 - cpu0) / wall, 2) if cpu0 is not None and cpu1 is not None else None,
        "peak_rss_mb": round(samp.peak), "statuses": dict(sorted(codes.items())), "decisions": dict(sorted(decisions.items(), key=lambda kv: str(kv[0]))),
        # Little's law for a closed loop with no think time: workers = throughput x mean response time. About 1.00 means the
        # harness itself is not the bottleneck or lying about the latencies.
        "littles_law": round(len(allr) / wall * mean_all / n, 2),
        "calm_start": was_calm, "vm_cores_idle_before": vm_idle, "db_probe_ms_before": probe, "vm_cores_during": round(vm_during, 2),
        "load_avg_1m": round(os.getloadavg()[0], 1),
    }
    print(f"{label:>10} N={n:<4} {row['req_per_s']:>6} req/s  200={row['ok_pct']:>5}% 429={row['shed_pct']:>5}% other={row['failed_pct']:>4}%  p50={row['p50_ms']:>5} p95={row['p95_ms']:>5} "
          f"p99={row['p99_ms']:>5} max={row['max_ms']} ms  jvm={row['jvm_cores']} cores  rss={row['peak_rss_mb']} MB  "
          f"N/(X*R)={row['littles_law']}  {row['statuses']} {row['decisions']}", flush=True)
    print(f"{'':>10}   environment: {'calm start' if was_calm else 'NOISY START'}  vm idle={vm_idle} cores, db probe={probe} ms, "
          f"vm during={row['vm_cores_during']} cores, mac load={row['load_avg_1m']}", flush=True)
    print(f"{'':>10}   peaks (sampled twice a second): pool active={stats.peak['pool_active']} waiting={stats.peak['pool_waiting']}  "
          f"admission in flight={stats.peak['admission_in_flight']} queued={stats.peak['admission_waiting']}  "
          f"answered but not stored={not_stored}", flush=True)
    return row


class App:
    def __init__(self, workdir):
        self.gclog = os.path.join(workdir, "gc.log")
        self.logpath = os.path.join(workdir, "app.log")
        env = {k: v for k, v in os.environ.items() if not k.startswith("ANTHROPIC") and k != "JAVA_TOOL_OPTIONS"}
        self.proc = subprocess.Popen(
            ["java", "-Xmx921m", "-XX:ActiveProcessorCount=4", "--enable-native-access=ALL-UNNAMED", f"-Xlog:gc:file={self.gclog}",
             "-jar", JAR, f"--server.port={PORT}", f"--spring.datasource.url=jdbc:postgresql://127.0.0.1:5433/{DB}",
             "--app.llm.provider=extractive", "--app.session-store=postgres", "--app.limits.max-sessions=10000000"]
            + os.environ.get("LOADTEST_APP_ARGS", "").split(),   # added 2026-12-22: e.g. "--app.limits.chat-queue-wait-millis=1000"
            cwd=ROOT, stdout=open(self.logpath, "w"), stderr=subprocess.STDOUT, env=env)
        self.pid = self.proc.pid

    def get(self, path, timeout=10):
        try:
            c = http.client.HTTPConnection("127.0.0.1", PORT, timeout=timeout)
            c.request("GET", path)
            r = c.getresponse()
            r.read()
            c.close()
            return r.status
        except Exception:
            return 0

    def get_json(self, path, timeout=10):
        try:
            c = http.client.HTTPConnection("127.0.0.1", PORT, timeout=timeout)
            c.request("GET", path)
            r = c.getresponse()
            body = r.read()
            c.close()
            return json.loads(body) if r.status == 200 else None
        except Exception:
            return None

    def wait_ready(self, seconds=300):
        t0 = time.time()
        while time.time() - t0 < seconds:
            if self.proc.poll() is not None:
                raise RuntimeError("the application exited during startup, see " + self.logpath)
            if self.get("/readyz") == 200:
                return time.time() - t0
            time.sleep(2)
        raise RuntimeError("the application was not ready in time")

    def stop(self):
        if self.proc.poll() is None:
            self.proc.terminate()
            try:
                self.proc.wait(timeout=40)
            except subprocess.TimeoutExpired:
                self.proc.kill()


def machine():
    try:
        cpu = subprocess.run(["sysctl", "-n", "machdep.cpu.brand_string"], capture_output=True, text=True).stdout.strip()
        mem = int(subprocess.run(["sysctl", "-n", "hw.memsize"], capture_output=True, text=True).stdout.strip()) / 2 ** 30
    except Exception:
        cpu, mem = platform.processor(), 0
    jv = subprocess.run(["java", "-version"], capture_output=True, text=True).stderr.splitlines()[0]
    return {"cpu": cpu, "logical_cpus": os.cpu_count(), "memory_gb": round(mem), "os": platform.platform(), "java": jv,
            "load_avg_before": [round(x, 2) for x in os.getloadavg()]}


def gc_summary(path):
    pauses, full = [], 0
    try:
        for line in open(path, encoding="utf-8", errors="replace"):
            m = re.search(r"Pause (\w+).*? (\d+\.\d+)ms", line)
            if m:
                pauses.append(float(m.group(2)))
                if m.group(1) == "Full":
                    full += 1
    except OSError:
        pass
    return {"pauses": len(pauses), "full_gcs": full, "total_pause_ms": round(sum(pauses)), "max_pause_ms": round(max(pauses)) if pauses else 0}


def log_scan(path):
    seen, bad = {}, 0
    for line in open(path, encoding="utf-8", errors="replace"):
        if re.search(r"\bERROR\b|OutOfMemory|Exception", line):
            bad += 1
            key = re.sub(r"\d+", "#", line.strip())[:170]
            seen[key] = seen.get(key, 0) + 1
    top = sorted(seen.items(), key=lambda kv: -kv[1])[:6]
    return {"lines_with_error": bad, "top": top}


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--secs", type=int, default=30)
    ap.add_argument("--levels", default="1,2,4,8,16,32,64,128,256")
    ap.add_argument("--sse-levels", default="8,32")
    ap.add_argument("--out", default=os.path.join(HERE, "results.json"))
    a = ap.parse_args()
    qs = golden_questions()
    print(f"questions: {len(qs)} answerable golden-set questions; level length {a.secs} s", flush=True)
    work = tempfile.mkdtemp(prefix="loadtest-")
    info = machine()
    print("machine:", json.dumps(info), flush=True)
    psql("DROP DATABASE IF EXISTS " + DB, db="postgres")
    psql("CREATE DATABASE " + DB, db="postgres")
    app = App(work)
    result = {"machine": info, "levels": [], "workdir": work}
    try:
        t = app.wait_ready()
        print(f"ready after {t:.0f} s (includes indexing the documents)", flush=True)
        chunks = psql("select count(*) from chunks")
        result["chunks_indexed"] = chunks
        print(f"chunks in the index: {chunks}", flush=True)
        if int(chunks) == 0:
            raise RuntimeError("the index is empty: the numbers would measure nothing")
        # warm-up: JIT, caches, connection pool. Not measured.
        wcl = Client()
        for i in range(60):
            wcl.post("/v1/chat/sync", qs[i % len(qs)])
        run_level(app, "warm-up", False, 4, 10, qs, 9000)
        seed = 1
        for n in [int(x) for x in a.levels.split(",") if x]:
            result["levels"].append(run_level(app, "sync", False, n, a.secs, qs, seed))
            seed += 1000
        for n in [int(x) for x in a.sse_levels.split(",") if x]:
            result["levels"].append(run_level(app, "sse", True, n, a.secs, qs, seed))
            seed += 1000

        print("--- recovery check, 5 s after the heaviest level", flush=True)
        time.sleep(5)
        ready = app.get("/readyz")
        rec = Client()
        lat = []
        for i in range(20):
            s, ms, _, _ = rec.post("/v1/chat/sync", qs[i % len(qs)])
            if s == 200:
                lat.append(ms)
        lat.sort()
        base = next((r for r in result["levels"] if r["level"] == "sync" and r["workers"] == 1), None)
        result["recovery"] = {"readyz": ready, "ok_of_20": len(lat), "p50_ms": round(pct(lat, 50)),
                              "baseline_p50_ms_at_1_worker": base["p50_ms"] if base else None}
        print("recovery:", json.dumps(result["recovery"]), flush=True)
        after = app.get_json("/v1/admin/stats")
        result["admin_stats_after"] = after
        print("admin stats after the run (a slot that never came back would show as inFlight > 0):", json.dumps(after), flush=True)
        conns = psql("select coalesce(string_agg(state || '=' || n, ', '), 'none') from "
                     "(select coalesce(state,'?') state, count(*) n from pg_stat_activity where datname='" + DB + "' group by 1) s")
        result["db_connections_after"] = conns
        rows = psql("select (select count(*) from messages), (select count(*) from conversations), (select count(*) from sessions)")
        result["rows_written"] = rows
        print("database connections after the run:", conns, "| messages, conversations, sessions:", rows, flush=True)
    finally:
        app.stop()
        result["gc"] = gc_summary(app.gclog)
        result["log"] = log_scan(app.logpath)
        result["machine"]["load_avg_after"] = [round(x, 2) for x in os.getloadavg()]
        print("GC:", json.dumps(result["gc"]), flush=True)
        print("log lines with ERROR/Exception:", result["log"]["lines_with_error"], flush=True)
        for k, n in result["log"]["top"]:
            print(f"   {n:>6} x {k}", flush=True)
        try:
            psql("DROP DATABASE IF EXISTS " + DB, db="postgres")
        except Exception as e:
            print("could not drop the scratch database:", e, flush=True)
        json.dump(result, open(a.out, "w"), indent=1)
        print("results written to", a.out, "| app log:", app.logpath, flush=True)


if __name__ == "__main__":
    sys.exit(main())
