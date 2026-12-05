package org.tinymire;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

final class RegistrationCommand {
    private RegistrationCommand() { }

    static List<String> apply(Connection connection, UUID actor, String argument, WorldAuthorization authorization)
            throws SQLException {
        String text = argument.trim();
        UUID registry;
        String directory = "/_reg";
        boolean global = true;
        if (text.equalsIgnoreCase("#me") || text.toLowerCase(Locale.ROOT).startsWith("#me ")) {
            registry = actor;
            text = text.substring(3).trim();
            global = false;
        } else if (text.toLowerCase(Locale.ROOT).startsWith("#prop ")) {
            String rest = text.substring(6).trim();
            int space = rest.indexOf(' ');
            String selector = space < 0 ? rest : rest.substring(0, space);
            text = space < 0 ? "" : rest.substring(space + 1).trim();
            int colon = selector.indexOf(':');
            String object = colon < 0 ? selector : selector.substring(0, colon);
            if (colon >= 0) {
                String path = selector.substring(colon + 1);
                directory = path.isEmpty() || path.matches("/+") ? "" : PropertyCommand.path(path);
            }
            if (object.equals("@")) {
                registry = global(connection);
            } else {
                ExperimentalExamine.Target resolved = ExperimentalExamine.resolve(connection, actor,
                        object.isEmpty() ? "me" : object);
                if (resolved.error() != null) throw new IllegalArgumentException(resolved.error());
                registry = resolved.id();
            }
            global = false;
        } else {
            registry = global(connection);
        }
        int equals = text.indexOf('=');
        if (equals < 0) {
            if (!global && !authorization.allowsProperty(connection, actor, registry, directory, "read_property")) {
                throw new IllegalArgumentException("Permission denied.");
            }
            String prefix = text.isEmpty() ? directory + "/" : directory + "/" + text;
            List<String> result = new ArrayList<>();
            try (PreparedStatement query = connection.prepareStatement("""
                    SELECT p.prop_path, p.prop_type::text, o.dbref
                    FROM object_properties p LEFT JOIN objects o
                      ON o.id=p.prop_reference_id AND o.object_type <> 'USER'
                    WHERE p.object_id=? AND starts_with(lower(p.prop_path), lower(?))
                    ORDER BY lower(p.prop_path) LIMIT 101
                    """)) {
                query.setObject(1, registry);
                query.setString(2, prefix);
                try (ResultSet rows = query.executeQuery()) {
                    while (rows.next()) {
                        if (result.size() == 100) {
                            result.add("More registrations exist.");
                            return result;
                        }
                        if (!global && !authorization.allowsProperty(
                                connection, actor, registry, rows.getString(1), "read_property")) continue;
                        String type = rows.getString(2);
                        long dbref = rows.getLong(3);
                        boolean missing = rows.wasNull();
                        result.add(rows.getString(1).substring(directory.length() + 1) + ": "
                                + ("REFERENCE".equals(type) && !missing
                                    ? "#" + dbref : "<invalid>"));
                    }
                }
            }
            result.add("End of registrations.");
            return result;
        }
        String object = text.substring(0, equals).trim();
        String name = text.substring(equals + 1).trim();
        if (object.isEmpty() || name.isEmpty() || name.startsWith("/") || name.endsWith("/")
                || name.contains("//") || name.indexOf(':') >= 0
                || name.chars().anyMatch(Character::isWhitespace)) {
            throw new IllegalArgumentException("Use @register [#me|#prop object[:directory]] <object>=<name>.");
        }
        PropertyCommand command = new PropertyCommand("#" + registry, directory + "/" + name,
                PropertyCommand.Operation.SET, PropertyCommand.Type.REFERENCE, object);
        return List.of(ExperimentalProperties.apply(connection, actor, command, authorization));
    }

    private static UUID global(Connection connection) throws SQLException {
        try (PreparedStatement query = connection.prepareStatement("SELECT global_room_id FROM world_settings");
                ResultSet rows = query.executeQuery()) {
            if (!rows.next()) throw new SQLException("Global environment is not configured.");
            return rows.getObject(1, UUID.class);
        }
    }
}
