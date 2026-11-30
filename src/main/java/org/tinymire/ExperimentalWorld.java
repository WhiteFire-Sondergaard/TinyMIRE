package org.tinymire;

import java.net.InetAddress;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

final class ExperimentalWorld implements World {
    private final Database database;
    private final WorldAuthorization authorization;
    private final LoginService login;

    ExperimentalWorld(Database database, WorldAuthorization authorization) {
        this(database, authorization, ServerConfig.AuthenticationConfig.defaults());
    }

    ExperimentalWorld(Database database, WorldAuthorization authorization, ServerConfig.AuthenticationConfig config) {
        this.database = database;
        this.authorization = authorization;
        this.login = new LoginService(database, config);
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
            try (PreparedStatement auth = connection.prepareStatement("""
                    SELECT f.address, f.persona_id, f.failed_at, b.address, b.expires_at,
                           l.persona_id, l.expires_at
                    FROM login_failures f, login_ip_blocks b, login_persona_locks l LIMIT 0
                    """)) {
                auth.executeQuery().close();
            }
        }
    }

    @Override
    public List<String> examine(UUID actor, String target, String pattern) throws SQLException {
        try (Connection connection = database.connect()) {
            requirePersona(connection, actor, false);
            return ExperimentalExamine.examine(connection, actor, target, pattern, authorization);
        }
    }

    @Override
    public String changeProperty(UUID actor, PropertyCommand command) throws SQLException {
        try (Connection connection = database.connect()) {
            connection.setAutoCommit(false);
            try {
                requirePersona(connection, actor, false);
                String result = ExperimentalProperties.apply(connection, actor, command, authorization);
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
                ExperimentalBuilding.lockStructure(connection);
                requirePersona(connection, actor, false);
                String result = ExperimentalBuilding.apply(connection, actor, command, argument, authorization);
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
                if (option.equals("create")) {
                    ExperimentalBuilding.lockStructure(connection);
                }
                requirePersona(connection, actor, false);
                List<String> result = ExperimentalScripts.command(connection, actor, option, target, argument, authorization);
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
            requirePersona(connection, actor, false);
            return ExperimentalScripts.open(connection, actor, target, authorization);
        }
    }

    @Override
    public void saveScript(UUID actor, UUID script, ScriptLanguage language, String source) throws SQLException {
        try (Connection connection = database.connect()) {
            requirePersona(connection, actor, false);
            ExperimentalScripts.save(connection, actor, script, language, source, authorization);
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
    public boolean isAddressBlocked(InetAddress address) throws SQLException {
        return login.blocked(address);
    }

    @Override
    public Optional<UUID> authenticate(String name, String password, InetAddress address) throws SQLException {
        return login.authenticate(name, password, address);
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

    private void requirePersona(Connection connection, UUID actor, boolean lock) throws SQLException {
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
        try (Connection connection = database.connect();
                PreparedStatement query = connection.prepareStatement("""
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
            try (PreparedStatement statement = connection.prepareStatement("""
                    SELECT room.id, room.name, player.name,
                           description.prop_type, description.prop_text
                    FROM objects player
                    JOIN objects room ON room.id = player.location_id AND room.object_type = 'ROOM'
                    LEFT JOIN object_properties description
                        ON description.object_id = room.id AND lower(description.prop_path) = '/_/desc'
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

    @Override
    public MoveResult move(UUID actor, String name) throws SQLException {
        try (Connection connection = database.connect()) {
            connection.setAutoCommit(false);
            try {
                ExperimentalBuilding.lockStructure(connection);
                requirePersona(connection, actor, true);
                UUID exitId = null;
                try (PreparedStatement statement = connection.prepareStatement("""
                        SELECT e.id FROM objects player
                        JOIN objects e ON e.location_id = player.location_id AND e.object_type = 'EXIT'
                        WHERE player.id = ? AND EXISTS (
                            SELECT 1 FROM unnest(string_to_array(e.name, ';')) alias
                            WHERE lower(trim(alias)) = lower(?))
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
