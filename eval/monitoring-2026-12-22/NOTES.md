# Prometheus and Grafana in the cluster (2026-12-22)

What was added: `k8s/monitoring/` (Prometheus 3.17.0, Grafana 13.4.0, both pinned by digest), ten alert rules, one dashboard,
a read-only metrics token in the app, and counters that start at zero. How to use it: README, "Monitoring".

## Checks before the merge

Run against the real manifests in a throw-away namespace (`rag-montest`, `render_test.py`: no ingress, a locally built image,
anonymous read access so no password had to be typed), then removed.

| Check | Result |
|---|---|
| Unit tests | 508, 0 failures, 1 skipped |
| Metrics-token guard broken five ways (`mutate_guard.py`) | 5 of 5 caught |
| `promtool check config`, `promtool test rules alerts_test.yml` (all ten fire; a healthy half hour fires none) | passed |
| Prometheus targets | both app pods up, using the metrics token |
| Every dashboard query after real traffic (`traffic.py`, `check_dashboard.py`) | data on all panels but two: no alert was firing, and there is no Claude |
| Database pod calling Prometheus | blocked by the NetworkPolicy (the same pod could reach the app port) |
| Grafana log | no errors, no plugin downloads |
| Live: one app copy removed (`fire.py`) | `ChatbotCopyMissing` pending at once, firing about 5 minutes later |
| Live: both copies removed | `ChatbotDown` pending within a minute, firing about 2 minutes later |
| Live: both copies restored | no alerts left within 2 minutes |

`promtool` was run inside the Prometheus pod (`TMPDIR=/prometheus`, its `/tmp` is read-only).

## Weak points

- **Nobody is notified.** No Alertmanager, no contact point.
- The thresholds are guesses; nothing was tuned against real traffic.
- "Answers (24 h)" is Prometheus's estimate from samples: 48 answers sent showed as about 50 to 54.
- The first answer of a decision is missing from the answer-time graph after a pod starts.
- Claude panels and alerts have only been tested with made-up series.
- No tracing, no log collection, no Postgres or Traefik metrics. Nothing watches Prometheus.
- One Prometheus on a local volume: if the cluster goes, the history goes.
- The two third-party images are not scanned by CI.
