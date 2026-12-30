-- Apply only to a version 3 TinyMIRE schema, in one transaction.
BEGIN;
SELECT advance_schema_version(3);

ALTER TABLE objects ADD COLUMN owner_generation BIGINT NOT NULL DEFAULT 0;
CREATE FUNCTION track_object_owner_generation() RETURNS TRIGGER AS $$
BEGIN
    NEW.owner_generation := OLD.owner_generation
        + CASE WHEN OLD.owner_id IS DISTINCT FROM NEW.owner_id THEN 1 ELSE 0 END;
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;
CREATE TRIGGER before_change_object_owner_generation
    BEFORE UPDATE ON objects FOR EACH ROW EXECUTE FUNCTION track_object_owner_generation();

ALTER TABLE personas ADD COLUMN requester_name_policy TEXT NOT NULL DEFAULT 'inherit'
    CHECK (requester_name_policy IN ('inherit', 'allow', 'deny'));
ALTER TABLE world_settings ADD COLUMN requester_name_default BOOLEAN NOT NULL DEFAULT TRUE;

COMMIT;
