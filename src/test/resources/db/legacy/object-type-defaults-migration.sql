-- Apply once after invoker-property-grants-migration.sql.
BEGIN;

CREATE TABLE principal_capability_type_defaults (
    principal_type object_type_enum NOT NULL CHECK (principal_type <> 'USER'),
    capability TEXT NOT NULL,
    scope_kind TEXT NOT NULL,
    scope_object_id UUID REFERENCES objects(id) ON DELETE CASCADE,
    scope_group_id UUID REFERENCES groups(object_id) ON DELETE CASCADE,
    granted_by UUID REFERENCES personas(object_id) ON DELETE SET NULL,
    granted_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    FOREIGN KEY (capability, scope_kind) REFERENCES capability_allowed_scopes(capability, scope_kind),
    CHECK ((scope_kind='GLOBAL' AND scope_object_id IS NULL AND scope_group_id IS NULL)
        OR (scope_kind='OBJECT' AND scope_object_id IS NOT NULL AND scope_group_id IS NULL)
        OR (scope_kind='GROUP_OWNED' AND scope_object_id IS NULL AND scope_group_id IS NOT NULL)),
    UNIQUE NULLS NOT DISTINCT (principal_type, capability, scope_kind, scope_object_id, scope_group_id)
);

CREATE TABLE object_capability_type_defaults (
    target_type object_type_enum NOT NULL CHECK (target_type <> 'USER'),
    capability TEXT NOT NULL REFERENCES capability_definitions(name),
    principal_id UUID REFERENCES objects(id) ON DELETE CASCADE,
    granted_by UUID REFERENCES personas(object_id) ON DELETE SET NULL,
    granted_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    UNIQUE NULLS NOT DISTINCT (target_type, capability, principal_id)
);

CREATE FUNCTION check_capability_type_default() RETURNS TRIGGER AS $$
DECLARE
    expected_target object_type_enum;
    expected_principal object_type_enum;
BEGIN
    SELECT target_type, principal_type INTO expected_target, expected_principal
    FROM capability_definitions WHERE name=NEW.capability;
    IF NEW.capability IN ('script.approved_library', 'registration.environment') THEN
        RAISE EXCEPTION 'Capability % requires individual object trust', NEW.capability;
    END IF;
    IF TG_TABLE_NAME='principal_capability_type_defaults' THEN
        IF NEW.capability='exit.accept_arguments' THEN
            RAISE EXCEPTION 'Capability % requires an object policy', NEW.capability;
        END IF;
        IF expected_principal IS NOT NULL AND NEW.principal_type <> expected_principal THEN
            RAISE EXCEPTION 'Principal has the wrong type for capability %', NEW.capability;
        END IF;
        IF NEW.scope_kind='OBJECT' AND expected_target IS NOT NULL AND NOT EXISTS
            (SELECT 1 FROM objects WHERE id=NEW.scope_object_id AND object_type=expected_target) THEN
            RAISE EXCEPTION 'Target has the wrong type for capability %', NEW.capability;
        END IF;
    ELSE
        IF NEW.capability='script.approve_library' OR NOT EXISTS
            (SELECT 1 FROM capability_allowed_scopes
             WHERE capability=NEW.capability AND scope_kind='OBJECT') THEN
            RAISE EXCEPTION 'Object policy is not allowed for capability %', NEW.capability;
        END IF;
        IF expected_target IS NOT NULL AND NEW.target_type <> expected_target THEN
            RAISE EXCEPTION 'Target has the wrong type for capability %', NEW.capability;
        END IF;
        IF NEW.capability='exit.accept_arguments' AND NEW.principal_id IS NOT NULL THEN
            RAISE EXCEPTION 'Capability % requires a public policy', NEW.capability;
        END IF;
        IF NEW.principal_id IS NOT NULL AND expected_principal IS NOT NULL AND NOT EXISTS
            (SELECT 1 FROM objects WHERE id=NEW.principal_id AND object_type=expected_principal) THEN
            RAISE EXCEPTION 'Principal has the wrong type for capability %', NEW.capability;
        END IF;
    END IF;
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;
CREATE TRIGGER before_change_principal_capability_type_default
    BEFORE INSERT OR UPDATE ON principal_capability_type_defaults
    FOR EACH ROW EXECUTE FUNCTION check_capability_type_default();
CREATE TRIGGER before_change_object_capability_type_default
    BEFORE INSERT OR UPDATE ON object_capability_type_defaults
    FOR EACH ROW EXECUTE FUNCTION check_capability_type_default();

CREATE TABLE property_type_defaults (
    id UUID PRIMARY KEY DEFAULT uuidv7(),
    target_type object_type_enum NOT NULL CHECK (target_type <> 'USER'),
    recipient_kind TEXT NOT NULL CHECK (recipient_kind IN ('OBJECT', 'TYPE', 'PUBLIC')),
    recipient_id UUID REFERENCES objects(id) ON DELETE CASCADE,
    recipient_type object_type_enum CHECK (recipient_type <> 'USER'),
    operation TEXT NOT NULL CHECK (operation IN ('READ', 'WRITE')),
    prop_path TEXT NOT NULL CHECK ((prop_path='/' AND subtree)
        OR (prop_path ~ '^/[^/]+(/[^/]+)*$' AND position(':' IN prop_path) = 0)),
    subtree BOOLEAN NOT NULL,
    restricted BOOLEAN NOT NULL,
    granted_by UUID NOT NULL,
    granted_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    CHECK ((recipient_kind='OBJECT' AND recipient_id IS NOT NULL AND recipient_type IS NULL)
        OR (recipient_kind='TYPE' AND recipient_id IS NULL AND recipient_type IS NOT NULL)
        OR (recipient_kind='PUBLIC' AND recipient_id IS NULL AND recipient_type IS NULL))
);
CREATE INDEX property_type_defaults_lookup ON property_type_defaults(target_type, operation);

ALTER TABLE property_grant_history DROP CONSTRAINT property_grant_history_grant_kind_check;
ALTER TABLE property_grant_history ADD CONSTRAINT property_grant_history_grant_kind_check
    CHECK (grant_kind IN ('ACCESS', 'DELEGATION', 'TYPE_DEFAULT'));
CREATE TRIGGER audit_property_type_default
    AFTER INSERT OR DELETE ON property_type_defaults
    FOR EACH ROW EXECUTE FUNCTION audit_property_grant('TYPE_DEFAULT');
CREATE TRIGGER prevent_property_type_default_update
    BEFORE UPDATE ON property_type_defaults
    FOR EACH ROW EXECUTE FUNCTION prevent_property_grant_update();

CREATE OR REPLACE FUNCTION revoke_property_grants_on_owner_change() RETURNS TRIGGER AS $$
BEGIN
    IF OLD.owner_id IS DISTINCT FROM NEW.owner_id THEN
        DELETE FROM property_access_grants
        WHERE target_id=NEW.id OR recipient_id=NEW.id OR invoker_script_id=NEW.id;
        DELETE FROM property_grant_delegations
        WHERE delegate_id=NEW.id OR target_id=NEW.id OR recipient_id=NEW.id;
        DELETE FROM property_type_defaults WHERE recipient_id=NEW.id;
    END IF;
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;

COMMIT;
