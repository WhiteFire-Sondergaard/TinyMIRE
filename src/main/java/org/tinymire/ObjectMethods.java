package org.tinymire;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Optional;
import java.util.UUID;

final class ObjectMethods {
    private final Connection connection;
    private final WorldAuthorization authorization;

    ObjectMethods(Connection connection, WorldAuthorization authorization) {
        this.connection = connection;
        this.authorization = authorization;
    }

    Optional<String> describe(UUID requester, UUID receiver) throws SQLException {
        DatabaseWorld.requirePersona(connection, requester, false);
        try (PreparedStatement query = connection.prepareStatement("""
                SELECT 1 FROM objects requester
                JOIN objects room ON room.id=requester.location_id AND room.object_type='ROOM'
                WHERE requester.id=? AND room.id=?
                """)) {
            query.setObject(1, requester);
            query.setObject(2, receiver);
            try (ResultSet rows = query.executeQuery()) {
                if (!rows.next()) {
                    throw new SQLException("Describe requires the requester's current room");
                }
            }
        }
        if (!authorization.allows(connection, requester, receiver, "look")) {
            throw new SQLException("Policy denied looking at the room");
        }
        return staticDescription(receiver);
    }

    private Optional<String> staticDescription(UUID receiver) throws SQLException {
        try (PreparedStatement query = connection.prepareStatement("""
                SELECT prop_type, prop_text FROM object_properties
                WHERE object_id=? AND lower(prop_path)='/_/de'
                """)) {
            query.setObject(1, receiver);
            try (ResultSet rows = query.executeQuery()) {
                if (!rows.next()) {
                    return Optional.empty();
                }
                if (!rows.getString(1).equals("STRING")) {
                    throw new SQLException("Room description must be a STRING property");
                }
                return Optional.of(rows.getString(2));
            }
        }
    }
}
