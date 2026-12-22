#!/usr/bin/env bash
# Creates the namespace and, once each, the Secrets with random credentials: database (owner and app) and admin, then
# monitoring. None is in git.
#   ./scripts/ensure-secrets.sh k3d-<cluster>
set -euo pipefail
cd "$(dirname "$0")/.."
CTX="${1:?usage: ensure-secrets.sh k3d-<cluster>}"
case "$CTX" in k3d-*) ;; *) echo "Refusing: '$CTX' is not a local k3d context." >&2; exit 1 ;; esac
K="kubectl --context $CTX"
NS=rag-chatbot
$K apply -f k8s/namespace.yaml
if ! $K -n "$NS" get secret rag-chatbot-secrets >/dev/null 2>&1; then
  echo "    creating secret rag-chatbot-secrets with random values (never printed)"
  $K -n "$NS" create secret generic rag-chatbot-secrets \
    --from-literal=db-password="$(openssl rand -hex 16)" \
    --from-literal=db-app-password="$(openssl rand -hex 16)" \
    --from-literal=admin-token="$(openssl rand -hex 24)" >/dev/null
fi
# A cluster set up before the app had its own database user: add that password to the existing Secret.
if [ -z "$($K -n "$NS" get secret rag-chatbot-secrets -o jsonpath='{.data.db-app-password}')" ]; then
  echo "    adding db-app-password to rag-chatbot-secrets (random, never printed)"
  printf '{"stringData":{"db-app-password":"%s"}}' "$(openssl rand -hex 16)" \
    | $K -n "$NS" patch secret rag-chatbot-secrets --type merge --patch-file /dev/stdin >/dev/null
fi
if ! $K -n "$NS" get secret rag-chatbot-monitoring >/dev/null 2>&1; then
  echo "    creating secret rag-chatbot-monitoring (the metrics token and the Grafana password; never printed)"
  $K -n "$NS" create secret generic rag-chatbot-monitoring \
    --from-literal=metrics-token="$(openssl rand -hex 24)" \
    --from-literal=grafana-admin-password="$(openssl rand -hex 16)" >/dev/null
fi
