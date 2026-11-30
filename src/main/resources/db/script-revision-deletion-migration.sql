-- Apply once after script-revisions-migration.sql on an older disposable database.
BEGIN;

CREATE OR REPLACE FUNCTION trg_guard_script_revision()
RETURNS TRIGGER AS $$
BEGIN
    RAISE EXCEPTION 'Published script revisions are immutable';
END;
$$ LANGUAGE plpgsql;

DROP TRIGGER before_change_script_revision ON script_revisions;
CREATE TRIGGER before_change_script_revision
    BEFORE UPDATE ON script_revisions
    FOR EACH ROW EXECUTE FUNCTION trg_guard_script_revision();

COMMIT;
