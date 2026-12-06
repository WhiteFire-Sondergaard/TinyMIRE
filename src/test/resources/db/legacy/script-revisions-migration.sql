-- Apply once to a disposable database using the earlier scripts table.
-- Existing language and source remain drafts; no revision is published.
BEGIN;

COMMENT ON TABLE scripts IS
    'Script drafts and their current published revision; language and source_code describe the draft.';

CREATE TABLE script_revisions (
    revision_id UUID PRIMARY KEY DEFAULT uuidv7(),
    script_id UUID NOT NULL REFERENCES scripts(object_id) ON DELETE CASCADE,
    language script_language_enum NOT NULL,
    source_code TEXT NOT NULL,
    version_label TEXT,
    published_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    UNIQUE (script_id, revision_id),
    UNIQUE (script_id, version_label),
    CHECK (version_label IS NULL OR (version_label = btrim(version_label) AND version_label <> ''))
);

ALTER TABLE scripts ADD COLUMN published_revision_id UUID;
ALTER TABLE scripts ADD CONSTRAINT scripts_published_revision_fk
    FOREIGN KEY (object_id, published_revision_id)
    REFERENCES script_revisions(script_id, revision_id);

CREATE OR REPLACE FUNCTION trg_guard_script_revision()
RETURNS TRIGGER AS $$
BEGIN
    IF TG_OP = 'UPDATE' OR EXISTS (SELECT 1 FROM scripts WHERE object_id = OLD.script_id) THEN
        RAISE EXCEPTION 'Published script revisions are immutable';
    END IF;
    RETURN OLD;
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER before_change_script_revision
    BEFORE UPDATE OR DELETE ON script_revisions
    FOR EACH ROW EXECUTE FUNCTION trg_guard_script_revision();

CREATE OR REPLACE FUNCTION publish_script(p_script_id UUID, p_version_label TEXT DEFAULT NULL)
RETURNS UUID AS $$
DECLARE
    v_script scripts%ROWTYPE;
    v_revision_id UUID;
BEGIN
    SELECT * INTO v_script FROM scripts WHERE object_id = p_script_id FOR UPDATE;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'Script % does not exist', p_script_id;
    END IF;
    INSERT INTO script_revisions (script_id, language, source_code, version_label)
        VALUES (p_script_id, v_script.language, v_script.source_code, p_version_label)
        RETURNING revision_id INTO v_revision_id;
    UPDATE scripts SET published_revision_id = v_revision_id WHERE object_id = p_script_id;
    RETURN v_revision_id;
END;
$$ LANGUAGE plpgsql;

COMMIT;
