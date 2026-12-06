-- Apply once to a disposable database using the earlier typed-property schema.
-- Invalid paths or case-insensitive duplicates abort the entire migration.
BEGIN;

ALTER TABLE object_properties
    ADD CONSTRAINT object_properties_canonical_path_check
    CHECK (prop_path ~ '^/[^/]+(/[^/]+)*$' AND position(':' IN prop_path) = 0);

CREATE UNIQUE INDEX idx_object_properties_canonical_path
    ON object_properties(object_id, lower(prop_path));

COMMIT;
