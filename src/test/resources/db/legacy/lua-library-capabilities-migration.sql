-- Apply after object-capability-policies-migration.sql to a disposable database.
BEGIN;

INSERT INTO capability_definitions (name, description, target_type, principal_type, owner_manageable)
VALUES
    ('script.approve_library', 'Manage library approval for scripts', 'SCRIPT', 'PERSONA', FALSE),
    ('script.approved_library', 'Allow this script to be loaded as a library', 'SCRIPT', NULL, FALSE)
ON CONFLICT (name) DO UPDATE SET
    description=EXCLUDED.description,
    target_type=EXCLUDED.target_type,
    principal_type=EXCLUDED.principal_type,
    owner_manageable=FALSE;

INSERT INTO capability_allowed_scopes (capability, scope_kind) VALUES
    ('script.approve_library', 'GLOBAL'), ('script.approve_library', 'OBJECT'),
    ('script.approve_library', 'GROUP_OWNED'), ('script.approved_library', 'OBJECT')
ON CONFLICT DO NOTHING;

COMMIT;
