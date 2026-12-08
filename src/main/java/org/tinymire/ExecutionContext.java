package org.tinymire;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.HashSet;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/** Server-owned identity and source snapshot for a single initial invocation. */
final class ExecutionContext {
    record Process(UUID id, UUID invoker, UUID trigger, UUID location) { }
    record Revision(UUID script, UUID owner, UUID id, World.ScriptLanguage language, String source) { }
    enum AuthorityMode { SCRIPT_OWNER, EXIT_OWNER, INVOKER }
    record Frame(UUID principal, AuthorityMode authorityMode, Revision revision) { }
    record Command(World.CommandInput input, String matchedName, String arguments) { }

    private final Process process;
    private final Frame frame;
    private final Command command;
    private final boolean exitInvocation;
    private final boolean wizardAuthority;
    private final Set<UUID> libraries = new HashSet<>();
    private boolean authorityLost;

    private ExecutionContext(Process process, Frame frame, Command command, boolean exitInvocation,
            boolean wizardAuthority) {
        this.process = process;
        this.frame = frame;
        this.command = command;
        this.exitInvocation = exitInvocation;
        this.wizardAuthority = wizardAuthority;
    }

    Process process() {
        return process;
    }

    Frame frame() {
        return frame;
    }

    Command command() {
        return command;
    }

    boolean exitInvocation() {
        return exitInvocation;
    }

    boolean wizardAuthority() {
        return wizardAuthority;
    }

    void addLibrary(UUID library) {
        libraries.add(library);
    }

    ExecutionContext forRun() {
        ExecutionContext run = new ExecutionContext(process, frame, command, exitInvocation, wizardAuthority);
        run.authorityLost = authorityLost;
        return run;
    }

    void invalidateAuthority() {
        authorityLost = true;
    }

    void requireAuthority(Connection connection) throws SQLException {
        if (authorityLost) {
            throw new ScriptPermissionException("Execution authority was revoked.");
        }
        try {
            checkAuthority(connection);
        } catch (ScriptPermissionException e) {
            authorityLost = true;
            throw e;
        }
    }

    private void checkAuthority(Connection connection) throws SQLException {
        requirePrincipal(connection, frame.principal());
        if (frame.authorityMode() == AuthorityMode.INVOKER) {
            try (PreparedStatement query = connection.prepareStatement("""
                    SELECT EXISTS (
                      SELECT 1 FROM objects s JOIN exits e ON e.object_id=?
                      WHERE s.id=? AND s.owner_id=? AND e.authority_mode='INVOKER'
                        AND EXISTS (SELECT 1 FROM object_capability_policies p
                          WHERE p.object_id=s.id AND p.capability='script.invoker_allowed'
                            AND p.principal_id IS NULL))
                    """)) {
                query.setObject(1, process.trigger());
                query.setObject(2, frame.revision().script());
                query.setObject(3, frame.revision().owner());
                try (ResultSet rows = query.executeQuery()) {
                    if (!rows.next() || !rows.getBoolean(1)) {
                        throw new ScriptPermissionException("Invoker execution approval is no longer available.");
                    }
                }
            }
        }
        if (wizardAuthority && !wizardEligible(connection, frame.principal(), frame.revision().script())) {
            throw new ScriptPermissionException("Wizard execution authority is no longer available.");
        }
        for (UUID library : libraries) {
            if (!libraryEligible(connection, library)) {
                throw new ScriptPermissionException("Lua library execution approval is no longer available.");
            }
        }
    }

    boolean libraryEligible(Connection connection, UUID library) throws SQLException {
        try (PreparedStatement query = connection.prepareStatement("""
                SELECT EXISTS (
                  SELECT 1 FROM objects o
                  WHERE o.id=? AND o.object_type='SCRIPT'
                    AND (o.owner_id=? OR EXISTS (SELECT 1 FROM object_capability_policies p
                      WHERE p.object_id=o.id AND p.capability='script.approved_library'
                        AND p.principal_id IS NULL))
                    AND (NOT ? OR (
                      EXISTS (SELECT 1 FROM object_capability_policies p
                        WHERE p.object_id=o.id AND p.capability='script.approved_library'
                          AND p.principal_id IS NULL)
                      AND EXISTS (SELECT 1 FROM object_capability_policies p
                        WHERE p.object_id=o.id AND p.capability='script.invoker_allowed'
                          AND p.principal_id IS NULL)))
                    AND (NOT ? OR ('WIZARD'::object_flag_enum=ANY(o.flags)
                      AND EXISTS (SELECT 1 FROM objects owner
                        WHERE owner.id=o.owner_id AND owner.object_type='PERSONA'
                          AND 'WIZARD'::object_flag_enum=ANY(owner.flags))))
                )
                """)) {
            query.setObject(1, library);
            query.setObject(2, frame.principal());
            query.setBoolean(3, frame.authorityMode() == AuthorityMode.INVOKER);
            query.setBoolean(4, wizardAuthority);
            try (ResultSet rows = query.executeQuery()) {
                return rows.next() && rows.getBoolean(1);
            }
        }
    }

    private static boolean wizardEligible(Connection connection, UUID principal, UUID script) throws SQLException {
        try (PreparedStatement query = connection.prepareStatement("""
                SELECT EXISTS (
                  SELECT 1 FROM objects s JOIN objects owner ON owner.id=s.owner_id
                  JOIN objects p ON p.id=?
                  WHERE s.id=? AND s.object_type='SCRIPT'
                    AND 'WIZARD'::object_flag_enum=ANY(s.flags)
                    AND owner.object_type='PERSONA' AND 'WIZARD'::object_flag_enum=ANY(owner.flags)
                    AND p.object_type='PERSONA' AND 'WIZARD'::object_flag_enum=ANY(p.flags)
                    AND NOT 'QUELL'::object_flag_enum=ANY(p.flags))
                """)) {
            query.setObject(1, principal);
            query.setObject(2, script);
            try (ResultSet rows = query.executeQuery()) {
                return rows.next() && rows.getBoolean(1);
            }
        }
    }

    static ExecutionContext start(Connection connection, UUID invoker, UUID script, UUID trigger)
            throws SQLException {
        return start(connection, invoker, script, trigger, null, false);
    }

    static ExecutionContext start(Connection connection, UUID invoker, UUID script, UUID trigger, Command command,
            boolean exitInvocation)
            throws SQLException {
        Objects.requireNonNull(invoker, "invoker");
        Objects.requireNonNull(script, "script");
        DatabaseWorld.requirePersona(connection, invoker, false);
        UUID location;
        try (PreparedStatement query = connection.prepareStatement("SELECT location_id FROM objects WHERE id=?")) {
            query.setObject(1, invoker);
            try (ResultSet rows = query.executeQuery()) {
                if (!rows.next()) {
                    throw new IllegalArgumentException("Execution invoker does not exist.");
                }
                location = rows.getObject(1, UUID.class);
            }
        }
        if (trigger != null) {
            try (PreparedStatement query = connection.prepareStatement(
                    "SELECT 1 FROM objects WHERE id=? AND object_type <> 'USER'")) {
                query.setObject(1, trigger);
                try (ResultSet rows = query.executeQuery()) {
                    if (!rows.next()) {
                        throw new IllegalArgumentException("Execution trigger does not exist.");
                    }
                }
            }
        }
        UUID exitOwner = null;
        AuthorityMode mode = AuthorityMode.SCRIPT_OWNER;
        if (exitInvocation) {
            try (PreparedStatement query = connection.prepareStatement("""
                    SELECT o.owner_id, e.authority_mode FROM exits e
                    JOIN objects o ON o.id=e.object_id WHERE e.object_id=?
                    """)) {
                query.setObject(1, trigger);
                try (ResultSet rows = query.executeQuery()) {
                    if (!rows.next()) throw new IllegalArgumentException("Execution exit does not exist.");
                    exitOwner = rows.getObject(1, UUID.class);
                    mode = AuthorityMode.valueOf(rows.getString(2));
                }
            }
        }
        try (PreparedStatement query = connection.prepareStatement("""
                SELECT o.owner_id, s.is_enabled, r.revision_id, r.language::text, r.source_code,
                       r.delegated_publisher IS NOT NULL
                FROM objects o JOIN scripts s ON s.object_id=o.id
                LEFT JOIN script_revisions r
                  ON r.script_id=s.object_id AND r.revision_id=s.published_revision_id
                WHERE o.id=?
                """)) {
            query.setObject(1, script);
            try (ResultSet rows = query.executeQuery()) {
                if (!rows.next()) {
                    throw new IllegalArgumentException("Script does not exist.");
                }
                if (!rows.getBoolean(2)) {
                    throw new IllegalStateException("Script is disabled.");
                }
                UUID revisionId = rows.getObject(3, UUID.class);
                if (revisionId == null) {
                    throw new IllegalStateException("Script has no published revision.");
                }
                UUID scriptOwner = rows.getObject(1, UUID.class);
                if (mode == AuthorityMode.EXIT_OWNER && !rows.getBoolean(6)) {
                    throw new ScriptPermissionException("Script revision is not eligible for delegated authority.");
                }
                UUID principal = switch (mode) {
                    case EXIT_OWNER -> exitOwner;
                    case SCRIPT_OWNER -> scriptOwner;
                    case INVOKER -> invoker;
                };
                requirePrincipal(connection, principal);
                boolean wizardAuthority = mode == AuthorityMode.INVOKER
                        && wizardEligible(connection, principal, script);
                Revision revision = new Revision(script, scriptOwner, revisionId,
                        World.ScriptLanguage.valueOf(rows.getString(4)), rows.getString(5));
                ExecutionContext context = new ExecutionContext(new Process(UUID.randomUUID(), invoker, trigger, location),
                        new Frame(principal, mode, revision), command, exitInvocation, wizardAuthority);
                context.requireAuthority(connection);
                return context;
            }
        }
    }

    static void requirePrincipal(Connection connection, UUID principal) throws SQLException {
        try (PreparedStatement query = connection.prepareStatement("""
                SELECT EXISTS (
                  SELECT 1 FROM objects o
                  WHERE o.id=? AND (o.object_type='GROUP' OR
                    (o.object_type='PERSONA' AND EXISTS (
                      SELECT 1 FROM personas p JOIN users u ON u.object_id=o.owner_id
                      WHERE p.object_id=o.id AND p.is_active AND u.is_active))))
                """)) {
            query.setObject(1, principal);
            try (ResultSet rows = query.executeQuery()) {
                if (!rows.next() || !rows.getBoolean(1)) {
                    throw new ScriptPermissionException("Execution principal is unavailable.");
                }
            }
        }
    }
}
