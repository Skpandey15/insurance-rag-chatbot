# Redeploy of main to the local cluster, 2026-12-22: metrics, redaction cost fix, JWT, name redaction (off), Flyway

Main at `42a5be2` (PRs #21 to #26). The image was built from a **clean checkout** of that commit with only the relevance model copied in, so the
109 MB name model that sits in the developer's working folder is not in the image (`/app/models` holds only `xenova-ms-marco-minilm-l6-v2`). Before
building: the CI run for the merged commit on `main` was green and the full suite passed locally on it (485 tests, 0 failures, 1 skipped). That matters
here because #25 had been rebased before #26 merged, so no pull-request run had tested the two together.

`KUBE_CONTEXT=k3d-platform SKIP_TESTS=1 ./scripts/deploy-k3d.sh`: 99 seconds from start to "rolled out".

## The first Flyway start on a populated database

One new pod created `flyway_schema_history` with a baseline at version 0 and applied V1 (the old `schema.sql`) in 12 ms; the second found the schema up
to date. That one start logs six `WARN` lines ("already exists, skipping"): expected when V1 runs over tables that are already there, and later starts
run no migration.

| | documents | chunks | conversations | messages | feedback | sessions |
|---|---|---|---|---|---|---|
| before | 9 | 70 | 12,468 | 25,046 | 12 | 20 |
| after | 9 | 70 | 12,514 | 25,138 | 12 | 46 |

The growth is exactly the probe below (46 new conversations, 92 messages). Idle sessions expire by themselves, so the session count is not a
before/after comparison.

## Did a caller notice the rollout?

One client asked one question every 3 seconds through the ingress from 9 s before the deploy until 29 s after it (`rollout_probe.txt`):
**46 requests, 46 answered 200, every turn stored.** This includes the time when pods of the old image (schema by `schema.sql`) and of the new one
(Flyway) ran together. It is light traffic, a handful of requests in the overlap, not a load test.

## Checks on the new deployment

- `eval/hardening-2026-12-20/verify_cluster.py`, unchanged: **24/24** (`verify_cluster.txt`), golden eval inside the image 89/106 with 0 unexpected
  failures, one pod deleted with no failed request (replacement ready after 13 s), gateway limit still answers 10 then 429.
- `check_batch_in_cluster.py`: **11/11** (`check_batch_in_cluster.txt`): 85 metric names served with the admin token, refused without it, no actuator
  page, none of it reachable through the ingress, no name-redaction meters (switch off), migration history unchanged after a third pod started, no
  restarts, no ERROR lines.

## Not covered

Name redaction is off and was not exercised in the cluster. Caller authentication is off, so the new JWT code path did not run here (tested before
against a stand-in identity provider only). Search mode, no Claude calls. No load test. The image tag `rag-chatbot:local` was overwritten, so
`kubectl rollout undo` would not bring back the previous code.
