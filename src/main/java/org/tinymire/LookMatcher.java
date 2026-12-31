package org.tinymire;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.UUID;

final class LookMatcher {
    record Match(UUID id, String error, boolean partial) { }

    private LookMatcher() { }

    static Match local(Connection connection, WorldAuthorization authorization, UUID actor, String name)
            throws SQLException {
        if (name.isEmpty() || name.equalsIgnoreCase("me") || name.equalsIgnoreCase("here")
                || "#$*".indexOf(name.charAt(0)) >= 0) {
            ObjectExamination.Target found = ObjectExamination.resolveLocal(connection, actor, name);
            if (found.id() != null
                    && !new ObjectInformation(connection, authorization, actor, actor).canSeeDark(found.id())) {
                return new Match(null, "I don't see that here.", false);
            }
            return new Match(found.id(), found.error(), false);
        }
        return names(connection, authorization, actor, null, name);
    }

    static Match contained(Connection connection, WorldAuthorization authorization, UUID actor, UUID container,
            String name) throws SQLException {
        if (name.isEmpty()) return new Match(null, "I don't see that here.", false);
        if ("#$*".indexOf(name.charAt(0)) >= 0) {
            ObjectExamination.Target found = ObjectExamination.resolveLocal(connection, actor, name);
            if (found.id() == null) return new Match(null, found.error(), false);
            try (PreparedStatement query = connection.prepareStatement(
                    "SELECT 1 FROM objects WHERE id=? AND location_id=?")) {
                query.setObject(1, found.id());
                query.setObject(2, container);
                try (ResultSet rows = query.executeQuery()) {
                    if (!rows.next()
                            || !new ObjectInformation(connection, authorization, actor, actor).canSeeDark(found.id())) {
                        return new Match(null, "I don't see that here.", false);
                    }
                }
            }
            return new Match(found.id(), null, false);
        }
        return names(connection, authorization, actor, container, name);
    }

    static Match localPersona(Connection connection, WorldAuthorization authorization, UUID actor, String name)
            throws SQLException {
        if (name.equalsIgnoreCase("me") || "#$*".indexOf(name.charAt(0)) >= 0) {
            return local(connection, authorization, actor, name);
        }
        try (PreparedStatement query = connection.prepareStatement("""
                SELECT p.id FROM objects p JOIN objects viewer ON viewer.id=?
                WHERE p.object_type='PERSONA' AND p.location_id IN (viewer.id, viewer.location_id)
                  AND lower(p.name)=lower(?)
                ORDER BY p.id LIMIT 2
                """)) {
            query.setObject(1, actor);
            query.setString(2, name);
            try (ResultSet rows = query.executeQuery()) {
                if (!rows.next()) return new Match(null, "I don't see that here.", false);
                UUID id = rows.getObject(1, UUID.class);
                return rows.next() ? new Match(null, "I don't know which one you mean.", false)
                        : new Match(id, null, false);
            }
        }
    }

    private static Match names(Connection connection, WorldAuthorization authorization, UUID actor, UUID container,
            String name) throws SQLException {
        ObjectInformation information = new ObjectInformation(connection, authorization, actor, actor);
        try (PreparedStatement query = connection.prepareStatement("""
                SELECT o.id, o.object_type='EXIT',
                  CASE WHEN o.object_type='EXIT' THEN EXISTS (
                    SELECT 1 FROM unnest(string_to_array(o.name, ';')) alias WHERE lower(trim(alias))=lower(?))
                  ELSE lower(o.name)=lower(?) END AS exact,
                  EXISTS (SELECT 1 FROM capability_grants g WHERE g.principal_id=o.id
                    AND g.capability='exit.dispatch_priority' AND g.scope_kind='GLOBAL') AS priority
                FROM objects o JOIN objects actor ON actor.id=?
                WHERE o.object_type NOT IN ('ROOM', 'USER')
                  AND (CASE WHEN ?::uuid IS NULL THEN o.location_id IN (actor.id, actor.location_id)
                            ELSE o.location_id=? END)
                  AND (CASE WHEN o.object_type='EXIT' THEN EXISTS (
                    SELECT 1 FROM unnest(string_to_array(o.name, ';')) alias WHERE lower(trim(alias))=lower(?))
                  ELSE EXISTS (
                    SELECT 1 FROM generate_series(1, char_length(o.name)) AS position(start)
                    WHERE (start=1 OR substr(o.name, start-1, 2) ~ '[^[:alnum:]][[:alnum:]]')
                      AND starts_with(substr(lower(o.name), start), lower(?))) END)
                ORDER BY o.id LIMIT 4097
                """)) {
            query.setString(1, name);
            query.setString(2, name);
            query.setObject(3, actor);
            query.setObject(4, container);
            query.setObject(5, container);
            query.setString(6, name);
            query.setString(7, name);
            UUID selected = null;
            int best = Integer.MAX_VALUE;
            boolean ambiguous = false;
            try (ResultSet rows = query.executeQuery()) {
                int examined = 0;
                while (rows.next()) {
                    if (++examined > ObjectInformation.MAX_RESULTS) throw new ObjectInformation.Limit();
                    UUID id = rows.getObject(1, UUID.class);
                    if (!information.canSeeDark(id)) continue;
                    boolean exit = rows.getBoolean(2);
                    boolean exact = rows.getBoolean(3);
                    int rank = !exit && exact ? 0 : exit ? (rows.getBoolean(4) ? 1 : 2) : 3;
                    if (rank < best) {
                        best = rank;
                        selected = id;
                        ambiguous = false;
                    } else if (rank == best) {
                        ambiguous = true;
                    }
                }
            }
            if (ambiguous) return new Match(null, "I don't know which one you mean.", best == 3);
            return selected == null ? new Match(null, "I don't see that here.", false)
                    : new Match(selected, null, best == 3);
        }
    }
}
