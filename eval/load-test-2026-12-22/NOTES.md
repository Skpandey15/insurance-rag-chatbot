# Overload fixes and the load test again, 2026-12-22

The first valid load test (`eval/load-test-2026-12-21/`) found two defects: overload showed up as 503 "Database unavailable" after
the CPU work was done (9.1 % of requests at 256 workers), and 57 turns were answered 200 but never stored, only a WARN in the log.
This change fixes both, and this folder is the same test run again.

> **Update, later on 2026-12-22: the shipped queue wait is now 1000 ms, not 250 ms.** The first version of this change shipped
> 250 ms because the brief said "short". Having the measured comparison (below), the owner chose **1000 ms**. Why: nothing is
> refused up to 64 simultaneous callers (p95 0.5 s there, half the old 1.06 s), and a burst of about 120 extra simultaneous
> requests is absorbed; the price is that **every answer at saturation has waited about a second** (256 workers: p50 about 1.04 s,
> p95 1.08 to 1.10 s, 36 to 51 % refused in two runs, instead of p95 0.35 s and 87 % refused with 250 ms). The two settings are one number apart
> (`APP_LIMITS_CHATQUEUEWAITMILLIS=250` gives the other); **the tables below keep both**, and the main run's table is the 250 ms
> one. See "Follow-up commit" for the other two changes of that update (a negative limit now fails the start; the chat page no
> longer offers feedback on an unstored answer) and for the one smoke level run on the final jar.

## What was changed, and how each number was decided

**1. Admission limit** (`ChatAdmission`, `ChatAdmissionInterceptor`, `ChatAdmissionConfig`; `app.limits.max-concurrent-chats`,
`chat-queue-wait-millis`, `chat-retry-after-seconds`).

- At most **8** chat requests are answered at once per pod. A ninth waits up to **1000 ms** (250 ms in the first version) for a slot (first come, first served) and
  is then answered **429 with `Retry-After: 1`** before its body is read: no retrieval, no embedding, no database connection.
  It applies to `POST /v1/chat` and `/v1/chat/sync` only. The chat page, `/healthz`, `/readyz`, `/v1/feedback` and `/v1/admin/**`
  are outside it (checked by tests, including odd spellings such as `/v1/%63hat/sync`, and live while the chat was saturated).
  It runs after the caller check and the per-client rate limit, so a request refused there never takes a slot.
- **Why 8.** From the 2026-12-21 run (a JVM that saw 4 CPUs): throughput stops growing at 4 answers in flight (124 answers/s at 4,
  127 at 8, 129 at 16), and the p95 grows with the number in flight (54 ms at 4, 107 ms at 8, 196 ms at 16, 1.06 s at 64). 8 is two
  per CPU: the same throughput as 4, some slack for database round trips, p95 about 0.1 s. It is an argument from one machine,
  **not a pod measurement**; the rule to carry over is "about two per CPU the pod really gets".
- **Why 1000 ms (the owner's choice between two measured settings), and what 250 ms would be.** The queue drains at about 127
  answers a second, so 1000 ms absorbs a burst of about 120 extra simultaneous requests without a refusal (250 ms: about 30), and
  an answered request has waited at most 1 s plus its own 0.1 s. Measured: with 1000 ms nothing is refused up to 64 workers (p95
  0.5 s), 0.9 % at 128, 50.5 % at 256 (p95 1.1 s); with 250 ms refusals start at about 30 workers (0.7 % at 32) and are 44 % at 64
  (p95 0.35 s at every level above 32). It is a policy choice about who is refused against how long an answered request may wait,
  not a measurement of a right answer (see "The queue wait" below). The wait must stay below the 3 s pool timeout and the 45 s
  request deadline; `AdmissionConfigTest` fails if it does not. `max-concurrent-chats` below 0 fails the start (see the follow-up).
- **Why a request-level slot, released in `afterCompletion`.** The slot must last until the response is finished, including a
  stream. Spring calls `preHandle` a second time when a stream is dispatched back to the container, so the permit is kept as a
  request attribute and the second call does not take another slot (a unit test with a limit of 1 fails without that; see the
  mutation list). A permit releases once, whatever happens (handler threw, client left).
- **Refusals do not flood the log.** One WARN line per 10 s with a count, plus counters in `/v1/admin/stats`
  (`admission.shed429`, `admitted`, `inFlight`, `waiting`).

**2. Connection pool: `maximum-pool-size: 16`** (it was the unset default, 10).

- A chat request holds one connection at a time (no transaction spans its statements), so what admitted chat work can hold is
  at most the admission limit: **8**. Indexing and the retention purge each hold a lock connection and a transaction connection
  (**2 + 2 = 4**), and `/readyz`, feedback and the admin endpoints need a few more (**4**): 8 + 4 + 4 = 16. A test
  (`AdmissionConfigTest`) fails if the pool is not at least limit + 8, so the two cannot drift apart again.
- **Measured:** the pool's peak use, sampled twice a second, was **8 of 16 at every level from 8 workers up, with 0 threads ever
  waiting for a connection** (7 to 8 is exactly the admission limit, which confirms the one-connection-at-a-time reading). The
  +8 for background work is **an argument, not a measurement**: no indexing or retention purge ran during the levels.
- Cost: every pod keeps 16 connections open; Postgres allows 100 by default, so about 5 pods before that needs revisiting.

**3. A turn that cannot be stored** (`ChatService`; `ChatResult.stored`).

Decision, with the trade-off. The two options were: (A) fail the request with 503 instead of returning an answer that cannot be
followed up, or (B) answer, and make the failure visible.

- *Against A:* the session row and the conversation-log rows are separate statements. If one succeeded and the other failed, a 503
  would mean "stored, and answered 503": the case `CommitGate` exists to prevent, because the retry finds the question in the
  history. A finished answer would be thrown away and paid for again (about 1 cent with Claude). The streaming endpoint has already
  sent the tokens and cannot take them back. And the window is narrow: a database that is down fails the request at its first
  read, before any work; only a failure between that read and the save gets here, and the admission limit now removes the
  overload cause (pool starvation).
- *Against B:* a client that ignores the new flag still does not know. What B costs is that the loss is reported, not prevented.
- **Chosen: B.** The answer is returned, `stored: false` is in the JSON (and in the streaming `final` event), the chat page shows
  "this answer could not be saved: if your next question refers to it, please repeat the details", the log line is **ERROR** and
  names the conversation and message ids, and `/v1/admin/stats` has `turnsNotStored`. Both writes are still attempted when the
  first fails. `CommitGate` / `RequestDeadline` are unchanged: the request has taken the commit switch before it saves, so a
  failed save is reported, never thrown, and the deadline can still not answer 503 for it (a test checks this).
- The 503 alternative was also tried as a mutation (M24): the tests that pin the chosen behaviour fail.

## How it was run, and what differs from 2026-12-21

Same script, same machine (M5 Pro, 15 cores), same Postgres (`postgres-0` in `k3d-platform` through a port-forward on 5433), same
57 golden questions, closed loop, 30 s per level, the jar on the Mac with `-Xmx921m -XX:ActiveProcessorCount=4`, search mode.
The Docker VM was idle (0.14 to 0.20 busy cores) before every level, every level has a calm start. Differences, in order of how
much they could matter:

- The Mac was a little busier than last time at the start: 1-minute load average 3.7 (2.7 last time), and the Python load
  generator shares the Mac's cores. Run-to-run spread on this machine is about +/- 15 % in answers per second (see the 32-worker
  and 256-worker lines of the old run: 151, 139, 129, 114 at neighbouring levels).
- **The jar for the main run was built from the commit before PR #15's review fixes were squash-merged**; `main` differs from it
  by two regular expressions in `PiiRedactor`. I rebuilt on the rebased branch and re-ran three levels (8, 256, stream 8):
  see "Confirmation" below. Same behaviour.
- `loadtest.py` changed **only additively** (the load is the same): it splits 200 / 429 / other, samples `/v1/admin/stats`
  twice a second for the peak of the connection pool and of the gate, counts answers whose turn was not stored, prints the
  gate's state after the run, and accepts `LOADTEST_APP_ARGS`.

## Result of the main run, queue wait 250 ms (the first shipped value; now the alternative)

The 1000 ms numbers for the levels from 32 workers up are in the supplementary table further down; levels up to 16 workers
never reach the limit, so the two settings behave the same there.

"answers/s" is 200 responses per second (the 2026-12-21 notes listed all requests, which included the 503s). p50/p95/max are of
the answered requests only. A closed-loop worker that is refused asks again at once; the harness does not honour `Retry-After`.

| Level | answers/s before → after | refused 429 (after) | other failures before → after | p50 ms | p95 ms | max ms | peak pool use (of 16) |
|---|---|---|---|---|---|---|---|
| sync 1 | 54.8 → 54.8 | 0 (0.0 %) | 0 → 0 | 20 → 20 | 29 → 29 | 54 → 72 | 1 |
| sync 2 | 87.2 → 86.5 | 0 (0.0 %) | 0 → 0 | 24 → 24 | 38 → 37 | 57 → 60 | 2 |
| sync 4 | 124.3 → 128.5 | 0 (0.0 %) | 0 → 0 | 33 → 32 | 54 → 52 | 114 → 127 | 4 |
| sync 8 | 127.5 → 136.9 | 0 (0.0 %) | 0 → 0 | 61 → 56 | 107 → 97 | 227 → 175 | 7 |
| sync 16 | 129.0 → 136.7 | 0 (0.0 %) | 0 → 0 | 118 → 115 | 196 → 165 | 335 → 244 | 7 |
| sync 32 | 151.2 → 128.6 | 28 (0.7 %) | 0 → 0 | 187 → 246 | 420 → 313 | 919 → 406 | 8 |
| sync 64 | 138.8 → 127.8 | 3012 (43.8 %) | 0 → 0 | 391 → 299 | 1056 → 348 | 2474 → 423 | 8 |
| sync 128 | 128.2 → 128.2 | 10475 (73.0 %) | 7 → 0 | 787 → 303 | 2463 → 348 | 5448 → 433 | 8 |
| **sync 256** | 114.1 → 126.9 | **25351 (86.8 %)** | **361 → 0** | 1555 → 306 | 4333 → 353 | 8902 → 449 | 8 |
| sse 8 | 102.8 → 115.8 | 0 (0.0 %) | 0 → 0 | 74 → 67 | 130 → 115 | 203 → 184 | 7 |
| sse 32 | 117.0 → 118.7 | 62 (1.7 %) | 0 → 0 | 237 → 265 | 549 → 326 | 1285 → 437 | 8 |

After the heaviest level (`results.json`): `/readyz` 200, 20 of 20 answers, p50 14 ms (baseline 20 ms at one worker); gate
`inFlight` 0 and pool `active` 0, `waitingForAConnection` 0 (nothing leaked); 16 idle connections; **0 full GCs**, 223 ms of GC in
total; **0 log lines with ERROR or an exception (425 before)**. The database holds **80,596 messages for 40,298 admitted requests
(exactly 2 each), and 19,937 conversations for 19,937 sessions**; last time 6 conversations had no session. 0 answers carried
`stored: false`.

### What improved

1. **Overload is now 429, not 503.** At 256 workers: 361 failures (9.1 %) → 0. The refusals are 429 and are decided before any
   work (JVM CPU at 256 workers is unchanged, 10.56 cores against 10.54, with 845 refusals a second). `Retry-After` and the body
   are checked live (below); the load generator does not record headers.
2. **The answers that are given stay fast under any load.** p95 of answers at 256 workers 4.3 s → 0.35 s, worst 8.9 s → 0.45 s
   with the 250 ms wait; with the shipped 1000 ms wait p95 is 1.10 s and worst 1.2 s (the answers have waited for their slot), still
   bounded where the old run was not.
3. **No turn is lost silently any more**, and the cause (a starved pool) is gone: peak pool use 8 of 16, nobody ever waited.
4. **The false "Database unavailable" is gone**: 0 such log lines (368 before).

### What did not improve, and what got worse

1. **Answers per second did not go up, and was not meant to.** The CPU is the limit and 8 answers in flight use it fully. At 256
   workers it was 114 → 127 (and 148 in the confirmation run); within the +/- 15 % spread of this machine, so the claim is "no
   loss", not "a gain".
2. **Refusals start earlier than before, and how much earlier is the queue wait.** Before, nothing was refused up to 64 workers
   (p95 1.06 s). With a 250 ms wait, refusals start at about 30 workers (0.7 % at 32) and are **44 % at 64 workers**. With the
   shipped 1000 ms nothing is refused up to 64 workers and 0.9 % at 128, but 50.5 % at 256. That is the price of bounding the wait.
3. **At 32 and 64 workers the answers per second were lower with the limit**: 151 → 129 and 139 → 128 (-15 % and -8 %), and the
   run with a 1000 ms wait got 145 and 143 at those levels. I did not establish whether that is noise or a cost of shedding (the
   refusals and the slot hand-overs run on the same few virtual-thread carrier threads as the answers). Not explained.
4. **p50 at 32 workers is worse** (187 → 246 ms): the time spent waiting at the front door.
5. **A refused request is not free for the caller.** It waits the configured time first (250 ms: mean latency of all requests at 256
   workers was 265 ms; with 1000 ms a refused caller waits a full second before being told to come back), then has to retry; `Retry-After` is a fixed 1 s with no jitter, so clients that all obey it retry together.
   Not measured with clients that do.
6. **In Claude mode this limit is probably too low and is not measured.** The slot is held for the whole request, including the
   wait for Claude (up to 30 s). With 8 slots, 8 slow Claude calls would make the ninth chat request 429 even though the CPU is
   idle, and `max-concurrent-llm-calls` (8, which degrades to search mode) can no longer be reached. Raise `max-concurrent-chats`
   before turning Claude on; I cannot say to what without a (paid) Claude-mode load test.

## The queue wait is a real trade-off, and the choice: 1000 ms (`results_wait1000ms.json`)

The same jar with `--app.limits.chat-queue-wait-millis=1000` (one setting changed), levels 32, 64, 128, 256 and stream 8, run
right after the others (the Mac's load average was higher at the start: 3.4 / 8.4 / 7.4 for 1, 5 and 15 minutes).

| Level | wait | answers/s | refused 429 | p50 / p95 / max ms of answers |
|---|---|---|---|---|
| sync 32 | before (no limit) | 151.2 | 0 (0.0 %) | 187 / 420 / 919 |
| sync 32 | 250 ms | 128.6 | 28 (0.7 %) | 246 / 313 / 406 |
| sync 32 | 1000 ms | 144.7 | 0 (0.0 %) | 220 / 270 / 346 |
| sync 64 | before (no limit) | 138.8 | 0 (0.0 %) | 391 / 1056 / 2474 |
| sync 64 | 250 ms | 127.8 | 3012 (43.8 %) | 299 / 348 / 423 |
| sync 64 | 1000 ms | 142.8 | 0 (0.0 %) | 448 / 513 / 588 |
| sync 128 | before (no limit) | 128.2 | 0 (0.0 %) + 7 x 503 | 787 / 2463 / 5448 |
| sync 128 | 250 ms | 128.2 | 10475 (73.0 %) | 303 / 348 / 433 |
| sync 128 | 1000 ms | 136.6 | 39 (0.9 %) | 921 / 1038 / 1144 |
| sync 256 | before (no limit) | 114.1 | 0 (0.0 %) + 361 x 503 | 1555 / 4333 / 8902 |
| sync 256 | 250 ms | 126.9 | 25351 (86.8 %) | 306 / 353 / 449 |
| sync 256 | 1000 ms | 122.1 | 3865 (50.5 %) | 1049 / 1100 / 1212 |
| sync 256 | 1000 ms, final jar (smoke run, see below) | 159.7 | 2743 (35.7 %) | 1037 / 1075 / 1157 |

A longer wait serves bursts (nothing refused up to 64 workers, p95 0.5 s there, half the old p95) at the price of every answer at
saturation having waited about a second. A shorter wait is a tighter promise on the answer time and refuses sooner. **Neither is
"right" without an agreed p95 at an agreed peak, which still does not exist.** The first version shipped 250 ms because the brief
said "short". **The owner then chose 1000 ms, which is what ships now** (default in `LimitsProperties` and `application.yml`,
pinned by `AdmissionConfigTest`). To go back: `APP_LIMITS_CHATQUEUEWAITMILLIS=250`. Two cautions about this table: the 1000 ms
rows are from a single supplementary run made right after the main one on a busier Mac (load average 3.4 / 8.4 / 7.4), not a
repeat of the whole test; and at 256 workers the 1000 ms setting still refuses half of the callers, after making them wait a
second, so "nothing refused up to 64" is the benefit, not "no refusals under overload".

## Confirmation on the exact PR code (`results_rebased_check.json`)

After rebasing onto `main` (the squash-merged #15, #16, #17), rebuilt and re-ran levels 8 and 256 and stream 8:

| Level | answers/s | 429 | other failures | p50 / p95 / max ms |
|---|---|---|---|---|
| sync 8 | 146.4 | 0 | 0 | 53 / 91 / 177 |
| sync 256 | 148.0 | 24848 (84.7 %) | 0 | 297 / 337 / 457 |
| sse 8 | 140.1 | 0 | 0 | 55 / 95 / 143 |

Afterwards: `/readyz` 200, 20 of 20 answers, gate `inFlight` 0, 0 log lines with ERROR, 0 unstored turns.

## Live checks the load test cannot show (`verify_live.py`, `verify_live_output.txt`)

Against the real jar and a scratch Postgres in the cluster pod, 19 of 19 checks pass. With a limit of 1: 12 callers got 9 answers
and 471 refusals and nothing else; every 429 carries `Retry-After: 2` (the configured value) and the message "The service is busy
answering other questions right now. Your question was not processed and nothing was saved; please try again in a moment." (it does
not say "database"); a refusal took a median 1.8 ms against 21.4 ms for an answer; the page, `/healthz`, `/readyz` and
`/v1/admin/stats` answered 200 every time while saturated; no slot leaked. With database triggers that make writes fail while
reads keep working: a failed session save and a failed log write each gave HTTP 200 with the answer, `stored: false` (in the
synchronous response and in the streaming `final` event), one ERROR line each, a counter that moved by exactly the failures, and
`stored: true` again once the cause was removed. The first run of this script had one failure, in the script's own SSE parser (the
server's final event did contain `"stored":false`); it is fixed and the output is from the second run.

## Tests, and what happens when each behaviour is broken on purpose

45 new tests (36 in the first commit, 9 in the follow-up; 290 before the first commit; 337 on the rebased tree, which also has the tests merged
with #15 to #17; **346 on the final tree, 0 failures, 0 skipped** with the model files present). `mutation_checks.py` breaks 24
behaviours one at a time and runs the new test classes; **all 24 were caught, none survived** (`mutation_checks_result.txt` lists
the failing tests for each): no real limit; the wait ignored; a permit released twice frees two slots; a log line per refusal;
`Retry-After: 0`; a slot never released; a stream taking a second slot; 429 turned into 503; no `Retry-After`; a message that blames
the database; GET taking a slot; limiting all of `/v1`; limiting only `/v1/chat/sync`; running before the caller checks; pool back to
10; pool size unset; limit raised without the pool; limit switched off in the shipped file; an unstored turn not flagged; not
counted; only a WARN (twice); one failed write skipping the other; a failed save turned into a thrown error. The concurrency tests
use real threads: 64 threads against 4 slots (the number inside never exceeds 4 and does reach 4), and 48 callers through a real
Spring MVC configuration (every response is 200 or 429, nothing else, no slot leaked). They passed 5 runs in a row. The 24 runs
were made while the working tree also had an unrelated edit to `loadtest.py`, which is why the first result file says "git status
clean: False"; the sources were verified equal to the commit afterwards, and the script now checks only the files it mutates.

## Follow-up commit (same day): wait 1000 ms, a negative limit refused, feedback on unstored answers

Three changes, made at the owner's request on top of the PR; nothing else was changed (the Claude-mode problem below stays
documented as the blocker for switching Claude on, and the gate is unchanged for it).

1. **`chat-queue-wait-millis` 250 → 1000** (`LimitsProperties` built-in default and `application.yml`). Reasons and both sets of
   numbers are in "The queue wait is a real trade-off". `AdmissionConfigTest.theWaitTheOwnerChoseIsTheWaitThatShips` pins the
   value, so changing it again is a deliberate edit of a test. The test literals `250` in `RateLimitInterceptorTest`,
   `CustomerAccessTest`, `InMemorySessionStoreTest` and `ChatAdmissionInterceptorTest` are arbitrary constructor arguments, not
   assumptions about the shipped value; they were left alone.
2. **A negative `app.limits.max-concurrent-chats` fails the start.** Before, `ChatAdmission` clamped it to 0, and 0 means "no
   limit", so a typo such as `-8` silently switched the protection off (a review finding). The check is in the `LimitsProperties`
   constructor, so it covers a value from a file, an environment variable or a command line. **0 keeps its meaning (no limit)**
   and is tested (200 permits held at once, none refused). Checked on the real jar: `negative_limit_startup.txt` shows
   `APPLICATION FAILED TO START ... Failed to bind properties under 'app.limits' ... app.limits.max-concurrent-chats is -1: use 0 to
   switch the chat admission limit off, or a positive number ...`, exit code 1, nothing listening. Only this one value is checked:
   a negative `chat-queue-wait-millis` is still clamped to 0 (a wait of zero, i.e. refuse at once), which was not asked for.
3. **The chat page** (`static/index.html`, `renderFinal`): an answer whose final event has `stored: false` gets the "could not be
   saved" badge as before and **no feedback buttons** (the message has no row to attach feedback to, and the server refuses it);
   the feedback call now keeps its response, says "Thanks" only if the response is OK, and otherwise shows "Could not save your
   feedback, please try again." with the buttons still there (a network error is handled the same way). Tested two ways:
   `ChatPageFeedbackTest` (4 static checks of the page source, in the build) and `page_feedback_check.js` (the page's own script
   run in node against a stub DOM, 11 checks; `page_feedback_check_output.txt` all pass; run against the page as it was before the
   fix, `page_feedback_check_before_fix.txt`, 7 of the checks fail, including a click handler that throws on a network error).
   A real browser was not used.

**Mutation checks of the follow-up** (`mutation_checks_followup.py`, `mutation_checks_followup_result.txt`): 9 behaviours broken
one at a time, **all 9 caught, none survived**: N01 negative limit accepted; N02 zero refused as well; N03 the error no longer
names the setting; N04 built-in default back to 250; N05 shipped value back to 250; N06 wait raised past the pool timeout; N07
feedback offered on an unstored answer; N08 thanks without checking the response; N09 failure not shown. (Cumulative with the
earlier 24: 33 mutations, none survived.)

**One level on the final jar** (`results_smoke_1000ms_final_jar.json`, `loadtest_console_smoke_1000ms_final_jar.txt`; the jar built
from the follow-up commit, started with no settings of its own: the 1000 ms came from `application.yml`, and the gate reports
`waitMillis: 1000`). Levels 256 only, plus the warm-up level that the script always runs:

| Level | answers/s | refused 429 | other failures | p50 / p95 / max ms | pool peak (active / waiting) | gate peak (in flight / queued) |
|---|---|---|---|---|---|---|
| sync 256 | 159.7 | 2743 (35.7 %) | 0 | 1037 / 1075 / 1157 | 8 / 0 | 8 / 248 |

After it: `/readyz` 200, 20 of 20 answers (p50 10 ms), gate `inFlight` 0 and `waiting` 0, pool `active` 0 and nobody waiting, `turnsNotStored`
0, 0 full GCs, 0 log lines with ERROR, messages 12,786 = 2 × 6,393 admitted, conversations = sessions (3,583). **What this adds and
what it does not:** the default binds (1000 ms) and the gate behaves as in the supplementary run. **It does not agree with that run on
the share refused**: 35.7 % against 50.5 %, because this run answered 160 requests a second and the supplementary one 122 (the latter
was made right after the main run, with the Mac's load average at 3.4 / 8.4 / 7.4 over 1, 5 and 15 minutes; this one started at
2.05 / 2.23 / 2.28; a difference in what else the Mac was doing is the likely cause, not proven). The queue holds
248 callers for about a second; the faster the CPU drains it, the fewer time out. So "36 to 51 %" is the honest range for 256
callers at 1000 ms on this laptop, and **the earlier statement that the machine's spread is about 15 % is too narrow** for this
measure: it is 31 % in answers per second between these two runs. Neither run is a pod measurement.

## Not measured, still weak

- **The pod's own CPU.** Everything ran on the Mac; ONNX Runtime sizes its threads from the Mac's 15 cores while the JVM was told it
  has 4. The limit of 8 and the pool of 16 are carried over by argument. The pod asks for 250m CPU and has no limit; unchanged.
- **Claude mode** (see above): the limit is probably too low there.
- **An open-loop arrival process**, and clients that honour `Retry-After` (with or without jitter).
- **More than one pod**, the 16 connections per pod against Postgres's 100, and the gateway limit in front (Traefik allows 30
  requests a minute per client, so a real client meets that before this one). The 429 was checked directly on the app, not through the ingress.
- **Indexing or the retention purge during a load** (the +8 in the pool is an argument).
- The slot belongs to the HTTP request. Work that cannot be interrupted (the embedding) may still be finishing for a request whose
  deadline already fired; the deadline fires after 45 s and is now rare, so this is bounded by one retrieval step per such request.
- ~~The chat page's feedback buttons still say "Thanks" when the server could not record the feedback.~~ Fixed in the follow-up
  commit below (not offered on an unstored answer; a failed call is reported).
- **Found, not fixed (not part of this task):** `RateLimitInterceptor` counts a streaming request **twice**, because Spring calls
  `preHandle` again when the stream is dispatched back to the container. Shown with a throwaway MockMvc test (burst 2: the first
  `POST /v1/chat` used both tokens, the second was refused). That halves the effective per-client allowance on the endpoint the page
  uses (about 15 a minute and a burst of 5, not 30 and 10) wherever the client is not exempt (everyone behind the ingress).
  `AuthInterceptor` is re-run on the same dispatch too (harmless unless a token expires mid-stream). The fix is the guard
  `ChatAdmissionInterceptor` already has.

## Files

`results.json`, `loadtest_console.txt` (the run), `results_wait1000ms.json`, `loadtest_console_wait1000ms.txt`,
`results_rebased_check.json`, `loadtest_console_rebased_check.txt`, `verify_live.py`, `verify_live_output.txt`,
`mutation_checks.py`, `mutation_checks_result.txt`, and from the follow-up: `mutation_checks_followup.py`,
`mutation_checks_followup_result.txt`, `negative_limit_startup.txt`, `page_feedback_check.js`, `page_feedback_check_output.txt`,
`page_feedback_check_before_fix.txt`, `results_smoke_1000ms_final_jar.json`, `loadtest_console_smoke_1000ms_final_jar.txt`. To repeat the load test:
`LOADTEST_K3D_CONTEXT=k3d-platform kubectl --context k3d-platform -n rag-chatbot port-forward pod/postgres-0 5433:5432`, the
database password from the cluster secret in `SPRING_DATASOURCE_PASSWORD`, then
`python3 -I eval/load-test-2026-12-20/loadtest.py --out eval/load-test-2026-12-22/results.json` (about 8 minutes, VM idle).
