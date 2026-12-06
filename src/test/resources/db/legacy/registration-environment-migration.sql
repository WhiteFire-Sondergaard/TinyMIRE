BEGIN;

INSERT INTO capability_definitions (name, description, target_type, principal_type, owner_manageable)
VALUES ('registration.environment', 'Trust registrations on this environment object', NULL, NULL, FALSE);

INSERT INTO capability_allowed_scopes (capability, scope_kind)
VALUES ('registration.environment', 'OBJECT');

INSERT INTO object_capability_policies (object_id, capability)
SELECT global_room_id, 'registration.environment' FROM world_settings;

CREATE FUNCTION trg_revoke_registration_environment() RETURNS TRIGGER AS $$
BEGIN
    IF OLD.owner_id IS DISTINCT FROM NEW.owner_id THEN
        DELETE FROM object_capability_policies
        WHERE object_id=NEW.id AND capability='registration.environment';
    END IF;
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER after_change_registration_environment_owner
    AFTER UPDATE OF owner_id ON objects
    FOR EACH ROW EXECUTE FUNCTION trg_revoke_registration_environment();

COMMIT;
