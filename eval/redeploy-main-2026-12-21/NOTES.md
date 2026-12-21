# Redeploy of main to the k3d cluster, 2026-12-21 (after PRs #15, #16 and #17)

`KUBE_CONTEXT=k3d-platform SKIP_TESTS=1 ./scripts/deploy-k3d.sh` on `main` at 4b7bccf (tests had run in CI on that commit).
It was the first local build of the final Dockerfile (Maven retry loops, `apt-get upgrade`, `/usr/bin/pebble` removed).

## What the cluster showed

- Both app pods Ready, 0 restarts, no ERROR or unexpected WARN line at startup (only the expected "search mode" and "caller
  authentication is OFF" notices). The running image has no `/usr/bin/pebble`, the process runs as uid 10001 on Java 25.
- `eval/hardening-2026-12-20/verify_cluster.py`:
  - **Run 1** (`verify_cluster_run1_harness_flaw.txt`): **20 of 24**. C9a, C9b and C12 failed with "connection refused", and C11
    failed on its old row-count assumption (see below). The three admin failures were **a flaw in the script, not the app**: its admin
    port-forward (`deploy/rag-chatbot`) is bound to one pod, check C8 then deletes the first pod in the list, and after this fresh
    rollout they were the same pod, so every later admin call lost its connection. Earlier runs had passed only because the two
    happened to differ. Evidence: the pod list afterwards shows the first pod replaced, and the same checks pass once the forward
    is reopened.
  - **The script was changed** (this PR): it reopens the admin port-forward after C8 if it died. Nothing else in it changed.
  - **Run 2** (`verify_cluster_run2.txt`): **24 of 24**; golden eval in the cluster 89/106 with 0 unexpected failures, a pod killed in
    the middle of a conversation lost no request (replacement ready after 13 s), the gateway burst gave 10 answers then 429s.
  - **C11 passed this time only because the database had grown to 210 messages** from repeated test runs (it needs at least 186).
    It is still a check about the state of a database, not about the upgrade; it was not made more meaningful.

## Redaction in the cluster (new DOB and address patterns, merged in #15)

Sent through the ingress, then read back with `psql`:
- feedback comment `born on 03/04/1985, 9 Elm St Unit #4, Austin, TX 78701 - wrong` is stored as `born on [DOB], [ADDRESS] - wrong`;
- chat questions with a birthday and an `Apt #12` address are stored as `my birthday is on [DOB] and I live at [ADDRESS]. ...`
  (the table only has `content_redacted`); in the 4 minutes around the check no stored row containing "Oak" held the raw address.
- A query I wrote to count raw "1985" occurrences returned nothing because of an error in my query, so there is no count to quote.

## Two things I noticed, neither fixed

1. **A state named in the question wins over the profile** (`QuestionScope`, by design), and it reads the raw question, so
   `I live at ..., Austin, TX 78701. Is earthquake damage covered?` is searched as Texas, where the documents have no earthquake
   answer: **NO_ANSWER (0.489)**, five times out of five, while the same question with a Los Angeles, CA address gave ANSWER (0.629),
   the same as the literal `I live at [ADDRESS].` The redaction is not the cause. Whether an address line should change the state
   scope is a product decision.
2. **Chatty preambles can flip an answer to NO_ANSWER.** "Is earthquake damage covered?" answers (0.665); with "I live in a quiet
   town near a river and my neighbour has a dog." in front it does not (0.487); with "Hi there." it does (0.642); with
   `my birthday is on [DOB].` it does not (0.547). Four hand-picked cases, so not a measured rate. I did not tune anything for
   this (the holdout is spent, and tuning on four examples would be fitting to them).

## Not shown

The load test was not rerun in the cluster (the overload PR #18 has its own run, on the laptop); Claude mode; two pods under load.
