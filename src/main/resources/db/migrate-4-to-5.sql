-- Apply only to a version 4 TinyMIRE schema, in one transaction.
BEGIN;
SELECT advance_schema_version(4);

ALTER TABLE objects ADD COLUMN remote_look_policy TEXT NOT NULL DEFAULT 'inherit'
    CHECK (remote_look_policy IN ('inherit', 'allow', 'deny'));

CREATE OR REPLACE FUNCTION track_object_owner_generation() RETURNS TRIGGER AS $$
BEGIN
    NEW.owner_generation := OLD.owner_generation
        + CASE WHEN OLD.owner_id IS DISTINCT FROM NEW.owner_id THEN 1 ELSE 0 END;
    IF OLD.owner_id IS DISTINCT FROM NEW.owner_id AND OLD.remote_look_policy = 'allow' THEN
        NEW.remote_look_policy := 'inherit';
    END IF;
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;

COMMIT;
