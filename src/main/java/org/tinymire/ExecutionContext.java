package org.tinymire;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Objects;
import java.util.UUID;

/** Server-owned identity and source snapshot for a single initial invocation. */
final class ExecutionContext {
    record Process(UUID id, UUID invoker, UUID trigger, UUID location) { }
    record Revision(UUID script, UUID owner, UUID id, World.ScriptLanguage language, String source) { }
    enum AuthorityMode { SCRIPT_OWNER, EXIT_OWNER }
    record Frame(UUID principal, AuthorityMode authorityMode, Revision revision) { }
    record Command(World.CommandInput input, String matchedName, String arguments) { }

    private final Process process;
    private final Frame frame;
    private final Command command;
    private final boolean exitInvocation;

    private ExecutionContext(Process process, Frame frame, Command command, boolean exitInvocation) {
        this.process = process;
        this.frame = frame;
        this.command = command;
        this.exitInvocation = exitInvocation;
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

    static ExecutionContext start(Connection connection, UUID invoker, UUID script, UUID trigger)
            throws SQLException {
        return start(connection, invoker, script, trigger, null, false);
    }

    static ExecutionContext start(Connection connection, UUID invoker, UUID script, UUID trigger, Command command,
            boolean exitInvocation)
            throws SQLException {
        Objects.requireNonNull(invoker, "invoker");
        Objects.requireNonNull(script, "script");
        ExperimentalWorld.requirePersona(connection, invoker, false);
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
                UUID principal = mode == AuthorityMode.EXIT_OWNER ? exitOwner : scriptOwner;
                requirePrincipal(connection, principal);
                Revision revision = new Revision(script, scriptOwner, revisionId,
                        World.ScriptLanguage.valueOf(rows.getString(4)), rows.getString(5));
                return new ExecutionContext(new Process(UUID.randomUUID(), invoker, trigger, location),
                        new Frame(principal, mode, revision), command, exitInvocation);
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
