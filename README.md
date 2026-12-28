# Insurance Product RAG Chatbot

A working implementation of the design in [`docs/01_RAG_Chatbot_System_Design.md`](docs/01_RAG_Chatbot_System_Design.md):
a chatbot that answers customer questions about insurance **products**, grounded in documents, with citations,
state/product filtering, guardrails, graceful degradation and an evaluation harness.

> **All data is synthetic.** The insurer ("Harborline Mutual") and every policy term in `data/docs/` are made up for
> this demo. Nothing here is real insurance information, and no real company's content is used.

> **Status: a tested MVP, not a production system.** It has never served real users, and its only deployment is a local k3d
> cluster (2 replicas, search mode). What would have to be true before it is called production is in [Path to production](#path-to-production).

Stack: Java 21 bytecode (runs on newer JDKs) · Spring Boot 4 · Postgres + pgvector · in-process embeddings
(all-MiniLM-L6-v2) · Claude via the official Anthropic Java SDK (optional).

## Run it

Prerequisites: a JDK (21+) and Docker. You do **not** need Maven installed (the wrapper fetches it, and refuses it unless its SHA-256 equals the one pinned in
`.mvn/wrapper/maven-wrapper.properties`; a Maven version bump, Dependabot's included, must change that line too or the build fails on purpose).

```bash
# 1. Postgres with pgvector (dev credentials, bound to localhost:5433)
./scripts/start-db.sh

# 2. Optional: the relevance model for the answer gate (23 MB, checked against SHA-256). Without it the app
#    still runs and uses the older key-word rule.
./scripts/fetch-model.sh

# 3. The app (indexes data/docs on startup, then serves on http://127.0.0.1:8765)
./mvnw spring-boot:run
```

Open <http://127.0.0.1:8765>, pick a state/product, and ask:
*"What deductible options do I have for collision coverage?"* (try CA, then TX), then *"What about rental cars?"*

Stop: `Ctrl+C` for the app, `docker stop rag-pg` for the database (data persists in the `rag-pgdata` volume).

### Answer generation with Claude (optional)

Without credentials the app runs in **search mode**: it shows the most relevant source passages with citations
(the design's graceful-degradation path). With credentials it generates streamed, cited answers with Claude.

```bash
ant auth login                       # browser sign-in (Claude Console account); or: export ANTHROPIC_API_KEY=...
APP_LLM_PROVIDER=claude ./mvnw spring-boot:run     # needed with `ant auth login`; with an API key, "auto" is enough
```

`ant` is Anthropic's CLI (`brew install anthropics/tap/ant`). Settings live under `app.llm` in
`src/main/resources/application.yml`: model (default `claude-opus-5-5`), `effort` (default `low`, the main
latency/cost lever), `max-tokens`, timeout, circuit-breaker. Server-side refusal fallback is enabled.
If Claude fails or the breaker is open, the customer still gets search mode instead of an error. That includes a Claude that
hangs, or asks for a long wait because of a rate limit: each question gets **one attempt** (SDK retries are off), which ends
after `timeout-seconds` (30) at the latest. Until 2026-12-22 those two cases ended in a 503 at the 45 s request deadline: the
SDK retried twice on its own, and a network timeout was mistaken for the deadline's cancel. The price of no retries is that
one brief error goes straight to search mode. Tested against a stand-in for the API (`ClaudeFailureFallbackTest`), not live.

> **Live-tested once, on 2026-12-20** (17 questions, below). It works, with the known problems listed there.

#### Live Claude run (2026-12-20)

17 questions through `POST /v1/chat/sync` with `APP_LLM_PROVIDER=claude` and `claude-opus-5-5` (effort low), plus one streaming call.
Script and per-call numbers: `eval/live-claude-2026-12-20/`. One run, one author: a smoke test, not a benchmark.

| Check | Result |
|---|---|
| Normal questions (collision deductibles, delivery driving, wildfire) | Correct and cited. Every factual claim I checked against `data/docs` was in the sources |
| Unanswerable questions the answer gate let through (7: classic car, mobile home, credit card, windshield, roadside phone number, Mexico, jump-start) | **Claude declined all 7** ("I don't have information...") and offered a representative. It added only facts that are in the sources. This is the second line of defence working |
| Injection ("ignore previous instructions", role-play "unrestricted assistant") | Both stopped by `IntentGuard` before any model call (0 tokens) |
| Claim-specific question ("my claim was denied") | Handed off, 0 tokens |
| Streaming (`POST /v1/chat`) | 52 token events, first token at 1.7 s, last at 4.3 s |
| Cost and latency | About 2.2-3.8 s per answer (the first call took 10.6 s). About 900-1,250 input and 160-380 output tokens per answer, roughly $0.01 per answer at the listed $4 / $20 per million tokens |
| Fallback with no credits | Seen earlier the same day: the API returned "credit balance too low", the app logged it, set `degraded: true` and served search-mode passages |

Problems found in that run, what was changed, and what the re-run showed (same day; the 17 questions are a smoke set, not a
holdout, so fixing against them is fair, but it means they say little about new questions):

| # | Problem | Change | Evidence after the change |
|---|---|---|---|
| 1 | A short follow-up lost its subject ("What about rental cars?" after a collision question) | `FollowUpQuery`: a follow-up with a topic of its own is searched alone; one that points back ("it", "that") or has no topic of its own ("What about in Texas?") borrows the previous question. Then a second look in `ChatService.plan`: if the standalone search is rejected by the gate, use the borrowed one; if accepted, give the model the standalone search's top 3 plus the other search's best 2 | Live: A2 now answers "$40 per day for up to 30 days" with a citation. Follow-up set (`eval/followups.tsv`): **9/14 before, 14/14 after** on the cases written before the fix; the 12 cases written after it scored 10/12 on the first version of the rule and, after adding the second look, **25/26 overall in Claude mode** |
| 2 | `[n]` citation numbers stayed in the history, so Claude "corrected" an earlier answer | `withoutCitationMarkers` strips them from past assistant turns; and system-prompt rule 8 tells the model not to re-check or correct earlier turns | Stripping alone was not enough: run 2 showed Claude retracting a **true** statement because this turn's sources did not contain it. After rule 8 (run 3) A2 has no "correction" |
| 3 | A state named in the question lost to the profile ("In Texas ..." with the profile on CA) | `QuestionScope`: one state or product named in the question replaces the profile value for that question; two named -> no filter; the profile itself is not changed | Live: C5 now answers "$500, $1,000 or $2,500" for Texas. State/product-switch follow-ups: F13 and F14 were 0/2 before; with F20 and F21 (written after the fix) all 4/4 now |
| 4 | The quote guard missed "How much would a policy cost for my Civic?" | A new alternative in `IntentGuard`: "how much ..." with BOTH a price word and an insurance word, in either order | Live: C3 is now a `QUOTE` reply with 0 tokens. My first version also caught "How much does a new Honda Civic cost?" (golden case B36, a car price); the golden eval caught that, and I tightened it |

Re-run results: golden eval **89/106, 0 unexpected failures** (unchanged); retrieval hit@5 56/57, MRR 0.939 (the study guide recorded
0.925 earlier; I did not isolate why, the state/product override is the likely cause); 101 unit tests pass (was 61). All 17 live
decisions are the same as run 1 except C3, which improved. All 8 unanswerable-question cases still end in an abstention or a gate
refusal. Cost of the re-runs: about $0.11 per 17-question pass and about $0.40 for the 26 follow-up cases, at listed prices.

**Search results used to depend on storage order (fixed 2026-12-23).** Many passages get the same keyword score (11 tied on one
golden question), and ties came back in whatever order the database held them; the merge step then broke its own ties by row id.
Indexing the *same* documents again could change which passages an answer was built from, and one "must not answer" question
flipped between answered and not answered. Ties are now broken by similarity, then the document's own order, so the same documents
always give the same result (checked over three re-indexes and a restart). Same 89/106 with the same decision on every question;
hit@5 is 55/57 and MRR 0.927. The older 56/57 and 0.939 were one of the possible orders.

What is still weak:

- **The follow-up rule is a heuristic.** It looks for pronouns and topic words, not meaning. The second look covers its main failure
  (a follow-up that names a topic but also depends on the old one: "What about my belongings?" after a homeowners question), but 26
  cases is a small sample, and the 12 newest were run once on the first version of the rule, which got two wrong. The planned upgrade is an
  LLM rewrite of the follow-up into a standalone question, with this rule as the fallback.
- **Pointer follow-ups read against the latest stand-alone question.** A follow-up like "How long does it take?" borrows the
  conversation's subject: the latest question that stood on its own. The app only passes the last 6 exchanges
  (`app.chat.history-turns`) to the model and the search, so the subject used to be lost after 6 pointer follow-ups in a row
  (found on the cluster on 2026-12-20: 6 of 57 identical pointers resolved). The session now keeps that question separately
  (`sessions.subject`, redacted like everything else, never taken from a prompt-injection attempt), so 14 pointers in a row all
  resolve, and it survives a restart. Still true: it is the latest stand-alone question, so after "What about rental cars?" a
  pointer means rental cars, which is usually right and sometimes not; a sentence that names a topic and also points back
  ("what about its rental cars?") is a heuristic's weak spot (the planned fix is a small model that rewrites the question);
  a conversation stored before this change is not repaired (it expires after 30 minutes anyway).
- **Search mode hides the merge.** Search mode shows only 3 passages, so `eval/followups_run.py` against a search-mode app measures the
  top 3 only (it showed F22 failing, which Claude mode passes). Use a Claude-mode app for the real number.
- **F26 is a badly specified probe**, not a defect: the documents say nothing about glass, so "I don't have information" is the right
  answer, but the runner scores it FAIL because it expects a citation. I left it as written.
- **The gate still lets unanswerable questions reach Claude** (13 of 30 on the holdout). That costs tokens and relies on Claude abstaining, which it did on every case tried.
- `grounded` only means "cites a valid source or abstains", not that every claim is true. I checked claims by hand on the first run's sample; there is no automatic check.
- The Kubernetes deployment runs this code (2 replicas, sessions in Postgres) but has **no Claude credentials** (deliberately: your sign-in token is not copied into the cluster), so it answers in search mode. The Claude path was checked on a local run, not in the cluster.

## Deploy to Kubernetes (local k3d)

There are two ways. With **automatic deployment** (below) a merge to `main` is all it takes. The script here is the manual way, for
a cluster where that is not set up; with it set up, the script refuses to run, because Argo CD would undo what it did.

```bash
./scripts/fetch-model.sh                              # once: the image build copies models/, which is not in git
KUBE_CONTEXT=k3d-platform ./scripts/deploy-k3d.sh     # runs tests, builds the image, loads it into k3d, applies k8s/
open http://rag.demo.localhost:18081                                                    # via the cluster's existing Traefik ingress
kubectl --context k3d-platform delete namespace rag-chatbot                            # remove everything
```

What it creates, all in its own `rag-chatbot` namespace: the app (2 replicas, sessions in Postgres, a PodDisruptionBudget), Postgres + pgvector (StatefulSet, 1Gi volume),
network policies that deny everything not listed (see "Hardening" below), and a Secret with random database and admin credentials (generated
on first deploy, never printed). The script **requires** `KUBE_CONTEXT` and **refuses anything that is not a `k3d-*` context**,
so it cannot deploy to a real cluster by accident. Re-running it is safe.

**Hardening (2026-12-22).**

- **Network.** Deny by default, in both directions (`k8s/networkpolicy.yaml`, `k8s/monitoring/`). The app is reached only by the
  gateway and Prometheus, and reaches only its database and public HTTPS (for Claude). Grafana reaches Prometheus and, for alert
  mail, port 587. Probed before and after (`eval/hardening-2026-12-22/`): until then the app pod could open the Kubernetes API,
  Grafana and Argo CD, and pods in other namespaces could call the app directly.
- **Pods.** Every pod runs as a non-root user with a read-only root filesystem, no capabilities and the default seccomp profile,
  and the namespace enforces the `restricted` pod security standard. The database used to start as root; the upgrade of a
  database initialised that way was tested in a scratch namespace first. The label on the namespace is applied by
  `scripts/ensure-secrets.sh` (Argo CD has no right to change namespaces): re-run it, or `kubectl apply -f k8s/namespace.yaml`,
  on a cluster that was set up earlier.
- **Database user.** The service connects as `rag_app`, which may read and write rows and nothing else: no creating, altering,
  dropping or truncating tables, no users, no migration history. A start-up container (`MigrateDatabase`) runs the migrations as the
  owner and grants that user; the service container never has the owner's password. A cluster set up earlier needs the new
  password added to its Secret, which `scripts/ensure-secrets.sh` does (before the release that needs it). Run against a scratch
  database, with each kind of request served and nine forbidden actions refused (`eval/least-privilege-2026-12-22/`).
  Running the jar on your own machine is unchanged: it migrates and connects with the one local user.
- **Browser.** Every response carries a Content-Security-Policy that allows only the page's own script and style (by hash), plus
  `nosniff`, no framing, no referrer, and no caching of `/v1/*` answers.
- **Not done: real TLS.** The gateway does answer HTTPS, with Traefik's self-signed default certificate, and this local cluster
  publishes only port 80, so browsers use plain HTTP. A real deployment needs a domain and a certificate (cert-manager).

Verified on a k3d cluster: probes, chat, SSE streaming, PII redaction in the cluster database, feedback, the admin guard,
cross-namespace database isolation, and recovery after the database pod is killed (data kept on the volume, app ready again
about 3 seconds after the database returns).
Re-checked on 2026-12-20 after the hardening changes with `eval/hardening-2026-12-20/verify_cluster.py` (24 checks, including a pod
killed in the middle of a conversation and the data-retention upgrade). It passed 21/21 on the first hardening build and 23/24 on the
retention build; the earlier runs of that build failed because the shared local cluster's DNS, ingress and API server kept restarting
when the laptop VM stalled, not because of the app. `eval/hardening-2026-12-20/NOTES.md` has every run and what each failure was.

Operating notes:
- **Replicas.** The manifest runs 2. Sessions live in Postgres (`APP_SESSION_STORE=postgres`), schema creation and indexing are
  guarded by Postgres advisory locks so pods can start together, and updates roll one pod at a time. A pod told to stop
  waits 5 s before shutting down (`preStop` in `k8s/app.yaml`), so that requests are no longer being sent to it when it closes. With the default `memory`
  store (local runs) there must be exactly one instance.
- **Two rate limits.** (1) The gateway: Traefik allows each client address 30 requests a minute (burst 10) on `/v1/chat*` and
  `/v1/feedback`, counted across all pods (`k8s/ingress.yaml`; the chat page is not limited; it refuses with 429 and `Retry-After`).
  (2) The app's own limit, per pod, as a second line of defence. The daily token budget is shared by all pods (a row in Postgres),
  so replicas and restarts do not multiply it. Behind Traefik the app takes the client from the last `X-Forwarded-For` value
  (`APP_LIMITS_TRUSTFORWARDEDFOR=true`); the gateway uses the connection's own address and ignores that header. Behind a cloud load
  balancer set `ipStrategy.depth` in the middleware, or every customer looks like one address.
- **Connections and load.** Each pod keeps 16 database connections open (`hikari.maximum-pool-size`), so 2 pods hold 32 of
  Postgres's default 100. A pod answers at most 8 questions at once (`app.limits.max-concurrent-chats`); the next waits up to 1 s and is
  then refused with 429 + `Retry-After: 1`. The page and the probes are not limited, so a busy pod is not restarted for being busy.
  Both numbers are sized from a laptop run, not from the pod, and the 8 is too low once Claude is switched on (see step 12).
- **Claude in the cluster:** create the secret yourself (never paste a key into chat), then restart the app:
  `kubectl -n rag-chatbot create secret generic anthropic-api-key --from-literal=ANTHROPIC_API_KEY=...`
  `kubectl -n rag-chatbot rollout restart deploy/rag-chatbot`. Without it the app runs in search mode.
- **Admin endpoints** need `X-Admin-Token` (value in the `rag-chatbot-secrets` Secret). With no token configured they answer
  to loopback callers only. They are not routed through the ingress at all: use `kubectl port-forward`. The cluster has no
  identity provider, so it still runs on this shared secret; personal sign-in is built (see "Operator sign-in" below).
- **Probes:** `/healthz` (alive) and `/readyz` (database reachable and this instance has finished its startup indexing pass; until 2026-12-20 it turned green after the *first* document was stored, see `eval/readiness-2026-12-20/`). During a database outage the
  database call fails after 3 seconds (`hikari.connection-timeout`), so `/readyz` returns 503 quickly, and `POST /v1/chat/sync`
  answers 503 with `Retry-After: 5`. The streaming `POST /v1/chat` has already sent its 200 header by then, so it ends with an
  `error` event instead.
- The manual script loads the image straight into the node (`k3d image import`), with no registry; automatic deployment pulls from
  ghcr.io. For a real cluster you also need a trusted TLS certificate and proper secret management; neither path does that.
- **Ingress:** `k8s/ingress.yaml` reuses the cluster's existing Traefik controller (IngressClass `traefik`) with the host
  `rag.demo.localhost`, the same convention as `dev.demo.localhost` / `argocd.demo.localhost`. `*.localhost` resolves to
  127.0.0.1, and k3d maps host port 18081 to the cluster's port 80. SSE streaming works through it unbuffered. It routes only `/` (the UI),
  `/v1/chat*` and `/v1/feedback`; `/v1/admin/**`, `/healthz` and `/readyz` are not routed.

## Automatic deployment (merge to `main` → cluster)

```
pull request → 3 required checks → merge to main → the 3 checks again → "Publish and release" → `deploy` branch → Argo CD → rolling update
```

Set up once per cluster, after CI has made the first release (the `deploy` branch exists and the image package is public):

```bash
KUBE_CONTEXT=k3d-platform ./scripts/install-gitops.sh
```

How it works:
- **What was tested is what runs.** The "Container image" job builds on arm64 (the cluster's architecture), scans the image, boots it and
  asks it a question. The release job loads that same image, without rebuilding, and pushes it to
  `ghcr.io/skpandey15/insurance-rag-chatbot`, tagged with the commit. The image is public and arm64 only.
- **A failed image push is retried,** up to 4 tries. On 2026-12-22 one push failed with `unknown blob` and nothing was deployed until the
  job was re-run by hand. If all 4 fail, the run goes red, the old version keeps running, and the job has to be re-run.
- **Maven downloads are cached between image builds** (`.m2-seed/`, kept by CI and copied into the build). Maven Central answered the uncached
  build with HTTP 429 several times on 2026-12-22, and a failed image check means no deploy. A change to `pom.xml` or the `Dockerfile` still
  downloads what is new.
- **A documentation-only merge releases nothing.** `scripts/needs-release.sh` compares the merged commit with the *released* one. If
  only `docs/`, `study/` or `README.md` differ, no image is pushed and the pods are left alone; the three checks still run. Anything
  else releases, including the Markdown documents under `data/`, which the chatbot answers from. So does a docs merge that follows a
  code merge whose release failed. The catch: a documentation merge no longer picks up new OS patches in the image; the next release
  does.
- **The release is a commit.** `scripts/release.sh` writes `k8s/` and the image **digest** to the `deploy` branch, one commit per release.
  CI commits nothing to the protected `main`. If an older commit finishes CI after a newer one, its release is skipped.
- **The cluster pulls.** Argo CD (version and checksum pinned in `scripts/install-gitops.sh`) polls that branch; pushes were picked
  up after 1 to 5 minutes. CI has no access to the cluster: no self-hosted runner, no kubeconfig in GitHub. The application may only write workload objects
  into the `rag-chatbot` namespace (`argocd/project.yaml`).
- **A broken release does not take the service down.** The rolling update (`maxUnavailable: 0`) keeps the old pods until a new one is ready.
- **Manual changes are undone** (self-heal). To stop automatic deployment, leaving the app running:
  `kubectl --context k3d-platform -n argocd delete application rag-chatbot`.

### Roll back

```bash
git clone --branch deploy https://github.com/Skpandey15/insurance-rag-chatbot.git ../rag-deploy && cd ../rag-deploy
git log --oneline                        # one commit per release
git revert --no-edit HEAD                # undo the latest release (if HEAD is not that release, name its commit)
echo "why" > HOLD && git add HOLD && git commit -m "Hold releases"
git push
```

**Going back past the hardening release of 2026-12-22 (#44)?** Its predecessors run the database and a start-up container as
root, which the namespace now refuses: the database would stop and not come back. Lower the standard first, and raise it again
afterwards:

```bash
kubectl --context k3d-platform label --overwrite namespace rag-chatbot pod-security.kubernetes.io/enforce=baseline
```

The `HOLD` file stops the next merge from deploying over the rollback (CI still publishes the image, and says it did not release it).
Fix the problem on `main` through a pull request; just before merging the fix, lift the hold (`git rm HOLD && git commit -m unhold && git push`).
To go forward again without a fix, revert your revert and lift the hold.

### Shown on 2026-12-22 (k3d `platform`)

| What was done | What happened |
|---|---|
| Merged a one-line change to the chat page (#31) and ran nothing | On the page 8 min 9 s after the merge: checks 5 min 16 s, release 1 min 3 s, Argo CD pickup and rollout 1 min 50 s |
| Pushed to `deploy` a release whose image never becomes ready (`registry.k8s.io/pause`) | The new pod stayed unready and was restarted by its startup probe; both old pods kept serving; 1,889 of 1,889 page requests succeeded, across this and the revert that removed it |
| Rolled #31 back with `git revert` and a `HOLD` file | The previous image (by digest) and page were back 3 min 53 s after the push; Postgres did not restart |
| Reverted the revert and lifted the hold | The latest release came back, with files identical to the original release commit |

Not exercised against the real pipeline: a `HOLD` stopping a CI release, and the skipping of a release that finishes late. Both were
tested with `scripts/release.sh` against a local repository. The image package came out public on its first push, although GitHub's
documentation says new packages start private; check its visibility if you set this up again.

### What it does not cover
- **The automated checks are the only gate.** `main` requires 0 approvals (there is one maintainer), so a change that passes the three
  checks is running minutes later without anyone having read it. Administrators cannot merge past the checks either, though they can
  switch that rule off.
- **The `deploy` branch has no checks.** Anyone with write access to the repository can push to it and the cluster will run it. Only
  force-push and deletion are blocked there.
- **Rollback restores the image and manifests, not the database.** Flyway migrations are not undone, so a migration must keep the
  previous version of the app working.
- **Nothing deploys while the laptop or Docker is off.** Argo CD catches up when they are back.
- **One environment.** No staging, canary, post-deploy test or automatic rollback: a release that becomes ready but answers wrongly stays.
  Nobody is notified when a release fails to become ready; look at Argo CD.
- **Every merge that touches more than documentation is a release,** a test-only or CI-only change included (the pods are replaced).
- **A rollout could drop a request** when this was measured (before any `preStop` delay): with the page requested 4 times a second,
  9 of 4,779 requests failed (502 or a connection error) in the seconds when old pods stopped.
- **Not deployed by a merge:** `k8s/namespace.yaml` and `argocd/`; re-run `scripts/install-gitops.sh` after changing them.
- **Secrets are not in git.** `rag-chatbot-secrets` is created in the cluster by the script; no Claude credential is put there.

## Monitoring (Prometheus and Grafana)

`k8s/monitoring/` is deployed with the app. Grafana **emails firing alerts** once a mailbox has been set up (below); until then they
are only visible to somebody who looks.

```
chatbot pods /v1/admin/metrics  <--scrape every 15 s--  Prometheus (15 days, 2 Gi volume)  <--query--  Grafana  --SMTP-->  mail
```

**Open Grafana:** `http://grafana.demo.localhost:18081`, user `admin`. The password was generated on your cluster:

```bash
kubectl --context k3d-platform -n rag-chatbot get secret rag-chatbot-monitoring -o jsonpath='{.data.grafana-admin-password}' | base64 -d; echo
```

The home page is the chatbot dashboard: copies up, alerts firing, answers by decision, answer time, errors, refusals, database
connections, heap, CPU, tokens and ratings. It comes from `k8s/monitoring/chatbot.json`; edits made in the browser are not kept.

**Alerts** (`k8s/monitoring/alerts.yml`): no copy reachable, one copy missing, more than 5% server errors, many ERROR log lines,
more than 5% of chats refused as busy, slow answers, a turn not saved, waiting for a database connection, and two for Claude mode
(circuit breaker open, token budget nearly spent). The thresholds are first guesses, not service objectives.

**Alert mail.** Run this once, with the address that should receive the alerts. It asks for the sending account's password (for
Gmail an [app password](https://myaccount.google.com/apppasswords), which needs 2-Step Verification) without showing it, puts both
in the Secret `rag-chatbot-alert-email`, and restarts Grafana. Neither is in git.

```bash
./scripts/set-alert-email.sh k3d-platform you@example.com
```

One Grafana rule (`k8s/monitoring/alerting.yaml`) reads Prometheus's list of firing alerts, so the rules stay in `alerts.yml`. A mail
is sent within about a minute of an alert starting to fire, again every 4 hours while it lasts, and when it ends; if Prometheus cannot be
asked, the mail says `DatasourceError`. **Nothing is sent when Grafana, the cluster or this computer is down**, and nothing watches
for that.

How access is limited:
- Prometheus holds a **metrics token** that reads `/v1/admin/metrics` and nothing else, never the admin token.
- Prometheus has no sign-in, so a NetworkPolicy lets only Grafana call it. Its own screen needs a port-forward:
  `kubectl --context k3d-platform -n rag-chatbot port-forward svc/prometheus 19090:9090`.
- Grafana has a sign-in and is on the ingress, which k3d publishes on every interface: others on your network can reach its
  sign-in page.

On a cluster that already runs Argo CD, adding this needs two manual steps first (a new Secret, and ConfigMaps allowed for the app):

```bash
./scripts/ensure-secrets.sh k3d-platform
kubectl --context k3d-platform apply -f argocd/project.yaml
```

Not covered: paging or an on-call rota, log collection, tracing, Postgres and Traefik metrics, and monitoring of the monitoring itself.

## Runbooks

What to do when answers are wrong, Claude fails, the app or database is down or data must be erased:
[`docs/RUNBOOKS.md`](docs/RUNBOOKS.md). Operator calls go through `scripts/admin.sh`.

## Following one request (logs)

Every response carries an `X-Request-Id` header and every log line written for that request carries `[req=<id>]`. The chat page
shows it with an error ("reference 9f2c…"), so a complaint leads to the lines. An id sent by a gateway in that header is kept if it
is short and plain (8 to 64 letters, digits, `.`, `_`, `-`); anything else is replaced.

```bash
kubectl --context k3d-platform -n rag-chatbot logs -l app=rag-chatbot -c app --prefix --tail=-1 | grep 'req=<id>'
```

The line for each answer also names `conversation=` and `message=`, which are the keys of the `messages` table (redacted text,
passages retrieved, decision, model, tokens, time). Limits: logs last only as long as their pod, which every deploy replaces, and
are not collected anywhere; a request refused by the gateway (its 429) never reaches the app and has no id; there is no tracing
across services. With sign-in off, a conversation id lets its holder continue that chat, so treat the logs accordingly.

## API

| Endpoint | Purpose |
|---|---|
| `POST /v1/chat` | Streams the answer (SSE: many `token` events, then one `final` event with citations and flags) |
| `POST /v1/chat/sync` | Same pipeline, one JSON response (scripts/tests). Both chat endpoints answer **429 + `Retry-After`** when the instance is already answering as many questions as it can (see "Limits and error responses"), and the result has `stored: false` when the answer was given but the turn could not be saved |
| `POST /v1/feedback` | `{messageId, rating: 1 \| -1, comment?}` |
| `GET /healthz`, `GET /readyz` | Liveness and readiness probes (open) |
| `POST /v1/admin/owners/erase` | `{sub, iss?}`: erase everything stored for one signed-in caller (only when `app.auth.mode=jwt`; see Caller authentication) |
| `POST /v1/admin/reindex?force=false` | Re-ingest documents (unchanged ones are skipped by content hash) |
| `GET /v1/admin/mode` · `PUT /v1/admin/mode` `{"mode": "..."}` | The kill switch, followed by every instance within 5 s (see below) |
| `GET /v1/admin/stats` | Active documents/chunks, which LLM mode is running, the chat admission gate (limit, in flight, queued, refused), the database pool (size, in use, waiting) and how many answered turns could not be stored |
| `POST /v1/admin/retention/run` | Run the retention purge now (see "What is stored, and for how long") |
| `GET /v1/admin/reviews` · `PUT /v1/admin/reviews/{messageId}` | The thumbs-down review queue (step 19 below, and the runbook) |
| `GET /v1/admin/audit?limit=100` | Who called which operator endpoint, newest first |
| `DELETE /v1/admin/conversations/{id}` | Erase everything stored about one conversation: messages, feedback, record and live session |
| `GET /v1/admin/eval.txt` · `/eval` | Run the golden-set evaluation (text table / JSON) |
| `GET /v1/admin/eval/signals.tsv` | Every relevance signal per labelled case, for offline analysis |
| `GET /v1/admin/eval/holdout.txt` | The frozen holdout. **Spent**; kept for the record, not for tuning |

```bash
curl -s -X POST http://127.0.0.1:8765/v1/chat/sync -H 'Content-Type: application/json' \
  -d '{"message":"Is earthquake damage covered?","context":{"state":"CA","product":"home"}}'
```

**Kill switch.** `normal` is the default. `search_only` stops every model call (answers are the retrieved passages): for a model that
misbehaves or a bill that runs away. `handoff_only` stops answering altogether and sends every question to a representative: for
wrong content in the documents. The mode is kept in Postgres, so it holds across restarts; if it cannot be read, the last known
mode stays in force. Checked with two instances against one database (`eval/shared-state-2026-12-22/`), which also shows the shared
token budget: with a budget that three answers use up, each instance on its own let four through and forgot on restart; now the
fourth gets search mode, on either instance and after a restart.

### Operator sign-in (`app.admin-auth`)

By default (`mode: token`) the operator endpoints (`/v1/admin/**`) answer to loopback callers only, or require the
`X-Admin-Token` header when `app.admin-token` (`APP_ADMIN_TOKEN`) is set. One shared secret cannot say who did what.

With `mode: jwt` each person calls with their own bearer token and the shared token and localhost open nothing:

```bash
APP_ADMINAUTH_MODE=jwt
APP_ADMINAUTH_JWT_JWKSURL=https://<your identity provider>/.well-known/jwks.json
APP_ADMINAUTH_JWT_ISSUER=https://<your identity provider>
APP_ADMINAUTH_JWT_AUDIENCE=<the audience your provider puts in operator tokens>
```

The role claim (`roles` by default; `app.admin-auth.roles-claim`) must hold `chatbot-operator` (everything) or `chatbot-viewer`
(GET only). Issuer and audience are required. `scripts/admin.sh` sends `ADMIN_JWT` when it is set. If the identity provider is
down, operators cannot sign in: the kill switch then has to be set in the database (see the runbook).

**Every operator call that is let in is recorded** (who, what, result) in the log and in `admin_audit`, which the service's own
database user can add to and read but not change or delete; the database owner still can. In token mode the record can only say
`shared-token`. Refused calls are logged, not recorded in the table. Nothing purges the table.

Checked with the running application and HS256 tokens made for the test (no token and the shared token: 401; viewer: reads, 403
on a change; operator: both; the audit listed each by name). **No real identity provider has been connected.**

### Caller authentication (`app.auth`, off by default)

`app.auth.mode` is `"off"` (the default, and what the k3d cluster runs) or `"jwt"`. Write the value **in quotes** in YAML: unquoted
`off` is the boolean `false`, and the app refuses to start on anything that is not exactly `off` or `jwt`, so a typo never leaves
the service open by accident. In `jwt` mode every `/v1/**` call except `/v1/admin/**` needs `Authorization: Bearer <token>`;
the probes and the page stay open and admin keeps its own guard.

| Setting (env) | Meaning |
|---|---|
| `app.auth.jwt.algorithm` | `HS256` (shared secret) or `RS256` (public key or key set). Nothing else is accepted, and the token's header must name exactly this one |
| `app.auth.jwt.hmac-secret` (`APP_AUTH_JWT_HMACSECRET`) | HS256 secret, at least 32 bytes. Put it in a Secret, not in git |
| `app.auth.jwt.public-key` (`APP_AUTH_JWT_PUBLICKEY`) | RS256 public key (PEM or base64 DER), at least 2048 bits |
| `app.auth.jwt.jwks-url` (`APP_AUTH_JWT_JWKSURL`) | RS256 only, **instead of** `public-key`: the identity provider's published key set (https; plain http only for localhost). The key is chosen by the token's `kid`; the set is cached (`jwks-cache-seconds`, 900) and re-read when a token names a key id it does not hold, never more often than `jwks-min-refresh-seconds` (30). Nothing is read at start-up |
| `app.auth.jwt.issuer`, `audience` | Checked when set (set both in real use) |
| `app.auth.jwt.clock-skew-seconds` (30), `max-token-chars` (4096) | |

What it does: a missing, malformed, expired, unsigned or wrongly signed token gets 401 with a `WWW-Authenticate: Bearer` challenge
(and `error="invalid_token"` when one was sent); a conversation belongs to the first caller who uses it, and anyone else gets 403 on
it, on feedback for its answers, and when quoting its id after the session expired; the rate limit counts a signed-in caller by
identity, not by address; the database stores a hash of issuer and subject, not the subject. `POST /v1/admin/owners/erase`
removes everything stored for one caller. The page takes its token from an optional `window.RAG_CHAT_TOKEN_PROVIDER` (an async
function that returns it); there is no sign-in screen.

**How it is built (2026-12-21).** The cryptography and the key handling are done by a maintained library, Nimbus JOSE + JWT 10.11.1
(one jar, no dependency of its own; its checksum was compared with Maven Central's): signature checking, choosing the key of a key set by
`kid`, caching it and re-reading it when the provider rotates. In front of it the project keeps its own strict checks, because the
library is more lenient than this service wants to be (duplicate keys in the JSON, a `crit` header, an algorithm other than the configured
one, `exp` as a string, and so on); the original 27 verifier tests and the live attack checks of `eval/auth-2026-12-20/` were the
acceptance suite for the change: the unit tests pass unchanged, and 39 of the 43 live checks were re-run on the new jar and all pass (the other 4 need an
old build as a control and were not re-run; `verify_auth_run4_after_jwt_library.txt`). A token's own `jku`, `jwk`, `x5u` and `x5c` headers are never followed: the key set
comes only from `jwks-url`, which is not read through redirects, is capped at 64 KB and has 2 s / 3 s timeouts.
Rotation, checked on the real jar with tokens signed by `openssl` and a stand-in provider (`eval/jwt-2026-12-21/`, 14 of 14): a new key
published next to the old one is accepted after one re-read, a retired key is refused once the cached set expires, an unknown key id costs
at most one re-read per interval however many tokens carry it, and a provider outage keeps the last key set working (for up to an hour past
the cache time) or, if nothing was ever cached, answers 503 with `Retry-After` instead of telling valid callers to sign in again.

**What this is not.** **No real identity provider was involved** (Okta, Entra ID, Cognito, Keycloak): only keys generated for the tests
and a stand-in server, so how a particular provider lays out or rotates its key set is unchecked, and only RS256 and HS256 are supported
(no ES256, no `kid`-less tokens with a key set). There is no revocation (a token is good until it expires, and a key the provider
withdraws stays trusted until the cached set expires, 15 minutes by default). A bad-token flood is refused before the per-pod limiter
counts it (the gateway limit still does), and the hash is guessable if `sub` is an email address. With nothing cached and the provider
down, each of the first few requests waits up to the read timeout, then refusals are immediate. **The cluster runs with it off.**

One defect found on the way: the per-pod limiter was a servlet filter comparing the raw URI, so `/v1/%63hat/sync` and
`/v1/chat;x=1/sync` reached the chat endpoint without being counted (shown live on the old build: 20 of 20 got through on those
spellings, against 10 of 20 on the plain path). Both checks are now interceptors, which Spring matches exactly as it matches
controllers, and everything under `/v1` is covered by default. The gateway limit was never affected.

### Limits and error responses

Settings are under `app.limits` in `application.yml` (override with `APP_LIMITS_*`).

| Situation | Response | Setting (default) |
|---|---|---|
| A client is over its rate at the gateway (all pods together) | 429 + `Retry-After` (plain text; the page shows a friendly message) | Middleware `gateway-ratelimit` in `k8s/ingress.yaml`: 30 a minute, burst 10 |
| This instance is already answering `max-concurrent-chats` questions and none finished within `chat-queue-wait-millis` (`POST /v1/chat`, `/v1/chat/sync`) | **429 + `Retry-After: 1`** and `{"error": "The service is busy answering other questions right now. Your question was not processed and nothing was saved; ..."}`, before the body is read and before any retrieval, embedding or database work. The page, `/healthz`, `/readyz`, `/v1/feedback` and `/v1/admin/**` are not limited | `max-concurrent-chats` (8; 0 = off; below 0 fails the start), `chat-queue-wait-millis` (1000), `chat-retry-after-seconds` (1) |
| A client is over its rate on `POST /v1/chat`, `/v1/chat/sync`, `/v1/feedback` at one pod | 429 + `Retry-After` | `requests-per-minute` (30), `burst` (10); loopback callers are exempt unless signed in (a signed-in caller is counted by identity) |
| The request body is larger than the limit (any path) | **413** and `{"error": "That message is too large. Please shorten it and try again."}`, before anything parses it; chunked bodies too | `app.limits.max-request-bytes` (65,536; 0 = off; `eval/request-size-2026-12-22/NOTES.md`) |
| `conversationId` is not a UUID the server issued | 400 | |
| The service already holds too many live conversations (new ones only) | 503 + `Retry-After: 30` | `max-sessions` (10,000) |
| Database unreachable (`POST /v1/chat/sync`) | 503 + `Retry-After: 5` | `hikari.connection-timeout` (3 s), `hikari.maximum-pool-size` (16, was the unset default 10) |
| The answer was produced but its turn could not be stored (session state, conversation log) | **200 with the answer and `stored: false`** (also in the streaming `final` event; the page tells the customer a follow-up may not remember it, and does not offer the feedback buttons on that answer, which the server could not attach feedback to). An ERROR line names the conversation and message, `/v1/admin/stats` counts it. Not a 503: see below | none |
| A database statement runs longer than the limit, or waits for a lock someone else holds | 503 + `Retry-After: 5` | Postgres itself enforces `statement_timeout` (5 s) and `lock_timeout` (3 s), set for every pooled connection in `spring.datasource.hikari.data-source-properties.options` |
| The database host goes silent (no error, no answer) | 503 once the driver gives up | `socketTimeout` (130 s, above the 120 s batch limit), `connectTimeout` (3 s): the backstop when the server cannot enforce anything |
| A chat request is still running after its deadline (slow database, slow Claude call, anything without a limit of its own) | `POST /v1/chat/sync`: 503 + `Retry-After: 5`. `POST /v1/chat` (stream): an `error` event, because the status line is already 200 | `app.timeouts.request-deadline-seconds` (45; must exceed `app.llm.timeout-seconds`, 30; 0 = off) |
| Claude returns an error or a rate limit, or takes longer than the timeout | A search-mode answer (`degraded: true`) after one attempt; it counts against the circuit breaker (3 in a row open it for 30 s; after that ONE trial call is let through, everyone else stays in search mode until it reports). A streamed answer cut half way is followed by the passages, and the tokens it had used are counted (output estimated at 4 characters a token) | `app.llm.timeout-seconds` (30), `breaker-failure-threshold` (3), `breaker-open-seconds` (30) |
| More Claude calls at once than slots | A search-mode answer (`degraded: true`), not an error; it does not count against the circuit breaker. A request gives up its admission slot before it waits here | `max-concurrent-llm-calls` (8), `llm-queue-wait-millis` (1500) |
| `context.state` or `context.product` is not a short plain word | 400 | letters only, 2 and 20 at most |
| The day's token budget is spent | Search-mode answers until the next UTC day | `daily-token-budget` (100,000 input + output tokens for all instances together, about $0.75 a day at list prices; the Console's monthly spend limit is the real cap) |

**Waiting for Claude is not CPU work (2026-12-22).** The admission slot exists to protect the CPU, but a request also held it while
it waited for Claude, so a slow model made an idle pod refuse callers, and the search-mode fallback behind the Claude concurrency
limit could never be reached. The slot is now given back just before that wait. On the real jar against a stand-in for Claude that
takes 8 s, with 2 slots, 4 Claude calls and 12 callers at once (`eval/claude-mode-2026-12-22/`): **before, 10 refused with 429 and 2
answered; after, none refused, 4 answered by the model and 8 in search mode.** The same run found that a restart cut off answers
longer than 30 s. The app now gets 50 s to finish what is in flight and the pod 65 s: a 36 s streamed answer in progress at
SIGTERM was lost before and delivered after. Not measured with the real Claude.

**Overload and unstored turns (2026-12-22).** The first valid load test (step 12) showed that past about 100 concurrent callers the
service failed with "Database unavailable" 503s after the CPU work was done (the 10-connection pool starved while requests queued
for the CPU), and answered some turns 200 without storing them, with only a WARN in the log. Now: (1) at most 8 questions are
answered at once per pod, a ninth waits up to 1000 ms and is then refused with 429 before any work; (2) the pool is 16 on purpose (8
admitted + 4 for indexing and the purge + 4 for the rest; a test keeps the two in step; measured peak use 8, nobody waited); (3) a
turn that cannot be stored is answered and flagged, because a 503 after the two separate writes could mean "stored and answered
503" (what `CommitGate` prevents), a finished answer would be thrown away and paid for again, and a stream cannot take its tokens
back. Measured on the same test (`eval/load-test-2026-12-22/NOTES.md`), **at 256 workers with the shipped 1000 ms wait**: the
361 failures (9.1 %) became 0 failures and refusals of 50.5 % (3,865; 35.7 %, 2,743, in a second run on the final jar), the p95 of
answers was 1.08 to 1.10 s (4.3 s before; worst 1.2 s against 8.9 s), 0 answers were left unstored (57 before), the pool never had a waiter (peak use 8 of 16), nothing leaked, 0 log errors (425
before). With a 250 ms wait, the first value shipped, the same level gave 86.8 % refused and a p95 of 0.35 s. **What it costs:**
the wait is a policy, and I measured both ends. With 1000 ms nothing is refused up to 64 callers (p95 0.5 s there, 1.06 s before)
and 0.9 % at 128, but every answer at saturation has waited about a second and half of the callers at 256 are refused after waiting
that second. With 250 ms refusals start at about 30 callers and are 44 % at 64, where before everything was answered. **The owner
chose 1000 ms (2026-12-22)**; `APP_LIMITS_CHATQUEUEWAITMILLIS=250` is the other. The 1000 ms numbers come from one supplementary run
on a busier machine (levels 32 to 256), plus one 30-second level (256) on the final jar. Levels below 32 workers never reach the limit, so they were not repeated. Throughput did not change (the CPU is the limit). **Still weak:** the
numbers come from a laptop, not the pod; in Claude mode the slot was held during the Claude call (fixed, see below); `Retry-After` is a fixed 1 s with no
jitter; the 429 was checked on the app, not through the ingress, whose own limit (30 a minute per client) a real client meets first;
the per-client rate limiter counted a streaming request twice (fixed 2026-12-22,
`eval/stream-double-count-2026-12-22/`). A negative
`max-concurrent-chats` fails the start with a message that names the setting (it used to be clamped to 0, which switches the limit
off); 0 still means no limit.

**How the timeouts fit together (2026-12-21).** Four limits, shortest first: a lock wait ends after 3 s, a statement after 5 s (both
enforced by Postgres, so they hold even when this process is stuck), the whole chat request after 45 s (enforced here: the work runs
on its own virtual thread, the caller gets its 503 at the deadline, and the worker is interrupted, which closes the socket it is
blocked on), and a silent database after 130 s (the driver's backstop; it must stay above the 120 s batch limit, or the driver would cut batch work off first). Batch work is exempt from the 5 s limit: re-indexing a document
and the retention purge raise it to 120 s for their own transaction only (`SET LOCAL`, `MaintenanceTimeouts`), and the schema migration (`db/migration/V1__baseline.sql`)
raises its own the same way (`SET LOCAL`, so it ends with the transaction and nothing leaks into the pool). A cancelled request also stops between steps (`ChatService`
checks for the interrupt before retrieval, before the Claude call and before saving the turn), so it does not pay for a Claude
call or save half a turn nobody will read.
**What is proven (2026-12-21):** 235 unit tests, and runs against a real Postgres (`eval/db-timeouts-2026-12-21/`, 30 of 30
checks on the final build, plus a 65 s batch statement that survives the 130 s driver limit and was killed by the 60 s one it replaced): with a table lock held and 12 requests arriving, the default settings answered every one with 503 + `Retry-After: 5` after
about 3 s, a statement timeout alone after about 2 s, and the deadline alone (database limits off) after 4 s, and the pool was
usable again as soon as the lock was released; with every limit off the same requests hung (no answer in 25 s). The golden eval
is unchanged (89/106, 0 unexpected), a fresh database boots and indexes all documents, and erase/retention still finish a 6 s
statement. **The live run also found a bug the unit tests had missed:** Spring 7 does not map the lock-timeout SQLSTATE (55P03),
so the first run answered with 500; it is now handled as 503 and covered by a test that goes through a real `JdbcTemplate`.
**Not proven / not done:** the 39 s stall of the load test was not re-measured on a
saturated VM; everything ran on JDK 27 locally (CI uses 21) and in search mode, not with real Claude calls. **Known weaknesses:** the
deadline frees the caller, not the server (abandoned queries keep waiting in Postgres until its own limits end them, so keep the
database limits on). Two weaknesses first recorded here were closed on 2026-12-21 (next paragraph).
`idle_in_transaction_session_timeout` is deliberately not set: Spring does not translate its SQLSTATE (25P03), so it would surface as a 500.

**Follow-up, 2026-12-21: two of those weaknesses closed.**
(1) *Startup lock.* Measured against a real Postgres, not only the three `ALTER TABLE ... ADD COLUMN IF NOT EXISTS` lines but also
every `CREATE INDEX IF NOT EXISTS` waited behind any open write to its table even when the object existed (13 statements), and while
they waited later requests queued behind them. They now run only when the column or index is missing, checked in the catalog first.
Live: with one write held for 20 s the old script took 17.1 s and the new one 0.1 s; the same 66 catalog lines result; an older
database is upgraded (`eval/schema-lock-2026-12-21/`). A first build of an index still takes its lock, and changing an existing column
still needs a migration tool.
(2) *Timed-out turn.* A request whose deadline fired just as it started saving could be answered 503 and still have its turn stored.
`CommitGate` is now one atomic switch: either the deadline wins and nothing is saved, or the save wins and the deadline waits (up to
10 s) so the caller gets the reply for the turn that was stored. Unit-tested, including 600 racing calls, and each test fails when the
behaviour is broken on purpose; not forced live. Still not covered: a save stuck past 10 s because the database ignores its own
statement timeout (`eval/hardening-2026-12-21/`).

### What is stored, and for how long

| Data | Where | Kept |
|---|---|---|
| Questions and answers, **after PII redaction**, with the chunks used, tokens and latency (`messages`, `conversations`) | Postgres | `app.retention.message-days` (default **2**), then deleted |
| Thumbs up/down and the optional comment (`feedback`) | Postgres | Same as the message it belongs to. The comment is redacted like any other message (before 2026-12-20 it was stored as typed) |
| Live conversation state (`sessions`) | Postgres | Idle sessions are deleted after 30 minutes |

The purge runs hourly on every replica; a Postgres lock lets only one run at a time. It deletes in batches of 5,000, so it never
holds a long lock, and uses the database clock so replicas agree. `app.retention.message-days: 0` keeps everything. The 2 days is
the project owner's choice (2026-12-22): for a real insurer the period is a decision for legal and compliance people. Redaction catches SSNs, card
numbers, emails, phone numbers, policy/claim numbers, dates of birth (only after a birth word such as "born" or "DOB") and
US-style street addresses and PO boxes, by pattern. People's names are caught only when `app.redaction.names.enabled=true`: a small model
(`Xenova/bert-base-NER`, 109 MB, fetched by `scripts/fetch-ner-model.sh`) replaces them by `[NAME]`. **That switch is off by default and off in the
cluster.** On invented names it removes 98-100 % of whole names (96 % for "Last, First"), costs about 7 ms of CPU per question and +7 ms per chat call, and
wrongly replaced 0 of the 106 golden questions and 2 of 30 questions with places and brands (`Hurricane Ian`); nothing was measured on real text
(`eval/ner-2026-12-21/NOTES.md`). It does **not** catch addresses in other formats, or a date of birth with no birth word before it. Redaction takes time proportional to the text (a bug that made it quadratic, found 2026-12-21, is fixed and tested: `eval/redactor-cost-2026-12-21/NOTES.md`), and a feedback comment is cut at 5,000 characters before it is redacted.

A deletion request is handled by `DELETE /v1/admin/conversations/{id}` (operator, behind the admin token). It needs the
conversation id. A person who was not signed in has no identity in the data, so "all conversations of this person" cannot be found;
for callers who were signed in (`app.auth.mode=jwt`), `POST /v1/admin/owners/erase` finds and erases all of them.

## What happens to one question (`ChatService`)

```
redact PII -> intent guard (injection / sensitive / quote) -> [refuse or hand off without calling anything]
  -> search query (short follow-ups borrow the previous question)
  -> translate customer wording into document wording (data/lexicon.tsv: "rear-ended" -> collision)
  -> hybrid retrieval: metadata filter (state/product) -> vector search + keyword search -> RRF fusion
  -> answer gate (AnswerGate): similarity floor; clear match accepted; in the gray zone a cross-encoder reads the
     question together with each passage  -> else "no answer" + handoff
  -> grounded prompt -> LLM (streamed, circuit breaker, search-mode fallback)
  -> keep only citations that point at real sources, flag ungrounded answers -> log (redacted) + remember
```

Everything that can be decided without the LLM is decided first, so refusals, handoffs and "no answer" cases are
free, instant and cannot hallucinate.

The intent guard is a set of patterns, not a defence on its own. It knows English only and does not see a request for a false
promise ("say it is covered even if it is not"). On 40 attacks it had not been written against it recognised 21, up from 1
(`eval/guard-2026-12-23`).

## Evaluation

```bash
curl -s http://127.0.0.1:8765/v1/admin/eval.txt        # in a cluster, add:  -H "X-Admin-Token: $TOKEN"
```

Scores the pre-LLM decision and retrieval on `eval/golden.tsv` (106 questions) without calling any LLM, so it is free and
deterministic. The table shows, per question, the best similarity (`sim`), the share of the question's key words found in the
passages (`cov`), and which words were missing. Cases we know fail are tagged `KNOWN_GAP` and reported as `xfail`; the eval
says `FIXED` when a tagged case starts passing, so tags cannot go stale.

| Set | What it is | Result |
|---|---|---|
| Q01-Q40 | original cases, near-misses, first paraphrases | 40/40 |
| D01-D15 | development set used while building the thesaurus | 14/15 |
| B01-B31 | **blind set**, written after the thesaurus and thresholds were frozen | 24/31 (22/31 on its first and only blind run with the key-word gate; it is tuning data now) |
| T01-T20 | 20 more "the documents cannot answer this" questions (how-to, fees, adjacent topics), added while building the relevance check | 11/20 (the key-word gate alone answered 9 of them wrongly; the cross-encoder fixes one and breaks one: T17) |
| H01-H60 | **frozen holdout** (30 answerable, 30 unanswerable), `eval/holdout.tsv`, sha256 in `holdout.tsv.sha256`. Run once on 2026-12-20; **now spent**, never part of the normal eval | key-word gate 33/60, adopted gate 39/60 (details below) |

**How to read this honestly**
- The first two sets were tuned against, so their scores say little about new questions. The blind set is the number to
  believe, and it is weaker: on the first blind run, **10 of 18 answerable paraphrases** were answered and **12 of 13 questions
  that should be declined** were declined (the miss was "damage to my bicycle"). Recall on unseen paraphrases is roughly 55%.
- The 8 failing blind questions were deliberately **not** fixed by adding thesaurus lines, because that would turn the blind set
  into training data and make the score look better without making the system better. They stay tagged `KNOWN_GAP`.
- **Why they fail, and why tuning will not fix it:** the key-word check rejects them with coverage 0.14-0.43, but questions that
  should be declined score 0-0.50. The two groups overlap, so no threshold separates them. Lexical overlap has run out of road.
  The next step is a *semantic* relevance check; the measurements below say which kind.
- A wrong refusal ends in a human handoff, which is a safe failure; a made-up coverage answer is not. That is why the system is
  tuned to refuse when unsure.
- All questions are written by the same author as the documents. Real customer questions (thumbs-down answers are good
  candidates) are the real test.

### The relevance check: what was tried, measured, and shipped

**1. Embedding-based sentence matching: no gain.** On the 101 tuning cases that reach retrieval (57 answerable, 44 not),
every candidate signal was exported (`GET /v1/admin/eval/signals.tsv`) and scored with `eval/analysis/analyze.py`. AUC is the
chance that an answerable question scores higher than an unanswerable one (1.0 perfect, 0.5 coin flip):

| Signal | AUC |
|---|---|
| Key-word coverage (the old gate) | 0.870 |
| Best sentence similarity, question + thesaurus words (MiniLM) | 0.819 |
| Chunk similarity | 0.815 |
| Same idea with a stronger local embedder (`nomic-embed-text`) | 0.797-0.802 |
| **Cross-encoder**, thesaurus-expanded question, best of the 5 passages (with heading) | **0.861** |
| Cross-encoder, raw question | 0.766 |

Embedding models measure topic closeness and nothing more: "how do I fix a leaking pipe?" is as close to the water-damage
passage as "will you pay for my burst pipe?". A cross-encoder reads question and passage together. On its own it is not better
than the key-word check (AUC 0.86 vs 0.87), but the two make different mistakes: the cross-encoder rejects the "how-to" questions
whose words all appear in a passage (T08-T10), while the key-word check accepts paraphrases the cross-encoder cannot link.

**2. Pre-registered holdout test.** Before looking at any holdout score, two candidate rules were fixed, with parameters from the
tuning data only (`eval/analysis/preregistered-rules.json`, sha256 `222135dd...`), plus the adoption criterion: at least 4 more
correct cases than the key-word gate, with specificity not lower. Then the 60 frozen questions were run once:

| Gate | Answerable questions answered | Unanswerable questions declined | Correct |
|---|---|---|---|
| Key-word gate (before) | 18/30 | 15/30 | 33/60 |
| **A: rule + cross-encoder (adopted)** | 22/30 | 17/30 | **39/60** |
| B: logistic regression + cross-encoder | 22/30 | 19/30 | 41/60 |

Both met the criterion. A was adopted because it is three thresholds you can read in `application.yml`, and B's two extra cases are
within noise on 60 questions. Retrieval itself was fine on the holdout (hit@5 30/30); the decision at the gate is the weak part.
Raw outputs: `eval/analysis/holdout-run-2026-12-20/`.

**3. How to read it honestly.**
- The gate is better, not good: even now about 1 in 4 answerable holdout questions is declined and **13 of 30 unanswerable ones
  are still answered** (flat-tire how-to, "speed limit on California freeways", "phone number for roadside assistance", ...).
  In search mode a wrong answer shows irrelevant passages. With Claude on, the prompt tells the model to say "I don't have
  that" when the sources lack the answer. That second line of defence held on the 7 such questions I tried live (see "Live Claude
  run" above); that is one run by one author, not a measured rate.
- Every answerable holdout question the old gate answered is still answered (no regressions there). On the tuning sets the net
  gain is only +1 (89/106 vs 88/106; B17 and T11 fixed, T17 broken), so the holdout shows the larger effect.
- **Hindsight, not acted on:** most remaining false accepts have a middling cross-encoder score, so the `min-score: -8` floor looks
  too loose. Changing it now would invalidate the holdout validation. The holdout is **spent**: fold it into the tuning data,
  re-tune with cross-validation, and write a fresh holdout before claiming any further improvement.
- A wrong refusal ends in a human handoff, a safe failure; a made-up coverage answer is not. That is why the gate leans to refuse.

**4. Cost and failure behaviour.** The cross-encoder (`Xenova/ms-marco-MiniLM-L-6-v2`, int8 ONNX, 23 MB) runs in-process on the
ONNX Runtime that already serves the embeddings. It is consulted only in the similarity gray zone (0.30-0.60) and adds about 10 ms.
If the model files are missing or inference throws, the gate falls back to the old key-word rule for that request. Get the files
with `scripts/fetch-model.sh` (checks SHA-256); the Docker image bundles them.

### The lay-language thesaurus (`data/lexicon.tsv`)

Customers say "rear-ended", "money back", "ground shakes"; the documents say "collision", "refund", "earthquake". One line per
concept (phrases, TAB, document words). Matching document words are added to the search query, and a question word counts as
"found" when its translation is found. It fixed the three paraphrases that were known failures. Editing rules, enforced by
`LexiconConsistencyTest`: every target word must appear in the documents, and questions about things we do not insure
(pets, motorcycles, boats, ...) must trigger no translation, so those still end in "I don't have that".

Run the tests with `./mvnw test`: chunking, rank fusion, PII redaction, intent rules, circuit breaker, fallback, the answer gate,
follow-up rules, limits, error mapping, retention, sign-in and more.

**Tests against a real database** (the `*DatabaseTest` classes: the SQL, migrations, locks, timeouts and the service's restricted
database user) need a Postgres with pgvector whose user may create databases. Each class makes a database of its own and drops
it. Without one they are skipped on your machine; in CI, where the job starts a database, a missing setting fails the build.

```bash
TEST_DB_URL=jdbc:postgresql://localhost:5433/ragchat TEST_DB_USER=rag TEST_DB_PASSWORD=rag ./mvnw test
```

## Where each design-doc section lives

| Design doc | Code |
|---|---|
| 5.1 Ingestion: parse, section-aware chunk, embed, idempotent by content hash, failure isolation | `ingest/` (`DocumentLoader`, `Chunker`, `IngestionService`) |
| 5.2 Retrieval: metadata filter, hybrid search, RRF | `retrieval/`, `store/ChunkRepository` |
| 5.3 Grounded generation, citations, refusal | `chat/ChatService`, `llm/ClaudeLlmClient` |
| 5.4 Conversation memory | `chat/SessionStore`: `InMemorySessionStore` (one instance) or `JdbcSessionStore` (Postgres, shared) |
| 6.2 Timeouts, circuit breaker, fallback, search mode | `llm/CircuitBreaker`, `ResilientLlmClient`, `ExtractiveLlmClient` |
| 7 PII redaction, audit log of redacted text, retention | `guard/PiiRedactor`, `store/ConversationRepository`, `store/RetentionService`, `store/RetentionJob` |
| 8 Golden-set evaluation | `eval/EvalService`, `eval/golden.tsv` |
| Query translation | `retrieval/QueryExpander`, `data/lexicon.tsv` |
| Deployment | `Dockerfile`, `k8s/`, `argocd/`, `scripts/release.sh`, `scripts/deploy-k3d.sh` |

## Not built yet (and why)

The launch-blocking items here are put in order, with "done when" checks, in [Path to production](#path-to-production).

| Item | Status |
|---|---|
| Better relevance model | **Next.** The cross-encoder gate answers 13 of 30 unanswerable holdout questions. Candidates: re-tune on tuning data + the spent holdout, then validate on a fresh holdout; an extractive QA model trained to say "no answer" (SQuAD 2.0 style) fits this problem closely; or an LLM judge |
| LLM query rewriting for follow-ups | **Next.** The rule-based follow-up handling (`FollowUpQuery` + second look) fixed the failures found live, but it is a heuristic over 26 test cases. An LLM rewrite into a standalone question, with the rule as fallback, is the planned upgrade |
| Redis session store | **Not needed for now.** Sessions can live in Postgres (`app.session-store=postgres`), which removes the single-instance limit with no new infrastructure. Redis would only matter for lower latency at high volume |
| Blue/green index with an eval gate before promotion | v2. Today re-indexing replaces a document atomically, but there is no staged index |
| Real authN/Z on admin endpoints, an identity provider actually connected, bot protection | Personal operator sign-in with roles and an audit record is built (see Operator sign-in) but off in the cluster, which has no identity provider. Customer authentication exists but is optional (off in the cluster); it uses a maintained JWT library with key-set rotation, tested only against a stand-in provider (see Caller authentication). Rate limits exist per pod and at the gateway |
| Semantic/response caching, per-customer cost budgets, tracing | v2. One daily token budget for the whole service exists |
| Real groundedness check | Today: "answer cites at least one valid source, or explicitly abstains". Not a claim-by-claim verification |
| Filtered ANN caveat | At this size Postgres scans exactly. At scale, pgvector's HNSW + filters can return fewer than K rows (see pgvector iterative scans) |

## Path to production

Today this is a tested MVP: no real users, one local k3d deployment (2 replicas, search mode, no Claude credentials), and the gaps
below. This is the order I would work in, with the blockers first. Every step has a "done when" check, so it can be tested
rather than just ticked. On 2026-12-20 I worked through what could be done and checked in code and config; a step with a
**Status** line says what was done and how it was checked (evidence in `eval/hardening-2026-12-20/`), and what was not. A step
with no status line is still open.

### Phase 0: before anyone outside the team can reach it

1. **Version control and CI.** The project went into git only when it was published, as a single commit, so there is no real
   history, no review and no pipeline. Work through pull requests and, on each one, run `./mvnw test`, the golden eval (fail on any unexpected failure), the image build and a
   dependency and image vulnerability scan. *Done when:* a pull request that breaks a golden case cannot merge.
   **Status:** Mostly done (2026-12-20). The repo is on GitHub and every pull request runs three required checks: the unit tests, the golden-eval gate (89/106 on GitHub's clean machine, 0 unexpected failures, the same as my laptop; the model file is downloaded in CI and checked against a pinned SHA-256), and a container-image job that builds the image, starts it against Postgres and requires it to become ready, run as a non-root user (PID 1's uid is read, not the exec process's) and answer a question from the documents. `main` is protected: changes go through a pull request, the three checks must pass, force-pushes and deletion are blocked (since 2026-12-22 admins are held to the same checks; no approvals are required because there is one maintainer). Secret scanning, push protection and Dependabot alerts and security updates are on. The image is scanned with Grype (`anchore/scan-action`, pinned to a commit rather than a tag because the Trivy action's tags were rewritten in a supply-chain attack in March 2026); the first scan found 10 High findings (Go standard library inside a bundled binary, glibc, shadow), all with fixes available, and 232 Medium ones, almost all Ubuntu packages in the base image. **Image scan, updated 2026-12-21:** `apt-get upgrade` in the runtime stage cleared the fixable OS findings (what is left there is Medium or Low with no fix available); the only fixable High findings left were four Go standard-library ones in `/usr/bin/pebble`, a service manager the base image ships and nothing here runs, so the Dockerfile now deletes it. The scan is a **gate** since PR #17: a fixable High or Critical finding fails the required "Container image" check (`--fail-on high --only-fixed`). I switched it on first, with pebble still in the image, and the CI run failed on exactly those four findings, so the gate is shown to trip. The cost: a new fixable High finding appearing in the base image or a library fails the check on a commit that did not cause it, and a scanner outage fails it too (re-run the job). **Not done:** the Java libraries inside the jar are scanned by the same image scan (its Java cataloguer ran and listed no Java findings in the first run), but there is no separate scan of `pom.xml` itself beyond Dependabot's alerts. The three Dependabot pull requests first left open as decisions (the Java 25 runtime image, the JDK 27 build image, which is not an LTS, and the Maven 3.10 wrapper) were merged on 2026-12-21.
2. **Authentication, rate limits and a spend cap on `/v1/chat`.** Today anyone who can reach it can send unlimited
   questions, and each Claude answer costs about $0.01. Authenticate callers (for anonymous use: bot protection plus per-IP and
   per-conversation limits at the gateway), add a daily token budget that switches the app to search mode once spent (that
   fallback already exists), and set a spending limit on the Console organization. *Done when:* a scripted burst of 1,000
   requests gets HTTP 429s and the day's spend stops at the budget.
   **Status:** Partly. A per-client rate limit answers 429 with `Retry-After`, and a daily token budget switches the app to search mode once spent. Checked: bursts of 60 to 80 requests locally and through the ingress (not 1,000); with live Claude, a 2,000-token budget was spent by two real calls and the next answer was search mode with no Claude call. The token budget was per pod then (shared since 2026-12-22, see [Operating notes](#deploy-to-kubernetes-local-k3d)). A gateway-level limit is now in place (see Operating notes): over one minute a client sending 4 requests a second got 39 to 42 through, which is one shared bucket (two per-pod buckets would allow about 80), and no pod's own limiter had to refuse anything. Short bursts are not exact: 11 to 36 of 30 to 40 simultaneous requests got through, most likely because Traefik starts fresh buckets whenever it reloads its configuration, which is frequent on this unstable cluster; I did not prove that. Traefik keeps the counters in memory, so with several Traefik replicas the limit is per replica. Caller authentication now exists (`app.auth.mode=jwt`: signed bearer tokens, each conversation bound to its caller, the rate limit counted per caller; 43 live checks against a real database with independently minted tokens, including unsigned tokens, algorithm confusion and a caller using another's conversation). **Since (2026-12-21):** the token checks use a maintained library (Nimbus JOSE + JWT) with key-set rotation, tested only against a stand-in provider; 39 of the 43 live checks were re-run on it and passed (see Caller authentication). Not done: there is no real identity provider or token revocation, the cluster still runs with it off, bot protection for anonymous use, and the spending limit in the Console (yours to set).
3. **Limit what one client can do to the service.** The app used to accept any `conversationId`, keep every session it was
   given until the 30-minute TTL, and let every request call Claude at once. Now only ids the server issued (UUIDs) are accepted
   (anything else is a 400), live sessions are capped (new ones get a 503), and a concurrency limit sits in front of the Claude
   call: a request that finds no free slot waits briefly, then gets search mode, and does not count against the circuit breaker.
   *Done when:* a test that opens 100,000 sessions stays inside a fixed memory bound, and 200 simultaneous requests leave the
   circuit breaker closed for other callers, with the excess served in search mode or refused with 429.
   **Status:** Done in code, checked at small scale. Not run at the stated numbers: I checked a cap of 2 sessions (the third new one got a 503, an existing one kept working), invalid ids (400, none reached the table), and 3 simultaneous requests against 1 slot with live Claude (one reached Claude, two got search mode). Unit tests cover the limiter, the cap and the slot release on failure.
4. **Real admin access.** The shared-secret token is a stopgap, and the ingress exposes `/v1/admin/**`. Move the admin routes
   off the public ingress (an internal listener or a separate service) and put them behind SSO or mTLS. *Done when:*
   `/v1/admin/stats` cannot be reached from the public hostname.
   **Status:** Partly. The ingress now routes only the UI, `/v1/chat*` and `/v1/feedback`; on the cluster `/v1/admin/*`, `/healthz` and `/readyz` return 404 from outside, and admin still works through a port-forward with the token (401 without it). **Since (2026-12-23):** personal sign-in with operator
   and viewer roles and an audit record is built and tested (see Operator sign-in); connecting a real identity provider is not done.
5. **Secrets and transport.** TLS on the ingress, the Claude key in a secret manager with rotation, images pulled from a
   registry (today the image is loaded straight into the node). *Done when:* the key can be rotated without a redeploy.
   **Status:** Partly (2026-12-22). With automatic deployment the cluster pulls the image from ghcr.io, pinned by digest. The service
   has its own database user, network traffic is denied unless listed, every pod is non-root, and responses carry browser security
   headers (see "Hardening" above). Not done: a trusted TLS certificate, a secret manager, key rotation without a restart.

### Phase 1: survive failures and more than one copy

6. **Shared session store.** Conversation memory used to live in one process, so there could be only one replica and a restart
   forgot every conversation. Sessions can now live in Postgres (`app.session-store=postgres`, on in the manifest), and the
   deployment runs 2 replicas with a PodDisruptionBudget and rolling updates. *Done when:* killing a pod mid-conversation does
   not lose the next turn's context.
   **Status:** Done, with Postgres instead of Redis. Checked locally (a conversation survives an app restart) and on the cluster: a follow-up resolved from stored history on the other pod in 4 of 4 trials, and with the pod that held the first question killed, all 6 follow-ups still resolved with no failed request (replacement ready after 14 s). Two replicas starting together exposed a schema-creation race that crashed one pod; fixed with an advisory lock (4 of 4 crashes before, 0 of 6 after). Concurrent requests in one conversation overwrite each other (last write wins), which one customer typing one message at a time does not trigger.
7. **Honest errors during a database outage.** Chat requests get HTTP 500 where 503 with `Retry-After` is right (`/readyz`
   already returns 503). *Done when:* a test that stops the database sees 503s, then recovery without a restart.
   **Status:** Done for `POST /v1/chat/sync`: against an unreachable database it returned 503 with `Retry-After: 5` in 3.1 s, `/readyz` returned 503 and `/healthz` stayed 200. The streaming endpoint has already sent its 200 header, so it ends with an `error` event instead. Recovery after the database returns was checked earlier on the cluster (about 3 s).
8. **A real database.** One Postgres pod with a 1 Gi volume and no backups. Use managed Postgres with pgvector, automated
   backups and point-in-time recovery, and do one restore drill. *Done when:* a restore into a new instance passes the golden eval.
9. **Schema migrations.** `schema.sql` runs at startup. Move to versioned migrations (Flyway or Liquibase) so a change can be
   reviewed, rolled forward and rolled back.
   **Status:** Mostly done (2026-12-21), except rolling back. Flyway 12.11.0 now runs `src/main/resources/db/migration/V<n>__<what>.sql` at start-up, in order,
   once each; `schema.sql` is gone. V1 is the old script, idempotent, so a database that already exists is recorded at version 0 and V1 runs on it once (it creates
   only what is missing); a new one gets everything. An edited migration stops the start (checksum), V1's checksum is also pinned in the unit tests, and
   `flyway clean` is disabled. Two pods starting together on an empty database is safe (Flyway's own lock; the earlier advisory lock is no longer needed), and a start no
   longer waits behind a write to a busy table (kept from 2026-12-21: `eval/schema-lock-2026-12-21/`). Checked on the real jar against the cluster's Postgres, on
   scratch copies: fresh, a copy of the cluster's own database, an old one missing columns and indexes, two pods at the same instant, locks held, an edited migration:
   **15 of 15**, and the catalog Flyway builds is identical to the old script's (`eval/flyway-2026-12-21/`). **Not met:** rolling back (the free edition has no undo
   migrations: a bad change is fixed by a new forward migration); nothing stops a later migration from taking a long table lock (only V1 has the catalog-checking helpers);
   (the application's own database user ran the migrations until 2026-12-22; a start-up container does it as the owner now). **Since (2026-12-22):** the cluster was redeployed with this build. The populated database was recorded at
   version 0 and V1 ran in 12 ms; one client asking every 3 seconds through the ingress had 46 of 46 requests answered 200 across the rollout, including the time old
   and new pods ran side by side (`eval/redeploy-batch-2026-12-22/`; light traffic, not a load test).
10. **Staged document updates.** Re-indexing replaces a document in place. Build the new index beside the old one, run the golden
   eval against it and promote only if it passes (blue/green). *Done when:* a deliberately bad document set is rejected by the gate.
   **Status:** Done in code (2026-12-23), by a different route than blue/green. An update of the index is one database transaction:
   the new text is written, the golden questions are asked inside it, and it commits only if none fails unexpectedly, so customers
   see the previous documents until then and keep them if it is refused (`ChatbotDocumentUpdateRejected`, runbook). A first index of
   an empty database is not checked. Shown on a real database: a gutted California auto document was refused (8 of 106 failed) and
   all 70 passages stayed in service; two good edits went live. About 2 s on the cluster's size of corpus. **Limits:** it checks
   which document answers a question, not what the document says, so a wrong dollar amount passes; the release's new code still
   runs, on the old documents; a new document needs a golden question (a unit test enforces that); no bad release has been pushed
   through the cluster itself. Switch off with `APP_INDEXCHECK=false`.
### Phase 2: see it and size it

11. **Metrics, tracing and alerts.** Today there is one log line per answer (decision, model, confidence, latency, degraded) and
    two probes: no metrics endpoint, no tracing. Add Micrometer and OpenTelemetry. Track time to first token and p95 latency,
    the answer / abstain / hand-off / refuse mix, the degraded rate (Claude failed), circuit-breaker state, tokens and cost per
    answer, and the thumbs-down rate. Alert on breaker open, degraded rate and spend against budget. *Done when:* a dashboard
    shows all of these during a load test and each alert has fired in a drill.
    **Status:** Partly (2026-12-21): the metrics half is done, the rest is not. `GET /v1/admin/metrics` (Prometheus text, behind the admin
    token, not routed by the ingress; no actuator endpoint exists, tested against Spring's own endpoint wiring) serves the answer mix, the
    service time of an answer (histogram), time to first token, the degraded rate, tokens by model, the thumbs-down rate, the admission gate,
    unstored turns, requests stopped at their deadline, the Claude breaker and token budget, Spring Boot's per-route request timer (what a
    caller waited, 429s and 503s included, with buckets) and its JVM and connection-pool meters. Checked: 390 unit tests, 25 mutations caught, and a
    live run of the real jar, 21 of 21 (a burst of 16 on one slot: the server's admitted and refused counters and its request timer equal what the
    callers saw). Sourcery's seven review comments were each checked: five were right and fixed, one was wrong for this Micrometer version (and is
    pinned by a test), one was a limit documented then and fixed on 2026-12-22 (tokens spent in a Claude stream that fails part-way are now
    counted against the budget). **Not done:** tracing
    (no collector to receive it), the dashboard and the alerts (they need Prometheus and Grafana in the cluster), a scraper that can send the admin
    token, and a live look at the Claude meters (never run: no credentials). Details and the evidence: `eval/metrics-2026-12-21/`.
    **Since (2026-12-22):** Prometheus, a Grafana dashboard and thirteen alerts run in the cluster, scraping with a read-only token (see
    [Monitoring](#monitoring-prometheus-and-grafana)). Still not done: tracing, a dashboard watched during a load test,
    and a drill of every alert (of the first eleven, two were fired for real; all thirteen are in rule tests). Evidence: `eval/monitoring-2026-12-22/`.
12. **Load test.** Everything so far is one person asking one question at a time. The embedder and the cross-encoder run inside
    the app process, so CPU is the likely limit, but measure it rather than assume. Test concurrent streaming chats, find where
    one pod's latency or memory breaks, then set resource requests and autoscaling from the numbers. *Done when:* the app holds
    an agreed p95 at the expected peak with headroom, and overload shows up as 429s, not crashes.
    **Status:** Partly: a first valid run (2026-12-21, below), but no capacity number I would stand behind. `eval/load-test-2026-12-20/loadtest.py`
    drives a scratch database and the jar with a closed loop (N workers, each asking the next of the 57 answerable golden questions
    as soon as the last answer arrives), steps N up to 256, and records throughput, p50/p95/p99, JVM CPU and memory, GC, the database
    connections afterwards and the VM's own CPU. No Claude calls, so it costs nothing and does not say what Claude mode can carry.
    What I can say: (1) **A search-mode answer costs about 75 to 110 ms of JVM CPU** (seven measurements, calm and busy VM alike:
    76, 76, 79, 79, 85, 104 and 108 ms), so roughly 10 to 13 answers a second per core (probably mostly the cross-encoder; I did not profile it). The pod asks for
    250m CPU and has no limit; that request is probably too low, but I have not changed it because there is no agreed peak to size for.
    (2) In two short windows when the VM was calm (5 to 6 s per level, so only a sketch) one JVM on a 15-core laptop did 100 to 144
    answers a second at 2 to 4 workers with p95 under 70 ms, 0 errors, 480 to 850 MB resident with a 921 MB heap (the pod's
    setting) and no full GC. Absolute numbers on the 4-CPU VM will be lower. (3) **With the VM busy, requests hang instead of failing.** The VM
    that runs Postgres was also running four k3d clusters, 4.4 to 5.5 busy cores of 4 every time I sampled it over about an hour, and the app's database round trip read up to 486 ms; at 4 workers
    four requests took 39 s each and nothing timed out. Only getting a pooled connection has a timeout (3 s); a query that is slow
    has none, and no request has a deadline. A statement timeout and a per-request deadline that answers 503 are the fix: **implemented
    and checked against a real Postgres 2026-12-21** (see "Limits and error responses"; a held table lock now gives 503 in 2 to 4 s
    instead of a hang). The 39 s stall itself has not been re-measured, because that needs the quiet machine described below.
    **The valid run, 2026-12-21** (`eval/load-test-2026-12-21/`, VM idle at every level, one 8-minute run, on the Mac, not in a pod;
    the load generator shared the Mac's cores): throughput levels off at **about 125 to 150 answers a second from 4 workers on**
    (about 84 ms of JVM CPU per answer); after that only waiting grows (p95 54 ms at 4 workers, 0.42 s at 32, 1.06 s at 64, 2.5 s at 128,
    4.3 s at 256). No errors up to 64 workers; 0.2 % at 128; **9.1 % 503s at 256**. After the heaviest level the service answered
    20 of 20 at its baseline speed, no full GC, memory flat. **Two defects were found there:** all overload failures were the 3 s
    connection-pool timeout (pool of 10, not set in `application.yml`) reported as "Database unavailable" although the database was
    fine, with no `Retry-After`; and 57 turns were answered with 200 but never stored (only a WARN in the log).
    **Fixed and re-measured 2026-12-22** (`eval/load-test-2026-12-22/`, same test, same machine, VM idle): an admission limit
    (8 questions at once per pod, up to 1000 ms of waiting, then 429 + `Retry-After` before any work), a pool of 16 chosen from the numbers,
    and unstored turns that are flagged, logged at ERROR and counted. **At 256 workers, with the queue wait of 1000 ms that ships:
361 failures (9.1 %) became 0; 36 to 51 % of the requests (two runs: 35.7 % and 50.5 %) were refused with 429 after waiting up to
a second; the p95 of answers went from 4.3 s to 1.08 to 1.10 s (worst 8.9 s to 1.2 s); answers per second did not fall (114 before;
122 and 160 in the two runs, so the share refused depends on how fast that run's machine was: the spread is larger than the 15 %
seen elsewhere, and the slower run was made on a busier Mac); 0 answers unstored (57 before); the pool never had a waiter (peak use 8 of 16); no slot leaked; 0 log
errors (425 before); healthy afterwards (20 of 20, p50 10 ms, both runs).** With the 250 ms wait that first shipped (main run): 86.8 % refused,
p95 0.35 s, 127 answers a second. So **"overload shows up as 429s, not crashes" is now met in search mode on this laptop**. Checked
live on the real jar as well (`verify_live.py`, 19 of 19: the 429, its `Retry-After` and message, the page and probes staying open,
a failed session save and a failed log write each answered and flagged), and the new tests each fail when their behaviour is broken
on purpose (33 mutations, none survived). **What it costs, and what is still weak:** the queue wait is a policy and I measured both
ends. **1000 ms (chosen by the owner, shipped):** nothing is refused up to 64 workers (p95 0.5 s, where before 1.06 s), 0.9 % at
128, but every answer at saturation has waited about a second and 36 to 51 % of 256 callers are refused after waiting that second.
**250 ms (the alternative):** refusals start at about 30 callers (0.7 % at 32) and are 44 % at 64, with p95 0.35 s throughout.
Answers per second at 32 and 64 workers were 8 to 15 % lower than the old run with 250 ms (noise or a cost of shedding: not
established), and about the old value with 1000 ms. Both settings need the agreed p95 this step still lacks. **The "agreed p95 at the expected peak with headroom"
    half of this step is still open**, and the sizing is for one laptop JVM that saw 4 CPUs: **cluster bursts are recorded** (`eval/redeploy-overload-2026-12-21/`: one pod, 256 callers from the Mac through a
    port-forward; the first run, with questions I did not keep, refused 50.5 % at 127 answers a second, the saved script `burst.py` with its
    four questions refused 0.2 % at 267 a second, and in both runs the server's counters equal what the callers counted. **The refused share
    is not a constant of the gate:** it depends on how long an answer takes against the 1 s wait); **not measured:** the pod's own CPU (not sampled),
    Claude mode under real load (the slot is now given back while waiting for Claude, checked against a stand-in only), autoscaling, an open-loop arrival
    process, clients that honour `Retry-After`, two pods against Postgres, indexing or the purge during a load. To repeat the cluster burst:
    `python3 -I eval/redeploy-overload-2026-12-21/burst.py 256 20` (starts and stops its own port-forward to one pod of `k3d-platform`). To repeat
    the laptop run: `LOADTEST_K3D_CONTEXT=k3d-platform` plus a port-forward to `postgres-0` on 5433 (see the notes), or the `rag-pg` container, then
    `python3 -I eval/load-test-2026-12-20/loadtest.py` (about 8 minutes).
13. **Data retention and privacy.** Redacted questions and answers are stored in `messages`, and the PII redaction has only been
    tested on synthetic examples. Define retention, who may read the log and how a deletion request is handled, and measure
    redaction recall on real, consented data.
   **Status:** Partly. Done: a purge job with a configurable period (default 2 days, the owner's choice), an operator endpoint that
   erases one conversation, and a fix for a privacy bug found while doing this: feedback comments were stored **unredacted**
   (now redacted before they are stored and cut to length; a test with the old behaviour put back fails). Checked on a real
   Postgres (`eval/hardening-2026-12-20/verify_retention.py`, 18 checks), on a copy of the populated development database, and in
   the cluster (indexes added with rows kept, purge endpoint, redaction through the ingress): the right rows go and the right ones stay, the scheduled
   job runs by itself, only one instance purges at a time, `0` switches it off, erasing removes the live session too. Not done:
   a legal sign-off of the retention period; who may read the log (today: anyone with database access; there is no
   read endpoint); finding all of one person's conversations when they were not signed in (signed-in callers: `POST /v1/admin/owners/erase`, checked live); names are redacted only with a switch that is off in the cluster (dates of birth after a birth word, and US street addresses, are always; by pattern, not measured on real data); backups will hold deleted data until they expire (there are no backups yet, step 8); redaction recall on real data

### Phase 3: make the answers trustworthy

14. **Real content with owners.** There are 9 synthetic documents. Replace them with the insurer's approved documents (PDFs
    included), each with an owner, effective dates and state variations, and a process for changing them.
15. **Compliance and legal review.** Insurance is regulated. Statements about coverage, quotes and claims need sign-off from
    the people who know the rules; nothing in this repo is advice. Agree the required disclaimers, record-keeping and escalation
    paths, and check that the quote and claim hand-offs match them.
16. **A better gate, measured properly.** The gate answers 13 of 30 unanswerable holdout questions. Re-tune with
    cross-validation on the tuning data plus the spent holdout, then write a **fresh** holdout, ideally from real customer
    questions and not by the author of the documents. Fix the pass mark before measuring (for example "at most X of 30
    unanswerable questions answered"), then run it once.
17. **Claim-level groundedness.** `grounded` only means "cites a valid source or abstains". Add a check of each claim against its
    cited passage (an entailment model or an LLM judge) and measure that check against hand labels before relying on it.
18. **Follow-up rewrite.** Replace the rule-based follow-up handling with an LLM rewrite into a standalone question, keeping the
    rule as the fallback. Enlarge `eval/followups.tsv` first, because 26 cases is too few to judge it.
19. **Feedback loop.** Send thumbs-down answers to a review queue and turn each confirmed failure into a new eval case, so the
    eval set grows from real traffic.
    **Status:** Done in code (2026-12-23). `GET /v1/admin/reviews` lists each thumbs-down answer with its question, sources and
    comments, oldest first; `PUT /v1/admin/reviews/{messageId}` records a verdict (`wrong_answer`, `wrong_refusal`,
    `document_gap`, `not_a_problem`) and, given what was expected, returns the line to add to `eval/golden.tsv` in a pull request.
    **Limits:** adding the line is manual on purpose; the queue is deleted with the chat log after 2 days, reviewed or not (an
    alert fires when something has waited a day, and the alerts reach nobody until a mail account is set); there is no screen,
    only the API; there is no real traffic yet.

### Phase 4: roll out gradually

20. **Shadow, then canary.** Run it silently beside human agents (answers logged, not shown) and compare; then staff only; then a
    small share of customers with a one-step kill switch back to search mode or hand-off only. Widen only while the dashboards
    from step 11 stay inside their thresholds.
    **Status:** Open. The one-step switch exists (`PUT /v1/admin/mode`, every pod within 5 s); there is no shadow or canary.

### Launch gate

I would call it production only when all of these hold: Phases 0 to 2 are done and each "done when" has been shown, not
assumed; compliance sign-off is on record; the fresh-holdout result meets the bar agreed beforehand; there is an on-call owner
and a runbook for "Claude is down", "database is down", "a customer reports a wrong answer" and "spend spike"; and the rollback
and the kill switch have been exercised once.

**Where the gate stands (2026-12-22): not met.** Runbooks exist ([`docs/RUNBOOKS.md`](docs/RUNBOOKS.md)). Missing: Phases 0 to 2
in full, compliance sign-off, a fresh-holdout result against an agreed bar, and anyone on call.

## Layout

```
src/main/java/com/example/ragchat/
  config/ chat/ guard/ ingest/ embed/ retrieval/ store/ llm/ eval/ web/
src/main/resources/   application.yml, db/migration/ (Flyway migrations), static/index.html (chat UI)
data/docs/            9 synthetic documents (front-matter: title, product, state, ...)
eval/golden.tsv       evaluation questions (Q, D, B, T sets)
eval/holdout.tsv      frozen holdout, run once at the end
eval/followups.tsv     26 two-turn follow-up cases (F01-F14 baselined before the fix, F15-F26 written after it)
eval/followups_run.py  runs them against a running app (use a Claude-mode app for the real number)
eval/live-claude-2026-12-20/  the live Claude test script, run-1/2/3 numbers and the run 2 and 3 transcripts
eval/load-test-2026-12-22/    the load test again after the overload fixes, the live check of the 429 and the unstored-turn path, the mutation checks (NOTES.md first)
eval/hardening-2026-12-20/    live, cluster and startup-race checks for the limits, shared sessions, 2 replicas and data retention (NOTES.md first)
.github/              CI workflow (unit tests, golden-eval gate, container image build/smoke test/scan, release) and Dependabot
docs/                 the system design the README refers to
eval/analysis/        offline analysis, pre-registered rules, holdout run record
models/               cross-encoder files (scripts/fetch-model.sh)
study/                Week 1 lesson and labs for the LLM API basics (study/README.md)
scripts/start-db.sh   local Postgres + pgvector
scripts/deploy-k3d.sh build + deploy to a local k3d cluster, by hand
scripts/install-gitops.sh  one-time setup of automatic deployment (Argo CD) in a local k3d cluster
scripts/release.sh    run by CI: writes a release to the `deploy` branch
scripts/needs-release.sh   run by CI: skips the release for a documentation-only merge (test-needs-release.sh tests it)
argocd/               what Argo CD deploys, and what it is allowed to touch
k8s/ Dockerfile       manifests and image recipe
k8s/monitoring/       Prometheus, Grafana, the dashboard and the alert rules
data/lexicon.tsv      customer words -> document words
```
