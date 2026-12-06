-- Apply once after property-grants-migration.sql.
BEGIN;

ALTER TABLE property_access_grants ALTER COLUMN target_id DROP NOT NULL;
ALTER TABLE property_access_grants ADD COLUMN invoker_script_id UUID
    REFERENCES scripts(object_id) ON DELETE CASCADE;
ALTER TABLE property_access_grants ADD CONSTRAINT property_access_grants_target_check
    CHECK ((target_id IS NOT NULL AND invoker_script_id IS NULL)
        OR (target_id IS NULL AND recipient_id IS NULL AND invoker_script_id IS NOT NULL));
CREATE INDEX property_access_grants_invoker ON property_access_grants(invoker_script_id, operation);

ALTER TABLE property_grant_delegations DROP CONSTRAINT property_grant_delegations_target_kind_check;
ALTER TABLE property_grant_delegations ADD CONSTRAINT property_grant_delegations_target_kind_check
    CHECK (target_kind IN ('OBJECT', 'TYPE', 'GLOBAL', 'INVOKER'));
ALTER TABLE property_grant_delegations DROP CONSTRAINT property_grant_delegations_check;
ALTER TABLE property_grant_delegations ADD CONSTRAINT property_grant_delegations_check
    CHECK ((target_kind='OBJECT' AND target_id IS NOT NULL AND target_type IS NULL)
        OR (target_kind='TYPE' AND target_id IS NULL AND target_type IS NOT NULL)
        OR (target_kind IN ('GLOBAL', 'INVOKER') AND target_id IS NULL AND target_type IS NULL));

CREATE OR REPLACE FUNCTION revoke_property_grants_on_owner_change() RETURNS TRIGGER AS $$
BEGIN
    IF OLD.owner_id IS DISTINCT FROM NEW.owner_id THEN
        DELETE FROM property_access_grants
        WHERE target_id=NEW.id OR recipient_id=NEW.id OR invoker_script_id=NEW.id;
        DELETE FROM property_grant_delegations
        WHERE delegate_id=NEW.id OR target_id=NEW.id OR recipient_id=NEW.id;
    END IF;
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;

COMMIT;
