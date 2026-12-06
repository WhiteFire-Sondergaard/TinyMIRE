-- Apply once after capability-audit-migration.sql.
BEGIN;

ALTER TABLE exits ADD COLUMN authority_mode TEXT NOT NULL DEFAULT 'SCRIPT_OWNER'
    CHECK (authority_mode IN ('SCRIPT_OWNER', 'EXIT_OWNER'));
ALTER TABLE script_revisions ADD COLUMN delegated_publisher UUID;

CREATE FUNCTION reset_exit_authority_on_owner_change() RETURNS TRIGGER AS $$
BEGIN
    IF OLD.owner_id IS DISTINCT FROM NEW.owner_id THEN
        UPDATE exits SET authority_mode='SCRIPT_OWNER' WHERE object_id=NEW.id;
    END IF;
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;
CREATE TRIGGER after_change_exit_authority_owner
    AFTER UPDATE OF owner_id ON objects
    FOR EACH ROW EXECUTE FUNCTION reset_exit_authority_on_owner_change();

CREATE FUNCTION publish_script(p_script_id UUID, p_version_label TEXT, p_delegated_publisher UUID)
RETURNS UUID AS $$
DECLARE
    v_script scripts%ROWTYPE;
    v_revision_id UUID;
BEGIN
    IF p_delegated_publisher IS NULL THEN
        RAISE EXCEPTION 'Delegated publication requires a publisher';
    END IF;
    SELECT * INTO v_script FROM scripts WHERE object_id = p_script_id FOR UPDATE;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'Script % does not exist', p_script_id;
    END IF;
    INSERT INTO script_revisions (script_id, language, source_code, version_label, delegated_publisher)
        VALUES (p_script_id, v_script.language, v_script.source_code, p_version_label, p_delegated_publisher)
        RETURNING revision_id INTO v_revision_id;
    UPDATE scripts SET published_revision_id = v_revision_id WHERE object_id = p_script_id;
    RETURN v_revision_id;
END;
$$ LANGUAGE plpgsql;

COMMIT;
