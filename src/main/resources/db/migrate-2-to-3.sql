-- Apply only to a version 2 TinyMIRE schema, in one transaction.
BEGIN;
SELECT advance_schema_version(2);

-- Existing malformed library trust cannot safely be carried into version 3.
DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM capability_grants WHERE capability='script.approved_library')
       OR EXISTS (SELECT 1 FROM object_capability_policies
                  WHERE (capability='script.approved_library' AND principal_id IS NOT NULL)
                     OR capability='script.approve_library') THEN
        RAISE EXCEPTION 'Remove invalid script library grants or policies before migrating';
    END IF;
END;
$$;

INSERT INTO capability_definitions (name, description, target_type, principal_type) VALUES
    ('script.approve_invoker', 'Manage invoker authority approval for scripts', 'SCRIPT', 'PERSONA'),
    ('script.invoker_allowed', 'Allow this script to run with invoker authority', 'SCRIPT', NULL),
    ('exit.manage_invoker', 'Manage invoker authority mode on exits', 'EXIT', 'PERSONA');
INSERT INTO capability_allowed_scopes (capability, scope_kind) VALUES
    ('script.approve_invoker', 'GLOBAL'), ('script.approve_invoker', 'OBJECT'),
    ('script.approve_invoker', 'GROUP_OWNED'), ('script.invoker_allowed', 'OBJECT'),
    ('exit.manage_invoker', 'GLOBAL'), ('exit.manage_invoker', 'OBJECT'),
    ('exit.manage_invoker', 'GROUP_OWNED');

CREATE FUNCTION check_script_approval_capability() RETURNS TRIGGER AS $$
BEGIN
    IF NEW.capability IN ('script.approved_library', 'script.invoker_allowed') THEN
        IF TG_TABLE_NAME <> 'object_capability_policies' THEN
            RAISE EXCEPTION 'Capability % requires an individual object policy', NEW.capability;
        END IF;
        IF NEW.principal_id IS NOT NULL THEN
            RAISE EXCEPTION 'Capability % requires a public policy', NEW.capability;
        END IF;
    ELSIF NEW.capability IN ('script.approve_library', 'script.approve_invoker', 'exit.manage_invoker')
          AND TG_TABLE_NAME IN ('object_capability_policies', 'object_capability_type_defaults') THEN
        RAISE EXCEPTION 'Capability % requires a principal grant', NEW.capability;
    END IF;
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;
CREATE TRIGGER before_change_script_approval_policy
    BEFORE INSERT OR UPDATE ON object_capability_policies
    FOR EACH ROW EXECUTE FUNCTION check_script_approval_capability();
CREATE TRIGGER before_change_script_approval_grant
    BEFORE INSERT OR UPDATE ON capability_grants
    FOR EACH ROW EXECUTE FUNCTION check_script_approval_capability();
CREATE TRIGGER before_change_script_approval_principal_default
    BEFORE INSERT OR UPDATE ON principal_capability_type_defaults
    FOR EACH ROW EXECUTE FUNCTION check_script_approval_capability();
CREATE TRIGGER before_change_script_approval_object_default
    BEFORE INSERT OR UPDATE ON object_capability_type_defaults
    FOR EACH ROW EXECUTE FUNCTION check_script_approval_capability();

ALTER TABLE exits DROP CONSTRAINT exits_authority_mode_check;
ALTER TABLE exits ADD CONSTRAINT exits_authority_mode_check
    CHECK (authority_mode IN ('SCRIPT_OWNER', 'EXIT_OWNER', 'INVOKER'));

CREATE FUNCTION revoke_script_trust_on_owner_change() RETURNS TRIGGER AS $$
BEGIN
    IF NEW.object_type='SCRIPT' AND OLD.owner_id IS DISTINCT FROM NEW.owner_id THEN
        DELETE FROM object_capability_policies
        WHERE object_id=NEW.id AND capability IN ('script.approved_library', 'script.invoker_allowed');
        IF NOT EXISTS (SELECT 1 FROM objects WHERE id=NEW.owner_id AND object_type='PERSONA'
                       AND 'WIZARD'::object_flag_enum=ANY(flags)) THEN
            UPDATE objects SET flags=array_remove(flags, 'WIZARD'::object_flag_enum)
            WHERE id=NEW.id AND 'WIZARD'::object_flag_enum=ANY(flags);
        END IF;
    END IF;
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;
CREATE TRIGGER after_change_script_trust_owner
    AFTER UPDATE OF owner_id ON objects
    FOR EACH ROW EXECUTE FUNCTION revoke_script_trust_on_owner_change();

COMMIT;
