-- A person reviews thumbs-down answers. Only new nullable columns and one index: pods still on the previous version keep
-- inserting feedback as before while a rolling update is in progress.
ALTER TABLE feedback
    ADD COLUMN reviewed_at timestamptz,
    ADD COLUMN reviewed_by text,
    ADD COLUMN outcome     text,
    ADD COLUMN review_note text;

CREATE INDEX feedback_open_review_idx ON feedback (created_at) WHERE rating = -1 AND reviewed_at IS NULL;
