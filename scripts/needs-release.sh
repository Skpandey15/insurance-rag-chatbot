#!/usr/bin/env bash
# Does this commit need a release, or has nothing that could reach the image or the cluster changed since the last one?
# Run by CI (.github/workflows/ci.yml, "Publish and release") before it pushes anything, from a full checkout of the commit.
#
#   ./scripts/needs-release.sh <commit-sha>
#
# Prints "release=true" or "release=false" (and appends it to $GITHUB_OUTPUT).
# It compares with the commit that is RELEASED (the RELEASE file on the deploy branch), not with the previous commit: if a code
# merge's release failed or has not finished, a docs merge after it must still release that code.
# Every doubt answers "true": no deploy branch, no RELEASE file, an unknown commit, no file differing at all.
set -euo pipefail

SHA="${1:?commit sha}"
BRANCH="${DEPLOY_BRANCH:-deploy}" REMOTE="${DEPLOY_REMOTE:-origin}"
# Paths that reach neither the image (see the COPY lines of the Dockerfile) nor the deploy branch (release.sh copies k8s/ only).
# An allowlist on purpose. Never add '*.md': the documents the chatbot answers from, under data/, are Markdown.
NOT_SHIPPED='^(docs/|study/|README\.md$)'
git cat-file -e "$SHA^{commit}"

answer() {
  echo "$2"
  echo "release=$1"
  if [ -n "${GITHUB_OUTPUT:-}" ]; then echo "release=$1" >> "$GITHUB_OUTPUT"; fi
  if [ -n "${GITHUB_STEP_SUMMARY:-}" ]; then echo "$2" >> "$GITHUB_STEP_SUMMARY"; fi
  exit 0
}

# ls-remote: 0 = the branch exists, 2 = it does not yet, anything else is an error and must not look like "no branch".
rc=0; git ls-remote --exit-code "$REMOTE" "refs/heads/$BRANCH" >/dev/null || rc=$?
case "$rc" in
  0) git fetch -q "$REMOTE" "refs/heads/$BRANCH" ;;
  2) answer true "Releasing: there is no $BRANCH branch yet." ;;
  *) echo "cannot reach $REMOTE (git ls-remote exit $rc)" >&2; exit 1 ;;
esac

RELEASED="$(git show FETCH_HEAD:RELEASE 2>/dev/null | head -n1 || true)"
if [ -z "$RELEASED" ] || ! git cat-file -e "$RELEASED^{commit}" 2>/dev/null; then
  answer true "Releasing: the released commit is unknown."
fi

# --no-renames: a file moved from src/ to docs/ must show as removed from src/, not only as added to docs/.
CHANGED="$(git diff --name-only --no-renames "$RELEASED" "$SHA")"
if [ -z "$CHANGED" ]; then answer true "Releasing: no file differs from the released ${RELEASED:0:7}."; fi
SHIPPED="$(grep -E -v "$NOT_SHIPPED" <<< "$CHANGED" || true)"
if [ -z "$SHIPPED" ]; then
  answer false "Not releasing: since the released ${RELEASED:0:7} only documentation changed, so the running image stays."
fi
answer true "Releasing: changed since the released ${RELEASED:0:7}, for example $(head -n1 <<< "$SHIPPED")"
