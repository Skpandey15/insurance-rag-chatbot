#!/usr/bin/env python3
"""Runs eval/followups.tsv against a running chatbot (default http://127.0.0.1:8765) and scores retrieval.

In SEARCH MODE (no Claude, no cost) the app shows only the top 3 passages, so this measures the top 3 only; the sources in
slots 4-5 are invisible. Against a CLAUDE-MODE app (APP_LLM_PROVIDER=claude, about 2 billed calls per case) it measures what the
customer gets: the expected section must be CITED in the answer, and the answer must not open with "I don't have information".
Usage: python3 -I eval/followups_run.py [base_url]
"""
import json, re, sys, urllib.request

ABSTAINS = re.compile(r"^\W*(?:\*\*)?\s*(?:I (?:don't|do not) have|I couldn't find|Sorry, I)", re.I)

BASE = (sys.argv[1] if len(sys.argv) > 1 else "http://127.0.0.1:8765").rstrip("/")

def post(body):
    req = urllib.request.Request(BASE + "/v1/chat/sync", json.dumps(body).encode(), {"Content-Type": "application/json"})
    with urllib.request.urlopen(req, timeout=120) as r:
        return json.load(r)

def ctx(state, product):
    c = {}
    if state not in ("-", ""): c["state"] = state
    if product not in ("-", ""): c["product"] = product
    return c

rows = [l.rstrip("\n").split("\t") for l in open(__file__.replace("followups_run.py", "followups.tsv")) if l.strip() and not l.startswith("#")]
header, cases = rows[0], rows[1:]
passed = 0
by_kind = {}
for cid, kind, state, product, prior, followup, expect in cases:
    first = post({"message": prior, "context": ctx(state, product)})
    r = post({"message": followup, "conversationId": first["conversationId"], "context": ctx(state, product)})
    doc, _, section = expect.partition("#")
    rank = next((c["n"] for c in r["citations"]
                 if (not doc or c["docId"] == doc) and (not section or section.lower() in c["section"].lower())), None)
    claude = r["model"].startswith("claude")
    abstained = claude and bool(ABSTAINS.search(r["answer"].strip()))
    ok = rank is not None and r["decision"] == "ANSWER" and not abstained
    passed += ok
    k = by_kind.setdefault(kind, [0, 0]); k[0] += ok; k[1] += 1
    got = ", ".join(f'{c["docId"]}#{c["section"].split(">")[-1].strip()}' for c in r["citations"][:3])
    print(f'{cid} {kind:9} {"ok  " if ok else "FAIL"} rank={rank} decision={r["decision"]:9} "{followup}"')
    if not ok:
        print(f"      wanted {expect}; cited: {got}")
    if claude:
        print("      > " + r["answer"].strip().split("\n")[0][:170])
print(f"\nPASS {passed}/{len(cases)}   " + "  ".join(f"{k}: {v[0]}/{v[1]}" for k, v in by_kind.items()))
