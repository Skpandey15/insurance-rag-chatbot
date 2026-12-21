# Database timeouts and request deadline (2026-12-21)

**Status: implemented, unit-tested (235 tests) and run against a real Postgres 2026-12-21 (30 of 30 checks on the final build, run 5). NOT deployed
to the k3d cluster, which still runs the previous build.** The first live run found a real bug (a lock timeout became a 500); it is
described under "What the live run found" and was fixed before run 2. The PR review then found a second mistake of mine
(`socketTimeout` below the 120 s batch limit), see "Review of PR 13". Every run is kept here (`run1_before_fix`, `run2`, `run3_control_socket60`, `run4_socket130`, `run5_final`; console output and `results*.json` are committed; the raw application logs, `logs/` and
`logs_run1_before_fix/`, are excluded by the repo's `*.log` rule and exist only on the machine that ran them).

## Why

`eval/load-test-2026-12-20/` found that under a stalled VM "four requests took 39 s each and nothing timed out": only getting a
pooled connection had a limit (3 s). A slow query, a lock wait, a silent database host and a slow request had none. The service
hung instead of answering "try again".

## What changed

| Layer | Where | Limit |
|---|---|---|
| Lock wait | Postgres, `-c lock_timeout=3000` on every pooled connection | 3 s |
| Statement | Postgres, `-c statement_timeout=5000` | 5 s |
| Silent database host | pgjdbc `socketTimeout=130` (first version: 60, see "Review of PR 13"), `connectTimeout=3`, `tcpKeepAlive=true` | 130 s |
| Whole chat request | `RequestDeadline` (`app.timeouts.request-deadline-seconds`) | 45 s, must exceed `app.llm.timeout-seconds` (30) |

* The request runs on its own virtual thread; the caller gets a 503 + `Retry-After: 5` at the deadline (`/v1/chat/sync`) or an
  `error` event (`/v1/chat`, the status line is already 200), and the worker is interrupted. `ChatService` also stops between steps
  (before retrieval, before the Claude call, before saving the turn) so a cancelled request pays for nothing and saves nothing.
* Batch work is exempt from the 5 s limit: `ChunkRepository.replaceDocument` and `RetentionService` raise it to 120 s with
  `SET LOCAL` inside their own transaction (`MaintenanceTimeouts`; it throws if called outside a transaction, because Postgres
  would only warn and the short limit would silently stay). `schema.sql` sets its own 120 s limits and `RESET`s them last, because
  it waits on an advisory lock and on `ALTER TABLE` locks and its connection goes back into the pool.
* Side effect: the two statements of an erase request now commit together.

## What was run before the live run (unit level)

1. **Full suite: 228 tests, 0 failures at that point** (207 before; 21 new; 233 after the lock-timeout fix, 235 after the review fixes below): `RequestDeadlineTest` (7), `TimeoutConfigTest` (6),
   `TimeoutWiringTest` (3), `ChatServiceCancellationTest` (3), two more in `ApiExceptionHandlerTest`; `RetentionServiceReportTest` only
   needed its constructor call updated.
2. **The key assumption was tested, not assumed:** `RequestDeadlineTest.aReadBlockedOnASilentServerIsAbortedWhenTheDeadlinePasses`
   blocks a virtual thread reading from a local server that accepts and never answers; the deadline releases the caller at the
   deadline and the blocked read ends with an `IOException`. (Run on JDK 27 locally; the project and CI use 21, so CI is a second check.)
3. **Mutation checks (each break made on purpose, the tests had to fail, files restored afterwards):**

   | Break | Result |
   |---|---|
   | The deadline stops interrupting the worker | 2 of 7 tests fail |
   | `checkNotCancelled` does nothing | 2 of 3 fail |
   | `schema.sql` forgets to `RESET` its limits | 1 of 6 fails |
   | `application.yml` loses the database limits | 1 failure + 1 error of 6 |

4. **What Spring does with the SQLSTATEs Postgres sends: my first answer here was wrong** (see the live run below). I tested
   `SQLErrorCodeSQLExceptionTranslator("PostgreSQL")`, which maps 55P03 to `CannotAcquireLockException`. Spring 7's `JdbcTemplate`
   does not use that translator by default; it uses `SQLExceptionSubclassTranslator`, which does not know 55P03. The unit test
   agreed with my wrong assumption, so it passed while the real behaviour was a 500.

   Checked afterwards against the real `JdbcTemplate` and Postgres (`Translate2.java`, scratchpad):

   | SQLSTATE | Meaning | Spring exception (real translator) | Handled as |
   |---|---|---|---|
   | 57014 | statement timeout | `QueryTimeoutException` | 503 |
   | 55P03 | lock timeout | **`UncategorizedSQLException`** (was a 500 before the fix) | 503 now, see below |
   | 08006 | connection lost | `DataAccessResourceFailureException` | 503 |
   | 25P03 | idle-in-transaction timeout | also uncategorised | not handled, so the setting is not used |

   **A first version also set `idle_in_transaction_session_timeout`.** It was taken out again for the reason in the last row: it
   would have introduced a 500 path. Add it only together with a handler for 25P03. (The app holds no transaction open across a
   Claude call, so nothing is lost today.)

## What the live run found (2026-12-21)

Everything ran against the real `rag-pg` container (pgvector Postgres), a scratch database `ragchat_timeouttest` (created and
dropped by the script; the dev database `ragchat` was untouched: 70 chunks, 794 messages before and after), the built jar on
JDK 27 (CI uses 21), search mode only (`app.llm.provider=extractive`, no Claude calls). Script: `verify_timeouts.py`. Stall = a
second session holding `LOCK TABLE chunks IN ACCESS EXCLUSIVE MODE` in an open transaction while 12 requests arrive.

**Run 1 (`run1_before_fix.txt`, `results_run1_before_fix.json`, `logs_run1_before_fix/`): 27 passed, 3 failed. Both kinds of failure are
real and are kept.**

1. **Bug in my script, not the app:** `A: golden eval unchanged` failed because the script asked `/v1/admin/eval.txt` for
   `Accept: application/json`; that endpoint only serves text, so it answered 406. A manual request returned 200 with the table.
   Fixed in the script, re-checked in run 2.
2. **Bug in the app (the important one): S1 returned 500 for most requests under a lock stall.** The default settings, lock held:
   statuses were a mix of 500 and 503, and the log shows `UncategorizedSQLException ... SQL state [55P03] ... canceling statement due
   to lock timeout`. Postgres did its job at 3 s; my handler did not recognise the exception. Cause: the wrong-translator test
   above. The unit tests (228) were green and would have stayed green.
   **Fix:** `ApiExceptionHandler` now answers an `UncategorizedSQLException` with SQLSTATE 55P03 as 503 + `Retry-After: 5` (any
   other uncategorised SQL error stays a 500, so real bugs are not hidden), and the streaming path in `ChatController` ends such a
   request with the same "busy" `error` event. New test `DatabaseLimitErrorsTest` runs the failure through a real `JdbcTemplate` and
   the real handler for 57014, 55P03, 08006, 08003 and 53300 (503) and XX000 (500); the old wrong-translator test was removed. Suite
   after the fix: **233 tests, 0 failures.**

**Run 2 (`run2.txt`, `results.json`, `logs/`), on the fixed build: 30 passed, 0 failed.**

| Check | Result |
|---|---|
| Fresh database boots, runs the modified `schema.sql`, indexes all 9 documents | 70 chunks = dev database's 70; no ingestion error (so `replaceDocument` with `SET LOCAL` works inside its transaction) |
| Normal question | 200 in 0.08 s |
| Golden eval (S5) | **89/106, 0 unexpected failures**, same as CI |
| Control: a 6 s statement (statement-level trigger on `messages`) under a plain 5 s limit | cancelled at 5.0 s (`canceling statement due to statement timeout`), so the trigger really would have been killed |
| Erase a conversation / run the retention purge with the same 6 s statement | both 200 (6.2 s / 7.2 s), 0 rows left: the 120 s `SET LOCAL` works and is not leaking to other work |
| **S1** default settings, lock held, 12 concurrent `/v1/chat/sync` | all 503 + `Retry-After: 5`, 3.0 s median, 6.0 s max; stream ends with an `error` event at 3.04 s; no query left waiting in Postgres; after release 12 of 12 give 200 |
| **S2** only `statement_timeout=2000` | all 503 + `Retry-After: 5`, 2.2 s median, 4.2 s max; `error` event at 2.17 s; clean; recovered |
| **S0 control** all limits off (what the service did before) | no answer within 25 s for any request (client gave up); recovered after release |
| **S3** deadline only (4 s), database limits off | all 503 + `Retry-After: 5`, 4.0 s median; `error` event at 4.01 s; recovered at once |

* The 6.0 s and 4.2 s maxima are the two requests beyond the pool: the pool size is not set in `application.yml`, so it is HikariCP's
  default of 10, and the 12th and 11th requests wait for a connection until the first ones fail, then spend their own limit. This is my
  reading of the numbers (3 + 3 and 2.1 + 2.1), not something I measured separately.
* **S3 finding (not a pass/fail item): the deadline frees the caller, not the server.** After the 12 callers had been answered,
  11 queries were still waiting in Postgres (`active / Lock: relation`), and they ended by themselves once the lock was released.
  With the database limits on (S1, S2) none were left waiting. So the deadline is a backstop; the server-side limits are what clean
  up. Both are needed, which is the design.
* **S7 finding (real, not fixed):** `ALTER TABLE sessions ADD COLUMN IF NOT EXISTS ...` in `schema.sql` **does** wait for an
  exclusive lock even when the column already exists (it failed after 2.7 s in run 1 and 3.0 s in run 2 with `lock_timeout=1s` while
  another session held a read lock on `sessions`). Every pod start runs it. On a busy database a starting pod can therefore queue
  behind a long reader, and while it waits, new readers queue behind it. Today `schema.sql` allows itself 120 s for it. A proper fix
  is a migration tool or checking `information_schema` first; that is a separate change and needs a decision, so it is only
  recorded here.
* The first suspicion about S7 in the pre-registered table below turned out to be right.

## Review of PR 13 (Sourcery, 10 findings, 2026-12-21)

I read each against the code instead of merging past it. Fixed three, documented the rest with the reason.

| Finding | Verdict | What I did |
|---|---|---|
| `socketTimeout` 60 s is below the 120 s batch allowance, so the driver cuts batch work off first | **Right, and a mistake of mine**: I wrote "batch work gets 120 s" and only tested 6 s statements | `socketTimeout` is now 130 s (must exceed the longest limit Postgres is told to enforce); `TimeoutConfigTest` asserts it against `MaintenanceTimeouts.STATEMENT_MILLIS` (fails when set back to 60: checked). **Live A/B, one 65 s statement:** with 60 the erase failed (`SocketTimeoutException: Read timed out`, SQLSTATE 08006; `run3_control_socket60.txt`); with 130 it finished, 200 after 65.1 s, 0 rows left (`run4_socket130.txt`) |
| A deadline-cancelled Claude call counts against the circuit breaker | **Right, narrow** (the interrupt has to land during the Claude call, i.e. after 15 s or more spent elsewhere) | `ResilientLlmClient` rethrows without recording a failure or building a fallback answer when the thread was interrupted or the failure was caused by an interrupt. Two new tests; both fail with the fix removed (checked) |
| `lock_timeout == statement_timeout` would pass the ordering test | Right (`isLessThanOrEqualTo`) | Strict `isLessThan` |
| Timed-out turn can still be stored (the deadline lands after the last `checkNotCancelled`) | **Right, small window, not fixed.** A caller can see 503 and a retry then appends the question again. A fix means one atomic save that a cancelled worker cannot commit, a larger change | Recorded under "Known limits" |
| Erase removes the live session before the database delete, so a lock-timeout failure leaves session gone, rows still there | Real but harmless in effect: the call fails with 503, is idempotent, and a retry finishes the job; removing the session first also keeps a concurrent request from re-saving a conversation while its rows are deleted (my reading of the order in `AdminController`; not tested) | No change |
| `schema.sql` `ALTER TABLE ... IF NOT EXISTS` takes an exclusive lock on every start | Already found (S7) and recorded; fix = a migration tool, a separate decision | No change |
| Deadline not greater than the Claude timeout only warns | Intended: a startup warning, tested in `TimeoutWiringTest`; 0 means "off" and must stay legal | No change |
| `session.setContext` runs before the cancellation check, so a timed-out request leaves its profile context | True, harmless: it is the context the client sent, and a retry sends it again | No change |
| Two "subprocess without a static string" warnings on `verify_timeouts.py` | False positives: argument lists (no shell) built from constants and the script's own fixed paths, a developer-run script | No change |

## Not run

* **S6 as a separate psql check** (`schema.sql` through `psql` with `PGOPTIONS`, then `SHOW statement_timeout` in the same session)
  was not written. The indirect evidence is S1/S2: 12 requests over 10 pooled connections, the pool's connections (including
  whichever one ran `schema.sql`) all enforced the 3 s / 2 s limit; none kept the 120 s one.
* **The k3d cluster:** still runs the previous build. Deploying needs `scripts/deploy-k3d.sh` with an explicit
  `--context k3d-platform`, and the VM is shared with other clusters. Not done, not asked.
* **The 39 s stall of `eval/load-test-2026-12-20/` was not re-measured.** The live run reproduces the cause (a lock) on a quiet
  machine instead of the cause there (a saturated VM); it shows the limits fire, not what a saturated VM does to the numbers.
* **JDK 21** (CI) is not run locally; the socket-interrupt behaviour was confirmed on JDK 27 only. CI is the second check.
* Claude mode (`app.llm.provider=claude`): none of this ran with real Claude calls.

## Scenarios as written BEFORE running (kept so the result cannot be fitted to them)

Planned scenarios, written before running, so the result cannot be fitted to them. The stall is a second `psql` session holding
`LOCK TABLE chunks IN ACCESS EXCLUSIVE MODE` inside an open transaction while a request arrives:

| # | Setup | Expected |
|---|---|---|
| S0 | Control: no database limits, no deadline (`options` blank, deadline 0) | The request hangs until the lock is released (recorded as "no answer in 20 s") |
| S1 | Default settings, lock held | 503 + `Retry-After: 5` in about 3 s (lock timeout) |
| S2 | Only `statement_timeout=2000`, lock held | 503 in about 2 s |
| S3 | Database limits blank, deadline 4 s, lock held | 503 in about 4 s; pool usable straight after the lock is released |
| S4 | Same as S3 on `POST /v1/chat` | An `error` event within about 4 s |
| S5 | Normal request, no lock | 200, answer unchanged, golden eval still 89/106 with 0 unexpected |
| S6 | `schema.sql` run through `psql` with `PGOPTIONS="-c statement_timeout=5000"`, then `SHOW statement_timeout` in the same session | `5s` (the RESET restored the pool's limit) |
| S7 | `ALTER TABLE sessions ADD COLUMN IF NOT EXISTS subject TEXT` with another session holding a read lock on `sessions` and `lock_timeout=1s` | Unknown: if it fails, every pod start queues an exclusive lock request, which is a hazard for rolling updates on a busy database. I have NOT verified this; it is a suspicion, not a finding |

## Known limits

* A request can still save its turn if the deadline lands just after the last cancellation check: the caller gets a 503 and a retry
  appends the question again. Closing it needs one atomic save that a cancelled worker cannot commit.
* Interrupting cannot stop work that only computes (the embedding model); it finishes in the background and its result is dropped.
* The streaming endpoint cannot return a 503 status (the response is already 200 by then); it ends with an `error` event.
* `/v1/feedback` has no request deadline of its own; the database limits bound it (about 3 s to get a connection plus 5 s).
* The worker runs on another thread than the request handler, so thread-locals set by a filter are not visible to it. Nothing in
  `ChatService` uses any today.
* The deadline is per request, not per pod: it does not reduce load, it only bounds how long one caller waits.
