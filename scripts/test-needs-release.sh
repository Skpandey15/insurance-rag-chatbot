#!/usr/bin/env bash
# Tests scripts/needs-release.sh against throwaway repositories. Run by CI in the "Unit tests" job; needs only git.
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
unset GITHUB_OUTPUT GITHUB_STEP_SUMMARY DEPLOY_BRANCH DEPLOY_REMOTE
TMP="$(mktemp -d)"
trap 'rm -rf "$TMP"' EXIT
failures=0

git init -q --bare "$TMP/remote.git"
git init -q -b main "$TMP/work"
cd "$TMP/work"
git config user.name test
git config user.email test@example.invalid
git config commit.gpgsign false
git remote add origin "$TMP/remote.git"

commit() {  # commit <path> [content]; prints the new commit
  mkdir -p "$(dirname "$1")"
  echo "${2:-$RANDOM$RANDOM}" >> "$1"
  git add -A
  git commit -q -m "change $1"
  git rev-parse HEAD
}

released() {  # released <text of the RELEASE file>: rewrites the deploy branch
  local blob tree
  blob="$(echo "$1" | git hash-object -w --stdin)"
  tree="$(printf '100644 blob %s\tRELEASE\n' "$blob" | git mktree)"
  git push -q -f origin "$(git commit-tree "$tree" -m release):refs/heads/deploy"
}

expect() {  # expect <true|false> <commit> <case>
  local got
  got="$("$ROOT/scripts/needs-release.sh" "$2" | tail -n1)" || got="the script failed"
  if [ "$got" = "release=$1" ]; then echo "ok    $3"; else echo "FAIL  $3: wanted release=$1, got $got"; failures=$((failures + 1)); fi
}

commit src/Older.java >/dev/null   # so the released commit has a parent, as in real history
base="$(commit src/App.java)"
git push -q origin main
expect true "$base" "no deploy branch yet"

released "$base"
expect true "$base" "the released commit itself (a re-run)"
expect true "$(git commit-tree "$base^{tree}" -p "$base" -m empty)" "an empty commit, the way to force a rebuild"
expect false "$(commit docs/design.md)" "docs/ only"
commit study/week1/lesson.md >/dev/null
expect false "$(commit README.md)" "docs/, study/ and README.md"

for path in data/docs/policy.md src/App.java eval/golden.json pom.xml Dockerfile k8s/app.yaml scripts/release.sh \
            .github/workflows/ci.yml docsother/x.md src/README.md; do
  git reset -q --hard "$base"
  expect true "$(commit "$path")" "$path releases"
done

git reset -q --hard "$base"
commit src/App.java >/dev/null
expect true "$(commit docs/after.md)" "code that was never released, then a docs commit"

git reset -q --hard "$base"
mkdir -p docs && git mv src/App.java docs/App.java && git commit -q -m move
expect true "$(git rev-parse HEAD)" "a file moved from src/ to docs/"

git reset -q --hard "$base"
docs="$(commit docs/x.md)"
released 0000000000000000000000000000000000000000
expect true "$docs" "the released commit is unknown"

# The allowlist is only right while the image does not take these paths in. Fail if the Dockerfile starts to.
if grep -E '^(COPY|ADD) ' "$ROOT/Dockerfile" | grep -E '[ /](docs|study|README\.md)([ /]|$)|^(COPY|ADD)( --[^ ]+)* \./? '; then
  echo "FAIL  the Dockerfile copies a path that needs-release.sh treats as not shipped"; failures=$((failures + 1))
else
  echo "ok    the Dockerfile takes in none of the skipped paths"
fi

[ "$failures" -eq 0 ] || { echo "$failures failed"; exit 1; }
