#!/usr/bin/env bash
# Sets up automatic deployment in a LOCAL k3d cluster: installs Argo CD and points it at this repository's `deploy` branch.
# Run once per cluster; re-running it is safe. After it, merging to main is all it takes to deploy.
#
#   KUBE_CONTEXT=k3d-platform ./scripts/install-gitops.sh
#
# Like deploy-k3d.sh it needs an explicit k3d context and never uses your current one.
set -euo pipefail
cd "$(dirname "$0")/.."

CTX="${KUBE_CONTEXT:?set KUBE_CONTEXT to a local k3d context, e.g. KUBE_CONTEXT=k3d-platform}"
case "$CTX" in k3d-*) ;; *) echo "Refusing: '$CTX' is not a local k3d context." >&2; exit 1 ;; esac
K="kubectl --context $CTX"

# Pinned version and checksum: change both together.
ARGOCD_VERSION=v3.6.7
ARGOCD_SHA256=d66136c93d0bb5af563e5dc784dfdf1276e13a2e2dbcd559454c84ebebcfbb04

git ls-remote --exit-code https://github.com/Skpandey15/insurance-rag-chatbot.git refs/heads/deploy >/dev/null \
  || { echo "There is no deploy branch yet: CI creates it on the first merge to main." >&2; exit 1; }

TMP="$(mktemp -d)"; trap 'rm -rf "$TMP"' EXIT
curl -fsSL -o "$TMP/install.yaml" "https://raw.githubusercontent.com/argoproj/argo-cd/$ARGOCD_VERSION/manifests/install.yaml"
echo "$ARGOCD_SHA256  $TMP/install.yaml" | shasum -a 256 -c - >/dev/null

echo "==> Namespace and secret for the app"
./scripts/ensure-secrets.sh "$CTX"

echo "==> Argo CD $ARGOCD_VERSION"
$K create namespace argocd --dry-run=client -o yaml | $K apply -f -
$K apply -n argocd --server-side --force-conflicts -f "$TMP/install.yaml" >/dev/null
# Not used here (no SSO, no notifications, no ApplicationSets): off.
$K -n argocd scale deploy argocd-dex-server argocd-notifications-controller argocd-applicationset-controller --replicas=0
for d in argocd-redis argocd-repo-server argocd-server; do $K -n argocd rollout status "deploy/$d" --timeout=300s; done
$K -n argocd rollout status sts/argocd-application-controller --timeout=300s

echo "==> The application"
$K apply -f argocd/project.yaml -f argocd/application.yaml

cat <<MSG

Argo CD now deploys the deploy branch into rag-chatbot. Watch it:
  kubectl --context $CTX -n argocd get application rag-chatbot -w
UI (not exposed through the ingress; user "admin", password in the Secret argocd-initial-admin-secret):
  kubectl --context $CTX -n argocd port-forward svc/argocd-server 18443:443     # then https://localhost:18443

Stop automatic deployment (the app keeps running):  kubectl --context $CTX -n argocd delete application rag-chatbot
MSG
