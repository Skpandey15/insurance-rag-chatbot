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
  and, only when Claude is configured, `rag_llm_breaker_open`, `rag_llm_daily_tokens_used`, `rag_llm_daily_tokens_limit`. Spring Boot adds the JVM and
  Hikari connection-pool meters. Every sample carries `application="insurance-rag-chatbot"`.
- Tag values come from closed sets (decision enum, true/false, a model name that must match a plain-name pattern, fixed words); a question's
  text never reaches a tag. Checked in a unit test (500 random decisions and model names add no series) and live (M4c, M8: 379 samples, 50 KB).

## Checks

- Unit tests: 367 (346 before + 21 new), all pass. 19 mutations (a tag dropped, raw values used as tags, no histogram, zero-token counting,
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

## What this does not cover (so a dashboard is not read wrongly)

- **No dashboard, no alerts, no tracing.** Step 11 is done only when a dashboard shows these under a load and each alert has fired in a drill.
  That needs Prometheus and Grafana in the cluster (container images: not approved, not downloaded). Tracing (OpenTelemetry) is not added: with no
  collector there is nothing to send to.
- **A scraper cannot send `X-Admin-Token` out of the box** (Prometheus sends `Authorization: Bearer`, or custom headers only in newer versions).
  When the scraper exists, either it sets that header or `AdminAccess` learns to accept a bearer token; not decided or done.
- **The latency timer only sees turns that finished.** A request refused with 429 is counted (`rag_admission_shed_total`); a request stopped at its deadline (503)
  is not counted anywhere yet, so a p95 computed from the timer alone is optimistic when deadlines are being hit.
- **The Claude meters were never seen live**: no credentials, and spending Claude credits was not approved. The breaker, token-budget and
  token-count meters are covered by unit tests only. In the cluster (search mode) they do not exist at all.
- **The first-token hook has no unit test** (it is a lambda in `ChatController`): only the live check M5 covers it. It starts at the request's
  arrival at the controller, so it includes retrieval and the answer gate, and in search mode it is not the model's first token.
- Cost per answer is tokens only; turning them into money is a dashboard formula with prices that are not in the app.
- Counters restart at zero with the pod, and each pod has its own; the monitoring system adds them up.
