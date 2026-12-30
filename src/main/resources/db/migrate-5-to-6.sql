-- Apply only to a version 5 TinyMIRE schema, in one transaction.
BEGIN;
SELECT advance_schema_version(5);

DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM objects
               WHERE object_type IN ('USER', 'GROUP') AND remote_look_policy <> 'inherit') THEN
        RAISE EXCEPTION 'Unsupported remote-look policy on a USER or GROUP; resolve it before migration';
    END IF;
END;
$$ LANGUAGE plpgsql;

INSERT INTO capability_definitions (name, description, target_type, principal_type)
VALUES ('policy.manage', 'Manage object policy rules in scope', NULL, 'PERSONA');
INSERT INTO capability_allowed_scopes (capability, scope_kind) VALUES
    ('policy.manage', 'GLOBAL'), ('policy.manage', 'OBJECT'), ('policy.manage', 'GROUP_OWNED');

ALTER TABLE capability_grant_history DROP CONSTRAINT capability_grant_history_source_kind_check;
ALTER TABLE capability_grant_history ADD CONSTRAINT capability_grant_history_source_kind_check
    CHECK (source_kind IN ('PRINCIPAL', 'OBJECT', 'PRINCIPAL_DEFAULT', 'OBJECT_DEFAULT', 'FLAG',
                           'POLICY_OBJECT', 'POLICY_TYPE_DEFAULT'));

CREATE FUNCTION check_policy_manage_capability() RETURNS TRIGGER AS $$
BEGIN
    IF NEW.capability='policy.manage' THEN
        RAISE EXCEPTION 'policy.manage requires a principal grant';
    END IF;
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;
CREATE TRIGGER before_policy_manage_object
    BEFORE INSERT OR UPDATE ON object_capability_policies
    FOR EACH ROW EXECUTE FUNCTION check_policy_manage_capability();
CREATE TRIGGER before_policy_manage_default
    BEFORE INSERT OR UPDATE ON object_capability_type_defaults
    FOR EACH ROW EXECUTE FUNCTION check_policy_manage_capability();

CREATE TABLE policy_definitions (
    name TEXT PRIMARY KEY,
    description TEXT NOT NULL,
    clear_allow_on_transfer BOOLEAN NOT NULL,
    clear_deny_on_transfer BOOLEAN NOT NULL
);
CREATE TABLE policy_object_types (
    policy_name TEXT NOT NULL REFERENCES policy_definitions(name),
    object_type object_type_enum NOT NULL,
    PRIMARY KEY (policy_name, object_type)
);
INSERT INTO policy_definitions VALUES
    ('look.remote', 'Remote inspection of an object or its contents', TRUE, FALSE);
INSERT INTO policy_object_types (policy_name, object_type)
SELECT 'look.remote', unnest(ARRAY['ROOM', 'THING', 'PERSONA', 'SCRIPT', 'EXIT']::object_type_enum[]);

CREATE TABLE object_policy_rules (
    id UUID PRIMARY KEY DEFAULT uuidv7(),
    object_id UUID NOT NULL REFERENCES objects(id) ON DELETE CASCADE,
    policy_name TEXT NOT NULL REFERENCES policy_definitions(name),
    effect TEXT NOT NULL CHECK (effect IN ('allow', 'deny')),
    UNIQUE (object_id, policy_name)
);
CREATE TABLE object_policy_type_defaults (
    id UUID PRIMARY KEY DEFAULT uuidv7(),
    policy_name TEXT NOT NULL,
    object_type object_type_enum NOT NULL,
    effect TEXT NOT NULL CHECK (effect IN ('allow', 'deny')),
    FOREIGN KEY (policy_name, object_type) REFERENCES policy_object_types(policy_name, object_type),
    UNIQUE (policy_name, object_type)
);

CREATE FUNCTION check_object_policy_type() RETURNS TRIGGER AS $$
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM objects o JOIN policy_object_types t ON t.object_type=o.object_type
        WHERE o.id=NEW.object_id AND t.policy_name=NEW.policy_name
    ) THEN
        RAISE EXCEPTION 'Object type is not supported by policy %', NEW.policy_name;
    END IF;
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;
CREATE TRIGGER before_change_object_policy_rule
    BEFORE INSERT OR UPDATE ON object_policy_rules
    FOR EACH ROW EXECUTE FUNCTION check_object_policy_type();

INSERT INTO object_policy_rules (object_id, policy_name, effect)
SELECT id, 'look.remote', remote_look_policy FROM objects WHERE remote_look_policy <> 'inherit';
INSERT INTO capability_grant_history (source_kind, event, source_id, capability, details)
SELECT 'POLICY_OBJECT', 'BASELINE', id, 'policy:' || policy_name, to_jsonb(r)
FROM object_policy_rules r;

CREATE FUNCTION audit_policy_rule() RETURNS TRIGGER AS $$
DECLARE
    entry JSONB;
    entry_event TEXT;
    actor UUID := NULLIF(current_setting('tinymire.capability_actor', true), '')::uuid;
    issuer UUID;
BEGIN
    IF TG_OP='UPDATE' AND to_jsonb(OLD)=to_jsonb(NEW) THEN RETURN NULL; END IF;
    FOR entry, entry_event IN
        SELECT v.entry, v.event FROM (VALUES
            (CASE WHEN TG_OP <> 'INSERT' THEN to_jsonb(OLD) END, 'REVOKE'),
            (CASE WHEN TG_OP <> 'DELETE' THEN to_jsonb(NEW) END, 'GRANT')
        ) AS v(entry, event) WHERE v.entry IS NOT NULL
    LOOP
        issuer := actor;
        IF entry_event='REVOKE' THEN
            SELECT h.issued_by INTO issuer FROM capability_grant_history h
            WHERE h.source_kind=TG_ARGV[0] AND h.source_id=(entry->>'id')::uuid
              AND h.event IN ('GRANT', 'BASELINE')
            ORDER BY h.occurred_at DESC, h.id DESC LIMIT 1;
        END IF;
        INSERT INTO capability_grant_history
            (source_kind, event, source_id, capability, issued_by, changed_by, details)
        VALUES (TG_ARGV[0], entry_event, (entry->>'id')::uuid,
            'policy:' || (entry->>'policy_name'), issuer, actor, entry);
    END LOOP;
    RETURN NULL;
END;
$$ LANGUAGE plpgsql;
CREATE TRIGGER audit_object_policy_rule
    AFTER INSERT OR UPDATE OR DELETE ON object_policy_rules
    FOR EACH ROW EXECUTE FUNCTION audit_policy_rule('POLICY_OBJECT');
CREATE TRIGGER audit_object_policy_type_default
    AFTER INSERT OR UPDATE OR DELETE ON object_policy_type_defaults
    FOR EACH ROW EXECUTE FUNCTION audit_policy_rule('POLICY_TYPE_DEFAULT');

CREATE FUNCTION revoke_object_policies_on_transfer() RETURNS TRIGGER AS $$
BEGIN
    IF OLD.owner_id IS DISTINCT FROM NEW.owner_id THEN
        DELETE FROM object_policy_rules r USING policy_definitions d
        WHERE r.object_id=NEW.id AND d.name=r.policy_name
          AND ((r.effect='allow' AND d.clear_allow_on_transfer)
            OR (r.effect='deny' AND d.clear_deny_on_transfer));
    END IF;
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;
CREATE TRIGGER after_change_object_policy_owner
    AFTER UPDATE OF owner_id ON objects
    FOR EACH ROW EXECUTE FUNCTION revoke_object_policies_on_transfer();

CREATE OR REPLACE FUNCTION track_object_owner_generation() RETURNS TRIGGER AS $$
BEGIN
    NEW.owner_generation := OLD.owner_generation
        + CASE WHEN OLD.owner_id IS DISTINCT FROM NEW.owner_id THEN 1 ELSE 0 END;
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;
ALTER TABLE objects DROP COLUMN remote_look_policy;

COMMIT;
