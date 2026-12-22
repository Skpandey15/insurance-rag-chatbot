#!/usr/bin/env bash
# Creates the namespace and, once, the Secret with random database and admin credentials. Neither is in git.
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
    --from-literal=admin-token="$(openssl rand -hex 24)" >/dev/null
fi
