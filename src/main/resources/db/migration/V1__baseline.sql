-- V1: the whole schema as it stood when migrations were introduced (it used to be schema.sql, run on every start).
--
-- THIS FILE IS IDEMPOTENT ON PURPOSE. Databases that already exist (the cluster's, every developer's) have no flyway_schema_history
-- table; Flyway records them at version 0 (spring.flyway.baseline-on-migrate, baseline-version 0) and then runs this file once,
-- which creates what is missing (an old database may lack a column or an index a later build added) and changes nothing else.
-- A new database gets everything. After this file ran, it is NEVER edited: Flyway compares its checksum on every start and refuses to
-- start if it changed (and MigrationsTest pins it). Every later change is a new file, V2__..., V3__..., written as plain DDL.
--
-- Flyway runs this file in one transaction and serialises instances with its own lock: two pods starting together on an empty
-- database is safe (the old script needed a Postgres advisory lock for that). Every pooled connection starts with a short
-- statement_timeout and lock_timeout (application.yml), which suits a customer request but not this script: the first build of an
-- index or column on a big table can take a while. SET LOCAL raises the limits for THIS TRANSACTION only; they go back by
-- themselves at commit, so nothing leaks into the pool (a plain SET would: MigrationsTest refuses it).
SET LOCAL statement_timeout = '120s';
SET LOCAL lock_timeout = '120s';

-- ALTER TABLE ... ADD COLUMN IF NOT EXISTS and CREATE INDEX IF NOT EXISTS still take a table lock when the column or index
-- ALREADY EXISTS: ACCESS EXCLUSIVE for the ALTER, SHARE for the index. So on every start they waited behind any transaction
-- writing to that table (the 120 s retention purge, for one), and while they waited every later reader and writer queued
-- behind them (measured 2026-12-21: all 13 statements timed out behind one open write). The two helpers below look in the
-- catalog first, which takes no lock on the table, and run the DDL only when the object is missing. They live in pg_temp:
-- they belong to this connection only and leave nothing behind in the database. The body is single-quoted on purpose, so
-- that every script splitter (Flyway's, and Spring's in MigrationsTest) reads the semicolons inside it the same way.
CREATE OR REPLACE FUNCTION pg_temp.ensure_index(idx text, ddl text) RETURNS void LANGUAGE plpgsql AS '
BEGIN
    IF to_regclass(idx) IS NULL THEN
        EXECUTE ddl;
    END IF;
END';

CREATE OR REPLACE FUNCTION pg_temp.ensure_column(tbl text, col text, ddl text) RETURNS void LANGUAGE plpgsql AS '
BEGIN
    IF NOT EXISTS (SELECT 1 FROM information_schema.columns
                   WHERE table_schema = current_schema() AND table_name = tbl AND column_name = col) THEN
        EXECUTE ddl;
    END IF;
END';

-- Idempotent: safe to run on every startup.
CREATE EXTENSION IF NOT EXISTS vector;

CREATE TABLE IF NOT EXISTS documents (
    doc_id         TEXT PRIMARY KEY,
    title          TEXT        NOT NULL,
    product        TEXT        NOT NULL,              -- auto | home | renters | all
    state          TEXT        NOT NULL,              -- 2-letter code or ALL
    doc_type       TEXT        NOT NULL,
    version        TEXT        NOT NULL,
    effective_date DATE,
    source_path    TEXT        NOT NULL,
    content_hash   TEXT        NOT NULL,              -- change detection / idempotent ingestion
    status         TEXT        NOT NULL DEFAULT 'ACTIVE',
    ingested_at    TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE TABLE IF NOT EXISTS chunks (
    chunk_id     BIGSERIAL PRIMARY KEY,
    doc_id       TEXT        NOT NULL REFERENCES documents (doc_id) ON DELETE CASCADE,
    ordinal      INT         NOT NULL,
    section_path TEXT        NOT NULL,
    text         TEXT        NOT NULL,
    token_count  INT         NOT NULL,
    product      TEXT        NOT NULL,                -- denormalised for fast filtering
    state        TEXT        NOT NULL,
    embedding    vector(384) NOT NULL,                -- all-MiniLM-L6-v2 = 384 dimensions
    tsv          tsvector GENERATED ALWAYS AS (to_tsvector('english', section_path || ' ' || text)) STORED
);

SELECT pg_temp.ensure_index('chunks_embedding_idx', 'CREATE INDEX chunks_embedding_idx ON chunks USING hnsw (embedding vector_cosine_ops)');
SELECT pg_temp.ensure_index('chunks_tsv_idx',       'CREATE INDEX chunks_tsv_idx ON chunks USING gin (tsv)');
SELECT pg_temp.ensure_index('chunks_filter_idx',    'CREATE INDEX chunks_filter_idx ON chunks (product, state)');

CREATE TABLE IF NOT EXISTS conversations (
    conv_id    TEXT PRIMARY KEY,
    state      TEXT,
    product    TEXT,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

-- Only REDACTED text is stored (no raw PII in the database).
CREATE TABLE IF NOT EXISTS messages (
    msg_id              TEXT PRIMARY KEY,
    conv_id             TEXT        NOT NULL REFERENCES conversations (conv_id),
    role                TEXT        NOT NULL,
    content_redacted    TEXT        NOT NULL,
    retrieved_chunk_ids BIGINT[],
    decision            TEXT,
    model               TEXT,
    input_tokens        INT,
    output_tokens       INT,
    latency_ms          INT,
    created_at          TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE TABLE IF NOT EXISTS feedback (
    id         BIGSERIAL PRIMARY KEY,
    msg_id     TEXT        NOT NULL REFERENCES messages (msg_id),
    rating     SMALLINT    NOT NULL,
    comment    TEXT,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

-- Conversation state for app.session-store=postgres (redacted text only). Rows expire after the session TTL.
CREATE TABLE IF NOT EXISTS sessions (
    conv_id    TEXT PRIMARY KEY,
    state      TEXT,
    product    TEXT,
    turn_roles TEXT[]      NOT NULL DEFAULT '{}',
    turn_texts TEXT[]      NOT NULL DEFAULT '{}',
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now()
);
-- The conversation's pinned subject (see FollowUpQuery). A column added later, so existing databases get it here. Nullable, and
-- the upsert of an older build does not touch it, so a rolling update can run old and new pods side by side.
SELECT pg_temp.ensure_column('sessions', 'subject', 'ALTER TABLE sessions ADD COLUMN subject TEXT');

-- Who a conversation belongs to when caller authentication is on (app.auth.mode=jwt): a hash of issuer and subject, never the
-- identifier itself. NULL = opened while authentication was off. Nullable and untouched by older builds, like subject above.
SELECT pg_temp.ensure_column('sessions', 'owner', 'ALTER TABLE sessions ADD COLUMN owner TEXT');
SELECT pg_temp.ensure_column('conversations', 'owner', 'ALTER TABLE conversations ADD COLUMN owner TEXT');
SELECT pg_temp.ensure_index('conversations_owner_idx', 'CREATE INDEX conversations_owner_idx ON conversations (owner) WHERE owner IS NOT NULL');
SELECT pg_temp.ensure_index('sessions_owner_idx', 'CREATE INDEX sessions_owner_idx ON sessions (owner) WHERE owner IS NOT NULL');
SELECT pg_temp.ensure_index('sessions_updated_idx', 'CREATE INDEX sessions_updated_idx ON sessions (updated_at)');

-- Indexes the retention purge and the erase-one-conversation request need (without them each delete scans the table).
SELECT pg_temp.ensure_index('conversations_created_idx', 'CREATE INDEX conversations_created_idx ON conversations (created_at)');
SELECT pg_temp.ensure_index('messages_created_idx',      'CREATE INDEX messages_created_idx ON messages (created_at)');
SELECT pg_temp.ensure_index('messages_conv_idx',         'CREATE INDEX messages_conv_idx ON messages (conv_id)');
SELECT pg_temp.ensure_index('feedback_msg_idx',          'CREATE INDEX feedback_msg_idx ON feedback (msg_id)');
