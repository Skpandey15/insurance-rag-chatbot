# `/readyz` said "ready" with one document of nine indexed (2026-12-20)

## How it was found

CI failed on commit `e2eb7e4` (the gateway rate limit). That commit changed no Java code, and the unit-test job was green. The
golden-eval job failed: **81/106 passed, 8 unexpected failures**, where every other run of the same code gave **89/106, 0**.
I first suspected the runner's CPU (the embedding model could give slightly different numbers on different hardware). The
per-question rows said otherwise: the failures were the home, renters and policy-change questions, with similarity 0.40 where the
good run had 0.70 and the expected document missing from the results altogether. Those are the last four of the nine documents
in load order (`auto-ca`, `auto-tx`, `claims`, `discounts`, `glossary`, `home-ca`, `home-tx`, `policy-changes`, `renters`): the
eval had run against an index that was still being built.

## The cause

`HealthController.ready()` returned 200 as soon as `activeChunks > 0`. The application stores documents one at a time from an
`ApplicationRunner`, which runs after the web server is already accepting requests, so the first stored document made the count
positive. CI polls `/readyz` every 3 s and then runs the eval, so a poll that landed mid-indexing started the eval on a partial
index. Its Javadoc even claimed the opposite ("so traffic is not sent to a pod that is still ingesting on startup").

This was a service defect, not only a CI flake: a pod starting on an empty or changed index, or a second replica that found the
first one indexing (it skipped and carried on), took traffic while some documents were missing. A question the corpus can answer
got "I don't have that".

## The fix

* `ingest/IndexReadiness`: a flag, set when this instance's own startup indexing pass has run.
* `IngestRunner`: runs the pass; **if another replica holds the indexing lock it waits and tries again** (its own pass then finds
  everything unchanged and is quick) instead of giving up. With `app.ingest-on-startup=false` it is ready at once, as before.
* `HealthController.ready()`: 200 only when that flag is set **and** something is indexed. A database outage still says
  "database unavailable", otherwise "indexing".
* `IngestionService.tryIngest` says plainly whether the call did the work (empty = another instance holds the lock).

A pass that ran but could not index one document (an error, logged) still counts as done: that pod serves what it has rather
than never becoming ready. That is a choice, not a proof that it is right.

## Checks

* 9 new unit tests (`IngestRunnerTest` 5, `HealthControllerTest` 4); full suite **207 pass**. Mutation checks, each caught:
  readiness back to "something is indexed" = 1 test fails; runner waits once instead of until it has had its turn = 1 fails;
  runner never marks done = 2 fail. (My first version of the second mutation did not compile and so "survived"; I noticed
  because it reported all tests passing, redid it as a valid change, and it was caught.)
* `verify_readiness.py` replays the CI sequence on an empty scratch database, polling every 10 ms (harsher than CI's 3 s), reading
  the document count at the first 200, then running the eval at once. `verify_readiness_run1.txt`, **7/7**:

| | Documents at first "ready" | Eval run at that moment |
|---|---|---|
| Build before the fix (control) | **1 of 9** | 79/106, **10 unexpected failures** (CI saw 81/106 and 8) |
| Fixed build, 3 starts | 9 of 9, 70 of 70 chunks, every time | 89/106, 0 unexpected, every time |
| Fixed build, two replicas started together | both 9 of 9; the one that found the other indexing logged it and answered 503 "indexing" in all 145 polls until done | not run |
| Fixed build, restart on a full database | 9 of 9, ready after 1.9 s | not run |

The control is a timing race and could have got lucky; it did not (one start was enough, so only one was run).

## What this says about earlier CI runs

The green runs are still valid evidence: a green run needs 89/106 and 0 unexpected, which a half-built index cannot produce. The
failure was the only run that showed the race. It means the earlier green runs were somewhat lucky about timing, and that a CI
failure of the eval job needs reading before it is blamed on the change.

## Not done

* Nothing reports *which* documents are indexed. `/v1/admin/stats` gives counts only.
* A document that fails to index is logged and the pod is still ready (see above); there is no alert.
* The CI workflow itself is unchanged: it was right to wait for `/readyz`; the endpoint was wrong.
