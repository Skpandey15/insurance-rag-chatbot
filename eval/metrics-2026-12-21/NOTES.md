# Metrics endpoint, 2026-12-21 (README step 11, the metrics half)

## What was added

- Dependencies (approved): `spring-boot-starter-actuator` (4.2.1) and `micrometer-registry-prometheus` (1.18.1, Spring Boot's own version list).
- `GET /v1/admin/metrics`: Prometheus text, under the same guard as every `/v1/admin/**` route (admin token, or loopback when none is set),
  not routed by the ingress. **No actuator endpoint is served**: `management.endpoints.web.exposure.exclude: "*"` and
  `discovery.enabled: false`. The live check found the second setting was needed: with only the first, `GET /actuator` still answered 200
  with the links page (`verify_metrics_live_run1_actuator_discovery_page.txt` is that run, kept as it was).
- Meters (names as Prometheus shows them): `rag_chat_answers_total{decision,degraded,handoff}`, `rag_chat_latency_seconds` (histogram
  buckets, so p95 is computed by the monitoring system), `rag_chat_first_token_seconds` (streamed chats only), `rag_llm_tokens_total{direction,model}`,
  `rag_feedback_total{rating}`, `rag_chat_unstored_answers_total`, `rag_chat_turns_not_stored_total`, `rag_admission_{limit,in_flight,waiting,admitted_total,shed_total}`,
  `rag_chat_deadline_exceeded_total{endpoint}`, Spring Boot's `http_server_requests_seconds` (what a caller waited, by route and status; ten explicit
  buckets in `application.yml`) and, only when Claude is configured, `rag_llm_breaker_open`, `rag_llm_daily_tokens_used`, `rag_llm_daily_tokens_limit`. Spring Boot adds the JVM and
  Hikari connection-pool meters. Every sample carries `application="insurance-rag-chatbot"`.
- Tag values come from closed sets (decision enum, true/false, a model name that must match a plain-name pattern, fixed words); a question's
  text never reaches a tag. Checked in a unit test (500 random decisions and model names add no series) and live (M4c, M8: 379 samples, 50 KB).

## Checks

- Unit tests: first version 367 (346 before + 21 new); after the review below see "After review". All pass. 19 mutations (a tag dropped, raw values used as tags, no histogram, zero-token counting,
  thumbs swapped, each admission meter reading the wrong field, breaker inverted, the route moved off `/v1/admin`, the actuator exposed or its
  discovery page on, ChatService or FeedbackController no longer reporting) were applied one at a time: **19 caught, 0 survived**.
- Live, real jar against the cluster's Postgres, search mode, admission limit set to one slot with no waiting (`verify_metrics_live.py`,
  output `verify_metrics_live.txt`): **16 of 16**. Highlights: 401/401/200 for no token, wrong token, right token; every `/actuator/**` path 404;
  four sequential chats give answers == 4 and latency count == 4 with buckets; one streamed chat gives first-token count == 1 (sync chats are
  not in it); thumbs up and down counted, a bad rating and an unknown message are not; **a burst of 16 on one slot: callers saw 1 answer and 15
  refusals, the server's counters were admitted +1 and shed +15**; no ERROR line in the application log.
- Through the cluster's ingress `/v1/admin/metrics` and `/actuator/prometheus` answer 404 (the ingress has no route for them). That was
  read with curl against the pod that is running now, which is the OLD image; the 404 comes from Traefik, so it does not depend on the image, but
  `verify_cluster.py` was not re-run and was not changed.

## After review (Sourcery's seven comments on PR #22, each checked rather than assumed)

| Comment | Verdict | What was done |
|---|---|---|
| Admission gauges built from a lambda go NaN after garbage collection | **Wrong for this Micrometer** (my own note said the same; I had not checked). `Gauge.builder(name, Supplier)` calls `strongReference(true)` itself in 1.18.1 (bytecode), and a probe (`gcprobe`) read 7.0 after five collections. | Nothing to fix. A test now pins it: after garbage collection the three gauges still read the gate, with a control gauge built the weak way that must read NaN (skipped, not passed, if the collector does not clear it). Three mutations that rewrite a gauge in the weak form are caught. My first "fix" (adding `strongReference(true)`) survived all three mutations, which is how the claim was found to be wrong. |
| `rag_admission_in_flight` reads 0 when the limit is 0 | **Right** | `ChatAdmission` now counts permits held whether or not there is a limit. An older test had pinned the wrong behaviour (1,000 admitted, in flight 0) and was corrected. Plus a concurrency test: the count never reads above the limit. |
| Latency histogram understates what callers wait | **Right** | `rag_chat_latency_seconds` is documented as service time (after admission, before the turn is saved). Caller time is Boot's `http_server_requests_seconds`, which now has buckets; live check M10 shows it counts 5 x 200 and 15 x 429 in a burst where the callers saw exactly that. |
| First token counted before the send succeeds | **Right** | Recorded after `send` returns; a stream that is already closed records nothing (tested with a closed emitter). It means "accepted by the servlet response", not "seen by the client". |
| M4c checks three words, a different prompt could leak unnoticed | **Right** | M4c now checks the whole questions as well as their words. |
| Actuator checks read the YAML / probe six URLs | **Right** | `ActuatorExposureTest` builds Spring's actuator wiring with the real `application.yml` and asks it which web endpoints it would serve: none. A control case with exposure switched on finds `beans, env, info`; `include=*` alone still finds none (exclude wins). |
| Claude tokens used before a failed stream are not counted | **Right, and not fixable here** | Documented in `ChatMetrics`, here and in the README: the token total can understate spend; the invoice is the authority. Claude mode has never been run, so this has not been compared with a bill. |

Also closed: a request stopped at its deadline is now counted, `rag_chat_deadline_exceeded_total{endpoint="sync"|"stream"}` (a streamed one is HTTP 200 with an
error event, so only a counter sees it; the sync one is a 503 and also shows in `http_server_requests_seconds`).

Checks after review: 390 tests (after the rebase onto the redaction fix), 25 mutations in two rounds (19 + 13, of which 3 were redone: see the first row above), the live script now 21 of 21 (`verify_metrics_live.txt`; the 16-check output
from before the review is kept as `verify_metrics_live_before_review_fixes.txt`).

## What this does not cover (so a dashboard is not read wrongly)

- **No dashboard, no alerts, no tracing.** Step 11 is done only when a dashboard shows these under a load and each alert has fired in a drill.
  That needs Prometheus and Grafana in the cluster (container images: not approved, not downloaded). Tracing (OpenTelemetry) is not added: with no
  collector there is nothing to send to.
- **A scraper cannot send `X-Admin-Token` out of the box** (Prometheus sends `Authorization: Bearer`, or custom headers only in newer versions).
  When the scraper exists, either it sets that header or `AdminAccess` learns to accept a bearer token; not decided or done.
- **`rag_chat_latency_seconds` is service time, not caller time** (see above): use `http_server_requests_seconds` for a latency objective.
- **The Claude meters were never seen live**: no credentials, and spending Claude credits was not approved. The breaker, token-budget and
  token-count meters are covered by unit tests only. In the cluster (search mode) they do not exist at all. Token counts omit Claude's
  usage in a stream that failed part-way.
- **The first-token time** starts at the request's arrival at the controller, so it includes retrieval and the answer gate, and in search mode it
  is not the model's first token.
- Cost per answer is tokens only; turning them into money is a dashboard formula with prices that are not in the app.
- Counters restart at zero with the pod, and each pod has its own; the monitoring system adds them up.
- `http_server_requests_seconds` was only read against a local jar in search mode with three routes; its series count under real traffic (many
  status and outcome combinations) was not measured beyond the 478 samples of the live check.
