-- Apply once to a disposable database with capability grants and object policies.
BEGIN;

CREATE TABLE property_access_grants (
    id UUID PRIMARY KEY DEFAULT uuidv7(),
    target_id UUID NOT NULL REFERENCES objects(id) ON DELETE CASCADE,
    recipient_id UUID REFERENCES objects(id) ON DELETE CASCADE,
    operation TEXT NOT NULL CHECK (operation IN ('READ', 'WRITE')),
    prop_path TEXT NOT NULL CHECK ((prop_path='/' AND subtree)
        OR (prop_path ~ '^/[^/]+(/[^/]+)*$' AND position(':' IN prop_path) = 0)),
    subtree BOOLEAN NOT NULL,
    restricted BOOLEAN NOT NULL,
    granted_by UUID NOT NULL,
    granted_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp()
);
CREATE INDEX property_access_grants_lookup ON property_access_grants(target_id, operation, recipient_id);

CREATE TABLE property_grant_delegations (
    id UUID PRIMARY KEY DEFAULT uuidv7(),
    delegate_id UUID NOT NULL REFERENCES personas(object_id) ON DELETE CASCADE,
    target_kind TEXT NOT NULL CHECK (target_kind IN ('OBJECT', 'TYPE', 'GLOBAL')),
    target_id UUID REFERENCES objects(id) ON DELETE CASCADE,
    target_type object_type_enum,
    recipient_kind TEXT NOT NULL CHECK (recipient_kind IN ('OBJECT', 'TYPE', 'PUBLIC', 'ANY')),
    recipient_id UUID REFERENCES objects(id) ON DELETE CASCADE,
    recipient_type object_type_enum,
    operation TEXT NOT NULL CHECK (operation IN ('READ', 'WRITE')),
    prop_path TEXT NOT NULL CHECK ((prop_path='/' AND subtree)
        OR (prop_path ~ '^/[^/]+(/[^/]+)*$' AND position(':' IN prop_path) = 0)),
    subtree BOOLEAN NOT NULL,
    restricted BOOLEAN NOT NULL,
    granted_by UUID NOT NULL,
    granted_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    CHECK ((target_kind='OBJECT' AND target_id IS NOT NULL AND target_type IS NULL)
        OR (target_kind='TYPE' AND target_id IS NULL AND target_type IS NOT NULL)
        OR (target_kind='GLOBAL' AND target_id IS NULL AND target_type IS NULL)),
    CHECK ((recipient_kind='OBJECT' AND recipient_id IS NOT NULL AND recipient_type IS NULL)
        OR (recipient_kind='TYPE' AND recipient_id IS NULL AND recipient_type IS NOT NULL)
        OR (recipient_kind IN ('PUBLIC', 'ANY') AND recipient_id IS NULL AND recipient_type IS NULL))
);
CREATE INDEX property_grant_delegations_delegate ON property_grant_delegations(delegate_id);

CREATE TABLE property_grant_history (
    id UUID PRIMARY KEY DEFAULT uuidv7(),
    grant_kind TEXT NOT NULL CHECK (grant_kind IN ('ACCESS', 'DELEGATION')),
    event TEXT NOT NULL CHECK (event IN ('GRANT', 'REVOKE')),
    grant_id UUID NOT NULL,
    granted_by UUID NOT NULL,
    changed_by UUID,
    occurred_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    details JSONB NOT NULL
);
CREATE INDEX property_grant_history_issuer ON property_grant_history(granted_by, occurred_at, id);

CREATE FUNCTION audit_property_grant() RETURNS TRIGGER AS $$
DECLARE
    entry JSONB;
BEGIN
    entry := CASE WHEN TG_OP='INSERT' THEN to_jsonb(NEW) ELSE to_jsonb(OLD) END;
    INSERT INTO property_grant_history (grant_kind, event, grant_id, granted_by, changed_by, details)
    VALUES (TG_ARGV[0], CASE WHEN TG_OP='INSERT' THEN 'GRANT' ELSE 'REVOKE' END,
        (entry->>'id')::uuid, (entry->>'granted_by')::uuid,
        NULLIF(current_setting('tinymire.property_grant_actor', true), '')::uuid, entry);
    RETURN NULL;
END;
$$ LANGUAGE plpgsql;
CREATE TRIGGER audit_property_access_grant
    AFTER INSERT OR DELETE ON property_access_grants
    FOR EACH ROW EXECUTE FUNCTION audit_property_grant('ACCESS');
CREATE TRIGGER audit_property_grant_delegation
    AFTER INSERT OR DELETE ON property_grant_delegations
    FOR EACH ROW EXECUTE FUNCTION audit_property_grant('DELEGATION');

CREATE FUNCTION prevent_property_grant_update() RETURNS TRIGGER AS $$
BEGIN
    RAISE EXCEPTION 'Property grants and delegations must be revoked and recreated';
END;
$$ LANGUAGE plpgsql;
CREATE TRIGGER prevent_property_access_grant_update
    BEFORE UPDATE ON property_access_grants
    FOR EACH ROW EXECUTE FUNCTION prevent_property_grant_update();
CREATE TRIGGER prevent_property_grant_delegation_update
    BEFORE UPDATE ON property_grant_delegations
    FOR EACH ROW EXECUTE FUNCTION prevent_property_grant_update();

CREATE FUNCTION revoke_property_grants_on_owner_change() RETURNS TRIGGER AS $$
BEGIN
    IF OLD.owner_id IS DISTINCT FROM NEW.owner_id THEN
        DELETE FROM property_access_grants WHERE target_id=NEW.id OR recipient_id=NEW.id;
        DELETE FROM property_grant_delegations
        WHERE delegate_id=NEW.id OR target_id=NEW.id OR recipient_id=NEW.id;
    END IF;
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;
CREATE TRIGGER after_change_property_grant_owner
    AFTER UPDATE OF owner_id ON objects
    FOR EACH ROW EXECUTE FUNCTION revoke_property_grants_on_owner_change();

COMMIT;
