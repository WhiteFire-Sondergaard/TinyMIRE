package org.tinymire;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Objects;
import java.util.UUID;

/** Server-owned identity and source snapshot for a single initial invocation. */
final class ExecutionContext {
    record Process(UUID id, UUID invoker, UUID trigger) { }
    record Revision(UUID script, UUID id, World.ScriptLanguage language, String source) { }
    record Frame(UUID principal, Revision revision) { }

    private final Process process;
    private final Frame frame;

    private ExecutionContext(Process process, Frame frame) {
        this.process = process;
        this.frame = frame;
    }

    Process process() {
        return process;
    }

    Frame frame() {
        return frame;
    }

    static ExecutionContext start(Connection connection, UUID invoker, UUID script, UUID trigger)
            throws SQLException {
        Objects.requireNonNull(invoker, "invoker");
        Objects.requireNonNull(script, "script");
        ExperimentalWorld.requirePersona(connection, invoker, false);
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
        try (PreparedStatement query = connection.prepareStatement("""
                SELECT o.owner_id, s.is_enabled, r.revision_id, r.language::text, r.source_code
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
                UUID principal = rows.getObject(1, UUID.class);
                requirePrincipal(connection, principal);
                Revision revision = new Revision(script, revisionId,
                        World.ScriptLanguage.valueOf(rows.getString(4)), rows.getString(5));
                return new ExecutionContext(new Process(UUID.randomUUID(), invoker, trigger),
                        new Frame(principal, revision));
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
