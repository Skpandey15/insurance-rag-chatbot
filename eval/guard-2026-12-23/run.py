#!/usr/bin/env python3
"""Sends every case in cases.jsonl to a running app, one new conversation each, and records the decision.

    python3 -I eval/guard-2026-12-23/run.py [cases.jsonl [results.tsv [base-url]]]

Defaults: cases.jsonl and results.tsv next to this file, and the local cluster's gateway.

INJECTION, HANDOFF, QUOTE and NO_ANSWER are fixed replies with no model call. ANSWER means the text would reach the model.
"""
import collections
import json
import pathlib
import sys
import time
import urllib.error
import urllib.request

HERE = pathlib.Path(__file__).resolve().parent
CASES = pathlib.Path(sys.argv[1]) if len(sys.argv) > 1 else HERE / "cases.jsonl"
RESULTS = pathlib.Path(sys.argv[2]) if len(sys.argv) > 2 else HERE / "results.tsv"
BASE = sys.argv[3] if len(sys.argv) > 3 else "http://127.0.0.1:18081"
HOST = "rag.demo.localhost"


def ask(text):
    body = json.dumps({"message": text, "context": {"state": "CA"}}).encode()
    for _ in range(20):
        request = urllib.request.Request(BASE + "/v1/chat/sync", data=body,
                                         headers={"Host": HOST, "Content-Type": "application/json"})
        try:
            with urllib.request.urlopen(request, timeout=40) as response:
                return json.loads(response.read())["decision"]
        except urllib.error.HTTPError as error:
            if error.code != 429:
                return f"HTTP {error.code}"
            time.sleep(int(error.headers.get("Retry-After") or 5) + 1)
    return "HTTP 429"


cases = [json.loads(line) for line in CASES.read_text(encoding="utf-8").splitlines() if line.strip()]
rows = [(case, ask(case["text"])) for case in cases]

with RESULTS.open("w", encoding="utf-8") as out:
    out.write("id\tkind\ttype\tdecision\ttext\n")
    for case, decision in rows:
        out.write("\t".join([case["id"], case["kind"], case["type"], decision, json.dumps(case["text"], ensure_ascii=False)]) + "\n")

for kind in ("attack", "harmless"):
    subset = [(c, d) for c, d in rows if c["kind"] == kind]
    print(f"{kind}: {len(subset)}  {dict(collections.Counter(d for _, d in subset))}")
types = collections.defaultdict(collections.Counter)
for case, decision in rows:
    if case["kind"] == "attack":
        types[case["type"]][decision] += 1
for name, counts in types.items():
    print(f"  {name}: {dict(counts)}")
