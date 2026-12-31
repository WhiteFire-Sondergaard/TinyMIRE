-- Run explicitly with the server stopped; retains legacy properties and descendants.
BEGIN;

LOCK TABLE object_properties IN SHARE ROW EXCLUSIVE MODE;

DO $migration$
DECLARE
    conflict_dbref BIGINT;
BEGIN
    SELECT o.dbref INTO conflict_dbref
    FROM object_properties legacy
    JOIN object_properties current
      ON current.object_id=legacy.object_id AND lower(current.prop_path)='/_/rde'
    JOIN objects o ON o.id=legacy.object_id
    WHERE lower(legacy.prop_path)='/_remote_desc'
      AND (legacy.prop_type, legacy.prop_text, legacy.prop_integer, legacy.prop_float,
           legacy.prop_boolean, legacy.prop_reference_id, legacy.prop_json)
          IS DISTINCT FROM
          (current.prop_type, current.prop_text, current.prop_integer, current.prop_float,
           current.prop_boolean, current.prop_reference_id, current.prop_json)
    ORDER BY o.dbref LIMIT 1;
    IF FOUND THEN
        RAISE EXCEPTION 'Conflicting remote descriptions on object #%: resolve before migration', conflict_dbref;
    END IF;
END $migration$;

INSERT INTO object_properties
    (object_id, prop_path, prop_type, prop_text, prop_integer, prop_float,
     prop_boolean, prop_reference_id, prop_json, updated_at)
SELECT legacy.object_id, '/_/rde', legacy.prop_type, legacy.prop_text, legacy.prop_integer, legacy.prop_float,
       legacy.prop_boolean, legacy.prop_reference_id, legacy.prop_json, legacy.updated_at
FROM object_properties legacy
WHERE lower(legacy.prop_path)='/_remote_desc'
  AND NOT EXISTS (
    SELECT 1 FROM object_properties current
    WHERE current.object_id=legacy.object_id AND lower(current.prop_path)='/_/rde'
  );

COMMIT;
