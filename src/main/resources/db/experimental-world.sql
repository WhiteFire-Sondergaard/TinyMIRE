-- Synthetic local-only fixture. Apply ONLY to a disposable database after
-- schema.sql and seed-new-world.sql. There is deliberately no authentication.
BEGIN;

DO $fixture$
DECLARE
    owner UUID;
    start_room UUID;
    garden UUID := uuidv7();
    account UUID := uuidv7();
    explorer UUID := uuidv7();
    north_exit UUID := uuidv7();
    south_exit UUID := uuidv7();
BEGIN
    IF (SELECT count(*) FROM objects) <> 5
        OR NOT EXISTS (SELECT 1 FROM objects WHERE dbref = 2 AND name = 'Wizard' AND object_type = 'PERSONA')
        OR NOT EXISTS (SELECT 1 FROM objects WHERE dbref = 1 AND name = 'Start/Limbo' AND object_type = 'ROOM') THEN
        RAISE EXCEPTION 'Experimental fixture requires a five-object new-world seed';
    END IF;
    SELECT id INTO owner FROM objects WHERE dbref = 2;
    SELECT id INTO start_room FROM objects WHERE dbref = 1;
    INSERT INTO objects (id, object_type, name, owner_id, location_id) VALUES
        (garden, 'ROOM', 'Garden', owner, start_room),
        (account, 'USER', 'Test account', NULL, NULL),
        (explorer, 'PERSONA', 'Explorer', account, start_room),
        (north_exit, 'EXIT', 'north', owner, start_room),
        (south_exit, 'EXIT', 'south', owner, garden);
    INSERT INTO rooms (object_id) VALUES (garden);
    INSERT INTO object_properties (object_id, prop_path, prop_value) VALUES
        (start_room, '/_/desc', to_jsonb('A quiet starting room with a path north.'::text)),
        (garden, '/_/desc', to_jsonb('A small garden. The path leads south.'::text));
    INSERT INTO users (object_id, login_name, password_hash) VALUES (account, 'test', '!UNSET_LOCKED_ACCOUNT!');
    INSERT INTO personas (object_id, home_id) VALUES (explorer, start_room);
    INSERT INTO exits (object_id) VALUES (north_exit), (south_exit);
    INSERT INTO exit_links (exit_id, destination_kind, destination_id, link_order) VALUES
        (north_exit, 'OBJECT', garden, 0), (south_exit, 'OBJECT', start_room, 0);
    CREATE TABLE experimental_world (
        singleton BOOLEAN PRIMARY KEY DEFAULT TRUE CHECK (singleton),
        persona_id UUID NOT NULL REFERENCES personas(object_id)
    );
    INSERT INTO experimental_world (persona_id) VALUES (explorer);
END $fixture$;

COMMIT;
