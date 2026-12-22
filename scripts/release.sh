#!/usr/bin/env bash
# Writes one release to the `deploy` branch: the manifests of a commit, with its image pinned by digest. Argo CD follows that
# branch. Run by CI (.github/workflows/ci.yml, "Publish and release") from a full checkout of the released commit.
#
#   ./scripts/release.sh <commit-sha> <image-repository> <sha256:digest>
#
# Refuses to go backwards: merges finish CI in any order, so a release of an older commit than the deployed one is skipped.
# A file named HOLD on the deploy branch stops releases (used during a rollback, see README).
set -euo pipefail

SHA="${1:?commit sha}" IMAGE="${2:?image repository}" DIGEST="${3:?image digest}"
BRANCH="${DEPLOY_BRANCH:-deploy}" REMOTE="${DEPLOY_REMOTE:-origin}"
[[ "$DIGEST" =~ ^sha256:[0-9a-f]{64}$ ]] || { echo "not a digest: '$DIGEST'" >&2; exit 1; }
git cat-file -e "$SHA^{commit}"

say() { echo "$*"; if [ -n "${GITHUB_STEP_SUMMARY:-}" ]; then echo "$*" >> "$GITHUB_STEP_SUMMARY"; fi; }

REPO_DIR="$PWD"
TMP="$(mktemp -d)"
trap 'cd "$REPO_DIR"; git worktree remove --force "$TMP/wt" >/dev/null 2>&1 || true; rm -rf "$TMP"' EXIT

for attempt in 1 2 3 4 5; do
  cd "$REPO_DIR"
  git worktree remove --force "$TMP/wt" >/dev/null 2>&1 || true
  # ls-remote: 0 = the branch exists, 2 = it does not yet, anything else is an error and must not look like "no branch".
  rc=0; git ls-remote --exit-code "$REMOTE" "refs/heads/$BRANCH" >/dev/null || rc=$?
  case "$rc" in
    0) git fetch -q "$REMOTE" "refs/heads/$BRANCH"
       git worktree add -q --detach "$TMP/wt" FETCH_HEAD ;;
    2) git worktree add -q --detach "$TMP/wt" "$SHA"
       git -C "$TMP/wt" checkout -q --orphan "release-$$-$attempt"
       git -C "$TMP/wt" rm -q -rf . ;;
    *) echo "cannot reach $REMOTE (git ls-remote exit $rc)" >&2; exit 1 ;;
  esac

  if [ -f "$TMP/wt/HOLD" ]; then
    say "::warning::Releases are on hold ($(head -n1 "$TMP/wt/HOLD")). Image for $SHA is published but NOT deployed."
    exit 0
  fi
  if [ -f "$TMP/wt/RELEASE" ]; then
    DEPLOYED="$(head -n1 "$TMP/wt/RELEASE")"
    if [ "$DEPLOYED" != "$SHA" ] && git merge-base --is-ancestor "$SHA" "$DEPLOYED" 2>/dev/null; then
      say "Skipped: $SHA is older than the released $DEPLOYED."
      exit 0
    fi
  fi

  rm -rf "$TMP/wt/k8s"
  mkdir -p "$TMP/wt/k8s"
  git archive "$SHA" k8s | tar -x -C "$TMP/wt"
  cat >> "$TMP/wt/k8s/kustomization.yaml" <<YAML

# ---- appended by scripts/release.sh ----
images:
  - name: rag-chatbot
    newName: $IMAGE
    digest: $DIGEST
patches:
  - target: { kind: Deployment, name: rag-chatbot }
    patch: |-
      - op: add
        path: /spec/template/metadata/annotations
        value: { release/commit: "$SHA" }
YAML
  echo "$SHA" > "$TMP/wt/RELEASE"
  cat > "$TMP/wt/README.md" <<MD
Releases of the chatbot, written by CI (\`scripts/release.sh\` on main). Argo CD deploys what is here.
Edit by hand only to roll back or to hold releases: see "Automatic deployment" in the README on main.
MD

  git -C "$TMP/wt" add -A
  if git -C "$TMP/wt" diff --cached --quiet; then
    say "Nothing to release: $BRANCH already holds $SHA with this image."
    exit 0
  fi
  git -C "$TMP/wt" commit -q -m "Release ${SHA:0:7}: $(git log -1 --format=%s "$SHA")" -m "commit $SHA" -m "image $IMAGE@$DIGEST"
  # Push from the main checkout, where CI's credentials are set up; the worktree shares its objects.
  RELEASE_COMMIT="$(git -C "$TMP/wt" rev-parse HEAD)"
  if git push -q "$REMOTE" "$RELEASE_COMMIT:refs/heads/$BRANCH"; then
    say "Released $SHA ($DIGEST) to the $BRANCH branch."
    exit 0
  fi
  echo "push rejected (another release got there first?), retrying ($attempt)"
  sleep $((attempt * 2))
done
echo "could not write the $BRANCH branch" >&2
exit 1
