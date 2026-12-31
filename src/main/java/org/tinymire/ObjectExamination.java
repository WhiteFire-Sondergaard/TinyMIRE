package org.tinymire;

import java.sql.Array;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;

final class ObjectExamination {
    private static final DateTimeFormatter TIMESTAMP =
            DateTimeFormatter.ofPattern("EEE MMM d HH:mm:ss z yyyy", Locale.US);

    private ObjectExamination() { }

    record Target(UUID id, String error) { }

    static List<String> listObjects(Connection connection, UUID actor, String command, String argument,
            WorldAuthorization authorization) throws SQLException {
        boolean exits = command.equals("@exits");
        if (!exits && !command.equals("inventory")) {
            throw new IllegalArgumentException("Unknown listing command.");
        }
        if (!exits && !argument.isEmpty()) {
            throw new IllegalArgumentException("Use inventory without arguments.");
        }
        Target target = exits ? resolve(connection, actor, argument) : new Target(actor, null);
        if (target.error() != null) return List.of(target.error());
        ObjectInformation information = new ObjectInformation(connection, authorization, actor, actor);
        if (!information.canCollection(target.id(), !exits)) {
            return List.of("Permission denied.");
        }
        List<String> output = new ArrayList<>();
        String filter = exits ? "object_type='EXIT'" : "object_type NOT IN ('ROOM', 'EXIT', 'USER')";
        try (PreparedStatement query = connection.prepareStatement(
                "SELECT id FROM objects WHERE location_id=? AND " + filter
                        + " ORDER BY location_order DESC, id LIMIT 4097")) {
            query.setObject(1, target.id());
            try (ResultSet rows = query.executeQuery()) {
                while (rows.next()) {
                    if (output.size() >= ObjectInformation.MAX_RESULTS) {
                        throw new IllegalArgumentException("Object information limit exceeded.");
                    }
                    UUID id = rows.getObject(1, UUID.class);
                    if (!information.canSeeDark(id)) continue;
                    output.add(information.read(id, ObjectInformation.Operation.UNPARSE).orElseThrow().value());
                    if (exits) {
                        if (!information.canRelationships(id)) {
                            output.add("Destination: (hidden)");
                        } else {
                            int before = output.size();
                            appendDestinations(connection, id, output, information);
                            if (output.size() == before) output.add("Destination: (unlinked)");
                        }
                        if (output.size() > ObjectInformation.MAX_RESULTS) {
                            throw new IllegalArgumentException("Object information limit exceeded.");
                        }
                    }
                }
            }
        }
        if (output.isEmpty()) {
            return List.of(exits ? "No exits." : "You aren't carrying anything.");
        }
        output.addFirst(exits ? "Exits:" : "You are carrying:");
        return output;
    }

    static List<String> examine(Connection connection, UUID actor, String target, String pattern,
            WorldAuthorization authorization) throws SQLException {
        Target resolved = resolve(connection, actor, target);
        if (resolved.error() != null) {
            return List.of(resolved.error());
        }
        UUID object = resolved.id();
        if (!authorization.allows(actor, object, "examine")) {
            return List.of("Permission denied.");
        }
        ObjectInformation information = new ObjectInformation(connection, authorization, actor, actor);
        if (!information.controls(object)) {
            try (PreparedStatement query = connection.prepareStatement("""
                    SELECT owner.name, owner.object_type FROM objects o
                    LEFT JOIN objects owner ON owner.id=o.owner_id WHERE o.id=?
                    """)) {
                query.setObject(1, object);
                try (ResultSet rows = query.executeQuery()) {
                    if (!rows.next()) throw new SQLException("Examined object no longer exists");
                    String owner = rows.getString(1);
                    return List.of("Owner: " + (owner == null ? "(none)"
                            : "USER".equals(rows.getString(2)) ? "(account hidden)" : owner));
                }
            }
        }
        if (!pattern.isEmpty()) {
            PropertyTree tree = properties(connection, actor, object, authorization, information);
            String canonicalPattern;
            try (PreparedStatement query = connection.prepareStatement("SELECT lower(?)")) {
                query.setString(1, pattern);
                try (ResultSet rows = query.executeQuery()) {
                    rows.next();
                    canonicalPattern = rows.getString(1);
                }
            }
            List<PropertyTree.Entry> entries = tree.matchCanonical(canonicalPattern);
            List<String> output = new ArrayList<>();
            for (PropertyTree.Entry entry : entries) {
                output.add(formatProperty(entry));
            }
            int count = entries.size();
            output.add(count + (count == 1 ? " property listed." : " properties listed."));
            return output;
        }
        return objectDetails(connection, actor, object, authorization, information);
    }

    static Target resolve(Connection connection, UUID actor, String target) throws SQLException {
        return resolve(connection, actor, actor, target);
    }

    static Target resolve(Connection connection, UUID actor, UUID principal, String target) throws SQLException {
        return resolve(connection, actor, principal, target, Set.of(World.ObjectType.values()));
    }

    static Target resolve(Connection connection, UUID actor, String target, Set<World.ObjectType> types)
            throws SQLException {
        return resolve(connection, actor, actor, target, types);
    }

    static Target resolve(Connection connection, UUID actor, UUID principal, String target, Set<World.ObjectType> types)
            throws SQLException {
        return resolve(connection, actor, principal, target, types, true);
    }

    static Target resolve(Connection connection, UUID actor, UUID principal, String target, Set<World.ObjectType> types,
            boolean wizardAuthority) throws SQLException {
        return resolve(connection, actor, principal, target, types, wizardAuthority, false);
    }

    static Target resolveLocal(Connection connection, UUID actor, String target) throws SQLException {
        return resolve(connection, actor, actor, target, Set.of(World.ObjectType.values()), true, true);
    }

    private static Target resolve(Connection connection, UUID actor, UUID principal, String target,
            Set<World.ObjectType> types, boolean wizardAuthority, boolean localOnly) throws SQLException {
        if (types.isEmpty()) {
            throw new IllegalArgumentException("Specify at least one object type.");
        }
        Array allowed = connection.createArrayOf("object_type_enum",
                types.stream().map(Enum::name).toArray(String[]::new));
        try {
            return resolve(connection, actor, principal, target, allowed, wizardAuthority, localOnly);
        } finally {
            allowed.free();
        }
    }

    private static Target resolve(Connection connection, UUID actor, UUID principal, String target, Array types,
            boolean wizardAuthority, boolean localOnly)
            throws SQLException {
        String expression;
        Object value;
        if (target.isEmpty() || target.equalsIgnoreCase("here")) {
            expression = "(SELECT location_id FROM objects WHERE id=?)";
            value = actor;
        } else if (target.equalsIgnoreCase("me")) {
            expression = "?";
            value = actor;
        } else if (target.startsWith("#")) {
            return reference(connection, target.substring(1), types);
        } else if (target.startsWith("$")) {
            Target registered = RegistrationLookup.object(connection, actor, principal, target.substring(1),
                    wizardAuthority);
            if (registered.error() != null) return registered;
            expression = "?";
            value = registered.id();
        } else if (target.startsWith("*")) {
            return playerName(connection, principal, target.substring(1), types, wizardAuthority);
        } else {
            return localName(connection, actor, target, types, localOnly);
        }
        try (PreparedStatement query = connection.prepareStatement(
                "SELECT id FROM objects WHERE id = " + expression + " AND object_type=ANY(?)")) {
            query.setObject(1, value);
            query.setArray(2, types);
            try (ResultSet rows = query.executeQuery()) {
                return rows.next() ? new Target(rows.getObject(1, UUID.class), null)
                        : new Target(null, "I don't see that here.");
            }
        }
    }

    private static Target reference(Connection connection, String reference, Array types) throws SQLException {
        String field;
        Object value;
        int end = 0;
        while (end < reference.length() && reference.charAt(end) >= '0'
                && reference.charAt(end) <= '9') {
            end++;
        }
        boolean numericReference = end > 0;
        for (int i = end; numericReference && i < reference.length(); i++) {
            char character = reference.charAt(i);
            numericReference = (character >= '0' && character <= '9')
                    || (character >= 'a' && character <= 'z')
                    || (character >= 'A' && character <= 'Z');
        }
        if (numericReference) {
            try {
                value = Long.parseLong(reference.substring(0, end));
            } catch (NumberFormatException e) {
                return new Target(null, "Invalid object reference.");
            }
            field = "dbref";
        } else {
            try {
                UUID uuid = UUID.fromString(reference);
                if (!uuid.toString().equalsIgnoreCase(reference)) {
                    return new Target(null, "Invalid object reference.");
                }
                value = uuid;
            } catch (IllegalArgumentException e) {
                return new Target(null, "Invalid object reference.");
            }
            field = "id";
        }
        try (PreparedStatement query = connection.prepareStatement(
                "SELECT id FROM objects WHERE " + field + " = ? AND object_type=ANY(?)")) {
            query.setObject(1, value);
            query.setArray(2, types);
            try (ResultSet rows = query.executeQuery()) {
                return rows.next() ? new Target(rows.getObject(1, UUID.class), null)
                        : new Target(null, "I don't see that here.");
            }
        }
    }

    private static Target localName(Connection connection, UUID actor, String name, Array types, boolean localOnly)
            throws SQLException {
        try (PreparedStatement query = connection.prepareStatement("""
                SELECT o.id FROM objects o JOIN objects actor ON actor.id=?
                WHERE o.object_type NOT IN ('ROOM', 'USER', 'EXIT')
                    AND o.location_id IN (actor.id, actor.location_id)
                    AND lower(o.name)=lower(?)
                    AND o.object_type=ANY(?)
                ORDER BY o.location_order DESC, o.id
                """)) {
            query.setObject(1, actor);
            query.setString(2, name);
            query.setArray(3, types);
            try (ResultSet rows = query.executeQuery()) {
                if (!rows.next()) {
                    Target inherited = inheritedExit(connection, actor, name, types, localOnly);
                    return inherited.id() != null || !inherited.error().equals("I don't see that here.")
                            ? inherited : partialName(connection, actor, name, types);
                }
                UUID id = rows.getObject(1, UUID.class);
                return rows.next() ? new Target(null, "I don't know which one you mean.")
                        : new Target(id, null);
            }
        }
    }

    private static Target inheritedExit(Connection connection, UUID actor, String name, Array types, boolean localOnly)
            throws SQLException {
        try (PreparedStatement query = connection.prepareStatement("""
                WITH RECURSIVE environment(id, parent, distance, path) AS (
                    SELECT room.id, room.location_id, 0, ARRAY[room.id]
                    FROM objects a JOIN objects room ON room.id=a.location_id WHERE a.id=?
                    UNION ALL
                    SELECT o.id, o.location_id, e.distance+1, e.path || o.id
                    FROM environment e JOIN objects o ON o.id=e.parent
                    WHERE NOT o.id=ANY(e.path) AND cardinality(e.path)<256
                ), sources(id, distance) AS (
                    SELECT id, distance FROM environment
                    UNION ALL
                    SELECT id, 0 FROM objects WHERE id=?
                    UNION ALL
                    SELECT item.id, 0 FROM objects actor
                    JOIN objects item ON item.location_id IN (actor.id, actor.location_id)
                    WHERE actor.id=? AND item.object_type='THING'
                )
                SELECT DISTINCT exit.id, sources.distance, EXISTS (
                    SELECT 1 FROM capability_grants g WHERE g.principal_id=exit.id
                      AND g.capability='exit.dispatch_priority' AND g.scope_kind='GLOBAL') AS priority
                FROM sources JOIN objects exit ON exit.location_id=sources.id AND exit.object_type='EXIT'
                WHERE EXISTS (SELECT 1 FROM unnest(string_to_array(exit.name, ';')) alias
                              WHERE lower(trim(alias))=lower(?))
                  AND exit.object_type=ANY(?)
                  AND (NOT ? OR exit.location_id IN (?, (SELECT location_id FROM objects WHERE id=?)))
                ORDER BY priority DESC, sources.distance, exit.id
                """)) {
            query.setObject(1, actor);
            query.setObject(2, actor);
            query.setObject(3, actor);
            query.setString(4, name);
            query.setArray(5, types);
            query.setBoolean(6, localOnly);
            query.setObject(7, actor);
            query.setObject(8, actor);
            try (ResultSet rows = query.executeQuery()) {
                if (!rows.next()) return new Target(null, "I don't see that here.");
                UUID id = rows.getObject(1, UUID.class);
                int distance = rows.getInt(2);
                boolean priority = rows.getBoolean(3);
                return rows.next() && rows.getInt(2) == distance && rows.getBoolean(3) == priority
                        ? new Target(null, "I don't know which one you mean.") : new Target(id, null);
            }
        }
    }

    private static Target playerName(Connection connection, UUID actor, String name, Array types,
            boolean wizardAuthority) throws SQLException {
        if (!wizardAuthority) return new Target(null, "I don't see that here.");
        try (PreparedStatement query = connection.prepareStatement("""
                SELECT p.id FROM objects p JOIN objects actor ON actor.id=?
                WHERE p.object_type='PERSONA' AND lower(p.name)=lower(?)
                  AND actor.object_type='PERSONA' AND 'WIZARD'::object_flag_enum=ANY(actor.flags)
                  AND NOT 'QUELL'::object_flag_enum=ANY(actor.flags)
                  AND p.object_type=ANY(?)
                """)) {
            query.setObject(1, actor);
            query.setString(2, name.trim());
            query.setArray(3, types);
            try (ResultSet rows = query.executeQuery()) {
                return rows.next() ? new Target(rows.getObject(1, UUID.class), null)
                        : new Target(null, "I don't see that here.");
            }
        }
    }

    private static Target partialName(Connection connection, UUID actor, String name, Array types) throws SQLException {
        try (PreparedStatement query = connection.prepareStatement("""
                SELECT o.id FROM objects o JOIN objects actor ON actor.id=?
                WHERE o.object_type NOT IN ('ROOM', 'USER', 'EXIT')
                  AND o.location_id IN (actor.id, actor.location_id)
                  AND EXISTS (
                    SELECT 1 FROM generate_series(1, char_length(o.name)) AS position(start)
                    WHERE (start=1 OR substr(o.name, start-1, 2) ~ '[^[:alnum:]][[:alnum:]]')
                      AND starts_with(substr(lower(o.name), start), lower(?)))
                  AND o.object_type=ANY(?)
                ORDER BY o.id
                """)) {
            query.setObject(1, actor);
            query.setString(2, name);
            query.setArray(3, types);
            try (ResultSet rows = query.executeQuery()) {
                if (!rows.next()) return new Target(null, "I don't see that here.");
                UUID id = rows.getObject(1, UUID.class);
                return rows.next() ? new Target(null, "I don't know which one you mean.") : new Target(id, null);
            }
        }
    }

    private static PropertyTree properties(Connection connection, UUID actor, UUID object,
            WorldAuthorization authorization, ObjectInformation information) throws SQLException {
        PropertyTree tree = new PropertyTree();
        try (PreparedStatement query = connection.prepareStatement("""
                SELECT p.prop_path, p.prop_type,
                       CASE p.prop_type
                         WHEN 'STRING' THEN p.prop_text
                         WHEN 'INTEGER' THEN p.prop_integer::text
                         WHEN 'FLOAT' THEN p.prop_float::text
                         WHEN 'BOOLEAN' THEN p.prop_boolean::text
                         WHEN 'ARRAY' THEN p.prop_json::text
                         WHEN 'DICTIONARY' THEN p.prop_json::text
                       END,
                       ref.name, ref.dbref, ref.object_type, array_to_string(ref.flags, ' '),
                       p.prop_reference_id, lower(p.prop_path)
                FROM object_properties p
                LEFT JOIN objects ref ON ref.id = p.prop_reference_id
                WHERE p.object_id = ? ORDER BY p.prop_path
                """)) {
            query.setObject(1, object);
            try (ResultSet rows = query.executeQuery()) {
                while (rows.next()) {
                    if (!authorization.allowsProperty(connection, actor, object, rows.getString(1), "read_property")) {
                        continue;
                    }
                    String type = rows.getString(2);
                    String value = rows.getString(3);
                    if (type.equals("REFERENCE")) {
                        value = relatedObject(information, rows, 4, 8);
                        if (value == null) {
                            value = rows.getString(8) + " (missing)";
                        }
                    }
                    tree.add(rows.getString(1), rows.getString(9), new PropertyTree.Value(type, value));
                }
            }
        }
        return tree;
    }

    private static String formatProperty(PropertyTree.Entry entry) {
        String path = entry.path() + (entry.directory() ? "/" : "");
        if (entry.value() == null) {
            return "dir " + path + ":(no value)";
        }
        String type = switch (entry.value().type()) {
            case "STRING" -> "str";
            case "INTEGER" -> "int";
            case "FLOAT" -> "flt";
            case "BOOLEAN" -> "bool";
            case "REFERENCE" -> "ref";
            case "ARRAY" -> "arr";
            case "DICTIONARY" -> "dict";
            default -> throw new IllegalStateException("Unknown property type: " + entry.value().type());
        };
        return type + " " + path + ":" + entry.value().text();
    }

    private static List<String> objectDetails(Connection connection, UUID actor, UUID object,
            WorldAuthorization authorization, ObjectInformation information) throws SQLException {
        List<String> output = new ArrayList<>();
        String type;
        String location;
        String home;
        String dropTo;
        try (PreparedStatement query = connection.prepareStatement("""
                SELECT o.name, o.dbref, o.object_type, array_to_string(o.flags, ' '),
                       owner.name, owner.object_type,
                       location.name, location.dbref,
                       o.created_at, o.updated_at, o.last_used_at, o.use_count,
                       d.prop_type, d.prop_text,
                       home.name, home.dbref, home.object_type,
                       dropto.name, dropto.dbref, dropto.object_type, location.object_type,
                       array_to_string(location.flags, ' '),
                       array_to_string(home.flags, ' '), array_to_string(dropto.flags, ' '),
                       location.id, home.id, dropto.id, remote.prop_type, remote.prop_text
                FROM objects o
                LEFT JOIN objects owner ON owner.id=o.owner_id
                LEFT JOIN objects location ON location.id=o.location_id
                LEFT JOIN object_properties d ON d.object_id=o.id AND lower(d.prop_path)='/_/de'
                LEFT JOIN object_properties remote ON remote.object_id=o.id AND lower(remote.prop_path)='/_/rde'
                LEFT JOIN personas p ON p.object_id=o.id
                LEFT JOIN things t ON t.object_id=o.id
                LEFT JOIN rooms r ON r.object_id=o.id
                LEFT JOIN objects home ON home.id=COALESCE(p.home_id, t.home_id)
                LEFT JOIN objects dropto ON dropto.id=r.drop_to_id
                WHERE o.id=?
                """)) {
            query.setObject(1, object);
            try (ResultSet rows = query.executeQuery()) {
                if (!rows.next()) {
                    throw new SQLException("Examined object no longer exists");
                }
                type = rows.getString(3);
                String owner = "USER".equals(rows.getString(6)) ? "(account hidden)" : rows.getString(5);
                UUID locationId = rows.getObject(25, UUID.class);
                location = rows.getString(7) == null ? "(none)" : "USER".equals(rows.getString(21))
                        ? "(account hidden)" : information.read(locationId, ObjectInformation.Operation.UNPARSE)
                                .orElseThrow().value();
                home = relatedObject(information, rows, 15, 26);
                dropTo = relatedObject(information, rows, 18, 27);
                String header = unparse(rows.getString(1), rows.getLong(2), type, rows.getString(4));
                if (owner != null) {
                    header += "  Owner: " + owner;
                }
                if (type.equals("ROOM")) {
                    header += "  Parent: " + location;
                }
                output.add(header);
                output.add("Type: " + type + "  Flags: " + rows.getString(4));
                output.add("UUID: " + object);
                boolean canReadDescription = authorization.allowsProperty(
                        connection, actor, object, "/_/de", "read_property");
                if (canReadDescription && "STRING".equals(rows.getString(13))) {
                    output.add(rows.getString(14));
                } else if (canReadDescription && rows.getString(13) != null) {
                    output.add("Description property is not a string.");
                }
                boolean canReadRemoteDescription = authorization.allowsProperty(
                        connection, actor, object, "/_/rde", "read_property");
                if (canReadRemoteDescription && "STRING".equals(rows.getString(28))) {
                    output.add("Remote description: " + rows.getString(29));
                } else if (canReadRemoteDescription && rows.getString(28) != null) {
                    output.add("Remote description property is not a string.");
                }
                output.add("Created:  " + time(rows, 9));
                output.add("Modified: " + time(rows, 10));
                output.add("Lastused: " + time(rows, 11));
                output.add("Usecount: " + rows.getLong(12));
                output.add("[ Use 'examine <object>=/' to list root properties. ]");
            }
        }
        appendContents(connection, object, type, output, information);
        if (type.equals("ROOM") && dropTo != null) {
            output.add("Dropped objects go to: " + dropTo);
        }
        if ((type.equals("PERSONA") || type.equals("THING")) && home != null) {
            output.add("Home: " + home);
        }
        if (!type.equals("ROOM") && !type.equals("GROUP")) {
            output.add((type.equals("EXIT") ? "Source: " : "Location: ") + location);
        }
        if (type.equals("EXIT")) {
            appendDestinations(connection, object, output, information);
        }
        List<String> permissions = PermissionInspection.direct(connection, actor, object, authorization);
        if (!permissions.isEmpty()) {
            output.add("Direct permission rules:");
            output.addAll(permissions);
        }
        List<String> gates = PolicyGates.direct(connection, actor, object, authorization);
        if (!gates.isEmpty()) {
            output.add("Direct envprop gate rules:");
            output.addAll(gates);
        }
        return output;
    }

    private static String relatedObject(ObjectInformation information, ResultSet rows, int column, int idColumn)
            throws SQLException {
        String name = rows.getString(column);
        if (name == null) {
            return null;
        }
        if ("USER".equals(rows.getString(column + 2))) {
            return "(account hidden)";
        }
        return information.read(rows.getObject(idColumn, UUID.class), ObjectInformation.Operation.UNPARSE)
                .orElseThrow().value();
    }

    static String unparse(String name, long dbref, String type, String flags) {
        StringBuilder result = new StringBuilder(name).append("(#").append(dbref).append(type.charAt(0));
        String[] parts = flags.split(" ");
        Arrays.sort(parts);
        for (String flag : parts) {
            if (!flag.isEmpty()) {
                result.append(flag.charAt(0));
            }
        }
        return result.append(')').toString();
    }

    private static String time(ResultSet rows, int column) throws SQLException {
        return TIMESTAMP.format(rows.getTimestamp(column).toInstant().atZone(ZoneId.systemDefault()));
    }

    private static void appendContents(Connection connection, UUID object, String type, List<String> output,
            ObjectInformation information)
            throws SQLException {
        List<String> contents = new ArrayList<>();
        List<String> exits = new ArrayList<>();
        try (PreparedStatement query = connection.prepareStatement("""
                SELECT id, object_type FROM objects
                WHERE location_id=? AND object_type NOT IN ('ROOM', 'USER')
                ORDER BY location_order DESC, id LIMIT 4097
                """)) {
            query.setObject(1, object);
            try (ResultSet rows = query.executeQuery()) {
                while (rows.next()) {
                    if (contents.size() + exits.size() >= ObjectInformation.MAX_RESULTS) {
                        throw new IllegalArgumentException("Object information limit exceeded.");
                    }
                    String item = information.read(rows.getObject(1, UUID.class), ObjectInformation.Operation.UNPARSE)
                            .orElseThrow().value();
                    (rows.getString(2).equals("EXIT") ? exits : contents).add(item);
                }
            }
        }
        if (!contents.isEmpty()) {
            output.add(type.equals("PERSONA") ? "Carrying:" : "Contents:");
            output.addAll(contents);
        }
        if (!exits.isEmpty()) {
            output.add(type.equals("ROOM") ? "Exits:" : "Actions/exits:");
            output.addAll(exits);
        } else if (type.equals("ROOM")) {
            output.add("No exits.");
        } else if (type.equals("PERSONA") || type.equals("THING")) {
            output.add("No actions attached.");
        }
    }

    private static void appendDestinations(Connection connection, UUID object, List<String> output,
            ObjectInformation information)
            throws SQLException {
        try (PreparedStatement query = connection.prepareStatement("""
                SELECT l.destination_kind, d.name, d.dbref, d.object_type, d.id
                FROM exit_links l LEFT JOIN objects d ON d.id=l.destination_id
                WHERE l.exit_id=? ORDER BY l.link_order LIMIT 4097
                """)) {
            query.setObject(1, object);
            try (ResultSet rows = query.executeQuery()) {
                int count = 0;
                while (rows.next()) {
                    if (++count > ObjectInformation.MAX_RESULTS) {
                        throw new IllegalArgumentException("Object information limit exceeded.");
                    }
                    output.add("Destination: " + (rows.getString(1).equals("HOME")
                            ? "*HOME*" : relatedObject(information, rows, 2, 5)));
                }
            }
        }
    }
}
