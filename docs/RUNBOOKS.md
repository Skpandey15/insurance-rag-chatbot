# Runbooks

What to do when something is wrong with the chatbot in the local k3d cluster. `<ctx>` is the cluster's context
(`k3d-platform`); always name it, so that nothing lands on another cluster.

## First look (any problem)

```bash
kubectl --context <ctx> -n rag-chatbot get pods
kubectl --context <ctx> -n rag-chatbot logs deploy/rag-chatbot -c app --since=15m | grep -E ' (ERROR|WARN) '
./scripts/admin.sh <ctx> GET /v1/admin/stats
```

- A customer quotes a reference code: it is the request id on every log line of that request
  (`kubectl ... logs -l app=rag-chatbot -c app --tail=-1 | grep <code>`).
- A pod stuck in `Init`: `logs <pod> -c wait-for-postgres` (database not reachable) or `-c migrate` (schema or database user).
- Dashboard: <http://grafana.demo.localhost:18081>.

## The kill switch

```bash
./scripts/admin.sh <ctx> PUT /v1/admin/mode '{"mode":"search_only"}'    # no model calls; answers are the passages
./scripts/admin.sh <ctx> PUT /v1/admin/mode '{"mode":"handoff_only"}'   # no answers; everyone is sent to a representative
./scripts/admin.sh <ctx> PUT /v1/admin/mode '{"mode":"normal"}'
```

Every pod follows within 5 s; it survives restarts; no deploy is involved. An alert fires if it is left on.

## Wrong answers are reported

1. If customers could be misled, switch to `handoff_only`.
2. Get the reference code or the question, and find the request in the log. The turn is in the database for the retention period.
3. A wrong or out-of-date **document**: fix it under `data/docs/` in a pull request. Merging it deploys it, and the changed
   document is indexed again at start-up.
4. A right document but a wrong choice of passage or a wrong refusal: add the question to the golden set, then fix.
5. Ask the same question, then switch back to `normal`.

## Claude is failing, slow or too expensive

Failing or slow needs no action at first: after repeated failures the breaker sends requests to search mode by itself, and a
spent daily token budget does the same (`ClaudeBreakerOpen`, `ClaudeTokenBudgetNearlySpent`). If it keeps going wrong, or the
bill is the problem, switch to `search_only`. The hard limit on money is the spending limit in the Claude Console.

## The app is down or erroring (`ChatbotDown`, `ChatbotServerErrors`, `ChatbotLoggingErrors`)

1. First look, above. `GET /readyz` through `admin.sh` says whether the database is the problem.
2. Did it start right after a merge? Roll back (README, "Roll back"). The previous release runs on the newer database
   (migrations only add; checked in `eval/backup-2026-12-22/`). Going back past release #44 needs the namespace standard
   lowered first, or the database will not start (same README section).
3. Otherwise the pods restart themselves on a failed liveness probe; read the log of the previous one with `logs <pod> --previous`.

## The app refuses requests as busy (`ChatbotRefusingAsBusy`, `ChatbotSlowAnswers`, `ChatbotWaitingForDatabase`)

The limit is on purpose (README, "Limits and error responses"). Look at the dashboard for what is slow: the database pool,
CPU, or Claude. Do not raise `max-concurrent-chats` without raising the database pool with it.

## The database is damaged or a migration went wrong

```bash
./scripts/admin.sh <ctx> PUT /v1/admin/mode '{"mode":"handoff_only"}'
./scripts/restore-backup.sh <ctx>                # newest backup, into ragchat_restored; the live one is untouched
# look at what it restored, then:
./scripts/switch-to-restored.sh <ctx>            # keeps the old database under another name
kubectl --context <ctx> -n rag-chatbot rollout restart deploy/rag-chatbot    # re-runs migrate (grants) and indexing
./scripts/admin.sh <ctx> PUT /v1/admin/mode '{"mode":"normal"}'
```

The restored database has the mode that was in force when it was backed up, so set the mode again after switching. Chat history
is not in backups. If the machine or its disk is lost, so are the backups: the database is then rebuilt empty and the documents
are indexed again from the image.

## No verified backup (`ChatbotBackupOverdue`)

```bash
kubectl --context <ctx> -n rag-chatbot get cronjob,jobs
kubectl --context <ctx> -n rag-chatbot create job backup-now --from=cronjob/postgres-backup
kubectl --context <ctx> -n rag-chatbot logs job/backup-now -f
```

## A customer asks for their data to be erased

`./scripts/admin.sh <ctx> DELETE /v1/admin/conversations/<id>`, or for a signed-in caller
`POST /v1/admin/owners/erase '{"sub":"..."}'`. Backups hold no conversations.

## Rotating secrets

Change the value in the Secret, then `rollout restart`: `admin-token` (app), `db-app-password` (app; the start-up container sets
it in the database), `metrics-token` (app and Prometheus). `db-password` (the owner) also has to be changed inside Postgres with
`ALTER ROLE rag PASSWORD ...` before the Secret.

## What these runbooks cannot do

Nobody is paged: alerts are mail, and only once `scripts/set-alert-email.sh` has been run. There are no traces, logs die with
their pod, and there is one node.
