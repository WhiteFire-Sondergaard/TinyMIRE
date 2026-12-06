-- Apply once to an earlier disposable typed-property database.
BEGIN;

CREATE TABLE capability_definitions (
    name TEXT PRIMARY KEY,
    description TEXT NOT NULL,
    target_type object_type_enum,
    principal_type object_type_enum
);

CREATE TABLE capability_allowed_scopes (
    capability TEXT NOT NULL REFERENCES capability_definitions(name),
    scope_kind TEXT NOT NULL CHECK (scope_kind IN ('GLOBAL', 'OBJECT', 'GROUP_OWNED')),
    PRIMARY KEY (capability, scope_kind)
);

INSERT INTO capability_definitions (name, description, target_type, principal_type) VALUES
    ('grant.manage', 'Manage capability grants system-wide', NULL, NULL),
    ('grant.view', 'Allow group members to view grants on group-owned objects', NULL, 'PERSONA'),
    ('script.publish_delegated', 'Publish scripts eligible for delegated authority', 'SCRIPT', NULL);

INSERT INTO capability_allowed_scopes (capability, scope_kind) VALUES
    ('grant.manage', 'GLOBAL'),
    ('grant.view', 'GROUP_OWNED'),
    ('script.publish_delegated', 'GLOBAL'), ('script.publish_delegated', 'OBJECT'),
    ('script.publish_delegated', 'GROUP_OWNED');

CREATE TABLE capability_grants (
    id UUID PRIMARY KEY DEFAULT uuidv7(),
    principal_id UUID NOT NULL REFERENCES objects(id) ON DELETE CASCADE,
    capability TEXT NOT NULL,
    scope_kind TEXT NOT NULL,
    scope_object_id UUID REFERENCES objects(id) ON DELETE CASCADE,
    scope_group_id UUID REFERENCES groups(object_id) ON DELETE CASCADE,
    granted_by UUID REFERENCES personas(object_id) ON DELETE SET NULL,
    granted_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    FOREIGN KEY (capability, scope_kind) REFERENCES capability_allowed_scopes(capability, scope_kind),
    CHECK ((scope_kind = 'GLOBAL' AND scope_object_id IS NULL AND scope_group_id IS NULL)
        OR (scope_kind = 'OBJECT' AND scope_object_id IS NOT NULL AND scope_group_id IS NULL)
        OR (scope_kind = 'GROUP_OWNED' AND scope_object_id IS NULL AND scope_group_id IS NOT NULL)),
    UNIQUE NULLS NOT DISTINCT (principal_id, capability, scope_kind, scope_object_id, scope_group_id)
);

CREATE OR REPLACE FUNCTION trg_check_capability_scope()
RETURNS TRIGGER AS $$
DECLARE
    expected_type object_type_enum;
    expected_principal object_type_enum;
BEGIN
    SELECT target_type, principal_type INTO expected_type, expected_principal
        FROM capability_definitions WHERE name = NEW.capability;
    IF expected_principal IS NOT NULL AND NOT EXISTS (
        SELECT 1 FROM objects WHERE id = NEW.principal_id AND object_type = expected_principal
    ) THEN
        RAISE EXCEPTION 'Principal has the wrong type for capability %', NEW.capability;
    END IF;
    IF NEW.scope_kind = 'OBJECT' THEN
        IF expected_type IS NOT NULL AND NOT EXISTS (
            SELECT 1 FROM objects WHERE id = NEW.scope_object_id AND object_type = expected_type
        ) THEN
            RAISE EXCEPTION 'Object scope has the wrong type for capability %', NEW.capability;
        END IF;
    END IF;
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER before_change_capability_grant
    BEFORE INSERT OR UPDATE ON capability_grants
    FOR EACH ROW EXECUTE FUNCTION trg_check_capability_scope();

COMMIT;
