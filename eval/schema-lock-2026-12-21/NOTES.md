# schema.sql no longer waits on a busy table at startup (2026-12-21)

## The problem, measured

`schema.sql` runs on every start. It was recorded earlier (DB-timeouts notes, finding S7) that
`ALTER TABLE ... ADD COLUMN IF NOT EXISTS` takes an exclusive lock on every start even when the column exists. Measuring it
against the real Postgres in the k3d cluster showed the problem was wider: with one ordinary write in flight on the
tables (a `ROW EXCLUSIVE` lock, as a request or the 120 s retention purge holds), with `lock_timeout` 1 s:

| Statement (object already exists) | Result |
|---|---|
| `ALTER TABLE sessions ADD COLUMN IF NOT EXISTS subject TEXT` | waited, lock timeout |
| `CREATE INDEX IF NOT EXISTS` on `sessions`, `messages`, and the `hnsw` index on `chunks` | waited, lock timeout |
| `CREATE TABLE IF NOT EXISTS`, `CREATE EXTENSION IF NOT EXISTS` | skipped at once |

That is 13 statements (3 `ALTER`, 10 `CREATE INDEX`) that could queue on every pod start. While one waits, later readers and
writers of that table queue behind it, so a pod restarting during a long write could stall customer traffic for as long as that
write lasts (the script's own limit is 120 s).

## The fix

Each of those 13 statements now runs only when the column or index is missing. Two helper functions look in the catalog first,
which takes no lock on the table, and run the DDL only if the object is absent. They are created in `pg_temp`, so they belong to
the connection that runs the script and leave nothing in the database. The function bodies are single-quoted, not `$$`-quoted,
because Spring's script runner splits on semicolons and does not understand `$$`; `SchemaScriptTest` runs the real file through
that runner and checks the bodies come through whole.

## Live results (`verify_schema_lock.sh`, `run1.txt`; scratch databases in the cluster's Postgres, the app's own `ragchat` untouched)

6 of 6 passed:

- the new script runs on an empty database and again on the same one;
- it produces exactly the same columns and indexes as the old script (66 catalog lines compared; `schema_before.sql` is the old script);
- no helper function is left behind in the database;
- a database missing 3 columns and 4 indexes (an older build) is brought back to the full schema;
- **control:** with one write held for 20 s, the OLD script took **17.1 s**; the NEW script took **0.1 s**.

Unit tests (`SchemaScriptTest`, 4): helper bodies survive the splitter, no statement is cut inside a quote, no plain
`ALTER ... IF NOT EXISTS` or `CREATE INDEX IF NOT EXISTS` comes back, and the name a helper checks is the name it creates.
Each was shown to fail when the matching behaviour was broken on purpose (plain `IF NOT EXISTS` put back: 2 failures; a
name mismatch: 1 failure).

## Things that went wrong on the way

- My first version of `SchemaScriptTest` hung forever at 100% CPU: my stand-in JDBC statement returned 0 from
  `getUpdateCount()`, and Spring loops until it sees -1. A test fault, not a schema fault; fixed, and found only by taking a
  thread dump of the stuck JVM.

## Limits

- The first build of an index or column (a new deployment, or an upgrade that adds one) still takes the locks it needs; that is
  unavoidable. This only removes the cost from the ordinary start where nothing is missing.
- It does not make a real change to an existing column or table safe: that still needs a migration tool (README step 9; a new
  dependency, not added).
- The helpers need the `TEMP` privilege on the database, which Postgres grants to everyone by default. A hardened setup that
  revokes it would make the script fail at start (loudly).
- Two pods starting together are still serialised by the advisory lock, as before.
- The app's own startup path (Spring's script runner, not psql) was exercised by the redeploy that followed: both new pods
  started against the populated cluster database in about 1.6 s with no errors and no restarts (`eval/hardening-2026-12-21/NOTES.md`).
  I did not count rows before and after the redeploy, so "no data lost" is by construction (nothing was missing, so no DDL ran),
  not a measurement. Not shown: a pod start while a long write is actually in flight in the cluster;
  the 17.1 s against 0.1 s comparison above is the evidence for that.
