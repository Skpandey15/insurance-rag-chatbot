#!/usr/bin/env bash
# Puts a restored database in the live one's place. Run scripts/restore-backup.sh first and look at what it restored.
# Nothing is deleted: the old database is kept as ragchat_replaced_<time>.
#   ./scripts/switch-to-restored.sh k3d-<cluster>
# The app reconnects by itself; questions asked during the switch (a few seconds) fail.
set -euo pipefail
CTX="${1:?usage: switch-to-restored.sh k3d-<cluster>}"
case "$CTX" in k3d-*) ;; *) echo "Refusing: '$CTX' is not a local k3d context." >&2; exit 1 ;; esac
DB="${DB:-ragchat}"
[[ "$DB" =~ ^[a-z_]+$ ]] || { echo "not a database name: '$DB'" >&2; exit 1; }
OLD="${DB}_replaced_$(date -u +%Y%m%d%H%M%S)"
run() { kubectl --context "$CTX" -n "${NAMESPACE:-rag-chatbot}" exec postgres-0 -c postgres -- psql -U rag -d postgres -v ON_ERROR_STOP=1 -X -q -tA "$@"; }

[ "$(run -c "SELECT count(*) FROM pg_database WHERE datname = '${DB}_restored'")" = 1 ] \
  || { echo "There is no ${DB}_restored database: run scripts/restore-backup.sh first." >&2; exit 1; }

# No new connections, end the open ones, then swap the names. If a step fails, let the live database take connections again.
trap 'run -c "ALTER DATABASE $DB WITH ALLOW_CONNECTIONS true" >/dev/null 2>&1 || true' EXIT
run -c "ALTER DATABASE $DB WITH ALLOW_CONNECTIONS false"
run -c "SELECT pg_terminate_backend(pid) FROM pg_stat_activity WHERE datname IN ('$DB', '${DB}_restored')" >/dev/null
run -c "ALTER DATABASE $DB RENAME TO $OLD"
run -c "ALTER DATABASE ${DB}_restored RENAME TO $DB"
echo "Now serving the restored database. The previous one is kept as $OLD (it takes no connections)."
