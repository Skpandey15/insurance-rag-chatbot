-- The backup job writes the time of each backup it has restored successfully; the app turns it into a metric and an alert watches
-- its age. Seeded with "now" so that backups which never succeed at all are noticed too.
INSERT INTO service_setting (name, value)
VALUES ('last_backup', to_char(now() AT TIME ZONE 'UTC', 'YYYY-MM-DD"T"HH24:MI:SS"Z"'))
ON CONFLICT (name) DO NOTHING;
