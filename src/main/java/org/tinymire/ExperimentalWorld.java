package org.tinymire;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

final class ExperimentalWorld {
    record Room(String persona, String name, String description, List<String> exits) { }
    enum MoveResult { MOVED, NOT_FOUND, AMBIGUOUS, UNAVAILABLE, DENIED }

    private final Database database;
    private final WorldAuthorization authorization;

    ExperimentalWorld(Database database, WorldAuthorization authorization) {
        this.database = database;
        this.authorization = authorization;
    }

    void verify() throws SQLException {
        look();
    }

    List<String> examine(String target, String pattern) throws SQLException {
        try (Connection connection = database.connect()) {
            return ExperimentalExamine.examine(connection, persona(connection, false), target, pattern, authorization);
        }
    }

    private UUID persona(Connection connection, boolean lock) throws SQLException {
        String sql = """
            SELECT o.id FROM experimental_world e
            JOIN objects o ON o.id = e.persona_id AND o.object_type = 'PERSONA'
            JOIN personas p ON p.object_id = o.id AND p.is_active
            JOIN objects room ON room.id = o.location_id AND room.object_type = 'ROOM'
            WHERE e.singleton
            """ + (lock ? " FOR UPDATE OF o" : "");
        try (PreparedStatement statement = connection.prepareStatement(sql);
                ResultSet result = statement.executeQuery()) {
            if (!result.next()) {
                throw new SQLException("Experimental world requires a configured active persona in a room");
            }
            return result.getObject(1, UUID.class);
        }
    }

    Room look() throws SQLException {
        try (Connection connection = database.connect()) {
            UUID actor = persona(connection, false);
            try (PreparedStatement statement = connection.prepareStatement("""
                    SELECT room.id, room.name, player.name,
                           description.prop_type, description.prop_text
                    FROM objects player
                    JOIN objects room ON room.id = player.location_id AND room.object_type = 'ROOM'
                    LEFT JOIN object_properties description
                        ON description.object_id = room.id AND description.prop_path = '/_/desc'
                    WHERE player.id = ?
                    """)) {
                statement.setObject(1, actor);
                try (ResultSet result = statement.executeQuery()) {
                    if (!result.next()) {
                        throw new SQLException("Experimental persona is not in a room");
                    }
                    UUID roomId = result.getObject(1, UUID.class);
                    if (!authorization.allows(actor, roomId, "look")) {
                        throw new SQLException("Experimental policy denied looking at the room");
                    }
                    String name = result.getString(2);
                    String descriptionType = result.getString(4);
                    if (descriptionType != null && !descriptionType.equals("STRING")) {
                        throw new SQLException("Room description must be a STRING property");
                    }
                    List<String> exits = new ArrayList<>();
                    try (PreparedStatement exitQuery = connection.prepareStatement("""
                            SELECT name FROM objects WHERE location_id = ? AND object_type = 'EXIT'
                            ORDER BY location_order DESC, id
                            """)) {
                        exitQuery.setObject(1, roomId);
                        try (ResultSet rows = exitQuery.executeQuery()) {
                            while (rows.next()) {
                                exits.add(rows.getString(1));
                            }
                        }
                    }
                    return new Room(result.getString(3), name, result.getString(5), List.copyOf(exits));
                }
            }
        }
    }

    MoveResult move(String name) throws SQLException {
        try (Connection connection = database.connect()) {
            connection.setAutoCommit(false);
            try {
                UUID actor = persona(connection, true);
                UUID exitId = null;
                try (PreparedStatement statement = connection.prepareStatement("""
                        SELECT e.id FROM objects player
                        JOIN objects e ON e.location_id = player.location_id AND e.object_type = 'EXIT'
                        WHERE player.id = ? AND lower(e.name) = lower(?)
                        ORDER BY e.location_order DESC, e.id
                        """)) {
                    statement.setObject(1, actor);
                    statement.setString(2, name);
                    try (ResultSet rows = statement.executeQuery()) {
                        if (!rows.next()) {
                            connection.rollback();
                            return MoveResult.NOT_FOUND;
                        }
                        exitId = rows.getObject(1, UUID.class);
                        if (rows.next()) {
                            connection.rollback();
                            return MoveResult.AMBIGUOUS;
                        }
                    }
                }
                UUID target;
                try (PreparedStatement statement = connection.prepareStatement("""
                        SELECT CASE WHEN link.destination_kind = 'HOME' THEN p.home_id
                                    ELSE link.destination_id END
                        FROM exit_links link JOIN personas p ON p.object_id = ?
                        WHERE link.exit_id = ? ORDER BY link.link_order
                        """)) {
                    statement.setObject(1, actor);
                    statement.setObject(2, exitId);
                    try (ResultSet rows = statement.executeQuery()) {
                        if (!rows.next()) {
                            connection.rollback();
                            return MoveResult.UNAVAILABLE;
                        }
                        target = rows.getObject(1, UUID.class);
                        if (rows.next()) {
                            connection.rollback();
                            return MoveResult.UNAVAILABLE;
                        }
                    }
                }
                if (!authorization.allows(actor, exitId, "move")) {
                    connection.rollback();
                    return MoveResult.DENIED;
                }
                try (PreparedStatement update = connection.prepareStatement("""
                        UPDATE objects SET location_id = ?
                        WHERE id = ? AND EXISTS (SELECT 1 FROM rooms WHERE object_id = ?)
                        """)) {
                    update.setObject(1, target);
                    update.setObject(2, actor);
                    update.setObject(3, target);
                    if (update.executeUpdate() != 1) {
                        connection.rollback();
                        return MoveResult.UNAVAILABLE;
                    }
                }
                connection.commit();
                return MoveResult.MOVED;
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
}
