-- State that all pods have to agree on. Two new, small tables: nothing existing is altered or locked, so pods still running the
-- previous version are not affected while a rolling update is in progress.

-- Claude tokens spent per UTC day. The daily budget used to be counted in each pod's memory, so N pods could spend N budgets and a
-- restart forgot the count.
CREATE TABLE token_usage (
    day    date   PRIMARY KEY,
    tokens bigint NOT NULL
);

-- Operator switches, read by every pod. Today one row: name = 'mode' (see ServiceMode).
CREATE TABLE service_setting (
    name       text        PRIMARY KEY,
    value      text        NOT NULL,
    updated_at timestamptz NOT NULL DEFAULT now()
);
