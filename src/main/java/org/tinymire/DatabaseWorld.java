package org.tinymire;

import java.net.InetAddress;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.logging.Level;
import java.util.logging.Logger;
import org.graalvm.polyglot.PolyglotException;

final class DatabaseWorld implements World {
    private record ExitCandidate(UUID exit, UUID room, int distance, int length, boolean scriptLinked) { }
    private record ExitMatch(UUID exit, int distance, int length, boolean priority, boolean randomizeAmbiguity) { }

    private static final Logger LOG = Logger.getLogger(DatabaseWorld.class.getName());
    private final Database database;
    private final WorldAuthorization authorization;
    private final LoginService login;
    private final ServerConfig.ScriptConfig scripting;
    private final JavaScriptRuntime javaScript;
    private final LuaRuntime lua;

    DatabaseWorld(Database database, WorldAuthorization authorization) {
        this(database, authorization, ServerConfig.AuthenticationConfig.defaults());
    }

    DatabaseWorld(Database database, WorldAuthorization authorization, ServerConfig.AuthenticationConfig config) {
        this(database, authorization, config, ServerConfig.ScriptConfig.defaults());
    }

    DatabaseWorld(Database database, WorldAuthorization authorization, ServerConfig.AuthenticationConfig config,
            ServerConfig.ScriptConfig scripting) {
        this.database = database;
        this.authorization = authorization;
        this.login = new LoginService(database, config);
        this.scripting = scripting;
        ScriptExecutionCoordinator coordinator = new ScriptExecutionCoordinator(scripting);
        this.javaScript = new JavaScriptRuntime(this, coordinator);
        this.lua = scripting.luaLibrary() == null ? null : new LuaRuntime(this, coordinator, scripting.luaLibrary());
    }

    void verify() throws SQLException {
        try (Connection connection = database.connect();
                PreparedStatement statement = connection.prepareStatement("""
                        SELECT o.id, p.legacy_password_hash, u.password_hash FROM objects o
                        JOIN personas p ON p.object_id = o.id
                        JOIN users u ON u.object_id = o.owner_id
                        JOIN rooms r ON r.object_id = o.location_id
                        LIMIT 0
                        """)) {
            statement.executeQuery().close();
            try (PreparedStatement versionTable = connection.prepareStatement("""
                    SELECT to_regclass('tinymire_schema_version') =
                           to_regclass(format('%I.tinymire_schema_version', n.nspname))
                    FROM pg_class c JOIN pg_namespace n ON n.oid=c.relnamespace
                    WHERE c.oid='objects'::regclass
                    """);
                    ResultSet rows = versionTable.executeQuery()) {
                if (!rows.next() || !rows.getBoolean(1)) {
                    throw new SQLException("Missing schema version; expected version 7");
                }
            }
            try (PreparedStatement version = connection.prepareStatement(
                    "SELECT version FROM tinymire_schema_version WHERE singleton");
                    ResultSet rows = version.executeQuery()) {
                if (!rows.next()) {
                    throw new SQLException("Missing schema version row; expected version 7");
                }
                int actual = rows.getInt(1);
                if (actual != 7) {
                    throw new SQLException("Unsupported schema version " + actual + "; expected version 7");
                }
            }
            try (PreparedStatement auth = connection.prepareStatement("""
                    SELECT f.address, f.persona_id, f.failed_at, b.address, b.expires_at,
                           l.persona_id, l.expires_at
                    FROM login_failures f, login_ip_blocks b, login_persona_locks l LIMIT 0
                    """)) {
                auth.executeQuery().close();
            }
            try (PreparedStatement descriptionPolicy = connection.prepareStatement("""
                    SELECT o.owner_generation, p.requester_name_policy, w.requester_name_default
                    FROM objects o, personas p, world_settings w LIMIT 0
                    """)) {
                descriptionPolicy.executeQuery().close();
            }
            try (PreparedStatement policy = connection.prepareStatement("""
                    SELECT r.effect, d.effect, g.effect
                    FROM object_policy_rules r, object_policy_type_defaults d, policy_gate_rules g LIMIT 0
                    """)) {
                policy.executeQuery().close();
            }
            try (PreparedStatement trigger = connection.prepareStatement("""
                    SELECT EXISTS (SELECT 1 FROM pg_trigger
                        WHERE tgrelid='objects'::regclass
                          AND tgname='before_change_object_owner_generation' AND NOT tgisinternal)
                    """); ResultSet rows = trigger.executeQuery()) {
                if (!rows.next() || !rows.getBoolean(1)) {
                    throw new SQLException("Missing description ownership tracking");
                }
            }
            try (PreparedStatement capability = connection.prepareStatement("""
                    SELECT 1 FROM capability_definitions d JOIN capability_allowed_scopes s ON s.capability=d.name
                    WHERE d.name='build.create' AND s.scope_kind='GLOBAL'
                    """); ResultSet rows = capability.executeQuery()) {
                if (!rows.next()) {
                    throw new SQLException("Missing build.create capability; schema does not match the current version");
                }
            }
            try (PreparedStatement policies = connection.prepareStatement("""
                    SELECT to_regclass('capability_flag_effects') IS NOT NULL
                       AND to_regclass('object_capability_policies') IS NOT NULL
                       AND EXISTS (SELECT 1 FROM pg_attribute
                           WHERE attrelid='capability_definitions'::regclass
                             AND attname='owner_manageable' AND NOT attisdropped)
                    """); ResultSet rows = policies.executeQuery()) {
                if (!rows.next() || !rows.getBoolean(1)) {
                    throw new SQLException("Missing object capability policies; schema does not match the current version");
                }
            }
            try (PreparedStatement propertyGrants = connection.prepareStatement("""
                    SELECT to_regclass('property_access_grants') IS NOT NULL
                       AND to_regclass('property_grant_delegations') IS NOT NULL
                       AND to_regclass('property_grant_history') IS NOT NULL
                       AND EXISTS (SELECT 1 FROM pg_trigger
                         WHERE tgrelid='objects'::regclass
                           AND tgname='after_change_property_grant_owner' AND NOT tgisinternal)
                       AND EXISTS (SELECT 1 FROM pg_trigger
                         WHERE tgrelid=to_regclass('property_access_grants')
                           AND tgname='audit_property_access_grant' AND NOT tgisinternal)
                       AND EXISTS (SELECT 1 FROM pg_trigger
                         WHERE tgrelid=to_regclass('property_grant_delegations')
                           AND tgname='audit_property_grant_delegation' AND NOT tgisinternal)
                       AND EXISTS (SELECT 1 FROM pg_trigger
                         WHERE tgrelid=to_regclass('property_access_grants')
                           AND tgname='prevent_property_access_grant_update' AND NOT tgisinternal)
                       AND EXISTS (SELECT 1 FROM pg_trigger
                         WHERE tgrelid=to_regclass('property_grant_delegations')
                           AND tgname='prevent_property_grant_delegation_update' AND NOT tgisinternal)
                    """); ResultSet rows = propertyGrants.executeQuery()) {
                if (!rows.next() || !rows.getBoolean(1)) {
                    throw new SQLException("Missing property grants; schema does not match the current version");
                }
            }
            try (PreparedStatement invokerGrants = connection.prepareStatement("""
                    SELECT EXISTS (SELECT 1 FROM pg_attribute
                        WHERE attrelid=to_regclass('property_access_grants')
                          AND attname='invoker_script_id' AND NOT attisdropped)
                    """); ResultSet rows = invokerGrants.executeQuery()) {
                if (!rows.next() || !rows.getBoolean(1)) {
                    throw new SQLException("Missing invoker property grants; schema does not match the current version");
                }
            }
            try (PreparedStatement defaults = connection.prepareStatement("""
                    SELECT to_regclass('principal_capability_type_defaults') IS NOT NULL
                       AND to_regclass('object_capability_type_defaults') IS NOT NULL
                       AND to_regclass('property_type_defaults') IS NOT NULL
                       AND EXISTS (SELECT 1 FROM pg_trigger
                         WHERE tgrelid=to_regclass('principal_capability_type_defaults')
                           AND tgname='before_change_principal_capability_type_default' AND NOT tgisinternal)
                       AND EXISTS (SELECT 1 FROM pg_trigger
                         WHERE tgrelid=to_regclass('object_capability_type_defaults')
                           AND tgname='before_change_object_capability_type_default' AND NOT tgisinternal)
                       AND EXISTS (SELECT 1 FROM pg_trigger
                         WHERE tgrelid=to_regclass('property_type_defaults')
                           AND tgname='audit_property_type_default' AND NOT tgisinternal)
                       AND EXISTS (SELECT 1 FROM pg_trigger
                         WHERE tgrelid=to_regclass('property_type_defaults')
                           AND tgname='prevent_property_type_default_update' AND NOT tgisinternal)
                    """); ResultSet rows = defaults.executeQuery()) {
                if (!rows.next() || !rows.getBoolean(1)) {
                    throw new SQLException("Missing object type defaults; schema does not match the current version");
                }
            }
            try (PreparedStatement audit = connection.prepareStatement("""
                    SELECT to_regclass('capability_grant_history') IS NOT NULL
                       AND EXISTS (SELECT 1 FROM pg_trigger WHERE tgrelid='objects'::regclass
                         AND tgname='audit_capability_flags' AND NOT tgisinternal)
                       AND EXISTS (SELECT 1 FROM pg_trigger WHERE tgrelid=to_regclass('capability_grants')
                         AND tgname='audit_principal_capability_grant' AND NOT tgisinternal)
                       AND EXISTS (SELECT 1 FROM pg_trigger WHERE tgrelid=to_regclass('object_capability_policies')
                         AND tgname='audit_object_capability_policy' AND NOT tgisinternal)
                       AND EXISTS (SELECT 1 FROM pg_trigger WHERE tgrelid=to_regclass('principal_capability_type_defaults')
                         AND tgname='audit_principal_capability_type_default' AND NOT tgisinternal)
                       AND EXISTS (SELECT 1 FROM pg_trigger WHERE tgrelid=to_regclass('object_capability_type_defaults')
                         AND tgname='audit_object_capability_type_default' AND NOT tgisinternal)
                    """); ResultSet rows = audit.executeQuery()) {
                if (!rows.next() || !rows.getBoolean(1)) {
                    throw new SQLException("Missing capability audit; schema does not match the current version");
                }
            }
            try (PreparedStatement authority = connection.prepareStatement("""
                    SELECT EXISTS (SELECT 1 FROM pg_attribute WHERE attrelid=to_regclass('exits')
                              AND attname='authority_mode' AND NOT attisdropped)
                       AND EXISTS (SELECT 1 FROM pg_attribute WHERE attrelid=to_regclass('script_revisions')
                              AND attname='delegated_publisher' AND NOT attisdropped)
                       AND EXISTS (SELECT 1 FROM pg_proc
                              WHERE oid=to_regprocedure('publish_script(uuid,text,uuid)')
                                AND pronamespace=(SELECT relnamespace FROM pg_class
                                  WHERE oid=to_regclass('script_revisions')))
                       AND EXISTS (SELECT 1 FROM pg_trigger WHERE tgrelid='objects'::regclass
                              AND tgname='after_change_exit_authority_owner' AND NOT tgisinternal)
                    """); ResultSet rows = authority.executeQuery()) {
                if (!rows.next() || !rows.getBoolean(1)) {
                    throw new SQLException("Missing exit authority; schema does not match the current version");
                }
            }
            try (PreparedStatement invokerAuthority = connection.prepareStatement("""
                    SELECT (SELECT count(*) FROM capability_definitions d
                      JOIN capability_allowed_scopes s ON s.capability=d.name
                      WHERE NOT d.owner_manageable
                        AND ((d.name='script.approve_invoker' AND d.target_type='SCRIPT'
                              AND d.principal_type='PERSONA'
                              AND s.scope_kind IN ('GLOBAL', 'OBJECT', 'GROUP_OWNED'))
                          OR (d.name='exit.manage_invoker' AND d.target_type='EXIT'
                              AND d.principal_type='PERSONA'
                              AND s.scope_kind IN ('GLOBAL', 'OBJECT', 'GROUP_OWNED'))
                          OR (d.name='script.invoker_allowed' AND d.target_type='SCRIPT'
                              AND d.principal_type IS NULL AND s.scope_kind='OBJECT'))) = 7
                      AND EXISTS (SELECT 1 FROM pg_trigger WHERE tgrelid='objects'::regclass
                        AND tgname='after_change_script_trust_owner' AND NOT tgisinternal)
                      AND (SELECT count(*) FROM pg_trigger WHERE NOT tgisinternal AND
                        ((tgrelid='object_capability_policies'::regclass AND tgname='before_change_script_approval_policy')
                         OR (tgrelid='capability_grants'::regclass AND tgname='before_change_script_approval_grant')
                         OR (tgrelid='principal_capability_type_defaults'::regclass
                             AND tgname='before_change_script_approval_principal_default')
                         OR (tgrelid='object_capability_type_defaults'::regclass
                             AND tgname='before_change_script_approval_object_default'))) = 4
                    """); ResultSet rows = invokerAuthority.executeQuery()) {
                if (!rows.next() || !rows.getBoolean(1)) {
                    throw new SQLException("Missing invoker authority policies; schema does not match the current version");
                }
            }
            try (PreparedStatement dispatchCapabilities = connection.prepareStatement("""
                    SELECT count(*) = 3
                    FROM capability_definitions d
                    JOIN capability_allowed_scopes s ON s.capability=d.name
                    WHERE d.owner_manageable=FALSE AND s.scope_kind='GLOBAL'
                      AND ((d.name='exit.dispatch_priority' AND d.principal_type='EXIT')
                        OR (d.name='exit.override_builtin' AND d.principal_type='EXIT')
                        OR (d.name='room.randomize_exit_ambiguity' AND d.principal_type='ROOM'))
                    """); ResultSet rows = dispatchCapabilities.executeQuery()) {
                if (!rows.next() || !rows.getBoolean(1)) {
                    throw new SQLException("Missing exit dispatch capabilities; schema does not match the current version");
                }
            }
            try (PreparedStatement argumentsCapability = connection.prepareStatement("""
                    SELECT EXISTS (
                      SELECT 1 FROM capability_definitions d
                      JOIN capability_allowed_scopes s ON s.capability=d.name AND s.scope_kind='OBJECT'
                      JOIN capability_flag_effects f ON f.capability=d.name
                      WHERE d.name='exit.accept_arguments' AND d.owner_manageable
                        AND d.target_type='EXIT' AND d.principal_type IS NULL
                        AND f.flag='HAVEN' AND f.object_type='EXIT' AND f.effect='PUBLIC_OBJECT')
                    """); ResultSet rows = argumentsCapability.executeQuery()) {
                if (!rows.next() || !rows.getBoolean(1)) {
                    throw new SQLException("Missing exit argument capability; schema does not match the current version");
                }
            }
            try (PreparedStatement objectCapabilities = connection.prepareStatement("""
                    SELECT (SELECT count(*) FROM capability_definitions d
                            JOIN capability_allowed_scopes s ON s.capability=d.name AND s.scope_kind='OBJECT'
                            WHERE d.name IN ('object.read_identity', 'object.read_relationships',
                                             'object.read_flags', 'object.hide_contents')
                              AND d.owner_manageable AND d.target_type IS NULL AND d.principal_type IS NULL) = 4
                      AND EXISTS (SELECT 1 FROM capability_flag_effects
                                  WHERE flag='DARK' AND object_type='ROOM'
                                    AND capability='object.hide_contents' AND effect='PUBLIC_OBJECT')
                      AND (SELECT count(*) FROM pg_trigger
                           WHERE NOT tgisinternal AND
                             ((tgrelid='object_capability_policies'::regclass AND tgname='before_change_hide_policy')
                               OR (tgrelid='capability_grants'::regclass AND tgname='before_change_hide_grant')
                               OR (tgrelid='principal_capability_type_defaults'::regclass
                                   AND tgname='before_change_hide_principal_default')
                               OR (tgrelid='object_capability_type_defaults'::regclass
                                   AND tgname='before_change_hide_object_default'))) = 4
                    """); ResultSet rows = objectCapabilities.executeQuery()) {
                if (!rows.next() || !rows.getBoolean(1)) {
                    throw new SQLException("Missing object information policies; schema does not match the current version");
                }
            }
            try (PreparedStatement registrations = connection.prepareStatement("""
                    SELECT EXISTS (
                      SELECT 1 FROM capability_definitions d
                      JOIN capability_allowed_scopes s ON s.capability=d.name
                      WHERE d.name='registration.environment' AND NOT d.owner_manageable
                        AND s.scope_kind='OBJECT')
                      AND EXISTS (SELECT 1 FROM pg_trigger
                        WHERE tgrelid='objects'::regclass
                          AND tgname='after_change_registration_environment_owner'
                          AND NOT tgisinternal)
                    """); ResultSet rows = registrations.executeQuery()) {
                if (!rows.next() || !rows.getBoolean(1)) {
                    throw new SQLException("Missing registration environment policy; schema does not match the current version");
                }
            }
            try (PreparedStatement policyCatalog = connection.prepareStatement("""
                    SELECT EXISTS (SELECT 1 FROM policy_definitions WHERE name='look.remote'
                                   AND clear_allow_on_transfer AND NOT clear_deny_on_transfer)
                       AND (SELECT count(*) FROM policy_object_types WHERE policy_name='look.remote'
                            AND object_type IN ('ROOM', 'THING', 'PERSONA', 'SCRIPT', 'EXIT'))=5
                       AND (SELECT count(*) FROM capability_allowed_scopes
                            WHERE capability='policy.manage'
                              AND scope_kind IN ('GLOBAL', 'OBJECT', 'GROUP_OWNED'))=3
                       AND EXISTS (SELECT 1 FROM pg_trigger WHERE tgrelid='objects'::regclass
                                   AND tgname='after_change_object_policy_owner' AND NOT tgisinternal)
                       AND EXISTS (SELECT 1 FROM pg_trigger WHERE tgrelid='object_policy_rules'::regclass
                                   AND tgname='before_change_object_policy_rule' AND NOT tgisinternal)
                       AND EXISTS (SELECT 1 FROM pg_trigger WHERE tgrelid='object_policy_rules'::regclass
                                   AND tgname='audit_object_policy_rule' AND NOT tgisinternal)
                       AND EXISTS (SELECT 1 FROM pg_trigger WHERE tgrelid='object_policy_type_defaults'::regclass
                                   AND tgname='audit_object_policy_type_default' AND NOT tgisinternal)
                       AND EXISTS (SELECT 1 FROM pg_trigger WHERE tgrelid='object_capability_policies'::regclass
                                   AND tgname='before_policy_manage_object' AND NOT tgisinternal)
                       AND EXISTS (SELECT 1 FROM pg_trigger WHERE tgrelid='object_capability_type_defaults'::regclass
                                   AND tgname='before_policy_manage_default' AND NOT tgisinternal)
                       AND EXISTS (SELECT 1 FROM policy_definitions WHERE name='envprop')
                       AND EXISTS (SELECT 1 FROM pg_trigger WHERE tgrelid='objects'::regclass
                                   AND tgname='after_change_policy_gate_owner' AND NOT tgisinternal)
                       AND EXISTS (SELECT 1 FROM pg_trigger WHERE tgrelid='policy_gate_rules'::regclass
                                   AND tgname='before_change_policy_gate_rule' AND NOT tgisinternal)
                       AND EXISTS (SELECT 1 FROM pg_trigger WHERE tgrelid='policy_gate_rules'::regclass
                                   AND tgname='audit_policy_gate_rule' AND NOT tgisinternal)
                    """); ResultSet rows = policyCatalog.executeQuery()) {
                if (!rows.next() || !rows.getBoolean(1)) {
                    throw new SQLException("Missing object policy definitions or transfer enforcement");
                }
            }
            try (PreparedStatement names = connection.prepareStatement("""
                    SELECT
                      (SELECT count(*) FROM pg_constraint
                       WHERE conrelid='objects'::regclass AND convalidated
                         AND conname IN ('objects_legacy_name_check', 'personas_legacy_name_check')) = 2
                      AND EXISTS (
                        SELECT 1 FROM pg_index i JOIN pg_class c ON c.oid=i.indexrelid
                        WHERE i.indrelid='objects'::regclass AND c.relname='idx_objects_persona_name'
                          AND i.indisunique AND i.indisvalid)
                    """); ResultSet rows = names.executeQuery()) {
                if (!rows.next() || !rows.getBoolean(1)) {
                    throw new SQLException("Missing object name constraints; schema does not match the current version");
                }
            }
            if (lua != null) {
                try (PreparedStatement language = connection.prepareStatement("""
                        SELECT EXISTS (SELECT 1 FROM pg_enum
                          WHERE enumtypid='script_language_enum'::regtype AND enumlabel='LUA')
                        """); ResultSet rows = language.executeQuery()) {
                    if (!rows.next() || !rows.getBoolean(1)) {
                        throw new SQLException("Missing Lua language; schema does not match the current version");
                    }
                }
                try (PreparedStatement capabilities = connection.prepareStatement("""
                        SELECT count(*) = 4 FROM capability_definitions d
                        JOIN capability_allowed_scopes s ON s.capability=d.name
                        WHERE NOT d.owner_manageable AND d.target_type='SCRIPT'
                          AND ((d.name='script.approve_library' AND d.principal_type='PERSONA'
                                AND s.scope_kind IN ('GLOBAL', 'OBJECT', 'GROUP_OWNED'))
                            OR (d.name='script.approved_library' AND d.principal_type IS NULL
                                AND s.scope_kind='OBJECT'))
                        """); ResultSet rows = capabilities.executeQuery()) {
                    if (!rows.next() || !rows.getBoolean(1)) {
                        throw new SQLException("Missing Lua library capabilities; schema does not match the current version");
                    }
                }
            }
        }
    }

    @Override
    public List<String> examine(UUID actor, String target, String pattern) throws SQLException {
        try (Connection connection = database.connect()) {
            connection.setAutoCommit(false);
            try {
                lockAuthorization(connection);
                requirePersona(connection, actor, false);
                List<String> result = ObjectExamination.examine(connection, actor, target, pattern, authorization);
                connection.commit();
                return result;
            } catch (SQLException | RuntimeException e) {
                try {
                    connection.rollback();
                } catch (SQLException rollbackError) {
                    e.addSuppressed(rollbackError);
                }
                throw e;
            }
        }
    }

    @Override
    public List<String> listObjects(UUID actor, String command, String argument) throws SQLException {
        try (Connection connection = database.connect()) {
            connection.setAutoCommit(false);
            try {
                lockAuthorization(connection);
                requirePersona(connection, actor, false);
                List<String> result = switch (command) {
                    case "@find", "@owned", "@contents", "@entrances" ->
                            ObjectSearch.execute(connection, actor, command, argument, authorization);
                    default -> ObjectExamination.listObjects(connection, actor, command, argument, authorization);
                };
                connection.commit();
                return result;
            } catch (SQLException | RuntimeException e) {
                try {
                    connection.rollback();
                } catch (SQLException rollbackError) {
                    e.addSuppressed(rollbackError);
                }
                throw e;
            }
        }
    }

    @Override
    public String changeProperty(UUID actor, PropertyCommand command) throws SQLException {
        try (Connection connection = database.connect()) {
            connection.setAutoCommit(false);
            try {
                lockAuthorization(connection);
                requirePersona(connection, actor, false);
                String result = PropertyOperations.apply(connection, actor, command, authorization);
                connection.commit();
                return result;
            } catch (SQLException | RuntimeException e) {
                try {
                    connection.rollback();
                } catch (SQLException rollbackError) {
                    e.addSuppressed(rollbackError);
                }
                throw e;
            }
        }
    }

    @Override
    public String changeFlag(UUID actor, FlagCommand command) throws SQLException {
        try (Connection connection = database.connect()) {
            connection.setAutoCommit(false);
            try {
                lockAuthorization(connection);
                requirePersona(connection, actor, false);
                ObjectExamination.Target target = ObjectExamination.resolve(connection, actor, command.target());
                if (target.error() != null) {
                    connection.commit();
                    return target.error();
                }
                String action = switch (command.flag()) {
                    case WIZARD, BUILDER, MUCKER, ZONE -> "flag.privileged";
                    case QUELL -> "flag.quell";
                    default -> "flag.ordinary";
                };
                if (!CapabilityGrants.canChangeFlag(connection, actor, target.id(), command.flag(),
                        command.clear(), action, authorization)) {
                    connection.commit();
                    return "Permission denied.";
                }
                if (command.flag() == FlagCommand.Flag.WIZARD && command.clear() && actor.equals(target.id())) {
                    throw new IllegalArgumentException("You cannot remove your own WIZARD flag.");
                }
                if (command.flag() == FlagCommand.Flag.WIZARD || command.flag() == FlagCommand.Flag.BUILDER
                        || command.flag() == FlagCommand.Flag.QUELL) {
                    try (PreparedStatement query = connection.prepareStatement(
                            "SELECT object_type FROM objects WHERE id=?")) {
                        query.setObject(1, target.id());
                        try (ResultSet rows = query.executeQuery()) {
                            if (!rows.next() || !(rows.getString(1).equals("PERSONA")
                                    || command.flag() == FlagCommand.Flag.WIZARD
                                        && rows.getString(1).equals("SCRIPT"))) {
                                throw new IllegalArgumentException(command.flag() == FlagCommand.Flag.WIZARD
                                        ? "That flag requires a persona or script."
                                        : "That flag requires a persona.");
                            }
                        }
                    }
                }
                String operation = command.clear() ? "array_remove(flags, ?::object_flag_enum)"
                        : "array_append(array_remove(flags, ?::object_flag_enum), ?::object_flag_enum)";
                CapabilityAudit.setActor(connection, actor);
                try (PreparedStatement update = connection.prepareStatement(
                        "UPDATE objects SET flags=" + operation + ", updated_at=clock_timestamp() WHERE id=?")) {
                    update.setString(1, command.flag().name());
                    int targetParameter = 2;
                    if (!command.clear()) {
                        update.setString(2, command.flag().name());
                        targetParameter = 3;
                    }
                    update.setObject(targetParameter, target.id());
                    if (update.executeUpdate() != 1) {
                        throw new SQLException("Flag target no longer exists");
                    }
                }
                connection.commit();
                return command.clear() ? "Flag reset." : "Flag set.";
            } catch (SQLException | RuntimeException e) {
                try {
                    connection.rollback();
                } catch (SQLException rollbackError) {
                    e.addSuppressed(rollbackError);
                }
                throw e;
            }
        }
    }

    private static void lockAuthorization(Connection connection) throws SQLException {
        Building.lockStructure(connection);
        try (PreparedStatement lock = connection.prepareStatement("SELECT pg_advisory_xact_lock(1414348114, 3)")) {
            lock.execute();
        }
    }

    ExecutionContext startScript(UUID invoker, UUID script, UUID trigger) throws SQLException {
        try (Connection connection = database.connect()) {
            connection.setAutoCommit(false);
            try {
                lockAuthorization(connection);
                ExecutionContext context = ExecutionContext.start(connection, invoker, script, trigger);
                connection.commit();
                return context;
            } catch (SQLException | RuntimeException e) {
                try {
                    connection.rollback();
                } catch (SQLException rollbackError) {
                    e.addSuppressed(rollbackError);
                }
                throw e;
            }
        }
    }

    record ScriptProperty(PropertyCommand.Type type, String value) { }
    record EnvironmentProperty(UUID source, ScriptProperty property) { }

    private WorldAuthorization scriptPropertyAuthorization(ExecutionContext context) {
        WorldAuthorization scoped = authorization.forScript(context.wizardAuthority());
        return new WorldAuthorization() {
            @Override
            public boolean allows(UUID actor, UUID target, String action) {
                return scoped.allows(actor, target, action);
            }

            @Override
            public boolean allowsProperty(Connection connection, UUID actor, UUID target, String path, String action)
                    throws SQLException {
                return scoped.allowsScriptProperty(connection, actor, context.frame().revision().script(),
                        context.process().invoker(), target, path, action);
            }
        };
    }

    enum AtomicPropertyOperation { INCREMENT, ARRAY_APPEND }

    static final class PropertySizeException extends IllegalArgumentException { }

    private ObjectInformation objectInformation(Connection connection, ExecutionContext context) {
        UUID origin = switch (context.frame().authorityMode()) {
            case SCRIPT_OWNER -> context.frame().revision().script();
            case EXIT_OWNER -> context.process().trigger();
            case INVOKER -> context.process().invoker();
        };
        return new ObjectInformation(connection, authorization.forScript(context.wizardAuthority()),
                context.frame().principal(), origin);
    }

    Optional<ScriptProperty> readScriptObjectInformation(ExecutionContext context, UUID target,
            ObjectInformation.Operation operation) throws SQLException {
        try (Connection connection = database.connect()) {
            configureScriptConnection(connection);
            try {
                lockAuthorization(connection);
                context.requireAuthority(connection);
                Optional<ScriptProperty> value = objectInformation(connection, context).read(target, operation);
                connection.commit();
                return value;
            } catch (SQLException | RuntimeException e) {
                try {
                    connection.rollback();
                } catch (SQLException rollbackError) {
                    e.addSuppressed(rollbackError);
                }
                throw e;
            }
        }
    }

    boolean scriptContextLocationVisible(ExecutionContext context) throws SQLException {
        UUID location = context.process().location();
        try (Connection connection = database.connect()) {
            configureScriptConnection(connection);
            try {
                lockAuthorization(connection);
                context.requireAuthority(connection);
                if (location == null) {
                    connection.commit();
                    return true;
                }
                boolean exists;
                try (PreparedStatement query = connection.prepareStatement(
                        "SELECT 1 FROM objects WHERE id=? AND object_type <> 'USER'")) {
                    query.setObject(1, location);
                    try (ResultSet rows = query.executeQuery()) {
                        exists = rows.next();
                    }
                }
                boolean visible = exists && objectInformation(connection, context)
                        .locationVisible(context.process().invoker(), location);
                connection.commit();
                return visible;
            } catch (SQLException | RuntimeException e) {
                try {
                    connection.rollback();
                } catch (SQLException rollbackError) {
                    e.addSuppressed(rollbackError);
                }
                throw e;
            }
        }
    }

    private void configureScriptConnection(Connection connection) throws SQLException {
        int wallMillis = scripting.wallSeconds() * 1000;
        connection.setNetworkTimeout(Runnable::run, Math.min(10000, wallMillis));
        connection.setAutoCommit(false);
        try (PreparedStatement limits = connection.prepareStatement("""
                SELECT set_config('statement_timeout', ?, true), set_config('lock_timeout', ?, true)
                """)) {
            limits.setString(1, Math.min(5000, wallMillis - 100) + "ms");
            limits.setString(2, Math.min(3000, wallMillis - 200) + "ms");
            limits.execute();
        }
    }

    void validateScriptAuthority(ExecutionContext context) throws SQLException {
        try (Connection connection = database.connect()) {
            configureScriptConnection(connection);
            try {
                lockAuthorization(connection);
                context.requireAuthority(connection);
                connection.commit();
            } catch (SQLException | RuntimeException e) {
                try {
                    connection.rollback();
                } catch (SQLException rollbackError) {
                    e.addSuppressed(rollbackError);
                }
                throw e;
            }
        }
    }

    Optional<ScriptProperty> readScriptProperty(ExecutionContext context, UUID target, String path)
            throws SQLException {
        return scriptProperty(context, target, path, false);
    }

    Optional<ScriptProperty> inspectScriptProperty(ExecutionContext context, UUID target, String path)
            throws SQLException {
        return scriptProperty(context, target, path, true);
    }

    private Optional<ScriptProperty> scriptProperty(ExecutionContext context, UUID target, String path,
            boolean metadataOnly) throws SQLException {
        String normalized = PropertyCommand.path(path);
        try (Connection connection = database.connect()) {
            configureScriptConnection(connection);
            try {
                lockAuthorization(connection);
                UUID principal = context.frame().principal();
                context.requireAuthority(connection);
                try (PreparedStatement query = connection.prepareStatement(
                        "SELECT 1 FROM objects WHERE id=? AND object_type <> 'USER'")) {
                    query.setObject(1, target);
                    try (ResultSet rows = query.executeQuery()) {
                        if (!rows.next()) {
                            throw new ScriptPermissionException("Property access denied.");
                        }
                    }
                }
                if (!scriptPropertyAuthorization(context).allowsProperty(
                        connection, principal, target, normalized, "read_property")) {
                    throw new ScriptPermissionException("Property access denied.");
                }
                Optional<ScriptProperty> property = fetchScriptProperty(connection, target, normalized, metadataOnly);
                connection.commit();
                return property;
            } catch (SQLException | RuntimeException e) {
                try {
                    connection.rollback();
                } catch (SQLException rollbackError) {
                    e.addSuppressed(rollbackError);
                }
                throw e;
            }
        }
    }

    private static Optional<ScriptProperty> fetchScriptProperty(Connection connection, UUID target, String path,
            boolean metadataOnly) throws SQLException {
        String valueExpression = metadataOnly ? "''" : """
                  CASE prop_type
                    WHEN 'STRING' THEN prop_text
                    WHEN 'INTEGER' THEN prop_integer::text
                    WHEN 'FLOAT' THEN prop_float::text
                    WHEN 'BOOLEAN' THEN prop_boolean::text
                    WHEN 'REFERENCE' THEN prop_reference_id::text
                    ELSE prop_json::text
                  END
                """;
        try (PreparedStatement query = connection.prepareStatement("""
                SELECT prop_type::text, %s
                FROM object_properties WHERE object_id=? AND lower(prop_path)=lower(?)
                """.formatted(valueExpression))) {
            query.setObject(1, target);
            query.setString(2, path);
            try (ResultSet rows = query.executeQuery()) {
                return rows.next()
                        ? Optional.of(new ScriptProperty(PropertyCommand.Type.valueOf(rows.getString(1)),
                                rows.getString(2))) : Optional.empty();
            }
        }
    }

    Optional<EnvironmentProperty> readScriptEnvironmentProperty(ExecutionContext context, UUID target, String path)
            throws SQLException {
        String normalized = PropertyCommand.path(path);
        try (Connection connection = database.connect()) {
            configureScriptConnection(connection);
            try {
                lockAuthorization(connection);
                UUID principal = context.frame().principal();
                context.requireAuthority(connection);
                Set<UUID> visited = new HashSet<>();
                UUID current = target;
                boolean start = true;
                try (PreparedStatement object = connection.prepareStatement(
                        "SELECT object_type::text, location_id FROM objects WHERE id=? AND object_type <> 'USER'")) {
                    while (current != null) {
                        if (!visited.add(current) || visited.size() > 256) {
                            throw new IllegalStateException("Environment traversal limit or cycle.");
                        }
                        object.setObject(1, current);
                        String type;
                        UUID parent;
                        try (ResultSet rows = object.executeQuery()) {
                            if (!rows.next()) {
                                if (start) throw new ScriptPermissionException("Property access denied.");
                                throw new SQLException("Environment object is unavailable.");
                            }
                            type = rows.getString(1);
                            parent = rows.getObject(2, UUID.class);
                        }
                        if ((start || type.equals("ROOM"))
                                && scriptPropertyAuthorization(context).allowsProperty(
                                        connection, principal, current, normalized, "read_property")) {
                            Optional<ScriptProperty> property = fetchScriptProperty(connection, current, normalized, false);
                            if (property.isPresent()) {
                                connection.commit();
                                return Optional.of(new EnvironmentProperty(current, property.get()));
                            }
                        }
                        current = parent;
                        start = false;
                    }
                }
                connection.commit();
                return Optional.empty();
            } catch (SQLException | RuntimeException e) {
                try {
                    connection.rollback();
                } catch (SQLException rollbackError) {
                    e.addSuppressed(rollbackError);
                }
                throw e;
            }
        }
    }

    boolean canWriteScriptProperty(ExecutionContext context, UUID target, String path) throws SQLException {
        String normalized = PropertyCommand.path(path);
        try (Connection connection = database.connect()) {
            configureScriptConnection(connection);
            try {
                lockAuthorization(connection);
                UUID principal = context.frame().principal();
                context.requireAuthority(connection);
                try (PreparedStatement query = connection.prepareStatement(
                        "SELECT 1 FROM objects WHERE id=? AND object_type <> 'USER'")) {
                    query.setObject(1, target);
                    try (ResultSet rows = query.executeQuery()) {
                        if (!rows.next()) throw new ScriptPermissionException("Property access denied.");
                    }
                }
                boolean allowed = scriptPropertyAuthorization(context).allowsProperty(
                        connection, principal, target, normalized, "set_property");
                connection.commit();
                return allowed;
            } catch (SQLException | RuntimeException e) {
                try {
                    connection.rollback();
                } catch (SQLException rollbackError) {
                    e.addSuppressed(rollbackError);
                }
                throw e;
            }
        }
    }

    void mutateScriptProperty(ExecutionContext context, UUID target, String path,
            PropertyCommand.Operation operation, PropertyCommand.Type type, String value) throws SQLException {
        String normalized = PropertyCommand.path(path);
        PropertyCommand command = new PropertyCommand("", normalized, operation, type, value);
        try (Connection connection = database.connect()) {
            configureScriptConnection(connection);
            try {
                lockAuthorization(connection);
                UUID principal = context.frame().principal();
                context.requireAuthority(connection);
                try (PreparedStatement query = connection.prepareStatement(
                        "SELECT 1 FROM objects WHERE id=? AND object_type <> 'USER'")) {
                    query.setObject(1, target);
                    try (ResultSet rows = query.executeQuery()) {
                        if (!rows.next()) throw new ScriptPermissionException("Property access denied.");
                    }
                }
                String result = PropertyOperations.applyToTarget(connection, principal, target, command,
                        scriptPropertyAuthorization(context));
                if (result.equals("Permission denied.") || result.equals("I don't see that here.")) {
                    throw new ScriptPermissionException("Property access denied.");
                }
                connection.commit();
            } catch (SQLException | RuntimeException e) {
                try {
                    connection.rollback();
                } catch (SQLException rollbackError) {
                    e.addSuppressed(rollbackError);
                }
                throw e;
            }
        }
    }

    ScriptProperty updateScriptProperty(ExecutionContext context, UUID target, String path,
            AtomicPropertyOperation operation, PropertyCommand.Type inputType, String input) throws SQLException {
        String normalized = PropertyCommand.path(path);
        try (Connection connection = database.connect()) {
            configureScriptConnection(connection);
            try {
                lockAuthorization(connection);
                UUID principal = context.frame().principal();
                context.requireAuthority(connection);
                try (PreparedStatement lock = connection.prepareStatement(
                        "SELECT id FROM objects WHERE id=? AND object_type <> 'USER' FOR UPDATE")) {
                    lock.setObject(1, target);
                    try (ResultSet rows = lock.executeQuery()) {
                        if (!rows.next()) throw new ScriptPermissionException("Property access denied.");
                    }
                }
                WorldAuthorization scriptAuthorization = scriptPropertyAuthorization(context);
                if (!scriptAuthorization.allowsProperty(connection, principal, target, normalized, "read_property")
                        || !scriptAuthorization.allowsProperty(connection, principal, target, normalized, "set_property")) {
                    throw new ScriptPermissionException("Property access denied.");
                }
                PropertyCommand.Type currentType = null;
                long integer = 0;
                double floating = 0;
                try (PreparedStatement query = connection.prepareStatement("""
                        SELECT prop_type::text, prop_integer, prop_float FROM object_properties
                        WHERE object_id=? AND lower(prop_path)=lower(?)
                        """)) {
                    query.setObject(1, target);
                    query.setString(2, normalized);
                    try (ResultSet rows = query.executeQuery()) {
                        if (rows.next()) {
                            currentType = PropertyCommand.Type.valueOf(rows.getString(1));
                            integer = rows.getLong(2);
                            floating = rows.getDouble(3);
                        }
                    }
                }
                ScriptProperty value;
                ScriptProperty result;
                if (operation == AtomicPropertyOperation.INCREMENT) {
                    if (inputType != PropertyCommand.Type.INTEGER && inputType != PropertyCommand.Type.FLOAT) {
                        throw new IllegalArgumentException("Expected a numeric delta.");
                    }
                    boolean missing = currentType == null;
                    if (currentType == null) currentType = inputType;
                    if (currentType == PropertyCommand.Type.INTEGER && inputType == PropertyCommand.Type.INTEGER) {
                        try {
                            integer = Math.addExact(integer, Long.parseLong(input));
                        } catch (ArithmeticException e) {
                            throw new IllegalArgumentException("Integer increment overflow.", e);
                        }
                        value = new ScriptProperty(currentType, Long.toString(integer));
                    } else if (currentType == PropertyCommand.Type.FLOAT) {
                        double delta = Double.parseDouble(input);
                        double sum = missing ? delta : floating + delta;
                        if (!Double.isFinite(delta) || !Double.isFinite(sum)) {
                            throw new IllegalArgumentException("Expected a finite increment result.");
                        }
                        value = new ScriptProperty(currentType, Double.toString(sum));
                    } else {
                        throw new IllegalArgumentException("Incompatible property type or delta.");
                    }
                    result = value;
                } else {
                    if (inputType != PropertyCommand.Type.ARRAY
                            || (currentType != null && currentType != PropertyCommand.Type.ARRAY)) {
                        throw new IllegalArgumentException("Expected an array property and array input.");
                    }
                    try (PreparedStatement query = connection.prepareStatement("""
                            WITH combined AS (
                              SELECT COALESCE((SELECT prop_json FROM object_properties
                                  WHERE object_id=? AND lower(prop_path)=lower(?)), '[]'::jsonb)
                                  || CAST(? AS jsonb) AS value
                            )
                            SELECT octet_length(value::text), jsonb_array_length(value), value::text FROM combined
                            """)) {
                        query.setObject(1, target);
                        query.setString(2, normalized);
                        query.setString(3, input);
                        try (ResultSet rows = query.executeQuery()) {
                            rows.next();
                            if (rows.getLong(1) > 8 * 1024 * 1024) throw new PropertySizeException();
                            result = new ScriptProperty(PropertyCommand.Type.INTEGER, Long.toString(rows.getLong(2)));
                            value = new ScriptProperty(PropertyCommand.Type.ARRAY, rows.getString(3));
                        }
                    }
                }
                PropertyCommand command = new PropertyCommand("", normalized, PropertyCommand.Operation.SET,
                        value.type(), value.value());
                String outcome = PropertyOperations.applyToTarget(connection, principal, target, command,
                        scriptAuthorization);
                if (!outcome.equals("Property set.")) throw new ScriptPermissionException("Property access denied.");
                connection.commit();
                return result;
            } catch (SQLException | RuntimeException e) {
                try {
                    connection.rollback();
                } catch (SQLException rollbackError) {
                    e.addSuppressed(rollbackError);
                }
                throw e;
            }
        }
    }

    int transferScriptProperties(ExecutionContext context, UUID source, UUID destination, String sourcePath,
            String destinationPath, boolean pattern, boolean move) throws SQLException {
        try (Connection connection = database.connect()) {
            configureScriptConnection(connection);
            try {
                lockAuthorization(connection);
                UUID principal = context.frame().principal();
                context.requireAuthority(connection);
                try (PreparedStatement lock = connection.prepareStatement("""
                        SELECT id FROM objects WHERE id IN (?, ?) AND object_type <> 'USER'
                        ORDER BY id FOR UPDATE
                        """)) {
                    lock.setObject(1, source);
                    lock.setObject(2, destination);
                    try (ResultSet rows = lock.executeQuery()) {
                        int count = 0;
                        while (rows.next()) count++;
                        if (count != (source.equals(destination) ? 1 : 2)) {
                            throw new ScriptPermissionException("Property access denied.");
                        }
                    }
                }
                int count = PropertyTransfers.transfer(connection, principal, source, destination,
                        sourcePath, destinationPath, pattern, move, scriptPropertyAuthorization(context));
                connection.commit();
                return count;
            } catch (SQLException | RuntimeException e) {
                try {
                    connection.rollback();
                } catch (SQLException rollbackError) {
                    e.addSuppressed(rollbackError);
                }
                throw e;
            }
        }
    }

    String scriptPronoun(ExecutionContext context, UUID target, boolean substitution, String input) throws SQLException {
        try (Connection connection = database.connect()) {
            configureScriptConnection(connection);
            try {
                lockAuthorization(connection);
                context.requireAuthority(connection);
                if (substitution && PronounService.usesObjectName(input)
                        && !objectInformation(connection, context).canIdentity(target)) {
                    throw new ScriptPermissionException("Pronoun access denied.");
                }
                String result = PronounService.resolve(connection, target, substitution, input);
                connection.commit();
                return result;
            } catch (SQLException | RuntimeException e) {
                try {
                    connection.rollback();
                } catch (SQLException rollbackError) {
                    e.addSuppressed(rollbackError);
                }
                throw e;
            }
        }
    }

    PropertyDirectories.Result queryScriptPropertyDirectory(ExecutionContext context, UUID target,
            PropertyDirectories.Operation operation, String path, String pattern) throws SQLException {
        try (Connection connection = database.connect()) {
            configureScriptConnection(connection);
            try {
                lockAuthorization(connection);
                UUID principal = context.frame().principal();
                context.requireAuthority(connection);
                try (PreparedStatement query = connection.prepareStatement(
                        "SELECT 1 FROM objects WHERE id=? AND object_type <> 'USER'")) {
                    query.setObject(1, target);
                    try (ResultSet rows = query.executeQuery()) {
                        if (!rows.next()) throw new ScriptPermissionException("Property access denied.");
                    }
                }
                PropertyDirectories.Result result = PropertyDirectories.query(
                        connection, principal, target, operation, path, pattern, scriptPropertyAuthorization(context));
                connection.commit();
                return result;
            } catch (SQLException | RuntimeException e) {
                try {
                    connection.rollback();
                } catch (SQLException rollbackError) {
                    e.addSuppressed(rollbackError);
                }
                throw e;
            }
        }
    }

    Optional<String> readLuaLibrary(ExecutionContext context, UUID library) throws SQLException {
        try (Connection connection = database.connect()) {
            configureScriptConnection(connection);
            try {
                lockAuthorization(connection);
                UUID principal = context.frame().principal();
                context.requireAuthority(connection);
                if (!context.libraryEligible(connection, library)) {
                    connection.commit();
                    return Optional.empty();
                }
                Optional<String> source;
                boolean sameOwner;
                try (PreparedStatement query = connection.prepareStatement("""
                        SELECT r.source_code, o.owner_id=? AS same_owner FROM scripts s
                        JOIN objects o ON o.id=s.object_id
                        JOIN script_revisions r ON r.script_id=s.object_id
                          AND r.revision_id=s.published_revision_id
                        WHERE s.object_id=? AND s.is_enabled AND r.language='LUA'
                          AND (o.owner_id=? OR EXISTS (
                            SELECT 1 FROM object_capability_policies p
                            WHERE p.object_id=s.object_id AND p.capability='script.approved_library'
                              AND p.principal_id IS NULL))
                        """)) {
                    query.setObject(1, principal);
                    query.setObject(2, library);
                    query.setObject(3, principal);
                    try (ResultSet rows = query.executeQuery()) {
                        source = rows.next() ? Optional.of(rows.getString(1)) : Optional.empty();
                        sameOwner = source.isPresent() && rows.getBoolean(2);
                    }

                }
                if (source.isPresent() && !sameOwner
                        && !authorization.hasCapability(connection, principal, "script.approved_library", library)) {
                    source = Optional.empty();
                }
                if (source.isPresent()) context.addLibrary(library);
                connection.commit();
                return source;
            } catch (SQLException | RuntimeException e) {
                try {
                    connection.rollback();
                } catch (SQLException rollbackError) {
                    e.addSuppressed(rollbackError);
                }
                throw e;
            }
        }
    }

    ObjectExamination.Target matchScriptObject(ExecutionContext context, boolean library, String name, UUID origin)
            throws SQLException {
        return matchScriptObject(context, library, name, origin, Set.of(World.ObjectType.values()));
    }

    ObjectExamination.Target matchScriptObject(ExecutionContext context, boolean library, String name, UUID origin,
            Set<World.ObjectType> types) throws SQLException {
        try (Connection connection = database.connect()) {
            configureScriptConnection(connection);
            try {
                lockAuthorization(connection);
                context.requireAuthority(connection);
                UUID subject = origin == null ? context.process().invoker() : origin;
                if ((origin != null || (!library && name.startsWith("$")))
                        && !authorization.forScript(context.wizardAuthority()).allowsBaseProperty(
                                connection, context.frame().principal(),
                                subject, "/_reg", "read_property")) {
                    throw new ScriptPermissionException("Match origin access denied.");
                }
                ObjectExamination.Target result = library
                        ? RegistrationLookup.library(connection, context.frame().revision().script(),
                                context.frame().revision().owner(), name)
                        : ObjectExamination.resolve(connection, subject, context.frame().principal(), name, types,
                                context.wizardAuthority());
                connection.commit();
                return result;
            } catch (SQLException | RuntimeException e) {
                try {
                    connection.rollback();
                } catch (SQLException rollbackError) {
                    e.addSuppressed(rollbackError);
                }
                throw e;
            }
        }
    }

    @Override
    public String build(UUID actor, String command, String argument) throws SQLException {
        try (Connection connection = database.connect()) {
            connection.setAutoCommit(false);
            try {
                lockAuthorization(connection);
                requirePersona(connection, actor, false);
                String result = Building.apply(connection, actor, command, argument, authorization);
                connection.commit();
                return result;
            } catch (SQLException | RuntimeException e) {
                try {
                    connection.rollback();
                } catch (SQLException rollbackError) {
                    e.addSuppressed(rollbackError);
                }
                throw e;
            }
        }
    }

    @Override
    public List<String> scriptCommand(UUID actor, String option, String target, String argument) throws SQLException {
        try (Connection connection = database.connect()) {
            connection.setAutoCommit(false);
            try {
                lockAuthorization(connection);
                requirePersona(connection, actor, false);
                List<String> result = ScriptCommands.command(connection, actor, option, target, argument,
                        authorization, lua);
                connection.commit();
                return result;
            } catch (SQLException | RuntimeException e) {
                try {
                    connection.rollback();
                } catch (SQLException rollbackError) {
                    e.addSuppressed(rollbackError);
                }
                throw e;
            }
        }
    }

    @Override
    public ScriptDraft openScript(UUID actor, String target) throws SQLException {
        try (Connection connection = database.connect()) {
            connection.setAutoCommit(false);
            try {
                lockAuthorization(connection);
                requirePersona(connection, actor, false);
                ScriptDraft draft = ScriptCommands.open(connection, actor, target, authorization);
                connection.commit();
                return draft;
            } catch (SQLException | RuntimeException e) {
                try {
                    connection.rollback();
                } catch (SQLException rollbackError) {
                    e.addSuppressed(rollbackError);
                }
                throw e;
            }
        }
    }

    @Override
    public void saveScript(UUID actor, UUID script, ScriptLanguage language, String source) throws SQLException {
        try (Connection connection = database.connect()) {
            connection.setAutoCommit(false);
            try {
                lockAuthorization(connection);
                requirePersona(connection, actor, false);
                ScriptCommands.save(connection, actor, script, language, source, authorization);
                connection.commit();
            } catch (SQLException | RuntimeException e) {
                try {
                    connection.rollback();
                } catch (SQLException rollbackError) {
                    e.addSuppressed(rollbackError);
                }
                throw e;
            }
        }
    }

    @Override
    public List<String> capabilityCommand(UUID actor, String option, String principal, String argument)
            throws SQLException {
        try (Connection connection = database.connect()) {
            connection.setAutoCommit(false);
            try {
                try (PreparedStatement lock = connection.prepareStatement("SELECT pg_advisory_xact_lock(1414348114, 3)")) {
                    lock.execute();
                }

                requirePersona(connection, actor, false);
                CapabilityAudit.setActor(connection, actor);
                List<String> result = CapabilityGrants.command(connection, actor, option, principal, argument, authorization);
                connection.commit();
                return result;
            } catch (SQLException | RuntimeException e) {
                try {
                    connection.rollback();
                } catch (SQLException rollbackError) {
                    e.addSuppressed(rollbackError);
                }
                throw e;
            }
        }
    }

    @Override
    public List<String> registrationCommand(UUID actor, String argument) throws SQLException {
        try (Connection connection = database.connect()) {
            connection.setAutoCommit(false);
            try {
                lockAuthorization(connection);
                requirePersona(connection, actor, false);
                List<String> result = RegistrationCommand.apply(connection, actor, argument, authorization);
                connection.commit();
                return result;
            } catch (SQLException | RuntimeException e) {
                try {
                    connection.rollback();
                } catch (SQLException rollbackError) {
                    e.addSuppressed(rollbackError);
                }
                throw e;
            }
        }
    }

    @Override
    public boolean isAddressBlocked(InetAddress address) throws SQLException {
        return login.blocked(address);
    }

    @Override
    public Optional<UUID> authenticate(String name, String password, InetAddress address) throws SQLException {
        return login.authenticate(name, password, address);
    }

    @Override
    public boolean isWizard(UUID persona) throws SQLException {
        try (Connection connection = database.connect();
                PreparedStatement query = connection.prepareStatement("""
                        SELECT EXISTS (
                          SELECT 1 FROM objects o JOIN personas p ON p.object_id=o.id
                          JOIN users u ON u.object_id=o.owner_id
                          WHERE o.id=? AND p.is_active AND u.is_active
                            AND 'WIZARD'::object_flag_enum=ANY(o.flags))
                        """)) {
            query.setObject(1, persona);
            try (ResultSet rows = query.executeQuery()) {
                if (!rows.next()) throw new SQLException("Unable to check wizard status");
                return rows.getBoolean(1);
            }
        }
    }

    Optional<UUID> findPersona(String name) throws SQLException {
        try (Connection connection = database.connect();
                PreparedStatement statement = connection.prepareStatement("""
                        SELECT o.id FROM objects o
                        JOIN personas p ON p.object_id = o.id AND p.is_active
                        JOIN users u ON u.object_id = o.owner_id AND u.is_active
                        JOIN rooms r ON r.object_id = o.location_id
                        WHERE o.object_type = 'PERSONA' AND lower(o.name) = lower(?)
                        LIMIT 2
                        """)) {
            statement.setString(1, name);
            try (ResultSet result = statement.executeQuery()) {
                if (!result.next()) {
                    return Optional.empty();
                }
                UUID actor = result.getObject(1, UUID.class);
                return result.next() ? Optional.empty() : Optional.of(actor);
            }
        }
    }

    static void requirePersona(Connection connection, UUID actor, boolean lock) throws SQLException {
        if (lock) {
            // Lock first, then validate the location using a fresh snapshot after any concurrent move.
            try (PreparedStatement statement = connection.prepareStatement(
                    "SELECT id FROM objects WHERE id = ? FOR UPDATE")) {
                statement.setObject(1, actor);
                try (ResultSet result = statement.executeQuery()) {
                    if (!result.next()) {
                        throw new SQLException("Persona is inactive, missing, or not in a room");
                    }
                }
            }
        }
        String sql = """
            SELECT o.id FROM objects o
            JOIN personas p ON p.object_id = o.id AND p.is_active
            JOIN users u ON u.object_id = o.owner_id AND u.is_active
            JOIN objects room ON room.id = o.location_id AND room.object_type = 'ROOM'
            WHERE o.id = ? AND o.object_type = 'PERSONA'
            """;
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setObject(1, actor);
            try (ResultSet result = statement.executeQuery()) {
                if (!result.next()) {
                    throw new SQLException("Persona is inactive, missing, or not in a room");
                }
            }
        }
    }

    @Override
    public RoomAudience roomAudience(UUID actor) throws SQLException {
        try (Connection connection = database.connect()) {
            return roomAudience(connection, actor);
        }
    }

    private RoomAudience roomAudience(Connection connection, UUID actor) throws SQLException {
        try (PreparedStatement query = connection.prepareStatement("""
                        SELECT speaker.name, room.object_id, recipient.id
                        FROM objects speaker
                        JOIN personas sp ON sp.object_id=speaker.id AND sp.is_active
                        JOIN users su ON su.object_id=speaker.owner_id AND su.is_active
                        JOIN rooms room ON room.object_id=speaker.location_id
                        JOIN objects recipient ON recipient.location_id=room.object_id
                        JOIN personas rp ON rp.object_id=recipient.id AND rp.is_active
                        JOIN users ru ON ru.object_id=recipient.owner_id AND ru.is_active
                        WHERE speaker.id=?
                        ORDER BY recipient.id
                        """)) {
            query.setObject(1, actor);
            try (ResultSet rows = query.executeQuery()) {
                if (!rows.next()) {
                    throw new SQLException("Persona is inactive, missing, or not in a room");
                }
                String name = rows.getString(1);
                UUID room = rows.getObject(2, UUID.class);
                if (!authorization.allows(actor, room, "send_room_message")) {
                    throw new IllegalArgumentException("Permission denied.");
                }
                List<UUID> recipients = new ArrayList<>();
                do {
                    UUID recipient = rows.getObject(3, UUID.class);
                    if (authorization.allows(actor, recipient, "receive_room_message")) {
                        recipients.add(recipient);
                    }
                } while (rows.next());
                if (!recipients.contains(actor)) {
                    throw new IllegalArgumentException("Permission denied.");
                }
                return new RoomAudience(room, name, List.copyOf(recipients));
            }
        }
    }

    @Override
    public HomeMove goHome(UUID actor) throws SQLException {
        try (Connection connection = database.connect()) {
            connection.setAutoCommit(false);
            try {
                lockAuthorization(connection);
                requirePersona(connection, actor, true);
                UUID home;
                try (PreparedStatement query = connection.prepareStatement("""
                        SELECT r.object_id FROM personas p
                        JOIN rooms r ON r.object_id=p.home_id WHERE p.object_id=?
                        """)) {
                    query.setObject(1, actor);
                    try (ResultSet rows = query.executeQuery()) {
                        if (!rows.next()) throw new IllegalArgumentException("Your home is not a room.");
                        home = rows.getObject(1, UUID.class);
                    }
                }
                if (!authorization.allows(actor, home, "move")) {
                    throw new IllegalArgumentException("Permission denied.");
                }
                RoomAudience departure = roomAudience(connection, actor);
                try (PreparedStatement update = connection.prepareStatement(
                        "UPDATE objects SET location_id=? WHERE id=?")) {
                    update.setObject(1, home);
                    update.setObject(2, actor);
                    if (update.executeUpdate() != 1) throw new SQLException("Persona no longer exists");
                }
                RoomAudience arrival = roomAudience(connection, actor);
                connection.commit();
                return new HomeMove(departure, arrival);
            } catch (SQLException | RuntimeException e) {
                try {
                    connection.rollback();
                } catch (SQLException rollbackError) {
                    e.addSuppressed(rollbackError);
                }
                throw e;
            }
        }
    }

    @Override
    public void authorizeNotification(UUID actor, UUID target) throws SQLException {
        try (Connection connection = database.connect()) {
            requirePersona(connection, actor, false);
            requirePersona(connection, target, false);
            if (!authorization.allows(actor, target, "notify")
                    || !authorization.allows(actor, target, "receive_notification")) {
                throw new IllegalArgumentException("Permission denied.");
            }
        }
    }

    @Override
    public Room look(UUID actor) throws SQLException {
        try (Connection connection = database.connect()) {
            requirePersona(connection, actor, false);
            UUID roomId;
            String name;
            String persona;
            try (PreparedStatement statement = connection.prepareStatement("""
                    SELECT room.id, room.name, player.name
                    FROM objects player
                    JOIN objects room ON room.id = player.location_id AND room.object_type = 'ROOM'
                    WHERE player.id = ?
                    """)) {
                statement.setObject(1, actor);
                try (ResultSet result = statement.executeQuery()) {
                    if (!result.next()) {
                        throw new SQLException("Persona is not in a room");
                    }
                    roomId = result.getObject(1, UUID.class);
                    name = result.getString(2);
                    persona = result.getString(3);
                }
            }
            Optional<String> description = new ObjectMethods(connection, authorization).describe(actor, roomId);
            List<String> exits = new ArrayList<>();
            try (PreparedStatement exitQuery = connection.prepareStatement("""
                    SELECT name FROM objects WHERE location_id = ? AND object_type = 'EXIT'
                    ORDER BY location_order DESC, id
                    """)) {
                exitQuery.setObject(1, roomId);
                try (ResultSet rows = exitQuery.executeQuery()) {
                    while (rows.next()) exits.add(rows.getString(1));
                }
            }
            return new Room(persona, name, description.orElse(null), List.copyOf(exits));
        }
    }

    @Override
    public MoveOutcome move(UUID actor, String name) throws SQLException {
        return move(actor, name, false);
    }

    @Override
    public MoveOutcome move(UUID actor, String name, boolean requireBuiltinOverride) throws SQLException {
        return move(actor, name, requireBuiltinOverride, null);
    }

    @Override
    public MoveOutcome move(UUID actor, String name, boolean requireBuiltinOverride, CommandInput input)
            throws SQLException {
        return move(actor, name, requireBuiltinOverride, input, null);
    }

    @Override
    public MoveOutcome move(UUID actor, String name, boolean requireBuiltinOverride, CommandInput input,
            ScriptInteraction interaction) throws SQLException {
        ExecutionContext execution;
        try (Connection connection = database.connect()) {
            connection.setAutoCommit(false);
            try {
                Building.lockStructure(connection);
                lockAuthorization(connection);
                requirePersona(connection, actor, true);
                List<ExitCandidate> candidates = new ArrayList<>();
                try (PreparedStatement statement = connection.prepareStatement("""
                        WITH RECURSIVE room_chain(room_id, distance, path, global_room_id) AS (
                            SELECT player.location_id, 0, ARRAY[player.location_id], settings.global_room_id
                            FROM objects player CROSS JOIN world_settings settings
                            WHERE player.id = ? AND player.location_id IS NOT NULL
                            UNION ALL
                            SELECT parent.id, chain.distance + 1, chain.path || parent.id, chain.global_room_id
                            FROM room_chain chain
                            JOIN objects current_room ON current_room.id = chain.room_id
                                AND current_room.object_type = 'ROOM'
                            JOIN objects parent ON parent.id = current_room.location_id
                                AND parent.object_type = 'ROOM'
                            WHERE chain.room_id <> chain.global_room_id
                                AND NOT parent.id = ANY(chain.path)
                        )
                        SELECT e.id, chain.room_id, chain.distance, char_length(trim(alias.name)),
                               EXISTS (
                                 SELECT 1 FROM exit_links link JOIN objects destination ON destination.id=link.destination_id
                                 WHERE link.exit_id=e.id AND destination.object_type='SCRIPT')
                        FROM room_chain chain
                        JOIN objects e ON e.location_id = chain.room_id AND e.object_type = 'EXIT'
                        CROSS JOIN LATERAL unnest(string_to_array(e.name, ';')) AS alias(name)
                        WHERE char_length(trim(alias.name)) > 0
                          AND lower(left(?, char_length(trim(alias.name)))) = lower(trim(alias.name))
                          AND (char_length(?) = char_length(trim(alias.name))
                               OR substring(? FROM char_length(trim(alias.name)) + 1 FOR 1) = ' ')
                        ORDER BY chain.distance, e.id
                        """)) {
                    statement.setObject(1, actor);
                    statement.setString(2, name);
                    statement.setString(3, name);
                    statement.setString(4, name);
                    try (ResultSet rows = statement.executeQuery()) {
                        while (rows.next()) {
                            candidates.add(new ExitCandidate(rows.getObject(1, UUID.class),
                                    rows.getObject(2, UUID.class), rows.getInt(3), rows.getInt(4),
                                    rows.getBoolean(5)));
                        }
                    }
                }
                Map<UUID, ExitMatch> matchingExits = new HashMap<>();
                int inputLength = name.codePointCount(0, name.length());
                for (ExitCandidate candidate : candidates) {
                    if (candidate.length() < inputLength && !candidate.scriptLinked()
                            && !authorization.hasCapability(connection, actor, "exit.accept_arguments",
                                    candidate.exit())) {
                        continue;
                    }
                    if (requireBuiltinOverride && !authorization.hasCapability(connection, candidate.exit(),
                            "exit.override_builtin", null)) {
                        continue;
                    }
                    ExitMatch match = new ExitMatch(candidate.exit(), candidate.distance(), candidate.length(),
                            authorization.hasCapability(connection, candidate.exit(), "exit.dispatch_priority", null),
                            authorization.hasCapability(connection, candidate.room(),
                                    "room.randomize_exit_ambiguity", null));
                    matchingExits.merge(candidate.exit(), match,
                            (first, second) -> first.length() >= second.length() ? first : second);
                }
                List<ExitMatch> matches = List.copyOf(matchingExits.values());
                if (matches.isEmpty()) {
                    connection.rollback();
                    return new MoveOutcome(MoveResult.NOT_FOUND);
                }
                boolean priority = matches.stream().anyMatch(ExitMatch::priority);
                int longest = matches.stream()
                        .filter(match -> match.priority() == priority)
                        .mapToInt(ExitMatch::length)
                        .max()
                        .orElseThrow();
                int distance = matches.stream()
                        .filter(match -> match.priority() == priority && match.length() == longest)
                        .mapToInt(ExitMatch::distance)
                        .min()
                        .orElseThrow();
                List<ExitMatch> nearest = matches.stream()
                        .filter(match -> match.priority() == priority && match.length() == longest
                                && match.distance() == distance)
                        .toList();
                if (nearest.size() > 1 && !nearest.getFirst().randomizeAmbiguity()) {
                    connection.rollback();
                    return new MoveOutcome(MoveResult.AMBIGUOUS);
                }
                ExitMatch selected = nearest.get(ThreadLocalRandom.current().nextInt(nearest.size()));
                UUID exitId = selected.exit();
                UUID target;
                String type;
                boolean scriptReady;
                try (PreparedStatement statement = connection.prepareStatement("""
                        SELECT CASE WHEN link.destination_kind = 'HOME' THEN p.home_id
                                    ELSE link.destination_id END,
                               destination.object_type::text,
                               COALESCE(s.is_enabled AND revision.revision_id IS NOT NULL, false)
                        FROM exit_links link JOIN personas p ON p.object_id = ?
                        LEFT JOIN objects destination ON destination.id =
                          CASE WHEN link.destination_kind = 'HOME' THEN p.home_id ELSE link.destination_id END
                        LEFT JOIN scripts s ON s.object_id = destination.id
                        LEFT JOIN script_revisions revision ON revision.script_id = s.object_id
                          AND revision.revision_id = s.published_revision_id
                        WHERE link.exit_id = ? ORDER BY link.link_order
                        """)) {
                    statement.setObject(1, actor);
                    statement.setObject(2, exitId);
                    try (ResultSet rows = statement.executeQuery()) {
                        if (!rows.next()) {
                            connection.rollback();
                            return new MoveOutcome(MoveResult.UNAVAILABLE);
                        }
                        target = rows.getObject(1, UUID.class);
                        type = rows.getString(2);
                        scriptReady = rows.getBoolean(3);
                        if (rows.next()) {
                            connection.rollback();
                            return new MoveOutcome(MoveResult.UNAVAILABLE);
                        }
                    }
                }
                if (!authorization.allows(actor, exitId, "move")) {
                    connection.rollback();
                    return new MoveOutcome(MoveResult.DENIED);
                }
                if ("SCRIPT".equals(type)) {
                    lockAuthorization(connection);
                    if (!authorization.allows(connection, actor, target, "invoke_script")) {
                        connection.rollback();
                        return new MoveOutcome(MoveResult.DENIED);
                    }
                    if (!scriptReady) {
                        connection.rollback();
                        return new MoveOutcome(MoveResult.UNAVAILABLE);
                    }
                    try {
                        int end = name.offsetByCodePoints(0, selected.length());
                        String matchedName = name.substring(0, end);
                        String arguments = end == name.length() ? "" : name.substring(end + 1);
                        if (input != null && (input.line().stripLeading().startsWith(":")
                                || input.line().stripLeading().startsWith("\""))) {
                            matchedName = null;
                        }
                        execution = ExecutionContext.start(connection, actor, target, exitId,
                                input == null ? null : new ExecutionContext.Command(input, matchedName, arguments), true);
                    } catch (ScriptPermissionException e) {
                        connection.rollback();
                        return new MoveOutcome(MoveResult.AUTHORITY_UNAVAILABLE, "", e.getMessage()
                                + " Contact an authorized administrator.");
                    }
                    connection.commit();
                } else {
                    try (PreparedStatement update = connection.prepareStatement("""
                            UPDATE objects SET location_id = ?
                            WHERE id = ? AND EXISTS (SELECT 1 FROM rooms WHERE object_id = ?)
                            """)) {
                        update.setObject(1, target);
                        update.setObject(2, actor);
                        update.setObject(3, target);
                        if (update.executeUpdate() != 1) {
                            connection.rollback();
                            return new MoveOutcome(MoveResult.UNAVAILABLE);
                        }
                    }
                    connection.commit();
                    return new MoveOutcome(MoveResult.MOVED);
                }
            } catch (SQLException | RuntimeException e) {
                try {
                    connection.rollback();
                } catch (SQLException rollbackError) {
                    e.addSuppressed(rollbackError);
                }
                throw e;
            }
        }
        try {
            return switch (execution.frame().revision().language()) {
                case JS -> {
                    JavaScriptRuntime.Output output = javaScript.execute(execution, interaction);
                    yield new MoveOutcome(MoveResult.SCRIPT, output.standard(), output.error());
                }
                case LUA -> {
                    if (lua == null) yield new MoveOutcome(MoveResult.UNAVAILABLE);
                    LuaRuntime.Output output = lua.execute(execution,
                            input != null && execution.exitInvocation() ? interaction : null,
                            interaction == null ? null : interaction::databaseFailure);
                    yield new MoveOutcome(MoveResult.SCRIPT, output.standard(), output.error());
                }
                default -> new MoveOutcome(MoveResult.UNAVAILABLE);
            };
        } catch (ScriptExecutionCoordinator.BusyException e) {
            return new MoveOutcome(MoveResult.SCRIPT_BUSY);
        } catch (ScriptExecutionCoordinator.DeadlineException e) {
            LOG.warning("Script exceeded its wall-clock deadline");
            return new MoveOutcome(MoveResult.SCRIPT_TIMEOUT);
        } catch (PolyglotException e) {
            LOG.log(Level.WARNING, "Script execution failed", e);
            return new MoveOutcome(e.isResourceExhausted() ? MoveResult.SCRIPT_LIMIT : MoveResult.SCRIPT_FAILED);
        } catch (LuaRuntime.Failure e) {
            LOG.log(Level.WARNING, "Lua script execution failed", e);
            return new MoveOutcome(e.resourceLimit() ? MoveResult.SCRIPT_LIMIT : MoveResult.SCRIPT_FAILED,
                    "", e.getMessage());
        } catch (LuaRuntime.Aborted e) {
            return new MoveOutcome(MoveResult.SCRIPT_ABORTED);
        } catch (ScriptPermissionException e) {
            return new MoveOutcome(MoveResult.AUTHORITY_UNAVAILABLE, "", e.getMessage()
                    + " Contact an authorized administrator.");
        } catch (IllegalArgumentException | IllegalStateException | UnsupportedOperationException e) {
            LOG.log(Level.WARNING, "Unable to initialize or run script", e);
            return new MoveOutcome(MoveResult.SCRIPT_FAILED);
        }
    }
}
