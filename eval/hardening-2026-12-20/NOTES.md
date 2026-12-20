# Production hardening, 2026-12-20: what was checked and what it found

All of this is on a laptop: the local app against the `rag-pg` container, and the local k3d cluster. None of it is production
traffic. Every file here is the raw output, kept as it came out.

| File | What it is |
|---|---|
| `verify_limits.py`, `verify_limits_run1.txt` | 20 checks against the real app: Postgres-backed sessions survive a restart, bad conversation ids are refused, rate limit (429), session cap (503), database outage (503 instead of 500), and, with live Claude, a concurrency cap of 1 and a 2,000-token daily budget (2 real Claude calls). 20/20. |
| `verify_cluster_after_retention_run1..5.txt` | The same cluster checks (now 24, with C11-C13 for retention) run five times against the retention build, kept as they came out: 18/24, 11/24, 20/24, 22/24, 23/24. See "Cluster re-verification" below for what each failure was. |
| `race_test.py`, `race_test_before_fix.txt`, `race_test_after_fix.txt` | Two instances starting at the same moment on an empty database. Before the schema lock: **4 of 4 crashed**. After: **6 of 6 started cleanly**. |
| `verify_cluster.py`, `verify_cluster_run1_before_fixes.txt`, `verify_cluster_run2.txt` | 21 checks against the k3d deployment (2 replicas). Run 1 scored 18/21; run 2, after the fixes below, 21/21. |
| `verify_retention.py`, `verify_retention_run1.txt` | 18 checks of data retention against a real Postgres (scratch database `retentiontest`, no Claude calls): the purge keeps and deletes the right rows, loops in batches, only one instance purges at a time, the schedule runs by itself, `0` switches it off, one conversation can be erased, and feedback comments are redacted. 18/18. |
| `followups_search_mode_after.txt` | The 26-case follow-up set after the chained-follow-up fix: 25/26 in search mode, the same as before (the one miss, F22, is the known search-mode blind spot). |

## What the first cluster run found

1. **A real startup crash, not in the checks.** When the 2-replica rollout began, one pod exited with code 1 after 37 seconds:
   both new pods ran `CREATE TABLE IF NOT EXISTS sessions` at the same instant and Postgres rejected one ("duplicate key value
   violates unique constraint pg_type_typname_nsp_index"). Kubernetes restarted it and it came up, which hid the problem. The same
   thing would have hit every table on a brand-new database. Fix: `schema.sql` now takes a Postgres advisory lock first and
   releases it last. Reproduced locally (4/4 crashes), fixed (6/6 clean starts).
2. **A real weakness in the follow-up rule (check C7b / C8a failed).** My test sent the same pointer follow-up ("What is its
   deductible range?") eight times in one conversation. Only the first resolved: each later one borrowed the previous *pointer*
   instead of the original question. The 26-case set never caught this because every case has exactly two turns. Fix:
   `FollowUpQuery` now borrows the latest earlier question that can stand on its own. Three unit tests added; the 26-case set did not regress.
   (The session store was not the problem: the stored row had all 10 turns and both pods served the conversation.)
3. **A test artifact (C9b).** After the "other instance is indexing" check, my script stopped the `kubectl exec` client, but the SQL it
   had started inside the pod kept running and holding the lock. The corrected test waits for the lock to be released (it was, after 54 s).

## What this does not show

- No real users, no load test beyond bursts of tens of requests, no Claude calls through the cluster (it has no credentials).
- The rate limit and token budget are per pod, so with 2 replicas the real allowance is up to 2x. A gateway limit is still needed.
- The streaming endpoint (`POST /v1/chat`) has already sent HTTP 200 when a database error happens, so it ends with an `error`
  event rather than a 503. Only `POST /v1/chat/sync` returns the 503.

## Retention, found and checked later the same day

Looking at what the database keeps turned up a privacy bug: the thumbs-down **comment** was stored exactly as the customer typed
it (only cut to 500 characters), although everything else in the database is redacted first and the schema said so. A comment
such as "my SSN is 123-45-6789" would have been stored in plain text. It is now redacted before it is stored, and redacted
*before* it is cut (cutting first can leave half an identifier that no pattern matches). The unit tests fail if the old
behaviour is put back (checked by putting it back). The one comment already in the development database was a 10-character
test with no digits or `@`; no scrubbing was needed.

What the retention check does not show: the 90-day period is a placeholder, redaction is by pattern (names, addresses and dates
of birth are not caught), and backups (none exist yet) would hold deleted data until they expire.

## Cluster re-verification after the retention build (five runs, and why they differ)

The retention build was rolled out to the local k3d cluster and checked with `verify_cluster.py`. It took five kept runs (and one more that crashed at the start because the
API server returned no pods at all, not kept) to get 23/24, and the useful part is *why* the first four did not. The shared `k3d-platform` cluster is unstable for reasons that are not
this project: when the VM stalls, the kubelet kills `coredns` (150 restarts), `traefik` (156) and `metrics-server` (227) for
missing health probes, and probes of Postgres itself (`pg_isready`) time out too. While that happens: new pods cannot resolve
`postgres` (the first new pod restarted 5 times before DNS came back), the ingress refuses connections (status 0 / 502 / 503), and
the API server times out. The old pods kept serving through the rollout because the update never lets the count of ready pods
drop. The checks that go through a port-forward (golden eval, shared sessions, locks, retention) passed in every run in which the
API answered.

| Run | Result | What the failures were |
|---|---|---|
| 1 | 18/24 | C2 (budget read during a readiness blip), C3 (ingress 503), C8b (one 502), C10 (ingress down): all while probes were timing out |
| 2 | 11/24 | Traefik was in a restart window: every ingress check got status 0 |
| 3 | 20/24 | After the script waited for the ingress: C2 again, and C10 because the wait sat *before* the 70 s pause, not after it (my script) |
| 4 | 22/24 | C2 and C10 fixed. C8a: **6 of 57** follow-ups resolved. See below. C8c: the replacement pod needed 152 s (its init container waits for DNS) |
| 5 | 23/24 | C8 rewritten (below). C1: an empty `kubectl` answer while the API server stalled. The script now retries it; that last edit has not had a full run of its own |

**C8a was a real finding, not only noise.** The test sent the same pointer follow-up 57 times in one conversation while waiting
for the replacement pod. Exactly 6 resolved, which is the number that fit in the 6-exchange history window before the original
question left it. So the pod loss was not the cause; the limit is in how a long run of pointer follow-ups is remembered (README,
"What is still weak"). The test now sends 5 follow-ups (inside the window) on the original conversation and uses fresh questions
for the rest of the wait, so it checks what it set out to check.

**What this does and does not show.** The retention checks (C11 indexes added to a populated database with rows kept, C12 purge
endpoint, C13 PII redacted through the ingress) passed in every run where the cluster answered. The schema upgrade was also run
on a copy of the development database (794 messages): 4 indexes added, no rows lost, app healthy, chat answering. It does not
show the cluster is stable; a laptop VM running five k3d clusters is not a place to judge that.

## Gateway-level rate limit (second pass, same day)

`k8s/ingress.yaml` now has two Ingress objects and a Traefik `Middleware`: the chat page is not limited; `/v1/chat*` and
`/v1/feedback` allow each client address 30 requests a minute (burst 10), counted across all pods. `verify_gateway_limit.py`
(8 checks, output in `verify_gateway_limit_run1.txt`) tests it through the real ingress. The proof is the **sustained** rate:
a client sending 4 requests a second for a minute got 39 to 42 through (burst 10 + 30), where two per-pod buckets would give
about 80. No pod ever had to answer 429, so the gateway did the limiting. Forged `X-Forwarded-For` headers are ignored.

What I got wrong on the way, kept because it changes how far to trust the burst numbers: my first version asserted "a burst of 25
lets about 10 through", and it passed once. Repeating the experiment gave 10, 18, 20 and 20 of 30, and 36 of 40 for feedback. A
single forged-header request was also flaky, because one token refills every 2 seconds. So bursts are not exact through Traefik
here. My best explanation (not proven) is that Traefik rebuilds its rate limiter, and so starts a full bucket, whenever its
configuration reloads, which happens often on this cluster because pods and probes keep flapping. The sustained check is not
affected by that to any visible degree (36 to 42 each time), and it is the one that protects the service and the bill.

## After the final deploy (2026-12-20, commit 69cf17b): what is and is not verified on the cluster

Deployed once, with the gateway limit, pinned subject, caller authentication (off) and the readiness fix all in the image. The
script's 240 s rollout wait timed out ("1 old replicas are pending termination") while the Docker VM was stalled; the rollout did
finish by itself a few minutes later.

**Verified, by reading the cluster:** both pods on the new image (`sha256:e34accde...`), 1/1, 0 restarts; the old pod gone; the
`gateway-ratelimit` middleware unchanged (average 30, burst 10, period 1m) and only the API ingress carries it; the database
upgraded in place (`conversations.owner`, `sessions.owner`, `sessions.subject` exist) with 1,446 stored messages and 9 active
documents kept. One new pod sat at 0/1 for a few minutes. Its log shows its own indexing pass had finished (9 documents, all
unchanged), and the events show readiness probes timing out on *every* pod, the old one too, with `NodeNotReady` events for the
single node. I read that as the stalled VM, not as the readiness code.

**Not verified:** the behaviour of the gateway limit and `verify_cluster.py` against this deployment. The one gateway run after
the deploy, `verify_gateway_limit_run2_after_auth_and_readiness.txt`, scored **2/8 and is not a result**: G1/G2 read the
middleware through kubectl and got empty strings (the same read later returned the right values); G3 managed to send 32 of about
240 requests with 4 connection errors and "ingress was down"; G5 assumed G3 had emptied the client's bucket, which it had not, so
8 forged requests all passing proves nothing; G6 and G7 hit the dead ingress. During and after the run Traefik had 177 restarts,
coredns 172, metrics-server 254, and the ingress answered 200 about twice in ten minutes (then 503). The host's VM was at about 5.3
busy cores on 4. The earlier run on the previous build, `verify_gateway_limit_run1.txt`, was 8/8. I did not re-run, because more
load on a VM already past its limit would not have made the result mean anything. To close this: stop or pause the other
clusters (yours, so I did not), wait for `kubectl -n kube-system get pods` to settle, then run `verify_gateway_limit.py` and
`verify_cluster.py`, one at a time.
