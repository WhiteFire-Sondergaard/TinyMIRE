-- ============================================================================
-- TinyMIRE Core Database Schema (PostgreSQL 18)
-- ============================================================================
-- Architecture Overview:
--   1. Internal vs. Display Identity:
--      - Every entity in `objects` has an immutable `id` (UUIDv7) used for ALL
--        internal foreign keys, Java domain models, web APIs, and JavaScript
--        script references.
--      - Every entity also has a reusable human-facing `dbref` (#0, #1, #42...)
--        for classic MUCK commands and display formatting.
--      - Because all foreign keys reference `objects(id)` (UUID) rather than
--        `dbref`, recycling and reusing a `#dbref` can NEVER cause stale/ghost
--        references to point to a newly created object.
--   2. Class Table Inheritance:
--      - `objects` stores universal fields (name, type, owner, location, flags,
--        ordering, and usage timestamps).
--      - Type-specific tables (`users`, `personas`, `groups`, `rooms`, `exits`,
--        `things`, `scripts`) share a 1-to-1 `object_id` PK/FK with `objects`.
--   3. Zero Garbage Objects:
--      - An explicitly authorized recycle operation resolves structural
--        references before deletion. Property references may remain dangling.
--        Successful deletes release the object's dbref.
--      - When a new object is inserted with `dbref IS NULL`, a `BEFORE INSERT`
--        trigger atomically pops the lowest available `#dbref` from
--        `recycled_dbrefs` (or advances `object_dbref_seq` if empty).
-- Apply once to an empty database or dedicated schema. This is not a migration.
-- ============================================================================

BEGIN;

CREATE EXTENSION IF NOT EXISTS citext;

CREATE TABLE tinymire_schema_version (
    singleton BOOLEAN PRIMARY KEY DEFAULT TRUE CHECK (singleton),
    version INTEGER NOT NULL CHECK (version >= 1)
);
INSERT INTO tinymire_schema_version (version) VALUES (8);

CREATE FUNCTION advance_schema_version(expected_version INTEGER) RETURNS VOID AS $$
DECLARE
    actual_version INTEGER;
BEGIN
    UPDATE tinymire_schema_version SET version = version + 1
    WHERE singleton AND version = expected_version;
    IF NOT FOUND THEN
        SELECT version INTO actual_version FROM tinymire_schema_version WHERE singleton;
        RAISE EXCEPTION 'Schema version mismatch: expected %, found %',
            expected_version, COALESCE(actual_version::TEXT, 'missing');
    END IF;
END;
$$ LANGUAGE plpgsql;

-- ============================================================================
-- 1. Core Enumerations
-- ============================================================================

-- Object types map 1-to-1 to legacy single-character MUCK type prefixes:
--   R = ROOM, P = PERSONA (formerly Player), E = EXIT, T = THING,
--   S = SCRIPT (formerly Program/MUF), G = GROUP, U = USER
DO $$ BEGIN
    CREATE TYPE object_type_enum AS ENUM (
        'ROOM',     -- R: Locations and global environments (#0, #2, etc.)
        'PERSONA',  -- P: In-world characters controlled by a User (formerly Player)
        'EXIT',     -- E: Exits and actions attached to a Room, Thing, or Persona
        'THING',    -- T: Physical items, props, containers
        'SCRIPT',   -- S: Executable programs (JavaScript primary; legacy MUF/MPI supported)
        'GROUP',    -- G: Shared ownership & build permission groups
        'USER'      -- U: Out-of-character authentication accounts owning Personas
    );
EXCEPTION
    WHEN duplicate_object THEN NULL;
END $$;

-- Active object flags (stored separately from object_type to avoid legacy bitmask
-- collisions such as 'M' for MUCKER vs. 'M' for MUF, or 'S' for STICKY vs. SCRIPT).
-- Obsolete flags from legacy MUCKs (KILL_OK, VEHICLE, INTERNAL, READMODE, ZOMBIE)
-- are intentionally omitted.
DO $$ BEGIN
    CREATE TYPE object_flag_enum AS ENUM (
        'WIZARD',   -- W: Full administrative/staff privileges
        'LINK_OK',  -- L: Allows other builders to @link exits to this object
        'DARK',     -- D: Hides object/persona from look/who lists (or suppresses script debug)
        'STICKY',   -- S: Sends Thing home when dropped; triggers Room drop-to behavior
        'BUILDER',  -- B: Grants building command privileges (@dig, @create, @open)
        'CHOWN_OK', -- C: Marks object available for @chown ownership transfer
        'JUMP_OK',  -- J: Allows teleportation (@tel) into or out of this room
        'HAVEN',    -- H: Marks room as quiet/safe or blocks pages/whispers on a Persona
        'ABODE',    -- A: Allows other Personas to set their home (@link me = here) here
        'MUCKER',   -- M: Grants scripting privileges (@script / JS execution)
        'QUELL',    -- Q: Temporarily suppresses WIZARD privileges on a Persona
        'ZONE'      -- Z: Marks a Room or Exit as a Zone controller for shared environment inheritance
    );
EXCEPTION
    WHEN duplicate_object THEN NULL;
END $$;

-- Supported scripting engines for SCRIPT objects
DO $$ BEGIN
    CREATE TYPE script_language_enum AS ENUM (
        'JS',       -- Primary modern TinyMIRE JavaScript engine
        'LUA',      -- Experimental Lua engine
        'MUF',      -- Legacy Multi-User Forth (compatibility/migration support)
        'MPI'       -- Legacy Message Parsing Interpreter (compatibility/migration support)
    );
EXCEPTION
    WHEN duplicate_object THEN NULL;
END $$;

DO $$ BEGIN
    CREATE TYPE property_type_enum AS ENUM (
        'STRING', 'INTEGER', 'FLOAT', 'BOOLEAN', 'REFERENCE', 'ARRAY', 'DICTIONARY'
    );
EXCEPTION
    WHEN duplicate_object THEN NULL;
END $$;

-- ============================================================================
-- 2. Sequences & #dbref Recycling Pool
-- ============================================================================

-- Monotonic sequence incremented every time an object moves into a container.
-- Replaces legacy C intrusive `next` linked-list pointers: sorting by
-- `location_order DESC` returns contents/exits in exact MUCK LIFO arrival order.
CREATE SEQUENCE IF NOT EXISTS object_move_seq START WITH 1 INCREMENT BY 1;

-- Explicit imports advance this sequence; automatic allocation starts at #0.
CREATE SEQUENCE IF NOT EXISTS object_dbref_seq MINVALUE 0 START WITH 0 INCREMENT BY 1;

-- Free-list pool of recycled #dbrefs so deleted objects leave zero TYPE_GARBAGE rows.
CREATE TABLE IF NOT EXISTS recycled_dbrefs (
    dbref BIGINT PRIMARY KEY CHECK (dbref >= 0),
    recycled_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp()
);

COMMENT ON TABLE recycled_dbrefs IS
    'Free-list pool of #dbrefs returned by deleted objects; popped lowest-first on new object creation.';

-- ============================================================================
-- 3. Base Objects Table (Universal Registry)
-- ============================================================================

CREATE TABLE IF NOT EXISTS objects (
    id UUID PRIMARY KEY DEFAULT uuidv7(),
    dbref BIGINT NOT NULL UNIQUE CHECK (dbref >= 0),
    object_type object_type_enum NOT NULL,
    name TEXT NOT NULL,
    CONSTRAINT objects_legacy_name_check CHECK (
        name <> '' AND left(name, 1) NOT IN ('#', '$', '*')
        AND position('=' IN name) = 0 AND position('&' IN name) = 0
        AND position('|' IN name) = 0 AND position(chr(13) IN name) = 0
        AND name !~ '(^| )!' AND lower(name) NOT IN ('me', 'here', 'home')
    ),
    CONSTRAINT personas_legacy_name_check CHECK (
        object_type <> 'PERSONA'
        OR (octet_length(name) <= 16 AND name COLLATE "C" ~ '^[!-~]+$')
    ),

    -- USERs have no owner; PERSONAs are owned by USERs; GROUPs by PERSONAs;
    -- all other object types by PERSONAs or GROUPs.
    owner_id UUID NULL REFERENCES objects(id) DEFERRABLE INITIALLY DEFERRED,
    owner_generation BIGINT NOT NULL DEFAULT 0,

    -- Container/parent location:
    --   * For PERSONA / THING: the ROOM or container holding them.
    --   * For EXIT: the source ROOM, THING, or PERSONA the exit is attached to.
    --   * For ROOM: the parent environment room (e.g., #0 Global Environment).
    --   * For USER / GROUP: NULL (non-spatial entities).
    location_id UUID NULL REFERENCES objects(id) DEFERRABLE INITIALLY DEFERRED,

    -- Monotonic arrival order within `location_id` (updated via nextval('object_move_seq') on move).
    -- Governs `look` display order; exit matching uses explicit capabilities and room depth.
    location_order BIGINT NOT NULL DEFAULT nextval('object_move_seq'),

    flags object_flag_enum[] NOT NULL DEFAULT '{}',
    created_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    last_used_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    use_count BIGINT NOT NULL DEFAULT 0
);

CREATE FUNCTION track_object_owner_generation() RETURNS TRIGGER AS $$
BEGIN
    NEW.owner_generation := OLD.owner_generation
        + CASE WHEN OLD.owner_id IS DISTINCT FROM NEW.owner_id THEN 1 ELSE 0 END;
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;
CREATE TRIGGER before_change_object_owner_generation
    BEFORE UPDATE ON objects FOR EACH ROW EXECUTE FUNCTION track_object_owner_generation();

COMMENT ON TABLE objects IS
    'Base registry for all TinyMIRE world entities. Uses UUIDv7 for internal FKs and reusable BIGINT dbref for display.';
COMMENT ON COLUMN objects.id IS
    'Immutable UUIDv7 primary key used for all foreign keys, APIs, and JS script handles.';
COMMENT ON COLUMN objects.dbref IS
    'Human-facing #dbref number (#0, #1, etc.). Automatically allocated and recycled via triggers.';
COMMENT ON COLUMN objects.location_order IS
    'Monotonic move sequence; ORDER BY location_order DESC yields most-recently-moved contents/exits first.';

-- Core indexes for spatial traversal, ownership queries, and flag filtering
CREATE INDEX IF NOT EXISTS idx_objects_location_order
    ON objects(location_id, location_order DESC);
CREATE INDEX IF NOT EXISTS idx_objects_owner
    ON objects(owner_id);
CREATE INDEX IF NOT EXISTS idx_objects_type
    ON objects(object_type);
CREATE INDEX IF NOT EXISTS idx_objects_flags
    ON objects USING GIN (flags);
CREATE UNIQUE INDEX idx_objects_persona_name
    ON objects (lower(name)) WHERE object_type = 'PERSONA';

-- ============================================================================
-- 4. Automatic #dbref Allocation & Recycling Triggers
-- ============================================================================

-- Allocation, explicit imports, and recycling share one transaction-level lock.
-- Sequence advances are intentionally not rolled back; failed imports may leave gaps.
CREATE OR REPLACE FUNCTION trg_lock_dbref_allocator()
RETURNS TRIGGER AS $$
BEGIN
    PERFORM pg_advisory_xact_lock(1414348114, 1);
    RETURN NULL;
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER lock_dbref_allocator
    BEFORE INSERT OR DELETE ON objects
    FOR EACH STATEMENT EXECUTE FUNCTION trg_lock_dbref_allocator();

CREATE OR REPLACE FUNCTION trg_allocate_object_dbref()
RETURNS TRIGGER AS $$
DECLARE
    v_dbref BIGINT;
    v_last BIGINT;
BEGIN
    IF NEW.dbref IS NULL THEN
        DELETE FROM recycled_dbrefs
        WHERE dbref = (
            SELECT dbref
            FROM recycled_dbrefs
            ORDER BY dbref ASC
            LIMIT 1
        )
        RETURNING dbref INTO v_dbref;

        IF v_dbref IS NULL THEN
            v_dbref := nextval('object_dbref_seq');
        END IF;

        NEW.dbref := v_dbref;
    ELSE
        DELETE FROM recycled_dbrefs WHERE dbref = NEW.dbref;
        SELECT last_value INTO v_last FROM object_dbref_seq;
        IF NEW.dbref >= v_last THEN
            PERFORM setval('object_dbref_seq', NEW.dbref, true);
        END IF;
    END IF;
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;

CREATE OR REPLACE FUNCTION trg_object_update()
RETURNS TRIGGER AS $$
BEGIN
    IF NEW.id IS DISTINCT FROM OLD.id OR NEW.dbref IS DISTINCT FROM OLD.dbref THEN
        RAISE EXCEPTION 'Object UUID and dbref cannot be changed';
    END IF;
    IF NEW.object_type IS DISTINCT FROM OLD.object_type THEN
        RAISE EXCEPTION 'Object type cannot be changed';
    END IF;
    IF NEW.location_id IS DISTINCT FROM OLD.location_id THEN
        NEW.location_order := nextval('object_move_seq');
    END IF;
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER before_update_object
    BEFORE UPDATE ON objects
    FOR EACH ROW EXECUTE FUNCTION trg_object_update();

DROP TRIGGER IF EXISTS before_insert_allocate_dbref ON objects;
CREATE TRIGGER before_insert_allocate_dbref
    BEFORE INSERT ON objects
    FOR EACH ROW
    EXECUTE FUNCTION trg_allocate_object_dbref();

-- Returns OLD.dbref to `recycled_dbrefs` whenever an object is deleted (@recycle).
CREATE OR REPLACE FUNCTION trg_recycle_object_dbref()
RETURNS TRIGGER AS $$
BEGIN
    INSERT INTO recycled_dbrefs (dbref)
    VALUES (OLD.dbref)
    ON CONFLICT (dbref) DO NOTHING;
    RETURN OLD;
END;
$$ LANGUAGE plpgsql;

DROP TRIGGER IF EXISTS after_delete_recycle_dbref ON objects;
CREATE TRIGGER after_delete_recycle_dbref
    AFTER DELETE ON objects
    FOR EACH ROW
    EXECUTE FUNCTION trg_recycle_object_dbref();

-- ============================================================================
-- 5. Type-Specific Detail Tables (1-to-1 with `objects`)
-- ============================================================================

-- Out-of-character player accounts (Object Type: USER / U)
-- Separated from in-world Personas so one person can manage multiple characters
-- under a single login without exposing alt relationships in-world.
CREATE TABLE IF NOT EXISTS users (
    object_id UUID PRIMARY KEY REFERENCES objects(id) ON DELETE CASCADE,
    login_name CITEXT NOT NULL UNIQUE,
    email CITEXT UNIQUE,
    password_hash TEXT NOT NULL,
    is_active BOOLEAN NOT NULL DEFAULT TRUE,
    last_login_at TIMESTAMPTZ
);

COMMENT ON TABLE users IS
    'Out-of-character authentication accounts (type USER). Never exposed directly in in-world output.';

-- In-world characters (Object Type: PERSONA / P, formerly Player)
-- owner_id on the base object identifies the associated USER.
CREATE TABLE IF NOT EXISTS personas (
    object_id UUID PRIMARY KEY REFERENCES objects(id) ON DELETE CASCADE,
    legacy_password_hash TEXT NULL,
    home_id UUID NOT NULL REFERENCES objects(id),
    is_active BOOLEAN NOT NULL DEFAULT TRUE,
    requester_name_policy TEXT NOT NULL DEFAULT 'inherit'
        CHECK (requester_name_policy IN ('inherit', 'allow', 'deny')),
    last_active_at TIMESTAMPTZ
);

COMMENT ON TABLE personas IS
    'In-world characters (type PERSONA). Linked to an out-of-character User account.';
COMMENT ON COLUMN personas.legacy_password_hash IS
    'Transition crypt() password hash; account ownership still requires a USER.';

CREATE TABLE login_failures (
    address INET NOT NULL,
    persona_id UUID REFERENCES personas(object_id) ON DELETE CASCADE,
    failed_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp()
);
CREATE INDEX login_failures_address_time ON login_failures(address, failed_at);
CREATE INDEX login_failures_time ON login_failures(failed_at);

CREATE TABLE login_ip_blocks (
    address INET PRIMARY KEY,
    expires_at TIMESTAMPTZ NOT NULL
);
CREATE INDEX login_ip_blocks_expiry ON login_ip_blocks(expires_at);

CREATE TABLE login_persona_locks (
    persona_id UUID PRIMARY KEY REFERENCES personas(object_id) ON DELETE CASCADE,
    expires_at TIMESTAMPTZ NOT NULL
);
CREATE INDEX login_persona_locks_expiry ON login_persona_locks(expires_at);

-- Shared ownership & collaborative build groups (Object Type: GROUP / G)
-- Membership is strictly Persona-based (never User-based) to preserve alt privacy.
CREATE TABLE IF NOT EXISTS groups (
    object_id UUID PRIMARY KEY REFERENCES objects(id) ON DELETE CASCADE,
    description TEXT NOT NULL DEFAULT ''
);

CREATE TABLE IF NOT EXISTS group_members (
    group_id UUID NOT NULL REFERENCES groups(object_id) ON DELETE CASCADE,
    persona_id UUID NOT NULL REFERENCES personas(object_id) ON DELETE CASCADE,
    role TEXT NOT NULL DEFAULT 'MEMBER', -- e.g., OWNER, BUILDER, MEMBER
    added_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (group_id, persona_id)
);

COMMENT ON TABLE group_members IS
    'Maps Personas (not Users) to shared build/ownership Groups to preserve character privacy.';

CREATE INDEX IF NOT EXISTS idx_group_members_persona
    ON group_members(persona_id);

-- Capability definitions are server-maintained, not editable through game commands.
CREATE TABLE capability_definitions (
    name TEXT PRIMARY KEY,
    description TEXT NOT NULL,
    target_type object_type_enum,
    principal_type object_type_enum
);

CREATE TABLE capability_allowed_scopes (
    capability TEXT NOT NULL REFERENCES capability_definitions(name),
    scope_kind TEXT NOT NULL CHECK (scope_kind IN ('GLOBAL', 'OBJECT', 'GROUP_OWNED')),
    PRIMARY KEY (capability, scope_kind)
);

INSERT INTO capability_definitions (name, description, target_type, principal_type) VALUES
    ('grant.manage', 'Manage capability grants system-wide', NULL, NULL),
    ('grant.view', 'Allow group members to view grants on group-owned objects', NULL, 'PERSONA'),
    ('policy.manage', 'Manage object policy rules in scope', NULL, 'PERSONA'),
    ('script.publish_delegated', 'Publish scripts eligible for delegated authority', 'SCRIPT', NULL),
    ('script.approve_library', 'Manage library approval for scripts', 'SCRIPT', 'PERSONA'),
    ('script.approved_library', 'Allow this script to be loaded as a library', 'SCRIPT', NULL),
    ('script.approve_invoker', 'Manage invoker authority approval for scripts', 'SCRIPT', 'PERSONA'),
    ('script.invoker_allowed', 'Allow this script to run with invoker authority', 'SCRIPT', NULL),
    ('exit.manage_invoker', 'Manage invoker authority mode on exits', 'EXIT', 'PERSONA'),
    ('registration.environment', 'Trust registrations on this environment object', NULL, NULL),
    ('build.create', 'Create world objects', NULL, NULL),
    ('exit.dispatch_priority', 'Prioritize this exit over ordinary matching exits', NULL, 'EXIT'),
    ('exit.override_builtin', 'Allow this exit to intercept exact eligible built-in names or aliases', NULL, 'EXIT'),
    ('room.randomize_exit_ambiguity', 'Randomize same-room ambiguous exit matches', NULL, 'ROOM');

INSERT INTO capability_allowed_scopes (capability, scope_kind) VALUES
    ('grant.manage', 'GLOBAL'), ('build.create', 'GLOBAL'),
    ('grant.view', 'GROUP_OWNED'),
    ('policy.manage', 'GLOBAL'), ('policy.manage', 'OBJECT'), ('policy.manage', 'GROUP_OWNED'),
    ('script.publish_delegated', 'GLOBAL'), ('script.publish_delegated', 'OBJECT'),
    ('script.publish_delegated', 'GROUP_OWNED'),
    ('script.approve_library', 'GLOBAL'), ('script.approve_library', 'OBJECT'),
    ('script.approve_library', 'GROUP_OWNED'), ('script.approved_library', 'OBJECT'),
    ('script.approve_invoker', 'GLOBAL'), ('script.approve_invoker', 'OBJECT'),
    ('script.approve_invoker', 'GROUP_OWNED'), ('script.invoker_allowed', 'OBJECT'),
    ('exit.manage_invoker', 'GLOBAL'), ('exit.manage_invoker', 'OBJECT'),
    ('exit.manage_invoker', 'GROUP_OWNED'),
    ('registration.environment', 'OBJECT'),
    ('exit.dispatch_priority', 'GLOBAL'), ('exit.override_builtin', 'GLOBAL'),
    ('room.randomize_exit_ambiguity', 'GLOBAL');

CREATE TABLE capability_grants (
    id UUID PRIMARY KEY DEFAULT uuidv7(),
    principal_id UUID NOT NULL REFERENCES objects(id) ON DELETE CASCADE,
    capability TEXT NOT NULL,
    scope_kind TEXT NOT NULL,
    scope_object_id UUID REFERENCES objects(id) ON DELETE CASCADE,
    scope_group_id UUID REFERENCES groups(object_id) ON DELETE CASCADE,
    granted_by UUID REFERENCES personas(object_id) ON DELETE SET NULL,
    granted_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    FOREIGN KEY (capability, scope_kind) REFERENCES capability_allowed_scopes(capability, scope_kind),
    CHECK ((scope_kind = 'GLOBAL' AND scope_object_id IS NULL AND scope_group_id IS NULL)
        OR (scope_kind = 'OBJECT' AND scope_object_id IS NOT NULL AND scope_group_id IS NULL)
        OR (scope_kind = 'GROUP_OWNED' AND scope_object_id IS NULL AND scope_group_id IS NOT NULL)),
    UNIQUE NULLS NOT DISTINCT (principal_id, capability, scope_kind, scope_object_id, scope_group_id)
);

CREATE OR REPLACE FUNCTION trg_check_capability_scope()
RETURNS TRIGGER AS $$
DECLARE
    expected_type object_type_enum;
    expected_principal object_type_enum;
BEGIN
    SELECT target_type, principal_type INTO expected_type, expected_principal
        FROM capability_definitions WHERE name = NEW.capability;
    IF expected_principal IS NOT NULL AND NOT EXISTS (
        SELECT 1 FROM objects WHERE id = NEW.principal_id AND object_type = expected_principal
    ) THEN
        RAISE EXCEPTION 'Principal has the wrong type for capability %', NEW.capability;
    END IF;
    IF NEW.scope_kind = 'OBJECT' THEN
        IF expected_type IS NOT NULL AND NOT EXISTS (
            SELECT 1 FROM objects WHERE id = NEW.scope_object_id AND object_type = expected_type
        ) THEN
            RAISE EXCEPTION 'Object scope has the wrong type for capability %', NEW.capability;
        END IF;
    END IF;
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER before_change_capability_grant
    BEFORE INSERT OR UPDATE ON capability_grants
    FOR EACH ROW EXECUTE FUNCTION trg_check_capability_scope();

ALTER TABLE capability_definitions ADD COLUMN owner_manageable BOOLEAN NOT NULL DEFAULT FALSE;

INSERT INTO capability_definitions (name, description, owner_manageable) VALUES
    ('link.destination', 'Allow a non-exit link to this object', TRUE),
    ('exit.destination', 'Allow an exit link to this object', TRUE),
    ('room.parent', 'Allow a new room to use this room as its parent', TRUE),
    ('teleport.destination', 'Allow teleportation to or from this object', TRUE),
    ('exit.accept_arguments', 'Allow an exit to match trailing arguments', TRUE),
    ('object.read_identity', 'Read an object identity', TRUE),
    ('object.read_relationships', 'Read object relationships and contents', TRUE),
    ('object.read_flags', 'Read object flags', TRUE),
    ('object.hide_contents', 'Hide contents and their locations from ordinary reads', TRUE);

UPDATE capability_definitions SET target_type='ROOM' WHERE name='room.parent';
UPDATE capability_definitions SET target_type='EXIT' WHERE name='exit.accept_arguments';

INSERT INTO capability_allowed_scopes (capability, scope_kind) VALUES
    ('link.destination', 'OBJECT'), ('exit.destination', 'OBJECT'),
    ('room.parent', 'OBJECT'), ('teleport.destination', 'OBJECT'),
    ('exit.accept_arguments', 'OBJECT'),
    ('object.read_identity', 'OBJECT'), ('object.read_relationships', 'OBJECT'),
    ('object.read_flags', 'OBJECT'), ('object.hide_contents', 'OBJECT');

CREATE TABLE capability_flag_effects (
    flag object_flag_enum NOT NULL,
    object_type object_type_enum NOT NULL,
    capability TEXT NOT NULL REFERENCES capability_definitions(name),
    effect TEXT NOT NULL CHECK (effect IN ('PRINCIPAL', 'PUBLIC_OBJECT')),
    PRIMARY KEY (flag, object_type, capability, effect)
);

INSERT INTO capability_flag_effects VALUES
    ('BUILDER', 'PERSONA', 'build.create', 'PRINCIPAL'),
    ('HAVEN', 'EXIT', 'exit.accept_arguments', 'PUBLIC_OBJECT'),
    ('DARK', 'ROOM', 'object.hide_contents', 'PUBLIC_OBJECT'),
    ('ABODE', 'ROOM', 'link.destination', 'PUBLIC_OBJECT'),
    ('ABODE', 'PERSONA', 'link.destination', 'PUBLIC_OBJECT'),
    ('ABODE', 'ROOM', 'room.parent', 'PUBLIC_OBJECT'),
    ('LINK_OK', 'ROOM', 'link.destination', 'PUBLIC_OBJECT'),
    ('LINK_OK', 'THING', 'link.destination', 'PUBLIC_OBJECT'),
    ('LINK_OK', 'PERSONA', 'link.destination', 'PUBLIC_OBJECT'),
    ('LINK_OK', 'ROOM', 'room.parent', 'PUBLIC_OBJECT'),
    ('LINK_OK', 'ROOM', 'exit.destination', 'PUBLIC_OBJECT'),
    ('LINK_OK', 'THING', 'exit.destination', 'PUBLIC_OBJECT'),
    ('LINK_OK', 'PERSONA', 'exit.destination', 'PUBLIC_OBJECT'),
    ('LINK_OK', 'EXIT', 'exit.destination', 'PUBLIC_OBJECT'),
    ('LINK_OK', 'SCRIPT', 'exit.destination', 'PUBLIC_OBJECT'),
    ('JUMP_OK', 'ROOM', 'teleport.destination', 'PUBLIC_OBJECT'),
    ('JUMP_OK', 'THING', 'teleport.destination', 'PUBLIC_OBJECT'),
    ('JUMP_OK', 'PERSONA', 'teleport.destination', 'PUBLIC_OBJECT');

CREATE TABLE object_capability_policies (
    object_id UUID NOT NULL REFERENCES objects(id) ON DELETE CASCADE,
    capability TEXT NOT NULL REFERENCES capability_definitions(name),
    principal_id UUID REFERENCES objects(id) ON DELETE CASCADE,
    granted_by UUID REFERENCES personas(object_id) ON DELETE SET NULL,
    granted_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    UNIQUE NULLS NOT DISTINCT (object_id, capability, principal_id)
);

CREATE FUNCTION trg_check_object_capability_policy() RETURNS TRIGGER AS $$
DECLARE
    expected_target object_type_enum;
    expected_principal object_type_enum;
BEGIN
    SELECT target_type, principal_type INTO expected_target, expected_principal
    FROM capability_definitions WHERE name=NEW.capability;
    IF NOT EXISTS (SELECT 1 FROM capability_allowed_scopes
                   WHERE capability=NEW.capability AND scope_kind='OBJECT') THEN
        RAISE EXCEPTION 'Object scope is not allowed for capability %', NEW.capability;
    END IF;
    IF expected_target IS NOT NULL AND NOT EXISTS
       (SELECT 1 FROM objects WHERE id=NEW.object_id AND object_type=expected_target) THEN
        RAISE EXCEPTION 'Target has the wrong type for capability %', NEW.capability;
    END IF;
    IF NEW.principal_id IS NOT NULL AND expected_principal IS NOT NULL AND NOT EXISTS
       (SELECT 1 FROM objects WHERE id=NEW.principal_id AND object_type=expected_principal) THEN
        RAISE EXCEPTION 'Principal has the wrong type for capability %', NEW.capability;
    END IF;
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER before_change_object_capability_policy
    BEFORE INSERT OR UPDATE ON object_capability_policies
    FOR EACH ROW EXECUTE FUNCTION trg_check_object_capability_policy();

-- Property grants are additive; a named-target grant with NULL recipient is public.
CREATE TABLE property_access_grants (
    id UUID PRIMARY KEY DEFAULT uuidv7(),
    target_id UUID REFERENCES objects(id) ON DELETE CASCADE,
    recipient_id UUID REFERENCES objects(id) ON DELETE CASCADE,
    invoker_script_id UUID,
    operation TEXT NOT NULL CHECK (operation IN ('READ', 'WRITE')),
    prop_path TEXT NOT NULL CHECK ((prop_path='/' AND subtree)
        OR (prop_path ~ '^/[^/]+(/[^/]+)*$' AND position(':' IN prop_path) = 0)),
    subtree BOOLEAN NOT NULL,
    restricted BOOLEAN NOT NULL,
    granted_by UUID NOT NULL,
    granted_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    CONSTRAINT property_access_grants_target_check CHECK ((target_id IS NOT NULL AND invoker_script_id IS NULL)
        OR (target_id IS NULL AND recipient_id IS NULL AND invoker_script_id IS NOT NULL))
);
CREATE INDEX property_access_grants_lookup ON property_access_grants(target_id, operation, recipient_id);
CREATE INDEX property_access_grants_invoker ON property_access_grants(invoker_script_id, operation);

CREATE TABLE property_grant_delegations (
    id UUID PRIMARY KEY DEFAULT uuidv7(),
    delegate_id UUID NOT NULL REFERENCES personas(object_id) ON DELETE CASCADE,
    target_kind TEXT NOT NULL CHECK (target_kind IN ('OBJECT', 'TYPE', 'GLOBAL', 'INVOKER')),
    target_id UUID REFERENCES objects(id) ON DELETE CASCADE,
    target_type object_type_enum,
    recipient_kind TEXT NOT NULL CHECK (recipient_kind IN ('OBJECT', 'TYPE', 'PUBLIC', 'ANY')),
    recipient_id UUID REFERENCES objects(id) ON DELETE CASCADE,
    recipient_type object_type_enum,
    operation TEXT NOT NULL CHECK (operation IN ('READ', 'WRITE')),
    prop_path TEXT NOT NULL CHECK ((prop_path='/' AND subtree)
        OR (prop_path ~ '^/[^/]+(/[^/]+)*$' AND position(':' IN prop_path) = 0)),
    subtree BOOLEAN NOT NULL,
    restricted BOOLEAN NOT NULL,
    granted_by UUID NOT NULL,
    granted_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    CHECK ((target_kind='OBJECT' AND target_id IS NOT NULL AND target_type IS NULL)
        OR (target_kind='TYPE' AND target_id IS NULL AND target_type IS NOT NULL)
        OR (target_kind IN ('GLOBAL', 'INVOKER') AND target_id IS NULL AND target_type IS NULL)),
    CHECK ((recipient_kind='OBJECT' AND recipient_id IS NOT NULL AND recipient_type IS NULL)
        OR (recipient_kind='TYPE' AND recipient_id IS NULL AND recipient_type IS NOT NULL)
        OR (recipient_kind IN ('PUBLIC', 'ANY') AND recipient_id IS NULL AND recipient_type IS NULL))
);
CREATE INDEX property_grant_delegations_delegate ON property_grant_delegations(delegate_id);

CREATE TABLE property_grant_history (
    id UUID PRIMARY KEY DEFAULT uuidv7(),
    grant_kind TEXT NOT NULL CHECK (grant_kind IN ('ACCESS', 'DELEGATION')),
    event TEXT NOT NULL CHECK (event IN ('GRANT', 'REVOKE')),
    grant_id UUID NOT NULL,
    granted_by UUID NOT NULL,
    changed_by UUID,
    occurred_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    details JSONB NOT NULL
);
CREATE INDEX property_grant_history_issuer ON property_grant_history(granted_by, occurred_at, id);

CREATE FUNCTION audit_property_grant() RETURNS TRIGGER AS $$
DECLARE
    entry JSONB;
BEGIN
    entry := CASE WHEN TG_OP='INSERT' THEN to_jsonb(NEW) ELSE to_jsonb(OLD) END;
    INSERT INTO property_grant_history (grant_kind, event, grant_id, granted_by, changed_by, details)
    VALUES (TG_ARGV[0], CASE WHEN TG_OP='INSERT' THEN 'GRANT' ELSE 'REVOKE' END,
        (entry->>'id')::uuid, (entry->>'granted_by')::uuid,
        NULLIF(current_setting('tinymire.property_grant_actor', true), '')::uuid, entry);
    RETURN NULL;
END;
$$ LANGUAGE plpgsql;
CREATE TRIGGER audit_property_access_grant
    AFTER INSERT OR DELETE ON property_access_grants
    FOR EACH ROW EXECUTE FUNCTION audit_property_grant('ACCESS');
CREATE TRIGGER audit_property_grant_delegation
    AFTER INSERT OR DELETE ON property_grant_delegations
    FOR EACH ROW EXECUTE FUNCTION audit_property_grant('DELEGATION');

CREATE FUNCTION prevent_property_grant_update() RETURNS TRIGGER AS $$
BEGIN
    RAISE EXCEPTION 'Property grants and delegations must be revoked and recreated';
END;
$$ LANGUAGE plpgsql;
CREATE TRIGGER prevent_property_access_grant_update
    BEFORE UPDATE ON property_access_grants
    FOR EACH ROW EXECUTE FUNCTION prevent_property_grant_update();
CREATE TRIGGER prevent_property_grant_delegation_update
    BEFORE UPDATE ON property_grant_delegations
    FOR EACH ROW EXECUTE FUNCTION prevent_property_grant_update();

CREATE FUNCTION revoke_property_grants_on_owner_change() RETURNS TRIGGER AS $$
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
CREATE TRIGGER after_change_property_grant_owner
    AFTER UPDATE OF owner_id ON objects
    FOR EACH ROW EXECUTE FUNCTION revoke_property_grants_on_owner_change();

CREATE TABLE principal_capability_type_defaults (
    principal_type object_type_enum NOT NULL CHECK (principal_type <> 'USER'),
    capability TEXT NOT NULL,
    scope_kind TEXT NOT NULL,
    scope_object_id UUID REFERENCES objects(id) ON DELETE CASCADE,
    scope_group_id UUID REFERENCES groups(object_id) ON DELETE CASCADE,
    granted_by UUID REFERENCES personas(object_id) ON DELETE SET NULL,
    granted_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    FOREIGN KEY (capability, scope_kind) REFERENCES capability_allowed_scopes(capability, scope_kind),
    CHECK ((scope_kind='GLOBAL' AND scope_object_id IS NULL AND scope_group_id IS NULL)
        OR (scope_kind='OBJECT' AND scope_object_id IS NOT NULL AND scope_group_id IS NULL)
        OR (scope_kind='GROUP_OWNED' AND scope_object_id IS NULL AND scope_group_id IS NOT NULL)),
    UNIQUE NULLS NOT DISTINCT (principal_type, capability, scope_kind, scope_object_id, scope_group_id)
);

CREATE TABLE object_capability_type_defaults (
    target_type object_type_enum NOT NULL CHECK (target_type <> 'USER'),
    capability TEXT NOT NULL REFERENCES capability_definitions(name),
    principal_id UUID REFERENCES objects(id) ON DELETE CASCADE,
    granted_by UUID REFERENCES personas(object_id) ON DELETE SET NULL,
    granted_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    UNIQUE NULLS NOT DISTINCT (target_type, capability, principal_id)
);

CREATE FUNCTION check_capability_type_default() RETURNS TRIGGER AS $$
DECLARE
    expected_target object_type_enum;
    expected_principal object_type_enum;
BEGIN
    SELECT target_type, principal_type INTO expected_target, expected_principal
    FROM capability_definitions WHERE name=NEW.capability;
    IF NEW.capability IN ('script.approved_library', 'script.invoker_allowed', 'registration.environment') THEN
        RAISE EXCEPTION 'Capability % requires individual object trust', NEW.capability;
    END IF;
    IF TG_TABLE_NAME='principal_capability_type_defaults' THEN
        IF NEW.capability='exit.accept_arguments' THEN
            RAISE EXCEPTION 'Capability % requires an object policy', NEW.capability;
        END IF;
        IF expected_principal IS NOT NULL AND NEW.principal_type <> expected_principal THEN
            RAISE EXCEPTION 'Principal has the wrong type for capability %', NEW.capability;
        END IF;
        IF NEW.scope_kind='OBJECT' AND expected_target IS NOT NULL AND NOT EXISTS
            (SELECT 1 FROM objects WHERE id=NEW.scope_object_id AND object_type=expected_target) THEN
            RAISE EXCEPTION 'Target has the wrong type for capability %', NEW.capability;
        END IF;
    ELSE
        IF NEW.capability IN ('script.approve_library', 'script.approve_invoker', 'exit.manage_invoker') OR NOT EXISTS
            (SELECT 1 FROM capability_allowed_scopes
             WHERE capability=NEW.capability AND scope_kind='OBJECT') THEN
            RAISE EXCEPTION 'Object policy is not allowed for capability %', NEW.capability;
        END IF;
        IF expected_target IS NOT NULL AND NEW.target_type <> expected_target THEN
            RAISE EXCEPTION 'Target has the wrong type for capability %', NEW.capability;
        END IF;
        IF NEW.capability='exit.accept_arguments' AND NEW.principal_id IS NOT NULL THEN
            RAISE EXCEPTION 'Capability % requires a public policy', NEW.capability;
        END IF;
        IF NEW.principal_id IS NOT NULL AND expected_principal IS NOT NULL AND NOT EXISTS
            (SELECT 1 FROM objects WHERE id=NEW.principal_id AND object_type=expected_principal) THEN
            RAISE EXCEPTION 'Principal has the wrong type for capability %', NEW.capability;
        END IF;
    END IF;
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;
CREATE TRIGGER before_change_principal_capability_type_default
    BEFORE INSERT OR UPDATE ON principal_capability_type_defaults
    FOR EACH ROW EXECUTE FUNCTION check_capability_type_default();
CREATE TRIGGER before_change_object_capability_type_default
    BEFORE INSERT OR UPDATE ON object_capability_type_defaults
    FOR EACH ROW EXECUTE FUNCTION check_capability_type_default();

CREATE FUNCTION check_script_approval_capability() RETURNS TRIGGER AS $$
BEGIN
    IF NEW.capability IN ('script.approved_library', 'script.invoker_allowed') THEN
        IF TG_TABLE_NAME <> 'object_capability_policies' THEN
            RAISE EXCEPTION 'Capability % requires an individual object policy', NEW.capability;
        END IF;
        IF NEW.principal_id IS NOT NULL THEN
            RAISE EXCEPTION 'Capability % requires a public policy', NEW.capability;
        END IF;
    ELSIF NEW.capability IN ('script.approve_library', 'script.approve_invoker', 'exit.manage_invoker')
          AND TG_TABLE_NAME IN ('object_capability_policies', 'object_capability_type_defaults') THEN
        RAISE EXCEPTION 'Capability % requires a principal grant', NEW.capability;
    END IF;
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;
CREATE TRIGGER before_change_script_approval_policy
    BEFORE INSERT OR UPDATE ON object_capability_policies
    FOR EACH ROW EXECUTE FUNCTION check_script_approval_capability();
CREATE TRIGGER before_change_script_approval_grant
    BEFORE INSERT OR UPDATE ON capability_grants
    FOR EACH ROW EXECUTE FUNCTION check_script_approval_capability();
CREATE TRIGGER before_change_script_approval_principal_default
    BEFORE INSERT OR UPDATE ON principal_capability_type_defaults
    FOR EACH ROW EXECUTE FUNCTION check_script_approval_capability();
CREATE TRIGGER before_change_script_approval_object_default
    BEFORE INSERT OR UPDATE ON object_capability_type_defaults
    FOR EACH ROW EXECUTE FUNCTION check_script_approval_capability();

CREATE FUNCTION check_hide_contents_policy() RETURNS TRIGGER AS $$
BEGIN
    IF NEW.capability = 'object.hide_contents' THEN
        IF TG_TABLE_NAME <> 'object_capability_policies' THEN
            RAISE EXCEPTION 'Hide contents requires an individual object policy';
        END IF;
        IF NEW.principal_id IS NOT NULL OR NOT EXISTS (
            SELECT 1 FROM objects WHERE id=NEW.object_id
              AND object_type IN ('ROOM', 'THING', 'PERSONA')
        ) THEN
            RAISE EXCEPTION 'Hide contents requires a public room, thing, or persona policy';
        END IF;
    END IF;
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;
CREATE TRIGGER before_change_hide_policy
    BEFORE INSERT OR UPDATE ON object_capability_policies
    FOR EACH ROW EXECUTE FUNCTION check_hide_contents_policy();
CREATE TRIGGER before_change_hide_grant
    BEFORE INSERT OR UPDATE ON capability_grants
    FOR EACH ROW EXECUTE FUNCTION check_hide_contents_policy();
CREATE TRIGGER before_change_hide_principal_default
    BEFORE INSERT OR UPDATE ON principal_capability_type_defaults
    FOR EACH ROW EXECUTE FUNCTION check_hide_contents_policy();
CREATE TRIGGER before_change_hide_object_default
    BEFORE INSERT OR UPDATE ON object_capability_type_defaults
    FOR EACH ROW EXECUTE FUNCTION check_hide_contents_policy();

CREATE TABLE property_type_defaults (
    id UUID PRIMARY KEY DEFAULT uuidv7(),
    target_type object_type_enum NOT NULL CHECK (target_type <> 'USER'),
    recipient_kind TEXT NOT NULL CHECK (recipient_kind IN ('OBJECT', 'TYPE', 'PUBLIC')),
    recipient_id UUID REFERENCES objects(id) ON DELETE CASCADE,
    recipient_type object_type_enum CHECK (recipient_type <> 'USER'),
    operation TEXT NOT NULL CHECK (operation IN ('READ', 'WRITE')),
    prop_path TEXT NOT NULL CHECK ((prop_path='/' AND subtree)
        OR (prop_path ~ '^/[^/]+(/[^/]+)*$' AND position(':' IN prop_path) = 0)),
    subtree BOOLEAN NOT NULL,
    restricted BOOLEAN NOT NULL,
    granted_by UUID NOT NULL,
    granted_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    CHECK ((recipient_kind='OBJECT' AND recipient_id IS NOT NULL AND recipient_type IS NULL)
        OR (recipient_kind='TYPE' AND recipient_id IS NULL AND recipient_type IS NOT NULL)
        OR (recipient_kind='PUBLIC' AND recipient_id IS NULL AND recipient_type IS NULL))
);
CREATE INDEX property_type_defaults_lookup ON property_type_defaults(target_type, operation);

ALTER TABLE property_grant_history DROP CONSTRAINT property_grant_history_grant_kind_check;
ALTER TABLE property_grant_history ADD CONSTRAINT property_grant_history_grant_kind_check
    CHECK (grant_kind IN ('ACCESS', 'DELEGATION', 'TYPE_DEFAULT'));
CREATE TRIGGER audit_property_type_default
    AFTER INSERT OR DELETE ON property_type_defaults
    FOR EACH ROW EXECUTE FUNCTION audit_property_grant('TYPE_DEFAULT');
CREATE TRIGGER prevent_property_type_default_update
    BEFORE UPDATE ON property_type_defaults
    FOR EACH ROW EXECUTE FUNCTION prevent_property_grant_update();

CREATE OR REPLACE FUNCTION revoke_property_grants_on_owner_change() RETURNS TRIGGER AS $$
BEGIN
    IF OLD.owner_id IS DISTINCT FROM NEW.owner_id THEN
        DELETE FROM property_access_grants
        WHERE target_id=NEW.id OR recipient_id=NEW.id OR invoker_script_id=NEW.id;
        DELETE FROM property_grant_delegations
        WHERE delegate_id=NEW.id OR target_id=NEW.id OR recipient_id=NEW.id;
        DELETE FROM property_type_defaults WHERE recipient_id=NEW.id;
    END IF;
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;

ALTER TABLE object_capability_policies ADD COLUMN id UUID NOT NULL DEFAULT uuidv7() UNIQUE;
ALTER TABLE principal_capability_type_defaults ADD COLUMN id UUID NOT NULL DEFAULT uuidv7() UNIQUE;
ALTER TABLE object_capability_type_defaults ADD COLUMN id UUID NOT NULL DEFAULT uuidv7() UNIQUE;

CREATE TABLE capability_grant_history (
    id UUID PRIMARY KEY DEFAULT uuidv7(),
    source_kind TEXT NOT NULL CHECK (source_kind IN
        ('PRINCIPAL', 'OBJECT', 'PRINCIPAL_DEFAULT', 'OBJECT_DEFAULT', 'FLAG',
         'POLICY_OBJECT', 'POLICY_TYPE_DEFAULT', 'POLICY_GATE')),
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

CREATE FUNCTION check_policy_manage_capability() RETURNS TRIGGER AS $$
BEGIN
    IF NEW.capability='policy.manage' THEN
        RAISE EXCEPTION 'policy.manage requires a principal grant';
    END IF;
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;
CREATE TRIGGER before_policy_manage_object
    BEFORE INSERT OR UPDATE ON object_capability_policies
    FOR EACH ROW EXECUTE FUNCTION check_policy_manage_capability();
CREATE TRIGGER before_policy_manage_default
    BEFORE INSERT OR UPDATE ON object_capability_type_defaults
    FOR EACH ROW EXECUTE FUNCTION check_policy_manage_capability();

-- Policy definitions describe storage and lifecycle, not general precedence.
CREATE TABLE policy_definitions (
    name TEXT PRIMARY KEY,
    description TEXT NOT NULL,
    clear_allow_on_transfer BOOLEAN NOT NULL,
    clear_deny_on_transfer BOOLEAN NOT NULL
);
CREATE TABLE policy_object_types (
    policy_name TEXT NOT NULL REFERENCES policy_definitions(name),
    object_type object_type_enum NOT NULL,
    PRIMARY KEY (policy_name, object_type)
);
INSERT INTO policy_definitions VALUES
    ('look.remote', 'Remote inspection of an object or its contents', TRUE, FALSE),
    ('envprop', 'Environment-property publication and acceptance', TRUE, FALSE),
    ('mpi.macro', 'MPI property macro execution', TRUE, FALSE),
    ('mpi.property', 'MPI direct property execution', TRUE, FALSE);
INSERT INTO policy_object_types (policy_name, object_type)
SELECT 'look.remote', unnest(ARRAY['ROOM', 'THING', 'PERSONA', 'SCRIPT', 'EXIT']::object_type_enum[]);

CREATE TABLE object_policy_rules (
    id UUID PRIMARY KEY DEFAULT uuidv7(),
    object_id UUID NOT NULL REFERENCES objects(id) ON DELETE CASCADE,
    policy_name TEXT NOT NULL REFERENCES policy_definitions(name),
    effect TEXT NOT NULL CHECK (effect IN ('allow', 'deny')),
    UNIQUE (object_id, policy_name)
);
CREATE TABLE object_policy_type_defaults (
    id UUID PRIMARY KEY DEFAULT uuidv7(),
    policy_name TEXT NOT NULL,
    object_type object_type_enum NOT NULL,
    effect TEXT NOT NULL CHECK (effect IN ('allow', 'deny')),
    FOREIGN KEY (policy_name, object_type) REFERENCES policy_object_types(policy_name, object_type),
    UNIQUE (policy_name, object_type)
);

CREATE FUNCTION check_object_policy_type() RETURNS TRIGGER AS $$
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM objects o JOIN policy_object_types t ON t.object_type=o.object_type
        WHERE o.id=NEW.object_id AND t.policy_name=NEW.policy_name
    ) THEN
        RAISE EXCEPTION 'Object type is not supported by policy %', NEW.policy_name;
    END IF;
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;
CREATE TRIGGER before_change_object_policy_rule
    BEFORE INSERT OR UPDATE ON object_policy_rules
    FOR EACH ROW EXECUTE FUNCTION check_object_policy_type();

CREATE FUNCTION audit_policy_rule() RETURNS TRIGGER AS $$
DECLARE
    entry JSONB;
    entry_event TEXT;
    actor UUID := NULLIF(current_setting('tinymire.capability_actor', true), '')::uuid;
    issuer UUID;
BEGIN
    IF TG_OP='UPDATE' AND to_jsonb(OLD)=to_jsonb(NEW) THEN RETURN NULL; END IF;
    FOR entry, entry_event IN
        SELECT v.entry, v.event FROM (VALUES
            (CASE WHEN TG_OP <> 'INSERT' THEN to_jsonb(OLD) END, 'REVOKE'),
            (CASE WHEN TG_OP <> 'DELETE' THEN to_jsonb(NEW) END, 'GRANT')
        ) AS v(entry, event) WHERE v.entry IS NOT NULL
    LOOP
        issuer := actor;
        IF entry_event='REVOKE' THEN
            SELECT h.issued_by INTO issuer FROM capability_grant_history h
            WHERE h.source_kind=TG_ARGV[0] AND h.source_id=(entry->>'id')::uuid
              AND h.event IN ('GRANT', 'BASELINE')
            ORDER BY h.occurred_at DESC, h.id DESC LIMIT 1;
        END IF;
        INSERT INTO capability_grant_history
            (source_kind, event, source_id, capability, issued_by, changed_by, details)
        VALUES (TG_ARGV[0], entry_event, (entry->>'id')::uuid,
            'policy:' || (entry->>'policy_name'), issuer, actor, entry);
    END LOOP;
    RETURN NULL;
END;
$$ LANGUAGE plpgsql;
CREATE TRIGGER audit_object_policy_rule
    AFTER INSERT OR UPDATE OR DELETE ON object_policy_rules
    FOR EACH ROW EXECUTE FUNCTION audit_policy_rule('POLICY_OBJECT');
CREATE TRIGGER audit_object_policy_type_default
    AFTER INSERT OR UPDATE OR DELETE ON object_policy_type_defaults
    FOR EACH ROW EXECUTE FUNCTION audit_policy_rule('POLICY_TYPE_DEFAULT');

CREATE TABLE policy_gate_rules (
    id UUID PRIMARY KEY DEFAULT uuidv7(),
    policy_name TEXT NOT NULL REFERENCES policy_definitions(name),
    rule_kind TEXT NOT NULL CHECK (rule_kind IN ('PUBLISH', 'SOURCE', 'ACCEPT')),
    authority TEXT NOT NULL CHECK (authority IN ('SITE', 'SOURCE', 'CONSUMER')),
    consumer_kind TEXT NOT NULL CHECK (consumer_kind IN ('ANY', 'OBJECT', 'OWNER')),
    consumer_id UUID REFERENCES objects(id) ON DELETE CASCADE,
    source_kind TEXT NOT NULL CHECK (source_kind IN ('ANY', 'OBJECT', 'OWNER')),
    source_id UUID REFERENCES objects(id) ON DELETE CASCADE,
    prop_path CITEXT NOT NULL,
    subtree BOOLEAN NOT NULL,
    effect TEXT NOT NULL CHECK (effect IN ('allow', 'deny', 'mandatory_allow')),
    CHECK ((consumer_kind='ANY') = (consumer_id IS NULL)),
    CHECK ((source_kind='ANY') = (source_id IS NULL)),
    CHECK (starts_with(prop_path::text, '/') AND position('//' IN prop_path::text)=0
           AND position(':' IN prop_path::text)=0
           AND (prop_path::text='/' OR right(prop_path::text, 1)<>'/')),
    CHECK (prop_path::text<>'/' OR subtree),
    CONSTRAINT policy_gate_rules_policy_name_check
        CHECK (policy_name IN ('envprop', 'mpi.macro', 'mpi.property')),
    CONSTRAINT policy_gate_rules_execution_effect_check
        CHECK (policy_name='envprop' OR effect<>'mandatory_allow'),
    CHECK ((rule_kind='PUBLISH' AND authority='SITE'
            AND consumer_kind='ANY' AND source_kind='ANY' AND effect IN ('allow', 'deny'))
        OR (rule_kind='SOURCE' AND authority IN ('SITE', 'SOURCE')
            AND effect IN ('allow', 'deny') AND (authority='SITE' OR source_kind<>'ANY'))
        OR (rule_kind='ACCEPT' AND authority IN ('SITE', 'CONSUMER')
            AND (authority='SITE' OR (consumer_kind<>'ANY' AND effect<>'mandatory_allow')))),
    UNIQUE NULLS NOT DISTINCT
        (policy_name, rule_kind, authority, consumer_kind, consumer_id, source_kind, source_id, prop_path, subtree)
);

CREATE FUNCTION check_policy_gate_selectors() RETURNS TRIGGER AS $$
DECLARE
    object_kind object_type_enum;
BEGIN
    IF NEW.consumer_id IS NOT NULL THEN
        SELECT object_type INTO object_kind FROM objects WHERE id=NEW.consumer_id;
        IF object_kind IS NULL OR object_kind='USER'
           OR (NEW.consumer_kind='OWNER' AND object_kind NOT IN ('PERSONA', 'GROUP')) THEN
            RAISE EXCEPTION 'Invalid gate consumer selector';
        END IF;
    END IF;
    IF NEW.source_id IS NOT NULL THEN
        SELECT object_type INTO object_kind FROM objects WHERE id=NEW.source_id;
        IF object_kind IS NULL OR object_kind='USER'
           OR (NEW.source_kind='OWNER' AND object_kind NOT IN ('PERSONA', 'GROUP')) THEN
            RAISE EXCEPTION 'Invalid gate source selector';
        END IF;
    END IF;
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;
CREATE TRIGGER before_change_policy_gate_rule
    BEFORE INSERT OR UPDATE ON policy_gate_rules
    FOR EACH ROW EXECUTE FUNCTION check_policy_gate_selectors();
CREATE TRIGGER audit_policy_gate_rule
    AFTER INSERT OR UPDATE OR DELETE ON policy_gate_rules
    FOR EACH ROW EXECUTE FUNCTION audit_policy_rule('POLICY_GATE');

CREATE FUNCTION revoke_policy_gates_on_transfer() RETURNS TRIGGER AS $$
BEGIN
    IF OLD.owner_id IS DISTINCT FROM NEW.owner_id THEN
        DELETE FROM policy_gate_rules r
        WHERE r.effect IN ('allow', 'mandatory_allow')
          AND (r.consumer_id=NEW.id OR r.source_id=NEW.id
            OR (NEW.object_type='GROUP' AND (
                EXISTS (SELECT 1 FROM objects o WHERE o.id=r.consumer_id AND o.owner_id=NEW.id)
                OR EXISTS (SELECT 1 FROM objects o WHERE o.id=r.source_id AND o.owner_id=NEW.id))));
    END IF;
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;
CREATE TRIGGER after_change_policy_gate_owner
    AFTER UPDATE OF owner_id ON objects
    FOR EACH ROW EXECUTE FUNCTION revoke_policy_gates_on_transfer();

CREATE FUNCTION revoke_object_policies_on_transfer() RETURNS TRIGGER AS $$
BEGIN
    IF OLD.owner_id IS DISTINCT FROM NEW.owner_id THEN
        DELETE FROM object_policy_rules r USING policy_definitions d
        WHERE r.object_id=NEW.id AND d.name=r.policy_name
          AND ((r.effect='allow' AND d.clear_allow_on_transfer)
            OR (r.effect='deny' AND d.clear_deny_on_transfer));
    END IF;
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;
CREATE TRIGGER after_change_object_policy_owner
    AFTER UPDATE OF owner_id ON objects
    FOR EACH ROW EXECUTE FUNCTION revoke_object_policies_on_transfer();

CREATE FUNCTION trg_revoke_registration_environment() RETURNS TRIGGER AS $$
BEGIN
    IF OLD.owner_id IS DISTINCT FROM NEW.owner_id THEN
        DELETE FROM object_capability_policies
        WHERE object_id=NEW.id AND capability='registration.environment';
    END IF;
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER after_change_registration_environment_owner
    AFTER UPDATE OF owner_id ON objects
    FOR EACH ROW EXECUTE FUNCTION trg_revoke_registration_environment();

CREATE FUNCTION revoke_script_trust_on_owner_change() RETURNS TRIGGER AS $$
BEGIN
    IF NEW.object_type='SCRIPT' AND OLD.owner_id IS DISTINCT FROM NEW.owner_id THEN
        DELETE FROM object_capability_policies
        WHERE object_id=NEW.id AND capability IN ('script.approved_library', 'script.invoker_allowed');
        IF NOT EXISTS (SELECT 1 FROM objects WHERE id=NEW.owner_id AND object_type='PERSONA'
                       AND 'WIZARD'::object_flag_enum=ANY(flags)) THEN
            UPDATE objects SET flags=array_remove(flags, 'WIZARD'::object_flag_enum)
            WHERE id=NEW.id AND 'WIZARD'::object_flag_enum=ANY(flags);
        END IF;
    END IF;
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;
CREATE TRIGGER after_change_script_trust_owner
    AFTER UPDATE OF owner_id ON objects
    FOR EACH ROW EXECUTE FUNCTION revoke_script_trust_on_owner_change();

-- Rooms & global environments (Object Type: ROOM / R)
CREATE TABLE IF NOT EXISTS rooms (
    object_id UUID PRIMARY KEY REFERENCES objects(id) ON DELETE CASCADE,
    drop_to_id UUID NULL REFERENCES objects(id) ON DELETE SET NULL
);

COMMENT ON TABLE rooms IS
    'Spatial locations and environment rooms (type ROOM).';

CREATE TABLE world_settings (
    singleton BOOLEAN PRIMARY KEY DEFAULT TRUE CHECK (singleton),
    global_room_id UUID NOT NULL REFERENCES rooms(object_id),
    player_start_id UUID NOT NULL REFERENCES rooms(object_id),
    lost_found_id UUID NOT NULL REFERENCES rooms(object_id),
    requester_name_default BOOLEAN NOT NULL DEFAULT TRUE
);

-- Exits & actions (Object Type: EXIT / E)
-- Note: The exit source object (Room, Thing, or Persona) is stored in `objects.location_id`
-- and ordered via `objects.location_order`.
CREATE TABLE IF NOT EXISTS exits (
    object_id UUID PRIMARY KEY REFERENCES objects(id) ON DELETE CASCADE,
    authority_mode TEXT NOT NULL DEFAULT 'SCRIPT_OWNER' CHECK (authority_mode IN ('SCRIPT_OWNER', 'EXIT_OWNER', 'INVOKER'))
);

CREATE FUNCTION reset_exit_authority_on_owner_change() RETURNS TRIGGER AS $$
BEGIN
    IF OLD.owner_id IS DISTINCT FROM NEW.owner_id THEN
        UPDATE exits SET authority_mode='SCRIPT_OWNER' WHERE object_id=NEW.id;
    END IF;
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;
CREATE TRIGGER after_change_exit_authority_owner
    AFTER UPDATE OF owner_id ON objects
    FOR EACH ROW EXECUTE FUNCTION reset_exit_authority_on_owner_change();

-- Multi-destination exit links (supports standard single-target exits, random multi-room
-- exits, and exits linked to Scripts).
CREATE TABLE IF NOT EXISTS exit_links (
    exit_id UUID NOT NULL REFERENCES exits(object_id) ON DELETE CASCADE,
    destination_kind TEXT NOT NULL DEFAULT 'OBJECT' CHECK (destination_kind IN ('OBJECT', 'HOME')),
    destination_id UUID NULL REFERENCES objects(id) ON DELETE CASCADE,
    link_order INTEGER NOT NULL CHECK (link_order >= 0),
    PRIMARY KEY (exit_id, link_order),
    CHECK ((destination_kind = 'OBJECT' AND destination_id IS NOT NULL)
        OR (destination_kind = 'HOME' AND destination_id IS NULL))
);

COMMENT ON TABLE exit_links IS
    'Target destinations for an Exit. Indexed on destination_id for instant @entrances reverse lookups.';

CREATE INDEX IF NOT EXISTS idx_exit_links_destination
    ON exit_links(destination_id);

-- Physical objects & containers (Object Type: THING / T)
CREATE TABLE IF NOT EXISTS things (
    object_id UUID PRIMARY KEY REFERENCES objects(id) ON DELETE CASCADE,
    home_id UUID NOT NULL REFERENCES objects(id)
);

COMMENT ON TABLE things IS
    'Physical items, props, and portable containers (type THING).';

-- Executable scripts (Object Type: SCRIPT / S)
CREATE TABLE IF NOT EXISTS scripts (
    object_id UUID PRIMARY KEY REFERENCES objects(id) ON DELETE CASCADE,
    language script_language_enum NOT NULL DEFAULT 'JS',
    source_code TEXT NOT NULL DEFAULT '',
    is_enabled BOOLEAN NOT NULL DEFAULT TRUE
);

ALTER TABLE property_access_grants ADD CONSTRAINT property_access_grants_invoker_script_id_fkey
    FOREIGN KEY (invoker_script_id) REFERENCES scripts(object_id) ON DELETE CASCADE;

COMMENT ON TABLE scripts IS
    'Script drafts and their current published revision; language and source_code describe the draft.';

CREATE TABLE script_revisions (
    revision_id UUID PRIMARY KEY DEFAULT uuidv7(),
    script_id UUID NOT NULL REFERENCES scripts(object_id) ON DELETE CASCADE,
    language script_language_enum NOT NULL,
    source_code TEXT NOT NULL,
    version_label TEXT,
    delegated_publisher UUID,
    published_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    UNIQUE (script_id, revision_id),
    UNIQUE (script_id, version_label),
    CHECK (version_label IS NULL OR (version_label = btrim(version_label) AND version_label <> ''))
);

ALTER TABLE scripts ADD COLUMN published_revision_id UUID;
ALTER TABLE scripts ADD CONSTRAINT scripts_published_revision_fk
    FOREIGN KEY (object_id, published_revision_id)
    REFERENCES script_revisions(script_id, revision_id);

CREATE OR REPLACE FUNCTION trg_guard_script_revision()
RETURNS TRIGGER AS $$
BEGIN
    RAISE EXCEPTION 'Published script revisions are immutable';
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER before_change_script_revision
    BEFORE UPDATE ON script_revisions
    FOR EACH ROW EXECUTE FUNCTION trg_guard_script_revision();

CREATE OR REPLACE FUNCTION publish_script(p_script_id UUID, p_version_label TEXT DEFAULT NULL)
RETURNS UUID AS $$
DECLARE
    v_script scripts%ROWTYPE;
    v_revision_id UUID;
BEGIN
    SELECT * INTO v_script FROM scripts WHERE object_id = p_script_id FOR UPDATE;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'Script % does not exist', p_script_id;
    END IF;
    INSERT INTO script_revisions (script_id, language, source_code, version_label)
        VALUES (p_script_id, v_script.language, v_script.source_code, p_version_label)
        RETURNING revision_id INTO v_revision_id;
    UPDATE scripts SET published_revision_id = v_revision_id WHERE object_id = p_script_id;
    RETURN v_revision_id;
END;
$$ LANGUAGE plpgsql;

CREATE FUNCTION publish_script(p_script_id UUID, p_version_label TEXT, p_delegated_publisher UUID)
RETURNS UUID AS $$
DECLARE
    v_script scripts%ROWTYPE;
    v_revision_id UUID;
BEGIN
    IF p_delegated_publisher IS NULL THEN
        RAISE EXCEPTION 'Delegated publication requires a publisher';
    END IF;
    SELECT * INTO v_script FROM scripts WHERE object_id = p_script_id FOR UPDATE;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'Script % does not exist', p_script_id;
    END IF;
    INSERT INTO script_revisions (script_id, language, source_code, version_label, delegated_publisher)
        VALUES (p_script_id, v_script.language, v_script.source_code, p_version_label, p_delegated_publisher)
        RETURNING revision_id INTO v_revision_id;
    UPDATE scripts SET published_revision_id = v_revision_id WHERE object_id = p_script_id;
    RETURN v_revision_id;
END;
$$ LANGUAGE plpgsql;

-- ============================================================================
-- 6. Normalized Property Tree
-- ============================================================================

-- Stores hierarchical MUCK properties (e.g., '/_/de', '/_prefs/color', '/_/lock/basic').
-- Normalized rows allow atomic single-property updates and fast cross-object property
-- searches without rewriting large JSON documents.
CREATE TABLE IF NOT EXISTS object_properties (
    object_id UUID NOT NULL REFERENCES objects(id) ON DELETE CASCADE,
    prop_path TEXT NOT NULL,
    prop_type property_type_enum NOT NULL,
    prop_text TEXT,
    prop_integer BIGINT,
    prop_float DOUBLE PRECISION,
    prop_boolean BOOLEAN,
    prop_reference_id UUID,
    prop_json JSONB,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (object_id, prop_path),
    CONSTRAINT object_properties_canonical_path_check
        CHECK (prop_path ~ '^/[^/]+(/[^/]+)*$' AND position(':' IN prop_path) = 0),
    CHECK (num_nonnulls(prop_text, prop_integer, prop_float, prop_boolean,
                        prop_reference_id, prop_json) = 1),
    CHECK (
        (prop_type = 'STRING' AND prop_text IS NOT NULL) OR
        (prop_type = 'INTEGER' AND prop_integer IS NOT NULL) OR
        (prop_type = 'FLOAT' AND prop_float IS NOT NULL) OR
        (prop_type = 'BOOLEAN' AND prop_boolean IS NOT NULL) OR
        (prop_type = 'REFERENCE' AND prop_reference_id IS NOT NULL) OR
        (prop_type = 'ARRAY' AND prop_json IS NOT NULL AND jsonb_typeof(prop_json) = 'array') OR
        (prop_type = 'DICTIONARY' AND prop_json IS NOT NULL AND jsonb_typeof(prop_json) = 'object')
    )
);

COMMENT ON TABLE object_properties IS
    'Normalized per-object property directory with typed scalar and structured values.';
COMMENT ON COLUMN object_properties.prop_reference_id IS
    'UUID of an object that existed when assigned; may become dangling after recycling.';

CREATE INDEX IF NOT EXISTS idx_object_properties_path
    ON object_properties(prop_path, object_id);
CREATE UNIQUE INDEX IF NOT EXISTS idx_object_properties_canonical_path
    ON object_properties(object_id, lower(prop_path));
CREATE INDEX IF NOT EXISTS idx_object_properties_json
    ON object_properties USING GIN (prop_json);
CREATE INDEX IF NOT EXISTS idx_object_properties_reference
    ON object_properties(prop_reference_id) WHERE prop_reference_id IS NOT NULL;

CREATE OR REPLACE FUNCTION trg_check_property_reference()
RETURNS TRIGGER AS $$
BEGIN
    IF NEW.prop_type <> 'REFERENCE' OR NEW.prop_reference_id IS NULL THEN
        RETURN NEW;
    END IF;
    IF TG_OP = 'UPDATE' AND OLD.prop_type = 'REFERENCE'
        AND OLD.prop_reference_id IS NOT DISTINCT FROM NEW.prop_reference_id
        AND OLD.object_id IS NOT DISTINCT FROM NEW.object_id
        AND OLD.prop_path IS NOT DISTINCT FROM NEW.prop_path THEN
        RETURN NEW;
    END IF;
    PERFORM 1 FROM objects WHERE id = NEW.prop_reference_id FOR KEY SHARE;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'Property reference target % does not exist', NEW.prop_reference_id
            USING ERRCODE = 'foreign_key_violation';
    END IF;
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER before_write_property_reference
    BEFORE INSERT OR UPDATE ON object_properties
    FOR EACH ROW EXECUTE FUNCTION trg_check_property_reference();

-- ============================================================================
-- 7. Deferred object/detail table consistency
-- ============================================================================

CREATE OR REPLACE FUNCTION check_object_details(p_id UUID)
RETURNS VOID AS $$
DECLARE
    v_type object_type_enum;
    v_count INTEGER;
    v_matches BOOLEAN;
    v_owner UUID;
    v_owner_type object_type_enum;
BEGIN
    SELECT object_type, owner_id INTO v_type, v_owner FROM objects WHERE id = p_id;
    IF NOT FOUND THEN
        RETURN;
    END IF;
    SELECT count(*), coalesce(bool_or(kind = v_type), false)
      INTO v_count, v_matches
      FROM (
        SELECT 'ROOM'::object_type_enum AS kind FROM rooms WHERE object_id = p_id
        UNION ALL SELECT 'PERSONA'::object_type_enum FROM personas WHERE object_id = p_id
        UNION ALL SELECT 'EXIT'::object_type_enum FROM exits WHERE object_id = p_id
        UNION ALL SELECT 'THING'::object_type_enum FROM things WHERE object_id = p_id
        UNION ALL SELECT 'SCRIPT'::object_type_enum FROM scripts WHERE object_id = p_id
        UNION ALL SELECT 'GROUP'::object_type_enum FROM groups WHERE object_id = p_id
        UNION ALL SELECT 'USER'::object_type_enum FROM users WHERE object_id = p_id
      ) AS details;
    IF v_count <> 1 OR NOT v_matches THEN
        RAISE EXCEPTION 'Object % of type % must have exactly one matching detail row', p_id, v_type
            USING ERRCODE = 'check_violation';
    END IF;
    IF v_type = 'USER' THEN
        IF v_owner IS NOT NULL THEN
            RAISE EXCEPTION 'USER % must not have an owner', p_id USING ERRCODE = 'check_violation';
        END IF;
    ELSE
        SELECT object_type INTO v_owner_type FROM objects WHERE id = v_owner;
        IF v_owner_type IS NULL OR NOT (
            (v_type = 'PERSONA' AND v_owner_type = 'USER')
            OR (v_type = 'GROUP' AND v_owner_type = 'PERSONA')
            OR (v_type IN ('ROOM', 'EXIT', 'THING', 'SCRIPT') AND v_owner_type IN ('PERSONA', 'GROUP'))
        ) THEN
            RAISE EXCEPTION 'Invalid owner for % object %', v_type, p_id USING ERRCODE = 'check_violation';
        END IF;
    END IF;
END;
$$ LANGUAGE plpgsql;

CREATE OR REPLACE FUNCTION trg_check_object_details()
RETURNS TRIGGER AS $$
BEGIN
    IF TG_TABLE_NAME = 'objects' THEN
        IF TG_OP <> 'DELETE' THEN
            PERFORM check_object_details(NEW.id);
        END IF;
    ELSE
        IF TG_OP <> 'INSERT' THEN
            PERFORM check_object_details(OLD.object_id);
        END IF;
        IF TG_OP <> 'DELETE' THEN
            PERFORM check_object_details(NEW.object_id);
        END IF;
    END IF;
    RETURN NULL;
END;
$$ LANGUAGE plpgsql;

DO $triggers$
DECLARE
    table_name TEXT;
BEGIN
    FOREACH table_name IN ARRAY ARRAY['objects', 'rooms', 'personas', 'exits',
                                      'things', 'scripts', 'groups', 'users']
    LOOP
        EXECUTE format('CREATE CONSTRAINT TRIGGER check_object_details_deferred
            AFTER INSERT OR UPDATE OR DELETE ON %I DEFERRABLE INITIALLY DEFERRED
            FOR EACH ROW EXECUTE FUNCTION trg_check_object_details()', table_name);
    END LOOP;
END $triggers$;

CREATE OR REPLACE FUNCTION trg_guard_account_deletion()
RETURNS TRIGGER AS $$
BEGIN
    IF OLD.object_type = 'USER' AND EXISTS (
        SELECT 1 FROM users WHERE object_id = OLD.id AND is_active
    ) THEN
        RAISE EXCEPTION 'User must be inactive before deletion';
    END IF;
    IF OLD.object_type = 'PERSONA' AND EXISTS (
        SELECT 1 FROM personas WHERE object_id = OLD.id AND is_active
    ) THEN
        RAISE EXCEPTION 'Persona must be inactive before deletion';
    END IF;
    RETURN OLD;
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER before_delete_account
    BEFORE DELETE ON objects FOR EACH ROW EXECUTE FUNCTION trg_guard_account_deletion();

-- Removal operations are storage primitives. Authorization, notifications,
-- active session handling, and script shutdown belong to the server layer.
CREATE OR REPLACE FUNCTION recycle_world_object(p_id UUID)
RETURNS VOID AS $$
DECLARE
    v_type object_type_enum;
    v_global UUID;
    v_start UUID;
    v_lost UUID;
    v_child RECORD;
    v_destination UUID;
BEGIN
    LOCK TABLE objects IN SHARE ROW EXCLUSIVE MODE;
    SELECT global_room_id, player_start_id, lost_found_id
        INTO v_global, v_start, v_lost FROM world_settings WHERE singleton;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'World settings must be configured before recycling';
    END IF;
    SELECT object_type INTO v_type FROM objects WHERE id = p_id FOR UPDATE;
    IF NOT FOUND OR v_type NOT IN ('ROOM', 'THING', 'EXIT', 'SCRIPT', 'PERSONA') THEN
        RAISE EXCEPTION 'Object % is not a recyclable world object', p_id;
    END IF;
    IF v_type = 'PERSONA' AND (
        NOT EXISTS (SELECT 1 FROM personas WHERE object_id = p_id AND NOT is_active)
        OR EXISTS (SELECT 1 FROM objects WHERE owner_id = p_id)
    ) THEN
        RAISE EXCEPTION 'Persona must be inactive and no longer own objects';
    END IF;
    IF p_id IN (v_global, v_start, v_lost) THEN
        RAISE EXCEPTION 'Configured world rooms cannot be recycled';
    END IF;

    FOR v_child IN SELECT id FROM objects WHERE location_id = p_id AND object_type = 'EXIT'
    LOOP
        PERFORM recycle_world_object(v_child.id);
    END LOOP;

    UPDATE personas SET home_id = v_start WHERE home_id = p_id;
    UPDATE things AS t
       SET home_id = COALESCE(
           (SELECT p.home_id FROM objects item
               JOIN objects owner ON owner.id = item.owner_id
               LEFT JOIN objects group_owner ON group_owner.id = owner.owner_id AND owner.object_type = 'GROUP'
               JOIN personas p ON p.object_id = CASE WHEN owner.object_type = 'GROUP'
                                                    THEN group_owner.id ELSE owner.id END
              WHERE item.id = t.object_id AND p.home_id <> p_id AND p.home_id <> t.object_id),
           v_lost)
     WHERE t.home_id = p_id AND t.object_id <> p_id;

    FOR v_child IN SELECT id, object_type, owner_id FROM objects
                   WHERE location_id = p_id AND id <> p_id ORDER BY location_order
    LOOP
        CASE v_child.object_type
            WHEN 'PERSONA' THEN
                SELECT home_id INTO v_destination FROM personas WHERE object_id = v_child.id;
            WHEN 'THING' THEN
                SELECT home_id INTO v_destination FROM things WHERE object_id = v_child.id;
            WHEN 'ROOM' THEN v_destination := v_global;
            WHEN 'SCRIPT' THEN v_destination := v_child.owner_id;
            ELSE
                RAISE EXCEPTION 'Cannot relocate % object %', v_child.object_type, v_child.id;
        END CASE;
        IF v_destination = p_id OR v_destination = v_child.id OR EXISTS (
            WITH RECURSIVE ancestors(id, location_id, path) AS (
                SELECT id, location_id, ARRAY[id] FROM objects WHERE id = v_destination
                UNION ALL
                SELECT o.id, o.location_id, a.path || o.id
                FROM ancestors a JOIN objects o ON o.id = a.location_id
                WHERE NOT o.id = ANY(a.path)
            )
            SELECT 1 FROM ancestors WHERE id = v_child.id
        ) THEN
            IF v_child.object_type = 'PERSONA' THEN
                v_destination := v_start;
            ELSE
                v_destination := v_lost;
            END IF;
        END IF;
        IF v_destination = v_child.id OR EXISTS (
            WITH RECURSIVE ancestors(id, location_id, path) AS (
                SELECT id, location_id, ARRAY[id] FROM objects WHERE id = v_destination
                UNION ALL
                SELECT o.id, o.location_id, a.path || o.id
                FROM ancestors a JOIN objects o ON o.id = a.location_id
                WHERE NOT o.id = ANY(a.path)
            )
            SELECT 1 FROM ancestors WHERE id = v_child.id
        ) THEN
            RAISE EXCEPTION 'No safe fallback location for object %', v_child.id;
        END IF;
        UPDATE objects SET location_id = v_destination WHERE id = v_child.id;
    END LOOP;
    DELETE FROM objects WHERE id = p_id;
END;
$$ LANGUAGE plpgsql;

CREATE OR REPLACE FUNCTION deactivate_account_object(p_id UUID)
RETURNS VOID AS $$
DECLARE
    v_type object_type_enum;
BEGIN
    LOCK TABLE objects IN SHARE ROW EXCLUSIVE MODE;
    SELECT object_type INTO v_type FROM objects WHERE id = p_id FOR UPDATE;
    CASE v_type
        WHEN 'USER' THEN UPDATE users SET is_active = FALSE WHERE object_id = p_id;
        WHEN 'PERSONA' THEN UPDATE personas SET is_active = FALSE WHERE object_id = p_id;
        ELSE RAISE EXCEPTION 'Object % is not a USER or PERSONA', p_id;
    END CASE;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'Object % does not have matching account details', p_id;
    END IF;
END;
$$ LANGUAGE plpgsql;

CREATE OR REPLACE FUNCTION remove_user(p_id UUID)
RETURNS VOID AS $$
BEGIN
    LOCK TABLE objects IN SHARE ROW EXCLUSIVE MODE;
    IF NOT EXISTS (SELECT 1 FROM users WHERE object_id = p_id AND NOT is_active) THEN
        RAISE EXCEPTION 'User must exist and be inactive';
    END IF;
    IF EXISTS (SELECT 1 FROM objects WHERE owner_id = p_id) THEN
        RAISE EXCEPTION 'User still owns personas; remove or reassign them first';
    END IF;
    DELETE FROM objects WHERE id = p_id AND object_type = 'USER';
END;
$$ LANGUAGE plpgsql;

CREATE OR REPLACE FUNCTION remove_empty_group(p_id UUID)
RETURNS VOID AS $$
BEGIN
    LOCK TABLE objects IN SHARE ROW EXCLUSIVE MODE;
    IF NOT EXISTS (SELECT 1 FROM objects WHERE id = p_id AND object_type = 'GROUP') THEN
        RAISE EXCEPTION 'Group does not exist';
    END IF;
    IF EXISTS (SELECT 1 FROM objects WHERE owner_id = p_id) THEN
        RAISE EXCEPTION 'Group still owns objects; transfer or recycle them first';
    END IF;
    DELETE FROM objects WHERE id = p_id;
END;
$$ LANGUAGE plpgsql;

CREATE OR REPLACE FUNCTION remove_persona(p_id UUID, p_disposition TEXT, p_new_owner UUID DEFAULT NULL)
RETURNS VOID AS $$
DECLARE
    v_owned RECORD;
BEGIN
    LOCK TABLE objects IN SHARE ROW EXCLUSIVE MODE;
    IF NOT EXISTS (SELECT 1 FROM personas WHERE object_id = p_id AND NOT is_active) THEN
        RAISE EXCEPTION 'Persona must exist and be inactive';
    END IF;
    IF EXISTS (SELECT 1 FROM objects WHERE owner_id = p_id AND object_type = 'GROUP') THEN
        RAISE EXCEPTION 'Persona owns groups; reassign or remove them first';
    END IF;
    IF p_disposition = 'TRANSFER' THEN
        IF p_new_owner IS NULL OR p_new_owner = p_id OR NOT EXISTS (
            SELECT 1 FROM objects o
            JOIN personas p ON p.object_id = CASE WHEN o.object_type = 'GROUP' THEN o.owner_id ELSE o.id END
            JOIN objects persona ON persona.id = p.object_id
            JOIN users u ON u.object_id = persona.owner_id
            WHERE o.id = p_new_owner AND o.object_type IN ('PERSONA', 'GROUP')
                  AND p.is_active AND u.is_active
        ) THEN
            RAISE EXCEPTION 'Replacement owner must be an active persona or a group owned by one';
        END IF;
        UPDATE objects SET owner_id = p_new_owner WHERE owner_id = p_id;
    ELSIF p_disposition = 'RECYCLE' THEN
        IF p_new_owner IS NOT NULL THEN
            RAISE EXCEPTION 'RECYCLE does not accept a replacement owner';
        END IF;
        FOR v_owned IN SELECT id FROM objects WHERE owner_id = p_id ORDER BY dbref
        LOOP
            IF EXISTS (SELECT 1 FROM objects WHERE id = v_owned.id) THEN
                PERFORM recycle_world_object(v_owned.id);
            END IF;
        END LOOP;
    ELSE
        RAISE EXCEPTION 'Disposition must be TRANSFER or RECYCLE';
    END IF;
    PERFORM recycle_world_object(p_id);
END;
$$ LANGUAGE plpgsql;

COMMIT;
