#!/usr/bin/env bash
# Calls an operator endpoint of the running app. Those are not reachable from outside the cluster, so this opens a port-forward
# for the one request. The admin token is read from the cluster and never printed or put on a command line.
#   ./scripts/admin.sh k3d-<cluster> GET /v1/admin/mode
#   ./scripts/admin.sh k3d-<cluster> PUT /v1/admin/mode '{"mode":"search_only"}'
set -euo pipefail
CTX="${1:?usage: admin.sh k3d-<cluster> METHOD PATH [JSON]}" METHOD="${2:?method}" URL_PATH="${3:?path}" BODY="${4:-}"
case "$CTX" in k3d-*) ;; *) echo "Refusing: '$CTX' is not a local k3d context." >&2; exit 1 ;; esac
K="kubectl --context $CTX -n rag-chatbot"
LOG="$(mktemp)"
$K port-forward deploy/rag-chatbot :8765 >"$LOG" 2>&1 & PF=$!
trap 'kill $PF 2>/dev/null; wait $PF 2>/dev/null; rm -f "$LOG"' EXIT
PORT=""
for _ in $(seq 100); do
  PORT="$(sed -n 's/^Forwarding from 127\.0\.0\.1:\([0-9]*\) .*/\1/p' "$LOG" | head -n 1)"
  [ -n "$PORT" ] && break
  sleep 0.1
done
[ -n "$PORT" ] || { cat "$LOG" >&2; exit 1; }
# With personal sign-in on (app.admin-auth.mode=jwt), export ADMIN_JWT with your own token; otherwise the shared one is read.
if [ -n "${ADMIN_JWT:-}" ]; then
  AUTH="Authorization: Bearer $ADMIN_JWT"
else
  AUTH="X-Admin-Token: $($K get secret rag-chatbot-secrets -o jsonpath='{.data.admin-token}' | base64 -d)"
fi
printf '%s' "$AUTH" \
  | curl -sS -X "$METHOD" -H @- -H 'Content-Type: application/json' ${BODY:+--data "$BODY"} -w '\nHTTP %{http_code}\n' \
      "http://127.0.0.1:$PORT$URL_PATH"
