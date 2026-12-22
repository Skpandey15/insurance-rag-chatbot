# Alert mail through Grafana (2026-12-22)

One Grafana rule reads Prometheus's `ALERTS` series and mails what is firing; no new image was needed. Tested on the k3d cluster in
a throwaway namespace (`rag-alerttest`, a copy of `k8s/monitoring/` without the ingress), with `sink.pl` as both the mail server and,
later, one fake healthy copy of the chatbot. Recipient `alerts-test@example.com`; the namespace was deleted afterwards.

| Step | Result |
|---|---|
| Grafana started with no mail Secret | ready, no error lines |
| `set-alert-email.sh` with a made-up password | Secret written (spaces removed), Grafana restarted, contact point shows the address |
| No copy of the chatbot | `[FIRING:1] ChatbotDown ... critical` mailed |
| A fake copy appears | `[RESOLVED] ChatbotDown` 5 minutes after the first mail; `ChatbotCopyMissing ... warning` followed |
| Prometheus scaled to 0 | `DatasourceError` mailed in under a minute: "Grafana cannot ask Prometheus, so the alerts are not being checked." |
| Script with an unreachable mail server | "the test mail failed: ... i/o timeout", exit 1 |
| Script with `aws-dev`, or a bad address | refused, exit 1 |
| From a pod to `smtp.gmail.com:587` | connects; STARTTLS offered (greeting only, no login) |

Found by the test and fixed: Grafana fills in environment variables in the contact point but not inside a rule, so `$$1` and
`$$labels` in the rule would have been mailed literally. The first version of the Prometheus-down mail said "[no value] is firing".

**Not tested:** signing in to a real mail server (the sink offers no STARTTLS or AUTH), so a real app password is first proven by the
script's own test mail. Nothing is sent while Grafana, the cluster or the computer is down.
