#!/usr/bin/env bash
# Points the chatbot's alerts at a mailbox. The address and the password go into a Secret in your cluster, never into git.
#   ./scripts/set-alert-email.sh k3d-<cluster> you@example.com
# It asks for the password of the SENDING account (by default the same address). For Gmail that must be an "app password"
# (https://myaccount.google.com/apppasswords, needs 2-Step Verification), not your normal password.
# Other senders: SMTP_HOST=host:port SMTP_USER=address ./scripts/set-alert-email.sh ...
set -euo pipefail
CTX="${1:?usage: set-alert-email.sh k3d-<cluster> you@example.com}"
TO="${2:?usage: set-alert-email.sh k3d-<cluster> you@example.com}"
case "$CTX" in k3d-*) ;; *) echo "Refusing: '$CTX' is not a local k3d context." >&2; exit 1 ;; esac
NS="${NS:-rag-chatbot}"
SMTP_HOST="${SMTP_HOST:-smtp.gmail.com:587}"
SMTP_USER="${SMTP_USER:-$TO}"
SMTP_STARTTLS="${SMTP_STARTTLS:-MandatoryStartTLS}"
for a in "$TO" "$SMTP_USER"; do
  [[ "$a" =~ ^[^[:space:]@]+@[^[:space:]@]+\.[^[:space:]@]+$ ]] || { echo "Not an email address: $a" >&2; exit 1; }
done
K="kubectl --context $CTX -n $NS"
printf 'App password for %s (nothing is shown as you type): ' "$SMTP_USER" >&2
IFS= read -r -s PASSWORD || true
echo >&2
PASSWORD="${PASSWORD//[[:space:]]/}"        # Gmail shows it in groups of four
[ -n "$PASSWORD" ] || { echo "No password given; nothing changed." >&2; exit 1; }

b64() { printf '%s' "$1" | base64 | tr -d '\n'; }   # printf is built into the shell: the password is never a program argument
{
  printf 'apiVersion: v1\nkind: Secret\nmetadata:\n  name: rag-chatbot-alert-email\ntype: Opaque\ndata:\n'
  printf '  %s: %s\n' \
    ALERT_EMAIL_TO "$(b64 "$TO")" \
    GF_SMTP_ENABLED "$(b64 true)" \
    GF_SMTP_HOST "$(b64 "$SMTP_HOST")" \
    GF_SMTP_USER "$(b64 "$SMTP_USER")" \
    GF_SMTP_PASSWORD "$(b64 "$PASSWORD")" \
    GF_SMTP_FROM_ADDRESS "$(b64 "$SMTP_USER")" \
    GF_SMTP_FROM_NAME "$(b64 'CTA RAG Chatbot alerts')" \
    GF_SMTP_STARTTLS_POLICY "$(b64 "$SMTP_STARTTLS")"
} | $K apply --server-side --force-conflicts -f - >/dev/null
unset PASSWORD
echo "Saved. Restarting Grafana so that it reads it (about a minute)..."
$K delete pod -l app=grafana --wait=true >/dev/null
$K rollout status deployment/grafana --timeout=300s >/dev/null
# Send one test mail now, so that a wrong password shows at once and not on the day something breaks.
PFLOG="$(mktemp)"
$K port-forward svc/grafana :3000 >"$PFLOG" 2>&1 &
PF=$!
trap '{ kill "$PF" && wait "$PF"; } 2>/dev/null || true; rm -f "$PFLOG"' EXIT
PORT=""
for _ in 1 2 3 4 5 6 7 8 9 10 11 12 13 14 15; do
  PORT="$(sed -n 's/^Forwarding from 127\.0\.0\.1:\([0-9]*\).*/\1/p' "$PFLOG" | head -1)"
  [ -n "$PORT" ] && break
  sleep 1
done
[ -n "$PORT" ] || { echo "Saved, but Grafana could not be reached to send the test mail." >&2; exit 1; }
ADMIN="$($K get secret rag-chatbot-monitoring -o jsonpath='{.data.grafana-admin-password}' | base64 -d)"
grafana() { printf 'user = "admin:%s"\n' "$ADMIN" | curl -s --max-time 60 -K - "$@"; }
API="http://127.0.0.1:$PORT/apis/notifications.alerting.grafana.app/v1beta1/namespaces/default/receivers"
NAME="$(grafana "$API" | python3 -I -c 'import json,sys; print(next(r["metadata"]["name"] for r in json.load(sys.stdin)["items"] if r["spec"]["title"] == "owner-email"))')"
BODY="$(python3 -I -c 'import json,sys; print(json.dumps({
  "integration": {"uid": "owner-email", "type": "email", "version": "v1", "settings": {"addresses": sys.argv[1], "singleEmail": True}},
  "alert": {"labels": {"alertname": "TestMail"}, "annotations": {"summary": "A test from set-alert-email.sh. Nothing is wrong."}}}))' "$TO")"
RESULT="$(grafana -H 'Content-Type: application/json' -d "$BODY" "$API/$NAME/test")"
case "$RESULT" in
  *'"status":"success"'*) echo "A test mail was sent to $TO. Look in the inbox and in spam." ;;
  *) echo "Saved, but the test mail failed: $RESULT" >&2; exit 1 ;;
esac
