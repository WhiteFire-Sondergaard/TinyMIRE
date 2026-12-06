-- Apply once after build-capability-migration.sql to a disposable database.
BEGIN;

ALTER TABLE capability_definitions ADD COLUMN owner_manageable BOOLEAN NOT NULL DEFAULT FALSE;

INSERT INTO capability_definitions (name, description, owner_manageable) VALUES
    ('link.destination', 'Allow a non-exit link to this object', TRUE),
    ('exit.destination', 'Allow an exit link to this object', TRUE),
    ('room.parent', 'Allow a new room to use this room as its parent', TRUE),
    ('teleport.destination', 'Allow teleportation to or from this object', TRUE);

UPDATE capability_definitions SET target_type='ROOM' WHERE name='room.parent';

INSERT INTO capability_allowed_scopes (capability, scope_kind) VALUES
    ('link.destination', 'OBJECT'), ('exit.destination', 'OBJECT'),
    ('room.parent', 'OBJECT'), ('teleport.destination', 'OBJECT');

CREATE TABLE capability_flag_effects (
    flag object_flag_enum NOT NULL,
    object_type object_type_enum NOT NULL,
    capability TEXT NOT NULL REFERENCES capability_definitions(name),
    effect TEXT NOT NULL CHECK (effect IN ('PRINCIPAL', 'PUBLIC_OBJECT')),
    PRIMARY KEY (flag, object_type, capability, effect)
);

INSERT INTO capability_flag_effects VALUES
    ('BUILDER', 'PERSONA', 'build.create', 'PRINCIPAL'),
    ('ABODE', 'ROOM', 'link.destination', 'PUBLIC_OBJECT'),
    ('ABODE', 'PERSONA', 'link.destination', 'PUBLIC_OBJECT'),
    ('ABODE', 'ROOM', 'room.parent', 'PUBLIC_OBJECT'),
    ('LINK_OK', 'ROOM', 'link.destination', 'PUBLIC_OBJECT'),
    ('LINK_OK', 'THING', 'link.destination', 'PUBLIC_OBJECT'),
    ('LINK_OK', 'PERSONA', 'link.destination', 'PUBLIC_OBJECT'),
    ('LINK_OK', 'ROOM', 'room.parent', 'PUBLIC_OBJECT'),
    ('LINK_OK', 'ROOM', 'exit.destination', 'PUBLIC_OBJECT'),
    ('LINK_OK', 'THING', 'exit.destination', 'PUBLIC_OBJECT'),
    ('LINK_OK', 'PERSONA', 'exit.destination', 'PUBLIC_OBJECT'),
    ('LINK_OK', 'EXIT', 'exit.destination', 'PUBLIC_OBJECT'),
    ('LINK_OK', 'SCRIPT', 'exit.destination', 'PUBLIC_OBJECT'),
    ('JUMP_OK', 'ROOM', 'teleport.destination', 'PUBLIC_OBJECT'),
    ('JUMP_OK', 'THING', 'teleport.destination', 'PUBLIC_OBJECT'),
    ('JUMP_OK', 'PERSONA', 'teleport.destination', 'PUBLIC_OBJECT');

CREATE TABLE object_capability_policies (
    object_id UUID NOT NULL REFERENCES objects(id) ON DELETE CASCADE,
    capability TEXT NOT NULL REFERENCES capability_definitions(name),
    principal_id UUID REFERENCES objects(id) ON DELETE CASCADE,
    granted_by UUID REFERENCES personas(object_id) ON DELETE SET NULL,
    granted_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    UNIQUE NULLS NOT DISTINCT (object_id, capability, principal_id)
);

CREATE FUNCTION trg_check_object_capability_policy() RETURNS TRIGGER AS $$
DECLARE
    expected_target object_type_enum;
    expected_principal object_type_enum;
BEGIN
    SELECT target_type, principal_type INTO expected_target, expected_principal
    FROM capability_definitions WHERE name=NEW.capability;
    IF NOT EXISTS (SELECT 1 FROM capability_allowed_scopes
                   WHERE capability=NEW.capability AND scope_kind='OBJECT') THEN
        RAISE EXCEPTION 'Object scope is not allowed for capability %', NEW.capability;
    END IF;
    IF expected_target IS NOT NULL AND NOT EXISTS
       (SELECT 1 FROM objects WHERE id=NEW.object_id AND object_type=expected_target) THEN
        RAISE EXCEPTION 'Target has the wrong type for capability %', NEW.capability;
    END IF;
    IF NEW.principal_id IS NOT NULL AND expected_principal IS NOT NULL AND NOT EXISTS
       (SELECT 1 FROM objects WHERE id=NEW.principal_id AND object_type=expected_principal) THEN
        RAISE EXCEPTION 'Principal has the wrong type for capability %', NEW.capability;
    END IF;
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER before_change_object_capability_policy
    BEFORE INSERT OR UPDATE ON object_capability_policies
    FOR EACH ROW EXECUTE FUNCTION trg_check_object_capability_policy();

COMMIT;
