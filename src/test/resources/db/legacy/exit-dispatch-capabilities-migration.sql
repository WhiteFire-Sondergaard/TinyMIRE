-- Apply once after object-capability-policies-migration.sql to an existing database.
BEGIN;

INSERT INTO capability_definitions (name, description, owner_manageable, target_type, principal_type) VALUES
    ('exit.dispatch_priority', 'Prioritize this exit over ordinary matching exits', FALSE, NULL, 'EXIT'),
    ('exit.override_builtin', 'Allow this exit to intercept exact eligible built-in names or aliases', FALSE, NULL, 'EXIT'),
    ('room.randomize_exit_ambiguity', 'Randomize same-room ambiguous exit matches', FALSE, NULL, 'ROOM')
ON CONFLICT (name) DO UPDATE SET
    description=EXCLUDED.description,
    owner_manageable=FALSE,
    target_type=EXCLUDED.target_type,
    principal_type=EXCLUDED.principal_type;

INSERT INTO capability_allowed_scopes (capability, scope_kind) VALUES
    ('exit.dispatch_priority', 'GLOBAL'),
    ('exit.override_builtin', 'GLOBAL'),
    ('room.randomize_exit_ambiguity', 'GLOBAL')
ON CONFLICT (capability, scope_kind) DO NOTHING;

COMMIT;
