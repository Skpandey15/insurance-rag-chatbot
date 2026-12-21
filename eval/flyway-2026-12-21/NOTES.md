# Versioned schema migrations with Flyway, 2026-12-21 (README step 9)

## What changed

- `src/main/resources/schema.sql` (run on every start) became `src/main/resources/db/migration/V1__baseline.sql` (moved with git, same statements). Spring's
  script runner is off (`spring.sql.init.mode: never`); Flyway runs the migrations at start-up, in order, once each, and records them in `flyway_schema_history`.
- Dependencies (approved): `spring-boot-starter-flyway` 4.2.1 and `org.flywaydb:flyway-database-postgresql` 12.11.0 (pulls `flyway-core` 12.11.0), versions from Spring Boot's list.
- **V1 is idempotent on purpose.** A database that already has tables but no history (every database before today, including the cluster's) is *baselined at version 0*
  (`baseline-on-migrate: true`, `baseline-version: "0"`) and V1 then runs on it once. V1 only creates what is missing (it keeps the catalog-checking helpers from
  PR #15, so it takes no table lock when nothing is missing), so an up-to-date database comes out unchanged and an old one gets its missing columns and indexes.
- Differences from the old script, each deliberate: `SET LOCAL` instead of `SET` + `RESET` (the limits end with the transaction and cannot leak into the connection pool; Flyway
  runs the file on a pooled connection); no `pg_advisory_lock` (Flyway serialises pods with its own lock; `lock-retry-count: 180`, one try a second, instead of the default 50);
  `validate-on-migrate: true` (an applied migration that was edited stops the start); `clean-disabled: true`; `out-of-order: false`.

## Checks

- Unit tests (`MigrationsTest`, 9 tests, the old SchemaScriptTest's 4 plus 5 new; `TimeoutConfigTest` loses the one that moved to it): the splitter keeps the function bodies whole and no statement is cut inside a quote;
  no naive `IF NOT EXISTS` on a column or index; the name checked is the name created; `SET LOCAL` only, before any work, and no session-level `SET` or advisory lock;
  file names are `V<n>__words.sql` with no gap, no undo and no repeatable file; **V1's SHA-256 is pinned** (add a line for each new migration, never change one);
  `schema.sql` must not exist; the Flyway settings are the ones above.
- **Mutations: 17 of 17 caught, none survived.** Each was applied alone with a clean build and the tests run: a plain `SET` instead of `SET LOCAL`, a naive `CREATE INDEX IF NOT EXISTS`, a session
  advisory lock, a mismatched index name, an edited V1, baseline off, baseline version 1, clean on, validation off, the old runner on, a short lock wait, out-of-order on, `schema.sql` back, a V3 without a V2, an
  undo file, an unpinned V2, a badly named file.
- Live, the real jar against the cluster's Postgres 17, on scratch databases (`verify_migrations_live.py`, output `verify_migrations_live.txt`): **15 of 15**. Run again on 2026-12-21 after the branch was rebased onto main (which by then had the metrics
  endpoint, the redaction fix and the Maven checksum pin): **15 of 15** again; 394 unit tests pass. The earlier output is kept as `verify_migrations_live_before_rebase.txt`.
  - Empty database: app starts in about 6 s, history `1:SQL:true`, and **the catalog is identical to the one the old schema.sql built in the cluster's own database** (75 lines of columns, indexes and constraints compared).
  - A copy of the cluster's own database (25,030 messages, 70 chunks, 12,460 conversations): history `0:BASELINE:true`, `1:SQL:true`; catalog and row counts unchanged.
  - A copy with 3 columns and 3 indexes dropped: V1 puts all of them back, catalog identical to the reference.
  - **Two pods started at the same instant on an empty database** (the failure the old advisory lock was added for): both start, V1 recorded once, no ERROR in either log. The logs show real contention: both validated at the same
    millisecond, one migrated, the other waited about one second for Flyway's lock and found "Schema is up to date".
  - Locks held on messages, sessions, conversations, chunks and feedback by another transaction while the app starts: an up-to-date database starts as fast as without (2.1 s and 2.1 s); the first start after the upgrade (V1 runs) has Flyway's own
    execution time at 0.026 s. (The old script waited 17 s behind one write in `eval/schema-lock-2026-12-21/`.)
  - After the checksum of V1 in the history was changed, the app **refuses to start** ("Migration checksum mismatch for migration version 1").
- The first run of that script had 4 FAILs that were the script's own expectations: psql prints booleans as `true`, not `t` (three checks), and the fifth compared whole start-up times, which vary by seconds with how
  long the tokenizer's native library takes to load before Flyway even runs (the 4 s difference was before Flyway; Flyway's own time was 0.02 s). Fixed the script, kept the first output
  (`verify_migrations_live_run1_harness_expectations.txt`).

## What this does not do

- **No rollback.** Flyway's free edition has no undo migrations (a paid feature), and I did not add any: a bad migration is fixed by a new forward migration. The README's "rolled back" half of step 9 is NOT met.
- **Later migrations are plain DDL, and nothing here stops a careless one from taking a long table lock.** The catalog-checking helpers exist only inside V1. A future `ALTER TABLE` on `messages` should start
  with `SET LOCAL lock_timeout` and be reviewed for what it blocks; there is no automated check for that.
- **The cluster itself was not changed.** It still runs the previous image, which runs the old script. Its own database `ragchat` was only read (a catalog fingerprint and a `pg_dump` into scratch copies, since dropped). The first start of a
  pod with this build baselines it; the first-start path was proved on the copy. A mixed fleet (old and new pods side by side during a rolling update) was not tested live; it should be harmless (V1 is the old script's statements and each
  side leaves the schema as it found it) but that is reasoning, not a measurement.
- `baseline-on-migrate: true` is permissive: pointed at a non-empty database that is not this application's, Flyway baselines it and V1 adds the tables. The database URL is configuration the operator controls.
- The application's own database user runs the migrations, so it has DDL rights at run time. A separate migration user (used by a deploy step, with the app user read/write only) is the usual production shape; not done.
- First start on an existing database prints about 14 WARN lines from Postgres ("relation ... already exists, skipping"). They are notices from V1's `CREATE ... IF NOT EXISTS`, once.
- The unit tests split V1 with Spring's splitter, because Flyway's parser is not a public API; the live run is what proves Flyway reads it.
