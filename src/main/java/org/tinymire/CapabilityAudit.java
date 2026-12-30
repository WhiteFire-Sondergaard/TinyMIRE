package org.tinymire;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

final class CapabilityAudit {
    private CapabilityAudit() { }

    static void setActor(Connection connection, UUID actor) throws SQLException {
        try (PreparedStatement query = connection.prepareStatement(
                "SELECT set_config('tinymire.capability_actor', ?, true)")) {
            query.setString(1, actor.toString());
            query.execute();
        }
    }

    static List<String> command(Connection connection, UUID actor, String option, String text, String argument,
            WorldAuthorization authorization) throws SQLException {
        if (!authorization.hasCapability(connection, actor, "grant.manage", null)) {
            throw new IllegalArgumentException("Permission denied.");
        }
        int offset = CapabilityGrants.offset(argument);
        String filter;
        Object value;
        switch (option) {
            case "audit" -> {
                filter = "issued_by=?";
                value = identity(connection, actor, text);
            }
            case "auditactor" -> {
                filter = "changed_by=?";
                value = identity(connection, actor, text);
            }
            case "auditcap" -> {
                if (text.isBlank()) throw new IllegalArgumentException("Specify a capability.");
                filter = "capability=?";
                value = text.toLowerCase(Locale.ROOT);
            }
            case "auditobject" -> {
                filter = """
                        (details @> jsonb_build_object('object_id', ?::text)
                          OR details @> jsonb_build_object('principal_id', ?::text)
                          OR details @> jsonb_build_object('scope_object_id', ?::text)
                          OR details @> jsonb_build_object('scope_group_id', ?::text)
                          OR (source_kind='POLICY_GATE' AND
                              (details @> jsonb_build_object('consumer_id', ?::text)
                               OR details @> jsonb_build_object('source_id', ?::text))))
                        """;
                value = identity(connection, actor, text).toString();
            }
            default -> throw new IllegalArgumentException("Unknown capability audit option.");
        }
        int repetitions = option.equals("auditobject") ? 6 : 1;
        String sql = """
                SELECT source_kind, event, source_id, capability, issued_by, changed_by, occurred_at, details::text
                FROM capability_grant_history WHERE
                """ + filter + " ORDER BY occurred_at, id LIMIT 51 OFFSET ?";
        List<String> result = new ArrayList<>();
        try (PreparedStatement query = connection.prepareStatement(sql)) {
            for (int i = 1; i <= repetitions; i++) query.setObject(i, value);
            query.setInt(repetitions + 1, offset);
            try (ResultSet rows = query.executeQuery()) {
                while (rows.next()) {
                    if (result.size() == 50) {
                        result.add("More audit entries: use offset " + ((long) offset + 50) + ".");
                        return result;
                    }
                    result.add(rows.getString(1) + " " + rows.getString(2) + " "
                            + rows.getObject(3, UUID.class) + " capability=" + rows.getString(4)
                            + " issued-by=" + rows.getString(5) + " actor=" + rows.getString(6)
                            + " at=" + rows.getString(7) + " " + rows.getString(8));
                }
            }
        }
        result.add(result.isEmpty() ? "No capability history." : "End of capability history.");
        return result;
    }

    private static UUID identity(Connection connection, UUID actor, String text) throws SQLException {
        try {
            return UUID.fromString(text);
        } catch (IllegalArgumentException e) {
            return CapabilityGrants.resolve(connection, actor, text);
        }
    }
}
