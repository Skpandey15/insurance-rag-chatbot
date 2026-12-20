#!/usr/bin/env python3
"""Two app instances starting at the same moment against an EMPTY database (the multi-replica first start).

Before the schema lock one of them could crash with 'duplicate key ... pg_type_typname_nsp_index' (seen on 2026-12-20 when two
pods started together). Each attempt creates a scratch database called racetest inside the existing rag-pg container,
starts two JVMs at once, waits for both to answer /healthz, and drops the scratch database again. It does not touch the
ragchat database and stops only the JVMs it starts.

Usage:  python3 -I race_test.py [attempts]     (needs ./mvnw -DskipTests package first)
"""
import os, subprocess, sys, tempfile, time, urllib.request

PROJECT = os.path.abspath(os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", ".."))
JAR = f"{PROJECT}/target/insurance-rag-chatbot-0.1.0-SNAPSHOT.jar"
PORTS = (8766, 8767)


def psql(sql, db="postgres"):
    return subprocess.run(["docker", "exec", "rag-pg", "psql", "-U", "rag", "-d", db, "-tAc", sql],
                          capture_output=True, text=True, timeout=60)


def up(port):
    try:
        urllib.request.urlopen(f"http://127.0.0.1:{port}/healthz", timeout=2).read()
        return True
    except Exception:
        return False


def attempt(n):
    psql("DROP DATABASE IF EXISTS racetest WITH (FORCE)")
    assert psql("CREATE DATABASE racetest").returncode == 0
    procs = []
    logs = []
    for port in PORTS:
        log = open(os.path.join(tempfile.gettempdir(), f"race_{n}_{port}.log"), "w")
        logs.append(log.name)
        procs.append(subprocess.Popen(
            ["java", "-jar", JAR, f"--server.port={port}",
             "--spring.datasource.url=jdbc:postgresql://127.0.0.1:5433/racetest",
             "--app.ingest-on-startup=false", "--app.relevance.model-dir=", "--app.llm.provider=extractive",
             "--app.session-store=postgres"],
            cwd=PROJECT, stdout=log, stderr=subprocess.STDOUT))
    end = time.time() + 120
    crashed = [False, False]
    ready = [False, False]
    while time.time() < end and not all(ready):
        for i, (p, port) in enumerate(zip(procs, PORTS)):
            if p.poll() is not None and not ready[i]:
                crashed[i] = True
                ready[i] = True  # stop waiting on it
            elif not ready[i] and up(port):
                ready[i] = True
        time.sleep(0.5)
    for p in procs:
        if p.poll() is None:
            p.terminate()
    for p in procs:
        try:
            p.wait(20)
        except subprocess.TimeoutExpired:
            p.kill()
    reasons = []
    for i, name in enumerate(logs):
        if crashed[i]:
            txt = open(name).read()
            reasons.append("duplicate key" if "duplicate key value" in txt else "other (see " + name + ")")
    psql("DROP DATABASE IF EXISTS racetest WITH (FORCE)")
    return crashed, reasons


if __name__ == "__main__":
    n = int(sys.argv[1]) if len(sys.argv) > 1 else 5
    failures = 0
    for i in range(1, n + 1):
        crashed, reasons = attempt(i)
        bad = any(crashed)
        failures += bad
        print(f"attempt {i}: {'CRASH ' + str(reasons) if bad else 'both instances started'}", flush=True)
    print(f"SUMMARY: {n - failures}/{n} attempts started cleanly")
    sys.exit(1 if failures else 0)
