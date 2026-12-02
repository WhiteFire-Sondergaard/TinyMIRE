-- Apply after object-capability-policies-migration.sql to a disposable database.
BEGIN;

INSERT INTO capability_definitions (name, description, owner_manageable, target_type, principal_type)
VALUES ('exit.accept_arguments', 'Allow an exit to match trailing arguments', TRUE, 'EXIT', NULL)
ON CONFLICT (name) DO UPDATE SET
    description=EXCLUDED.description,
    owner_manageable=TRUE,
    target_type='EXIT',
    principal_type=NULL;

INSERT INTO capability_allowed_scopes (capability, scope_kind)
VALUES ('exit.accept_arguments', 'OBJECT')
ON CONFLICT DO NOTHING;

INSERT INTO capability_flag_effects (flag, object_type, capability, effect)
VALUES ('HAVEN', 'EXIT', 'exit.accept_arguments', 'PUBLIC_OBJECT')
ON CONFLICT DO NOTHING;

COMMIT;
