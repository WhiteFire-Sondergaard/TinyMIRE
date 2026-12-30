package org.tinymire;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

final class RemoteLookPolicy {
    private RemoteLookPolicy() { }

    static List<String> command(Connection connection, UUID actor, String targetText, String argument,
            WorldAuthorization authorization) throws SQLException {
        UUID target = CapabilityGrants.resolve(connection, actor, targetText);
        if (!authorization.allows(connection, actor, target, "flag.ordinary")) {
            throw new IllegalArgumentException("Permission denied.");
        }
        if (!argument.isEmpty()) {
            String value = argument.toLowerCase(Locale.ROOT);
            if (!List.of("inherit", "allow", "deny").contains(value)) {
                throw new IllegalArgumentException("Use inherit, allow, or deny.");
            }
            try (PreparedStatement update = connection.prepareStatement("""
                    UPDATE objects SET remote_look_policy=?
                    WHERE id=? AND object_type NOT IN ('USER', 'GROUP')
                    """)) {
                update.setString(1, value);
                update.setObject(2, target);
                if (update.executeUpdate() != 1) {
                    throw new IllegalArgumentException("Remote look policy requires an in-world object.");
                }
            }
        }
        try (PreparedStatement query = connection.prepareStatement("""
                SELECT remote_look_policy FROM objects
                WHERE id=? AND object_type NOT IN ('USER', 'GROUP')
                """)) {
            query.setObject(1, target);
            try (ResultSet rows = query.executeQuery()) {
                if (!rows.next()) {
                    throw new IllegalArgumentException("Remote look policy requires an in-world object.");
                }
                return List.of("Remote look policy: " + rows.getString(1) + ".");
            }
        }
    }
}
