#!/usr/bin/env bash
# Builds the image and deploys the chatbot + Postgres/pgvector into a LOCAL k3d cluster, in its own namespace.
#
#   KUBE_CONTEXT=k3d-platform ./scripts/deploy-k3d.sh
#
# Safety: the context must be given explicitly and must be a k3d context. This script never uses your current
# context, so it cannot deploy to a real cluster by accident. Re-running it is safe (idempotent).
set -euo pipefail
cd "$(dirname "$0")/.."

CTX="${KUBE_CONTEXT:?set KUBE_CONTEXT to a local k3d context, e.g. KUBE_CONTEXT=k3d-platform}"
case "$CTX" in
  k3d-*) ;;
  *) echo "Refusing: '$CTX' is not a local k3d context (this script loads the image straight into k3d nodes)." >&2; exit 1 ;;
esac
CLUSTER="${CTX#k3d-}"
NS=rag-chatbot
K="kubectl --context $CTX"
IMAGE=rag-chatbot:local

# With automatic deployment set up, Argo CD would put the released image back within minutes, so this would only confuse.
if $K -n argocd get application rag-chatbot >/dev/null 2>&1; then
  echo "Refusing: Argo CD deploys rag-chatbot in this cluster and would undo a manual deploy. Merge to main instead." >&2
  echo "To go back to manual deploys: $K -n argocd delete application rag-chatbot" >&2
  exit 1
fi

echo "==> Target: context=$CTX namespace=$NS"
if [ "${SKIP_TESTS:-0}" != "1" ]; then
  echo "==> Unit tests (set SKIP_TESTS=1 to skip)"
  ./mvnw -B -ntp -q test
fi

echo "==> Building image $IMAGE"
docker build -t "$IMAGE" .

echo "==> Loading $IMAGE into k3d cluster '$CLUSTER'"
# Only our own image: bundling the multi-arch pgvector image into the same import made the whole import fail
# while k3d still printed "Successfully imported". The cluster pulls the database image from Docker Hub itself.
k3d image import "$IMAGE" -c "$CLUSTER"
# k3d can report success after a failed import, so check the node really has the image.
# (no `grep -q`: it exits early, SIGPIPEs crictl, and pipefail would then report a false failure)
if ! docker exec "k3d-$CLUSTER-server-0" crictl images 2>/dev/null | grep "rag-chatbot" >/dev/null; then
  echo "Image $IMAGE is not on the cluster node after import; aborting." >&2
  exit 1
fi

echo "==> Applying manifests"
./scripts/ensure-secrets.sh "$CTX"
EXISTED=0; $K -n "$NS" get deploy rag-chatbot >/dev/null 2>&1 && EXISTED=1
$K apply -f k8s/postgres.yaml -f k8s/app.yaml -f k8s/pdb.yaml -f k8s/networkpolicy.yaml -f k8s/ingress.yaml
$K apply -k k8s/monitoring
# Same image tag, new content: restart so the pod picks up the freshly loaded image.
[ "$EXISTED" = "1" ] && $K -n "$NS" rollout restart deploy/rag-chatbot

echo "==> Waiting for rollout"
$K -n "$NS" rollout status sts/postgres --timeout=180s
$K -n "$NS" rollout status deploy/rag-chatbot --timeout=240s

# Where the cluster's existing Traefik ingress is reachable from this machine:
# k3d maps a host port to the loadbalancer's port 80 (18081 on k3d-platform).
HOST_PORT="$(docker port "k3d-$CLUSTER-serverlb" 80/tcp 2>/dev/null | head -n1 | sed 's/.*://')"
URL="http://rag.demo.localhost${HOST_PORT:+:$HOST_PORT}"

cat <<MSG

Deployed through the cluster's existing Traefik ingress (host rag.demo.localhost). Open:
  $URL
(*.localhost resolves to 127.0.0.1 by itself; no /etc/hosts edit and no port-forward needed.)

Admin calls are NOT routed through the ingress (only the chat UI, /v1/chat* and /v1/feedback are). Reach them
through a port-forward, with the token:
  kubectl --context $CTX -n $NS port-forward deploy/rag-chatbot 18765:8765 &
  TOKEN=\$(kubectl --context $CTX -n $NS get secret rag-chatbot-secrets -o jsonpath='{.data.admin-token}' | base64 -d)
  curl -H "X-Admin-Token: \$TOKEN" http://127.0.0.1:18765/v1/admin/eval.txt

Remove everything:  kubectl --context $CTX delete namespace $NS
MSG
