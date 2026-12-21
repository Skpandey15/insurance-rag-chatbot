#!/usr/bin/env bash
# Checks the schema.sql startup-lock fix against the REAL Postgres in the local k3d cluster, in scratch databases only
# (ragchat_sl_old, ragchat_sl_new, ragchat_sl_hold); the app's own database `ragchat` is never touched. It only runs psql
# inside pod postgres-0 through the explicit context below and drops its scratch databases at the end.
#   bash eval/schema-lock-2026-12-21/verify_schema_lock.sh
set -u
CTX=k3d-platform; NS=rag-chatbot
HERE="$(cd "$(dirname "$0")" && pwd)"
OLD="$HERE/schema_before.sql"                       # schema.sql as it was before the change (copy of git HEAD at the time)
NEW="$HERE/../../src/main/resources/schema.sql"
pass=0; fail=0
psql_() { kubectl --context "$CTX" --request-timeout=60s -n "$NS" exec -i postgres-0 -c postgres -- psql -U rag -X -q -v ON_ERROR_STOP=1 "$@" 2>&1 | grep -v '^Defaulted'; return "${PIPESTATUS[0]}"; }
check() { if [ "$2" = "1" ]; then echo "PASS $1  [$3]"; pass=$((pass+1)); else echo "FAIL $1  [$3]"; fail=$((fail+1)); fi; }
now() { python3 -c 'import time; print(time.time())'; }
catalog() { psql_ -d "$1" -tA -c "select 'col '||table_name||'.'||column_name||' '||data_type from information_schema.columns where table_schema='public' union all select 'idx '||indexdef from pg_indexes where schemaname='public' order by 1"; }

for d in ragchat_sl_old ragchat_sl_new ragchat_sl_hold; do psql_ -d postgres -c "drop database if exists $d" >/dev/null; psql_ -d postgres -c "create database $d" >/dev/null; done

# S1 fresh database, new script, twice (idempotent)
psql_ -d ragchat_sl_new < "$NEW" >/dev/null; r1=$?
psql_ -d ragchat_sl_new < "$NEW" >/dev/null; r2=$?
check "S1 new schema.sql runs on an empty database and again on the same one" "$([ $r1 = 0 ] && [ $r2 = 0 ] && echo 1 || echo 0)" "exit codes $r1,$r2"

# S2 same columns and indexes as the old script produces
psql_ -d ragchat_sl_old < "$OLD" >/dev/null
catalog ragchat_sl_old > /tmp/sl_old.cat; catalog ragchat_sl_new > /tmp/sl_new.cat
n=$(wc -l < /tmp/sl_new.cat | tr -d ' ')
check "S2 new script creates exactly the columns and indexes the old script creates" "$(cmp -s /tmp/sl_old.cat /tmp/sl_new.cat && echo 1 || echo 0)" "$n catalog lines compared"

# S3 helpers leave nothing behind
left=$(psql_ -d ragchat_sl_new -tA -c "select count(*) from pg_proc where proname like 'ensure\\_%'")
check "S3 the pg_temp helper functions leave nothing in the database" "$([ "$left" = "0" ] && echo 1 || echo 0)" "functions left: $left"

# S4 upgrade path: a database from an older build (columns and indexes missing) gets them back
psql_ -d ragchat_sl_new -c "alter table sessions drop column owner, drop column subject; alter table conversations drop column owner; drop index messages_created_idx, feedback_msg_idx, chunks_filter_idx, sessions_updated_idx" >/dev/null
psql_ -d ragchat_sl_new < "$NEW" >/dev/null; r=$?
catalog ragchat_sl_new > /tmp/sl_new2.cat
check "S4 a database missing 3 columns and 4 indexes is brought back to the full schema" "$([ $r = 0 ] && cmp -s /tmp/sl_old.cat /tmp/sl_new2.cat && echo 1 || echo 0)" "exit $r"

# S5/S6 an ordinary in-flight write (ROW EXCLUSIVE, held 20 s) on the tables the script touches
hold() { psql_ -d ragchat_sl_hold -c "begin; lock table sessions, conversations, messages, feedback, chunks in row exclusive mode; select pg_sleep(20); commit;" >/dev/null & HP=$!; sleep 3; }
psql_ -d ragchat_sl_hold < "$NEW" >/dev/null
hold; t0=$(now); psql_ -d ragchat_sl_hold < "$OLD" >/dev/null; r=$?; t1=$(now); wait $HP
el=$(python3 -c "print(round($t1-$t0,1))")
check "S5 CONTROL: the OLD script waits behind that write" "$(python3 -c "print(1 if $t1-$t0 > 8 else 0)")" "took ${el}s, exit $r"
hold; t0=$(now); psql_ -d ragchat_sl_hold < "$NEW" >/dev/null; r=$?; t1=$(now); wait $HP
el=$(python3 -c "print(round($t1-$t0,1))")
check "S6 the NEW script does not wait behind it" "$([ $r = 0 ] && python3 -c "print(1 if $t1-$t0 < 5 else 0)")" "took ${el}s, exit $r"

for d in ragchat_sl_old ragchat_sl_new ragchat_sl_hold; do psql_ -d postgres -c "drop database if exists $d" >/dev/null; done
rm -f /tmp/sl_old.cat /tmp/sl_new.cat /tmp/sl_new2.cat
echo; echo "SUMMARY: $pass passed, $fail failed"; [ "$fail" = 0 ]
