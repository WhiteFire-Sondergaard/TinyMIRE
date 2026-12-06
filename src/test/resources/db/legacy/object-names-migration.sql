-- Apply once to an existing schema. Invalid or duplicate names must be
-- resolved before this migration can succeed.
BEGIN;

ALTER TABLE objects
    ADD CONSTRAINT objects_legacy_name_check CHECK (
        name <> '' AND left(name, 1) NOT IN ('#', '$', '*')
        AND position('=' IN name) = 0 AND position('&' IN name) = 0
        AND position('|' IN name) = 0 AND position(chr(13) IN name) = 0
        AND name !~ '(^| )!' AND lower(name) NOT IN ('me', 'here', 'home')
    ),
    ADD CONSTRAINT personas_legacy_name_check CHECK (
        object_type <> 'PERSONA'
        OR (octet_length(name) <= 16 AND name COLLATE "C" ~ '^[!-~]+$')
    );

CREATE UNIQUE INDEX idx_objects_persona_name
    ON objects (lower(name)) WHERE object_type = 'PERSONA';

COMMIT;
