-- Who did what on the operator endpoints. A new table only. The service's own database user may add and read rows but not
-- change or remove them (see AppRole), so what was recorded cannot be rewritten through the application.
CREATE TABLE admin_audit (
    id     bigserial   PRIMARY KEY,
    at     timestamptz NOT NULL DEFAULT now(),
    actor  text        NOT NULL,
    action text        NOT NULL,
    detail text,
    status int         NOT NULL
);

CREATE INDEX admin_audit_at_idx ON admin_audit (at);
