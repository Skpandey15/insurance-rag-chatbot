# Second redeploy of main to the cluster, 2026-12-21: with the overload limit (PR #18)

Built from the tip of PR #18 (51c7b8f) with `KUBE_CONTEXT=k3d-platform SKIP_TESTS=1 ./scripts/deploy-k3d.sh`; the PR merged as a4657f9
while it was building, and `git diff 51c7b8f main -- src data Dockerfile pom.xml scripts` is empty, so the image has the code main has.

## Cluster verification, unchanged script (`verify_cluster.txt`)

**24 of 24.** Golden eval in the cluster 89/106 with 0 unexpected failures; a pod killed mid-conversation lost no request (replacement
ready after 13 s); the ingress burst gave 10 answers then 429s with `Retry-After`; forged `X-Forwarded-For` bought nothing.
Pods Ready, 0 restarts, no ERROR or unexpected WARN at startup. `/v1/admin/stats` in the running app reports the gate
(limit 8, wait 1000 ms), a pool of 16 and `turnsNotStored` 0. (C11 passes here because the database holds 316 messages; it is still a
check about a database's size, not about the upgrade.)

## The admission limit in a real pod (two bursts, one pod, through `kubectl port-forward`, load generator on the Mac)

Python threads, each asking the next of four questions with no pause; admin counters read before and after.

| Callers x time | Answered | Refused | Answer p50 / p95 / max | Server counters |
|---|---|---|---|---|
| 48 x 15 s | 1,870 (all 200) | 0 | 387 / 486 ms | admitted +1,870, shed429 +0 |
| 256 x 20 s | 2,531 (127 a second) | 2,583 (**50.5 %**), body "The service is busy ... Your question was not processed and nothing was saved", `Retry-After: 1`, median 1.03 s | 1,040 / 1,145 / 1,241 ms | admitted +2,531, shed429 +2,583 |

- The server's counters equal what the callers counted, on both bursts. After the 256-caller burst: nothing in flight, nobody waiting
  for a connection (pool 16, idle 16), `turnsNotStored` 0, and the next request, 3 s later, answered 200.
- With 48 callers the 1 s queue absorbs everyone (8 slots, about 125 answers a second): nothing is refused. Shedding starts when the
  queue cannot drain inside the wait, as the laptop run predicted. 50.5 % is inside the 36 to 51 % range the laptop runs gave.

## What this does not show

- The pod's CPU (not sampled; the pod has no CPU limit, so it can use the VM's 4 CPUs), a burst through the ingress (the gateway's own
  limit of 30 a minute per client would answer first), two pods under load, Claude mode (8 slots is probably too low there), clients that
  honour `Retry-After`. The load generator shared the Mac with a port-forward hop in between; read the numbers as "the gate behaves in
  the pod", not as a capacity figure.
