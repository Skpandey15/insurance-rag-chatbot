-- Serialise schema creation across app instances. CREATE TABLE IF NOT EXISTS is NOT safe when two instances run it at
-- the same moment on an empty database (one fails with "duplicate key ... pg_type_typname_nsp_index", seen when two
-- pods started together). This session-level advisory lock sits on the connection that runs the script; it is
-- released by the last line, or by Postgres if the connection dies, so a crashed starter cannot block the others.
-- Every pooled connection starts with a short statement_timeout and lock_timeout (application.yml), which suits a customer
-- request but not this script: it WAITS on the lock below while another pod finishes the same script, and the ALTER TABLE
-- lines wait for a lock on a busy table. Allow this script to wait; RESET at the end puts the connection's own limits back
-- before it goes into the pool.
SET statement_timeout = '120s';
SET lock_timeout = '120s';

SELECT pg_advisory_lock(7301002);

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

CREATE INDEX IF NOT EXISTS chunks_embedding_idx ON chunks USING hnsw (embedding vector_cosine_ops);
CREATE INDEX IF NOT EXISTS chunks_tsv_idx       ON chunks USING gin (tsv);
CREATE INDEX IF NOT EXISTS chunks_filter_idx    ON chunks (product, state);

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
ALTER TABLE sessions ADD COLUMN IF NOT EXISTS subject TEXT;

-- Who a conversation belongs to when caller authentication is on (app.auth.mode=jwt): a hash of issuer and subject, never the
-- identifier itself. NULL = opened while authentication was off. Nullable and untouched by older builds, like subject above.
ALTER TABLE sessions ADD COLUMN IF NOT EXISTS owner TEXT;
ALTER TABLE conversations ADD COLUMN IF NOT EXISTS owner TEXT;
CREATE INDEX IF NOT EXISTS conversations_owner_idx ON conversations (owner) WHERE owner IS NOT NULL;
CREATE INDEX IF NOT EXISTS sessions_owner_idx ON sessions (owner) WHERE owner IS NOT NULL;
CREATE INDEX IF NOT EXISTS sessions_updated_idx ON sessions (updated_at);

-- Indexes the retention purge and the erase-one-conversation request need (without them each delete scans the table).
CREATE INDEX IF NOT EXISTS conversations_created_idx ON conversations (created_at);
CREATE INDEX IF NOT EXISTS messages_created_idx      ON messages (created_at);
CREATE INDEX IF NOT EXISTS messages_conv_idx         ON messages (conv_id);
CREATE INDEX IF NOT EXISTS feedback_msg_idx          ON feedback (msg_id);

SELECT pg_advisory_unlock(7301002);

RESET statement_timeout;
RESET lock_timeout;
