-- Apply once after the capability-grants migration.
BEGIN;
INSERT INTO capability_definitions (name, description, target_type, principal_type)
VALUES ('build.create', 'Create world objects', NULL, NULL);
INSERT INTO capability_allowed_scopes (capability, scope_kind) VALUES ('build.create', 'GLOBAL');
COMMIT;
