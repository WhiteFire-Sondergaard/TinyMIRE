-- Apply only to a version 6 TinyMIRE schema, in one transaction.
BEGIN;
SELECT advance_schema_version(6);

ALTER TABLE capability_grant_history DROP CONSTRAINT capability_grant_history_source_kind_check;
ALTER TABLE capability_grant_history ADD CONSTRAINT capability_grant_history_source_kind_check
    CHECK (source_kind IN ('PRINCIPAL', 'OBJECT', 'PRINCIPAL_DEFAULT', 'OBJECT_DEFAULT', 'FLAG',
                           'POLICY_OBJECT', 'POLICY_TYPE_DEFAULT', 'POLICY_GATE'));

INSERT INTO policy_definitions VALUES
    ('envprop', 'Environment-property publication and acceptance', TRUE, FALSE);

CREATE TABLE policy_gate_rules (
    id UUID PRIMARY KEY DEFAULT uuidv7(),
    policy_name TEXT NOT NULL REFERENCES policy_definitions(name),
    rule_kind TEXT NOT NULL CHECK (rule_kind IN ('PUBLISH', 'SOURCE', 'ACCEPT')),
    authority TEXT NOT NULL CHECK (authority IN ('SITE', 'SOURCE', 'CONSUMER')),
    consumer_kind TEXT NOT NULL CHECK (consumer_kind IN ('ANY', 'OBJECT', 'OWNER')),
    consumer_id UUID REFERENCES objects(id) ON DELETE CASCADE,
    source_kind TEXT NOT NULL CHECK (source_kind IN ('ANY', 'OBJECT', 'OWNER')),
    source_id UUID REFERENCES objects(id) ON DELETE CASCADE,
    prop_path CITEXT NOT NULL,
    subtree BOOLEAN NOT NULL,
    effect TEXT NOT NULL CHECK (effect IN ('allow', 'deny', 'mandatory_allow')),
    CHECK ((consumer_kind='ANY') = (consumer_id IS NULL)),
    CHECK ((source_kind='ANY') = (source_id IS NULL)),
    CHECK (starts_with(prop_path::text, '/') AND position('//' IN prop_path::text)=0
           AND position(':' IN prop_path::text)=0
           AND (prop_path::text='/' OR right(prop_path::text, 1)<>'/')),
    CHECK (prop_path::text<>'/' OR subtree),
    CHECK (policy_name='envprop'),
    CHECK ((rule_kind='PUBLISH' AND authority='SITE'
            AND consumer_kind='ANY' AND source_kind='ANY' AND effect IN ('allow', 'deny'))
        OR (rule_kind='SOURCE' AND authority IN ('SITE', 'SOURCE')
            AND effect IN ('allow', 'deny') AND (authority='SITE' OR source_kind<>'ANY'))
        OR (rule_kind='ACCEPT' AND authority IN ('SITE', 'CONSUMER')
            AND (authority='SITE' OR (consumer_kind<>'ANY' AND effect<>'mandatory_allow')))),
    UNIQUE NULLS NOT DISTINCT
        (policy_name, rule_kind, authority, consumer_kind, consumer_id, source_kind, source_id, prop_path, subtree)
);

CREATE FUNCTION check_policy_gate_selectors() RETURNS TRIGGER AS $$
DECLARE
    object_kind object_type_enum;
BEGIN
    IF NEW.consumer_id IS NOT NULL THEN
        SELECT object_type INTO object_kind FROM objects WHERE id=NEW.consumer_id;
        IF object_kind IS NULL OR object_kind='USER'
           OR (NEW.consumer_kind='OWNER' AND object_kind NOT IN ('PERSONA', 'GROUP')) THEN
            RAISE EXCEPTION 'Invalid gate consumer selector';
        END IF;
    END IF;
    IF NEW.source_id IS NOT NULL THEN
        SELECT object_type INTO object_kind FROM objects WHERE id=NEW.source_id;
        IF object_kind IS NULL OR object_kind='USER'
           OR (NEW.source_kind='OWNER' AND object_kind NOT IN ('PERSONA', 'GROUP')) THEN
            RAISE EXCEPTION 'Invalid gate source selector';
        END IF;
    END IF;
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;
CREATE TRIGGER before_change_policy_gate_rule
    BEFORE INSERT OR UPDATE ON policy_gate_rules
    FOR EACH ROW EXECUTE FUNCTION check_policy_gate_selectors();
CREATE TRIGGER audit_policy_gate_rule
    AFTER INSERT OR UPDATE OR DELETE ON policy_gate_rules
    FOR EACH ROW EXECUTE FUNCTION audit_policy_rule('POLICY_GATE');

CREATE FUNCTION revoke_policy_gates_on_transfer() RETURNS TRIGGER AS $$
BEGIN
    IF OLD.owner_id IS DISTINCT FROM NEW.owner_id THEN
        DELETE FROM policy_gate_rules r
        WHERE r.effect IN ('allow', 'mandatory_allow')
          AND (r.consumer_id=NEW.id OR r.source_id=NEW.id
            OR (NEW.object_type='GROUP' AND (
                EXISTS (SELECT 1 FROM objects o WHERE o.id=r.consumer_id AND o.owner_id=NEW.id)
                OR EXISTS (SELECT 1 FROM objects o WHERE o.id=r.source_id AND o.owner_id=NEW.id))));
    END IF;
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;
CREATE TRIGGER after_change_policy_gate_owner
    AFTER UPDATE OF owner_id ON objects
    FOR EACH ROW EXECUTE FUNCTION revoke_policy_gates_on_transfer();

COMMIT;
