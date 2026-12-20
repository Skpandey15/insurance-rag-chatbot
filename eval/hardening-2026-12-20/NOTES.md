# Production hardening, 2026-12-20: what was checked and what it found

All of this is on a laptop: the local app against the `rag-pg` container, and the local k3d cluster. None of it is production
traffic. Every file here is the raw output, kept as it came out.

| File | What it is |
|---|---|
| `verify_limits.py`, `verify_limits_run1.txt` | 20 checks against the real app: Postgres-backed sessions survive a restart, bad conversation ids are refused, rate limit (429), session cap (503), database outage (503 instead of 500), and, with live Claude, a concurrency cap of 1 and a 2,000-token daily budget (2 real Claude calls). 20/20. |
| `race_test.py`, `race_test_before_fix.txt`, `race_test_after_fix.txt` | Two instances starting at the same moment on an empty database. Before the schema lock: **4 of 4 crashed**. After: **6 of 6 started cleanly**. |
| `verify_cluster.py`, `verify_cluster_run1_before_fixes.txt`, `verify_cluster_run2.txt` | 21 checks against the k3d deployment (2 replicas). Run 1 scored 18/21; run 2, after the fixes below, 21/21. |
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
