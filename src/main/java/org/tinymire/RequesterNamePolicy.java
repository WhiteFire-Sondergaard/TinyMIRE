package org.tinymire;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

final class RequesterNamePolicy {
    private RequesterNamePolicy() { }

    static boolean allows(Connection connection, UUID requester) throws SQLException {
        try (PreparedStatement query = connection.prepareStatement("""
                SELECT CASE p.requester_name_policy
                         WHEN 'allow' THEN TRUE WHEN 'deny' THEN FALSE
                         ELSE settings.requester_name_default END
                FROM personas p CROSS JOIN world_settings settings
                WHERE p.object_id=? AND settings.singleton
                """)) {
            query.setObject(1, requester);
            try (ResultSet rows = query.executeQuery()) {
                if (!rows.next()) throw new SQLException("Requester name policy is unavailable");
                return rows.getBoolean(1);
            }
        }
    }

    static List<String> command(Connection connection, UUID actor, String option, String principal,
            String argument, WorldAuthorization authorization) throws SQLException {
        if (option.equals("requestdefault")) {
            if (!principal.equalsIgnoreCase("name")) {
                throw new IllegalArgumentException("Use @capability #requestdefault name[=allow|deny].");
            }
            if (!authorization.hasCapability(connection, actor, "grant.manage", null)) {
                throw new IllegalArgumentException("Permission denied.");
            }
            if (!argument.isEmpty()) {
                String value = choice(argument, false);
                try (PreparedStatement update = connection.prepareStatement(
                        "UPDATE world_settings SET requester_name_default=? WHERE singleton")) {
                    update.setBoolean(1, value.equals("allow"));
                    if (update.executeUpdate() != 1) throw new SQLException("World settings are unavailable");
                }
            }
            try (PreparedStatement query = connection.prepareStatement(
                    "SELECT requester_name_default FROM world_settings WHERE singleton");
                    ResultSet rows = query.executeQuery()) {
                if (!rows.next()) throw new SQLException("World settings are unavailable");
                return List.of("Requester name default: " + (rows.getBoolean(1) ? "allow" : "deny") + ".");
            }
        }
        if (!principal.equalsIgnoreCase("me")) {
            throw new IllegalArgumentException("Use @capability #requestname me[=inherit|allow|deny].");
        }
        if (!argument.isEmpty()) {
            String value = choice(argument, true);
            try (PreparedStatement update = connection.prepareStatement(
                    "UPDATE personas SET requester_name_policy=? WHERE object_id=?")) {
                update.setString(1, value);
                update.setObject(2, actor);
                if (update.executeUpdate() != 1) throw new SQLException("Persona no longer exists");
            }
        }
        try (PreparedStatement query = connection.prepareStatement("""
                SELECT p.requester_name_policy, settings.requester_name_default
                FROM personas p CROSS JOIN world_settings settings
                WHERE p.object_id=? AND settings.singleton
                """)) {
            query.setObject(1, actor);
            try (ResultSet rows = query.executeQuery()) {
                if (!rows.next()) throw new SQLException("Requester name policy is unavailable");
                return List.of("Requester name policy: " + rows.getString(1)
                        + " (site default: " + (rows.getBoolean(2) ? "allow" : "deny") + ").");
            }
        }
    }

    private static String choice(String argument, boolean inherit) {
        String value = argument.toLowerCase(Locale.ROOT);
        if (!value.equals("allow") && !value.equals("deny") && !(inherit && value.equals("inherit"))) {
            throw new IllegalArgumentException(inherit ? "Use inherit, allow, or deny." : "Use allow or deny.");
        }
        return value;
    }
}
