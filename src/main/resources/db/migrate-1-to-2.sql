-- Apply only to a version 1 TinyMIRE schema, in one transaction.
BEGIN;
SELECT advance_schema_version(1);

INSERT INTO capability_definitions (name, description, owner_manageable) VALUES
    ('object.read_identity', 'Read an object identity', TRUE),
    ('object.read_relationships', 'Read object relationships and contents', TRUE),
    ('object.read_flags', 'Read object flags', TRUE),
    ('object.hide_contents', 'Hide contents and their locations from ordinary reads', TRUE);

INSERT INTO capability_allowed_scopes (capability, scope_kind) VALUES
    ('object.read_identity', 'OBJECT'), ('object.read_relationships', 'OBJECT'),
    ('object.read_flags', 'OBJECT'), ('object.hide_contents', 'OBJECT');

INSERT INTO capability_flag_effects VALUES
    ('DARK', 'ROOM', 'object.hide_contents', 'PUBLIC_OBJECT');

INSERT INTO capability_grant_history (source_kind, event, source_id, capability, details)
SELECT 'FLAG', 'BASELINE', id, 'object.hide_contents',
       jsonb_build_object('object_id', id, 'object_type', object_type,
                          'flag', 'DARK', 'effect', 'PUBLIC_OBJECT')
FROM objects WHERE object_type='ROOM' AND 'DARK'::object_flag_enum=ANY(flags);

CREATE FUNCTION check_hide_contents_policy() RETURNS TRIGGER AS $$
BEGIN
    IF NEW.capability = 'object.hide_contents' THEN
        IF TG_TABLE_NAME <> 'object_capability_policies' THEN
            RAISE EXCEPTION 'Hide contents requires an individual object policy';
        END IF;
        IF NEW.principal_id IS NOT NULL OR NOT EXISTS (
            SELECT 1 FROM objects WHERE id=NEW.object_id
              AND object_type IN ('ROOM', 'THING', 'PERSONA')
        ) THEN
            RAISE EXCEPTION 'Hide contents requires a public room, thing, or persona policy';
        END IF;
    END IF;
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;
CREATE TRIGGER before_change_hide_policy
    BEFORE INSERT OR UPDATE ON object_capability_policies
    FOR EACH ROW EXECUTE FUNCTION check_hide_contents_policy();
CREATE TRIGGER before_change_hide_grant
    BEFORE INSERT OR UPDATE ON capability_grants
    FOR EACH ROW EXECUTE FUNCTION check_hide_contents_policy();
CREATE TRIGGER before_change_hide_principal_default
    BEFORE INSERT OR UPDATE ON principal_capability_type_defaults
    FOR EACH ROW EXECUTE FUNCTION check_hide_contents_policy();
CREATE TRIGGER before_change_hide_object_default
    BEFORE INSERT OR UPDATE ON object_capability_type_defaults
    FOR EACH ROW EXECUTE FUNCTION check_hide_contents_policy();

COMMIT;
