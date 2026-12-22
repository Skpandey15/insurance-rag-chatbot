# Redeploy to the local cluster, 2026-12-22: request size limit (#28) and streams counted once (#29)

## What was deployed, and one deviation

`main` at `7a3e9cb` (which has #28) **merged locally with the branch of #29**, built from a clean copy with only the relevance model, so the optional name
model is not in the image. #29 had **not merged yet**: its "Container image" check failed twice because Maven Central answered the image build's dependency
downloads with HTTP 429. Its "Unit tests" and "Golden eval gate" checks had passed, and the full suite passed locally on the exact code deployed (503
tests, 0 failures, 15 skipped: the real-model name tests, as that model is deliberately absent). The only difference between this image and `main` is
the content of #29. (#29 merged at 05:03 UTC as `d45d294`, so `main` then matched what was running. Deploys to this cluster became automatic the same
day with #30, and `deploy-k3d.sh` now refuses to run on it.)

`KUBE_CONTEXT=k3d-platform SKIP_TESTS=1 ./scripts/deploy-k3d.sh`: 32 seconds. The database was not changed by the deploy (9 documents, 70 chunks).

## Checks

| Check | Before | After |
|---|---|---|
| `check_fixes_in_cluster.py`: 200,000-character question, declared and chunked | HTTP 200 | HTTP 413 |
| same: streamed questions one pod answers out of an allowance of 10 | 5 | 10, then a clean 429 |
| `verify_cluster.py` (24 checks, golden eval included) | 24/24 | 24/24 |
| ERROR lines in the new pods' logs | | 0 |

After: 7/7 (`check_fixes_after.txt`, `check_fixes_before.txt`, `verify_cluster.txt`). The cut-off stream seen with a burst of 3 did not happen at the
cluster's 10, before or after: only the halved allowance did.

## Rolling updates could drop a request (found here, not caused by these changes)

- During the deploy (`rollout_probe.txt`, one request at a time): 12 answered and stored, **1 hung for 30 s with no answer**. It was sent about a second
  after the first old pod was told to stop. Nothing was stored for it. Because that probe waits for each answer, nothing else was sent for those 30 s.
- Three restarts of the same image with a probe that does not wait (`concurrent_probe.py`, `rollout_repeat.txt`): 91 of 92 answered 200, **1 got 502 at
  once**, sent the same second an old pod was told to stop.

So 2 failed requests over 4 rollouts. The likely cause (not proven; the gateway has no access log) is that the gateway still sends requests to a pod for a
moment after it has been told to stop: `k8s/app.yaml` has no `preStop` pause. The last redeploy's 46/46 was one probe over one rollout. A short `preStop`
sleep is the usual fix. It matters more once deploys are automatic, since every merge then causes a rollout.

**Fix, in the same pull request as these notes:** a 5-second `preStop` sleep and `terminationGracePeriodSeconds: 35`. It was not yet measured when
that pull request was committed, because it only reaches the cluster by merging. The result is below.

## Measured after the merge

`measure_rollouts.py 6`, six restarts under load, run before the merge and again after the pipeline had deployed `637448a` by itself (about 11 minutes
from merge to cluster; no deploy command was run).

| | page requests that failed | questions that failed |
|---|---|---|
| without the pause (`rollouts_before.txt`) | 73 of 2,343 | 4 of 97 |
| with the pause (`rollouts_after.txt`) | **0 of 2,244** | **0 of 93** |

Without it, failures (504 after 30 s, or an immediate 502) came in a burst at all 12 pod stops. The earlier "2 failed requests over 4 rollouts" badly
understated the problem: that probe sent too few requests to see it.

Limits: one laptop, search mode, light load, six restarts; the 5 s was not tuned; a request running longer than about 30 s could still be cut when its
pod stops (relevant once Claude is switched on).

## Not covered

Name redaction and caller authentication are off. Search mode, no Claude calls. No load test. The image tag `rag-chatbot:local` was overwritten, so
`kubectl rollout undo` would not bring back the previous code.
