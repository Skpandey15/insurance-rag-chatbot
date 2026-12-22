#!/usr/bin/env bash
# Restores a database backup into a NEW database, ragchat_restored, next to the live one, which is not touched.
#   ./scripts/restore-backup.sh k3d-<cluster> [ragchat-<time>.dump]      # without a file name: the newest
# Then see README, "Runbooks", for how to switch the service to it.
set -euo pipefail
CTX="${1:?usage: restore-backup.sh k3d-<cluster> [file.dump]}"
FILE="${2:-}"
case "$CTX" in k3d-*) ;; *) echo "Refusing: '$CTX' is not a local k3d context." >&2; exit 1 ;; esac
case "$FILE" in ""|ragchat-*.dump) ;; *) echo "Not a backup file name: '$FILE'" >&2; exit 1 ;; esac
K="kubectl --context $CTX -n ${NAMESPACE:-rag-chatbot}"
JOB="restore-$(date -u +%H%M%S)"

# The job is the backup job's pod with another script, so it has the same volume, rights and network access.
$K create job "$JOB" --from=cronjob/postgres-backup --dry-run=client -o json | python3 -I -c '
import json, sys
job = json.load(sys.stdin)
job["spec"]["backoffLimit"] = 0
job["metadata"].pop("ownerReferences", None)
container = job["spec"]["template"]["spec"]["containers"][0]
container["env"].append({"name": "FILE", "value": sys.argv[1]})
container["args"] = ["""
set -eu
n=0; until pg_isready -q; do n=$((n+1)); [ "$n" -lt 60 ] || { echo "database not reachable"; exit 1; }; sleep 2; done
file=${FILE:-$(ls -1 /backups/ragchat-*.dump | sort -r | head -n 1 | xargs -r basename)}
[ -n "$file" ] && [ -f "/backups/$file" ] || { echo "no such backup; there are:"; ls -1 /backups; exit 1; }
run() { psql -v ON_ERROR_STOP=1 -X -q -tA -d "$1" -c "$2"; }
exists=$(run postgres "SELECT count(*) FROM pg_database WHERE datname = \047ragchat_restored\047")
[ "$exists" = 0 ] || { echo "ragchat_restored already exists: look at it, then drop it yourself"; exit 1; }
run postgres "CREATE DATABASE ragchat_restored"
pg_restore --exit-on-error -d ragchat_restored "/backups/$file"
echo "restored $file into ragchat_restored: $(run ragchat_restored "SELECT count(*) FROM documents") documents, $(run ragchat_restored "SELECT count(*) FROM chunks") chunks"
"""]
json.dump(job, sys.stdout)
' "$FILE" | $K apply -f - >/dev/null

trap '$K delete job "$JOB" --ignore-not-found >/dev/null' EXIT
# "kubectl wait" would sit out its whole timeout on a job that has already failed, so watch for either ending.
for _ in $(seq 300); do
  ended=$($K get job "$JOB" -o jsonpath='{.status.conditions[?(@.status=="True")].type}')
  case "$ended" in
    *Complete*) $K logs "job/$JOB"; exit 0 ;;
    *Failed*) break ;;
  esac
  sleep 2
done
$K logs "job/$JOB" >&2 || true
exit 1
