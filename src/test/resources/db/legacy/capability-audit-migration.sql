-- Apply once after object-type-defaults-migration.sql.
BEGIN;

ALTER TABLE object_capability_policies ADD COLUMN id UUID NOT NULL DEFAULT uuidv7() UNIQUE;
ALTER TABLE principal_capability_type_defaults ADD COLUMN id UUID NOT NULL DEFAULT uuidv7() UNIQUE;
ALTER TABLE object_capability_type_defaults ADD COLUMN id UUID NOT NULL DEFAULT uuidv7() UNIQUE;

CREATE TABLE capability_grant_history (
    id UUID PRIMARY KEY DEFAULT uuidv7(),
    source_kind TEXT NOT NULL CHECK (source_kind IN
        ('PRINCIPAL', 'OBJECT', 'PRINCIPAL_DEFAULT', 'OBJECT_DEFAULT', 'FLAG')),
    event TEXT NOT NULL CHECK (event IN ('BASELINE', 'GRANT', 'REVOKE', 'METADATA', 'FLAG_SET', 'FLAG_CLEAR')),
    source_id UUID NOT NULL,
    capability TEXT,
    issued_by UUID,
    changed_by UUID,
    occurred_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    details JSONB NOT NULL
);
CREATE INDEX capability_history_issuer ON capability_grant_history(issued_by, occurred_at, id);
CREATE INDEX capability_history_actor ON capability_grant_history(changed_by, occurred_at, id);
CREATE INDEX capability_history_capability ON capability_grant_history(capability, occurred_at, id);
CREATE INDEX capability_history_source ON capability_grant_history(source_kind, source_id, occurred_at, id);
CREATE INDEX capability_history_details ON capability_grant_history USING GIN (details jsonb_path_ops);

CREATE FUNCTION audit_capability_grant() RETURNS TRIGGER AS $$
DECLARE
    before_entry JSONB;
    after_entry JSONB;
    entry JSONB;
    entry_event TEXT;
    issuer UUID;
    actor UUID := NULLIF(current_setting('tinymire.capability_actor', true), '')::uuid;
BEGIN
    IF TG_OP <> 'INSERT' THEN before_entry := to_jsonb(OLD); END IF;
    IF TG_OP <> 'DELETE' THEN after_entry := to_jsonb(NEW); END IF;
    IF TG_OP='UPDATE' AND before_entry=after_entry THEN RETURN NULL; END IF;
    IF TG_OP='UPDATE' AND (before_entry - 'granted_by' - 'granted_at')
            = (after_entry - 'granted_by' - 'granted_at') THEN
        issuer := (before_entry->>'granted_by')::uuid;
        IF issuer IS NULL THEN
            SELECT h.issued_by INTO issuer FROM capability_grant_history h
            WHERE h.source_kind=TG_ARGV[0] AND h.source_id=(before_entry->>'id')::uuid
              AND h.event IN ('GRANT', 'BASELINE') ORDER BY h.occurred_at DESC, h.id DESC LIMIT 1;
        END IF;
        INSERT INTO capability_grant_history (source_kind, event, source_id, capability, issued_by, changed_by, details)
        VALUES (TG_ARGV[0], 'METADATA', (after_entry->>'id')::uuid, after_entry->>'capability', issuer, actor,
            after_entry || jsonb_build_object('previous_granted_by', before_entry->'granted_by',
                                             'previous_granted_at', before_entry->'granted_at'));
        RETURN NULL;
    END IF;
    FOR entry, entry_event IN
        SELECT v.entry, v.event FROM (VALUES (before_entry, 'REVOKE'), (after_entry, 'GRANT')) AS v(entry, event)
        WHERE v.entry IS NOT NULL
    LOOP
        issuer := (entry->>'granted_by')::uuid;
        IF issuer IS NULL AND entry_event='REVOKE' THEN
            SELECT h.issued_by INTO issuer FROM capability_grant_history h
            WHERE h.source_kind=TG_ARGV[0] AND h.source_id=(entry->>'id')::uuid
              AND h.event IN ('GRANT', 'BASELINE') ORDER BY h.occurred_at DESC, h.id DESC LIMIT 1;
        END IF;
        INSERT INTO capability_grant_history (source_kind, event, source_id, capability, issued_by, changed_by, details)
        VALUES (TG_ARGV[0], entry_event, (entry->>'id')::uuid, entry->>'capability', issuer, actor, entry);
    END LOOP;
    RETURN NULL;
END;
$$ LANGUAGE plpgsql;
CREATE TRIGGER audit_principal_capability_grant
    AFTER INSERT OR UPDATE OR DELETE ON capability_grants
    FOR EACH ROW EXECUTE FUNCTION audit_capability_grant('PRINCIPAL');
CREATE TRIGGER audit_object_capability_policy
    AFTER INSERT OR UPDATE OR DELETE ON object_capability_policies
    FOR EACH ROW EXECUTE FUNCTION audit_capability_grant('OBJECT');
CREATE TRIGGER audit_principal_capability_type_default
    AFTER INSERT OR UPDATE OR DELETE ON principal_capability_type_defaults
    FOR EACH ROW EXECUTE FUNCTION audit_capability_grant('PRINCIPAL_DEFAULT');
CREATE TRIGGER audit_object_capability_type_default
    AFTER INSERT OR UPDATE OR DELETE ON object_capability_type_defaults
    FOR EACH ROW EXECUTE FUNCTION audit_capability_grant('OBJECT_DEFAULT');

CREATE FUNCTION audit_capability_flags() RETURNS TRIGGER AS $$
DECLARE
    old_flags object_flag_enum[] := ARRAY[]::object_flag_enum[];
    new_flags object_flag_enum[] := ARRAY[]::object_flag_enum[];
    target_id UUID;
    target_type object_type_enum;
    actor UUID := NULLIF(current_setting('tinymire.capability_actor', true), '')::uuid;
    issuer UUID;
    item RECORD;
    event_name TEXT;
BEGIN
    IF TG_OP <> 'INSERT' THEN old_flags := OLD.flags; END IF;
    IF TG_OP <> 'DELETE' THEN
        new_flags := NEW.flags; target_id := NEW.id; target_type := NEW.object_type;
    ELSE
        target_id := OLD.id; target_type := OLD.object_type;
    END IF;
    FOR item IN
        SELECT f.flag, m.capability, m.effect
        FROM (SELECT DISTINCT unnest(old_flags || new_flags) AS flag) f
        LEFT JOIN capability_flag_effects m ON m.flag=f.flag AND m.object_type=target_type
        WHERE (f.flag=ANY(old_flags)) <> (f.flag=ANY(new_flags))
          AND (m.capability IS NOT NULL OR f.flag IN ('WIZARD', 'QUELL'))
    LOOP
        event_name := CASE WHEN item.flag=ANY(new_flags) THEN 'FLAG_SET' ELSE 'FLAG_CLEAR' END;
        issuer := actor;
        IF event_name='FLAG_CLEAR' THEN
            SELECT h.issued_by INTO issuer FROM capability_grant_history h
            WHERE h.source_kind='FLAG' AND h.source_id=target_id
              AND h.capability IS NOT DISTINCT FROM item.capability
              AND h.details->>'flag'=item.flag::text
              AND h.details->>'effect' IS NOT DISTINCT FROM item.effect
              AND h.event IN ('FLAG_SET', 'BASELINE')
            ORDER BY h.occurred_at DESC, h.id DESC LIMIT 1;
        END IF;
        INSERT INTO capability_grant_history (source_kind, event, source_id, capability, issued_by, changed_by, details)
        VALUES ('FLAG', event_name, target_id, item.capability, issuer, actor,
            jsonb_build_object('object_id', target_id, 'object_type', target_type,
                               'flag', item.flag, 'effect', item.effect));
    END LOOP;
    RETURN NULL;
END;
$$ LANGUAGE plpgsql;
CREATE TRIGGER audit_capability_flags
    AFTER INSERT OR UPDATE OF flags OR DELETE ON objects
    FOR EACH ROW EXECUTE FUNCTION audit_capability_flags();

INSERT INTO capability_grant_history (source_kind, event, source_id, capability, issued_by, details)
SELECT 'PRINCIPAL', 'BASELINE', id, capability, granted_by, to_jsonb(g) FROM capability_grants g
UNION ALL
SELECT 'OBJECT', 'BASELINE', id, capability, granted_by, to_jsonb(p) FROM object_capability_policies p
UNION ALL
SELECT 'PRINCIPAL_DEFAULT', 'BASELINE', id, capability, granted_by, to_jsonb(d)
    FROM principal_capability_type_defaults d
UNION ALL
SELECT 'OBJECT_DEFAULT', 'BASELINE', id, capability, granted_by, to_jsonb(d)
    FROM object_capability_type_defaults d;

INSERT INTO capability_grant_history (source_kind, event, source_id, capability, details)
SELECT 'FLAG', 'BASELINE', o.id, m.capability,
    jsonb_build_object('object_id', o.id, 'object_type', o.object_type, 'flag', f.flag, 'effect', m.effect)
FROM objects o CROSS JOIN LATERAL (SELECT DISTINCT unnest(o.flags) AS flag) f
LEFT JOIN capability_flag_effects m ON m.flag=f.flag AND m.object_type=o.object_type
WHERE m.capability IS NOT NULL OR f.flag IN ('WIZARD', 'QUELL');

COMMIT;
