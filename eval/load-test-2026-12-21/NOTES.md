# Load test, 2026-12-21: the first valid run

`eval/load-test-2026-12-20/loadtest.py` (unchanged except that it can now use the cluster's Postgres, see below), run once, start
to finish, 8 minutes. Files: `loadtest_console.txt` (everything it printed), `results.json` (every number below).

## How it was run, and what is different from a pod

- The Docker VM was **idle**: 0.15 to 0.28 busy cores before every level, **every level has a calm start** (earlier attempts on
  2026-12-20 never did, because four other k3d clusters kept the VM at 4.4 to 5.5 busy cores of 4).
- The jar was built from the PR #15 branch (search mode, `app.llm.provider=extractive`, heap 921 MB, the pod's setting). It runs
  **on the Mac** (M5 Pro, 15 cores), not in a pod, and **the load generator (Python, up to 256 threads) runs on the same Mac**.
  The Mac's load average climbed from 4.5 to 21 during the run, i.e. the Mac itself was saturated from about 8 workers on, so the
  plateau below is partly the laptop's, not a property of the app on a pod.
- The scratch database `loadtest` lives in the cluster's `postgres-0` pod (the old `rag-pg` container no longer exists after the
  Docker wipe) and the JVM reaches it through `kubectl port-forward` on 5433. That adds a hop; the app's own round trip to it read
  2 to 3 ms before every level. `LOADTEST_K3D_CONTEXT=k3d-platform` selects this; the password comes from the cluster secret via
  the environment and is not in any file.
- 30 s per level, closed loop (each worker asks, waits for the answer, asks again, no think time), the 57 answerable golden
  questions in conversations of 1 to 4 turns.

## Result

| Level | req/s | p50 / p95 / p99 ms | max ms | 200 | errors (all 503) | JVM cores | RSS MB | calm start |
|---|---|---|---|---|---|---|---|---|
| sync 1 | 54.8 | 20 / 29 / 38 | 54 | 1642 | 0 (0.0 %) | 4.27 | 737 | yes |
| sync 2 | 87.2 | 24 / 38 / 48 | 57 | 2615 | 0 (0.0 %) | 7.01 | 511 | yes |
| sync 4 | 124.3 | 33 / 54 / 74 | 114 | 3730 | 0 (0.0 %) | 9.96 | 527 | yes |
| sync 8 | 127.5 | 61 / 107 / 135 | 227 | 3828 | 0 (0.0 %) | 10.69 | 505 | yes |
| sync 16 | 129.0 | 118 / 196 / 243 | 335 | 3877 | 0 (0.0 %) | 10.69 | 451 | yes |
| sync 32 | 151.2 | 187 / 420 / 565 | 919 | 4558 | 0 (0.0 %) | 11.43 | 454 | yes |
| sync 64 | 138.8 | 391 / 1056 / 1443 | 2474 | 4212 | 0 (0.0 %) | 10.97 | 424 | yes |
| sync 128 | 128.5 | 787 / 2463 / 3486 | 5448 | 3951 | 7 (0.2 %) | 10.82 | 458 | yes |
| sync 256 | 125.5 | 1555 / 4333 / 5886 | 8902 | 3607 | 361 (9.1 %) | 10.54 | 496 | yes |
| sse 8 | 102.8 | 74 / 130 / 164 | 203 | 3087 | 0 (0.0 %) | 10.42 | 520 | yes |
| sse 32 | 117.0 | 237 / 549 / 762 | 1285 | 3528 | 0 (0.0 %) | 10.87 | 505 | yes |

(workers = throughput x mean latency came out at 0.98 to 1.00 at every level, so the harness accounts for every request.
`sync` waits for the whole answer, `sse` streams it.)

After the heaviest level the service was healthy 5 s later: `/readyz` 200, 20 of 20 answers, p50 12 ms (20 ms at one worker).
Garbage collection: 119 pauses, **0 full collections**, 237 ms in total, longest 9 ms. The database held 80,063 messages when it
ended (the tool wrote them) and 10 idle connections.

## What it shows

1. **Throughput stops growing at about 125 to 150 answers a second from 4 workers on** (124 at 4, 127 at 8, 129 at 16, 151 at 32,
   139 at 64, 129 at 128, 126 at 256), with the JVM using 10 to 11 cores. About **84 ms of JVM CPU per answer** (10.7 cores / 127 per
   second), inside the 75 to 110 ms range of the earlier short runs. The CPU is the limit, as the README guessed. Which part of the
   84 ms (cross-encoder, embedding, retrieval) was not profiled.
2. **After that point only the waiting grows.** p95 is 54 ms at 4 workers, 196 ms at 16, 420 ms at 32, 1.06 s at 64, 2.5 s at 128
   and 4.3 s at 256; the worst single answer took 8.9 s. The 45 s request deadline never fired.
3. **No errors up to 64 workers.** 7 of 3,958 requests (0.2 %) failed at 128 workers and **361 of 3,968 (9.1 %) at 256**.
4. **The failure is the same every time and it is mislabelled.** All 368 failures are `CannotGetJdbcConnectionException`: the
   connection pool (HikariCP, size 10 because `application.yml` does not set one) could not give a connection within 3 s, and the
   caller got the 503 "Database unavailable". The database was fine (2 to 3 ms round trip, 1 active connection afterwards). The real
   cause is CPU saturation queueing at the pool. So the 503 is a crude, accidental form of load shedding, not a designed one.
5. **Two defects this exposes.** (a) The 503 body and the log line say the database is down when the service is overloaded, and
   there is no `Retry-After`, so a client or an alert would draw the wrong conclusion. The README target "overload shows up as 429s,
   not crashes" is therefore **not met**: it shows up as 503s, after the CPU work for the request was already done. (b) **57 turns
   were answered with 200 but not stored** (49 times "Could not save the conversation state", 8 times "Could not persist
   conversation log", same cause, only logged at WARN): the user got an answer, and a later "what about the second one?" in that
   conversation may have lost its context. This only happened past about 100 concurrent requests on this machine.

## What I would claim

- One search-mode answer costs about 84 ms of JVM CPU, so about 12 answers a second per core of JVM CPU. The pod asks for 250m
  and has no limit; at its request that would be about 3 answers a second, but there is **no agreed peak to size for**, so I did not change it.
- Up to 64 concurrent requests, nothing failed and p95 stayed at about 1 s on a laptop; past about 100 it sheds load through pool timeouts.
- The process does not leak or stall under overload: no full GC, memory flat (RSS 424 to 815 MB), service as fast as before 5 s later.

## What I would not claim

- Any capacity number for the cluster pod (different CPU, and the generator shared this Mac's cores).
- Anything about Claude mode (each real call costs money; the cluster has no key) or autoscaling.
- Anything about an arrival process that does not slow down when the server does (closed loop hides some of that queueing).
- That the two defects are fixed. They are recorded here; a fix (admission limit in front of the pool that answers `429` with
  `Retry-After` before any work is done, and a store that does not silently drop a turn) is a separate change.

## Update, 2026-12-22

Both defects are fixed (an admission limit that answers 429 with `Retry-After` before any work, an explicit pool of 16, and unstored
turns that are flagged, logged at ERROR and counted) and this same test was run again: see `eval/load-test-2026-12-22/NOTES.md`.
At 256 workers the 361 failures became 0 and 86.8 % of the requests were refused with 429.
