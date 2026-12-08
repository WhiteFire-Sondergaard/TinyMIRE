package org.tinymire;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;

final class Building {
    private record ObjectInfo(UUID id, String type, String name, long dbref, String flags,
            UUID location, UUID owner) {
        String display() {
            return ObjectExamination.unparse(name, dbref, type, flags);
        }
    }

    private record Destination(boolean home, UUID id) { }

    private Building() { }

    static void lockStructure(Connection connection) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("SELECT pg_advisory_xact_lock(1414348114, 2)")) {
            statement.execute();
        }
    }

    static String apply(Connection connection, UUID actor, String command, String argument,
            WorldAuthorization authorization) throws SQLException {
        String[] parts = argument.split("=", -1);
        if (parts.length > 2) {
            throw new IllegalArgumentException("Registration and additional '=' arguments are not implemented.");
        }
        String first = parts[0].trim();
        String second = parts.length == 2 ? parts[1].trim() : "";
        if (Set.of("@dig", "@create", "@open", "@action").contains(command)) {
            authorize(connection, authorization, actor, actor, "build.create");
        }
        return switch (command) {
            case "@dig" -> dig(connection, actor, first, second, authorization);
            case "@create" -> createThing(connection, actor, first, second, authorization);
            case "@open" -> createExit(connection, actor, first, second, true, authorization);
            case "@action" -> createExit(connection, actor, first, second, false, authorization);
            case "@link" -> link(connection, actor, first, second, authorization);
            case "@unlink" -> {
                if (parts.length != 1) {
                    throw new IllegalArgumentException("Use @unlink <object>.");
                }
                yield unlink(connection, actor, first, authorization);
            }
            case "@attach" -> attach(connection, actor, first, second, authorization);
            case "@teleport" -> teleport(connection, actor, first, second, parts.length == 2, authorization);
            case "@name" -> {
                if (parts.length != 2) throw new IllegalArgumentException("Use @name <object>=<name>.");
                yield rename(connection, actor, first, second, authorization);
            }
            case "@chown" -> chown(connection, actor, first,
                    parts.length == 1 ? "me" : required(second, "Specify a new owner."), authorization);
            default -> throw new IllegalArgumentException("Unknown building command.");
        };
    }

    private static String rename(Connection connection, UUID actor, String name, String replacement,
            WorldAuthorization authorization) throws SQLException {
        ObjectInfo target = resolve(connection, actor, required(name, "Specify an object to rename."),
                World.ObjectType.values());
        if (target.type().equals("PERSONA")) {
            throw new IllegalArgumentException("Renaming personas is not supported.");
        }
        authorize(connection, authorization, actor, target.id(), "rename");
        replacement = validName(replacement, target.type().equals("EXIT"));
        try (PreparedStatement update = connection.prepareStatement(
                "UPDATE objects SET name=?, updated_at=clock_timestamp() WHERE id=?")) {
            update.setString(1, replacement);
            update.setObject(2, target.id());
            if (update.executeUpdate() != 1) throw new SQLException("Rename target no longer exists");
        }
        return "Name set.";
    }

    private static String chown(Connection connection, UUID actor, String name, String ownerName,
            WorldAuthorization authorization) throws SQLException {
        authorize(connection, authorization, actor, actor, "chown");
        ObjectInfo target = resolve(connection, actor, required(name, "Specify an object to change ownership."),
                World.ObjectType.ROOM, World.ObjectType.THING, World.ObjectType.EXIT,
                World.ObjectType.SCRIPT, World.ObjectType.GROUP);
        String selector = ownerName.equalsIgnoreCase("me") || ownerName.equalsIgnoreCase("here")
                || ownerName.startsWith("#") || ownerName.startsWith("$") || ownerName.startsWith("*")
                ? ownerName : "*" + ownerName;
        ObjectInfo owner = resolve(connection, actor, selector, World.ObjectType.PERSONA);
        try (PreparedStatement query = connection.prepareStatement("""
                SELECT 1 FROM personas p JOIN objects o ON o.id=p.object_id
                JOIN users u ON u.object_id=o.owner_id
                WHERE p.object_id=? AND p.is_active AND u.is_active
                """)) {
            query.setObject(1, owner.id());
            try (ResultSet rows = query.executeQuery()) {
                if (!rows.next()) {
                    throw new IllegalArgumentException("The new owner must be an active persona with an active account.");
                }
            }
        }
        CapabilityAudit.setActor(connection, actor);
        PropertyGrants.setActor(connection, actor);
        try (PreparedStatement update = connection.prepareStatement(
                "UPDATE objects SET owner_id=?, updated_at=clock_timestamp() WHERE id=?")) {
            update.setObject(1, owner.id());
            update.setObject(2, target.id());
            if (update.executeUpdate() != 1) throw new SQLException("Ownership target no longer exists");
        }
        return "Owner changed.";
    }

    private static String dig(Connection connection, UUID actor, String name, String parentName,
            WorldAuthorization authorization) throws SQLException {
        name = validName(name, false);
        ObjectInfo parent = parentName.isEmpty()
                ? object(connection, defaultParent(connection, actor))
                : resolve(connection, actor, parentName, World.ObjectType.ROOM);
        requireType(parent, "ROOM");
        if (!parentName.isEmpty()) {
            authorize(connection, authorization, actor, parent.id(), "create_room");
        }
        UUID id = create(connection, actor, "ROOM", name, parent.id());
        insertDetail(connection, "rooms", id, null);
        return "Room created: " + object(connection, id).display() + ".";
    }

    private static String createThing(Connection connection, UUID actor, String name, String cost,
            WorldAuthorization authorization) throws SQLException {
        name = validName(name, false);
        if (!cost.isEmpty()) {
            throw new IllegalArgumentException("Object costs and registration are not implemented.");
        }
        ObjectInfo persona = object(connection, actor);
        UUID id = create(connection, actor, "THING", name, actor);
        insertDetail(connection, "things", id, persona.location());
        return "Thing created: " + object(connection, id).display() + ".";
    }

    private static String createExit(Connection connection, UUID actor, String name, String second,
            boolean open, WorldAuthorization authorization) throws SQLException {
        name = validName(name, true);
        ObjectInfo source = open ? object(connection, object(connection, actor).location())
                : resolve(connection, actor, required(second, "Specify an action source."),
                        World.ObjectType.ROOM, World.ObjectType.THING, World.ObjectType.PERSONA);
        requireType(source, "ROOM", "THING", "PERSONA");
        authorize(connection, authorization, actor, source.id(), "create_exit");
        UUID id = create(connection, actor, "EXIT", name, source.id());
        insertDetail(connection, "exits", id, null);
        if (open && !second.isEmpty()) {
            authorize(connection, authorization, actor, id, "link");
            linkExit(connection, actor, id, second, authorization);
        }
        return (open ? "Exit created: " : "Action created: ") + object(connection, id).display() + ".";
    }

    private static String link(Connection connection, UUID actor, String name, String destination,
            WorldAuthorization authorization) throws SQLException {
        ObjectInfo target = resolve(connection, actor, required(name, "Specify an object to link."),
                World.ObjectType.EXIT, World.ObjectType.ROOM, World.ObjectType.THING, World.ObjectType.PERSONA);
        required(destination, "Specify a link destination.");
        authorize(connection, authorization, actor, target.id(), "link");
        if (target.type().equals("EXIT")) {
            linkExit(connection, actor, target.id(), destination, authorization);
            return "Exit linked.";
        }
        if (destination.indexOf(';') >= 0) {
            throw new IllegalArgumentException("Only exits support multiple destinations.");
        }
        if (destination.equalsIgnoreCase("home")) {
            throw new IllegalArgumentException("HOME is only supported as an exit destination.");
        }
        ObjectInfo dest = target.type().equals("THING")
                ? resolve(connection, actor, destination,
                        World.ObjectType.ROOM, World.ObjectType.THING, World.ObjectType.PERSONA)
                : resolve(connection, actor, destination, World.ObjectType.ROOM);
        authorize(connection, authorization, actor, dest.id(), "link_destination");
        switch (target.type()) {
            case "ROOM" -> {
                requireType(dest, "ROOM");
                if (target.id().equals(dest.id())) {
                    throw new IllegalArgumentException("A room cannot drop objects to itself.");
                }
                updateReference(connection, "rooms", "drop_to_id", target.id(), dest.id());
                return "Dropto set.";
            }
            case "THING" -> {
                requireType(dest, "ROOM", "THING", "PERSONA");
                ensureNoContainmentCycle(connection, target.id(), dest.id());
                updateReference(connection, "things", "home_id", target.id(), dest.id());
                return "Home set.";
            }
            case "PERSONA" -> {
                requireType(dest, "ROOM");
                updateReference(connection, "personas", "home_id", target.id(), dest.id());
                return "Home set.";
            }
            default -> throw new IllegalArgumentException("That object type cannot be linked.");
        }
    }

    private static void linkExit(Connection connection, UUID actor, UUID exit, String input,
            WorldAuthorization authorization) throws SQLException {
        try (PreparedStatement check = connection.prepareStatement("SELECT 1 FROM exit_links WHERE exit_id=?")) {
            check.setObject(1, exit);
            try (ResultSet rows = check.executeQuery()) {
                if (rows.next()) {
                    throw new IllegalArgumentException("That exit is already linked; unlink it first.");
                }
            }
        }
        List<Destination> destinations = new ArrayList<>();
        for (String part : input.split(";", -1)) {
            String name = required(part.trim(), "A link destination is empty.");
            if (name.equalsIgnoreCase("HOME")) {
                destinations.add(new Destination(true, null));
            } else {
                ObjectInfo target = resolve(connection, actor, name, World.ObjectType.ROOM,
                        World.ObjectType.THING, World.ObjectType.PERSONA, World.ObjectType.SCRIPT, World.ObjectType.EXIT);
                requireType(target, "ROOM", "THING", "PERSONA", "SCRIPT", "EXIT");
                authorize(connection, authorization, actor, target.id(), "exit_destination");
                if (target.type().equals("EXIT") && exitReaches(connection, target.id(), exit)) {
                    throw new IllegalArgumentException("That link would create an exit loop.");
                }
                destinations.add(new Destination(false, target.id()));
            }
        }
        try (PreparedStatement insert = connection.prepareStatement("""
                INSERT INTO exit_links (exit_id, destination_kind, destination_id, link_order)
                VALUES (?, ?, ?, ?)
                """)) {
            for (int i = 0; i < destinations.size(); i++) {
                Destination destination = destinations.get(i);
                insert.setObject(1, exit);
                insert.setString(2, destination.home() ? "HOME" : "OBJECT");
                insert.setObject(3, destination.id());
                insert.setInt(4, i);
                insert.addBatch();
            }
            insert.executeBatch();
        }
        touch(connection, exit);
    }

    private static String unlink(Connection connection, UUID actor, String name,
            WorldAuthorization authorization) throws SQLException {
        ObjectInfo target = resolve(connection, actor, required(name, "Specify an object to unlink."),
                World.ObjectType.EXIT, World.ObjectType.ROOM, World.ObjectType.THING, World.ObjectType.PERSONA);
        authorize(connection, authorization, actor, target.id(), "unlink");
        switch (target.type()) {
            case "EXIT" -> {
                try (PreparedStatement delete = connection.prepareStatement("DELETE FROM exit_links WHERE exit_id=?")) {
                    delete.setObject(1, target.id());
                    delete.executeUpdate();
                }
                touch(connection, target.id());
                return "Exit unlinked.";
            }
            case "ROOM" -> {
                updateReference(connection, "rooms", "drop_to_id", target.id(), null);
                return "Dropto removed.";
            }
            case "PERSONA" -> {
                updateReference(connection, "personas", "home_id", target.id(), setting(connection, "player_start_id"));
                return "Home reset to the player start room.";
            }
            case "THING" -> {
                ObjectInfo owner = object(connection, target.owner());
                UUID home = owner.type().equals("GROUP") ? owner.owner() : owner.id();
                if (home == null) {
                    throw new IllegalArgumentException("Thing owner has no persona for a home.");
                }
                updateReference(connection, "things", "home_id", target.id(), home);
                return "Home reset to the owning persona.";
            }
            default -> throw new IllegalArgumentException("That object type cannot be unlinked.");
        }
    }

    private static String attach(Connection connection, UUID actor, String name, String sourceName,
            WorldAuthorization authorization) throws SQLException {
        ObjectInfo action = resolve(connection, actor, required(name, "Specify an action."), World.ObjectType.EXIT);
        ObjectInfo source = resolve(connection, actor, required(sourceName, "Specify an action source."),
                World.ObjectType.ROOM, World.ObjectType.THING, World.ObjectType.PERSONA);
        requireType(action, "EXIT");
        requireType(source, "ROOM", "THING", "PERSONA");
        authorize(connection, authorization, actor, action.id(), "attach");
        authorize(connection, authorization, actor, source.id(), "attach");
        updateLocation(connection, action.id(), source.id());
        return "Action attached.";
    }

    private static String teleport(Connection connection, UUID actor, String first, String second, boolean hasEquals,
            WorldAuthorization authorization) throws SQLException {
        ObjectInfo target = hasEquals ? resolve(connection, actor, required(first, "Specify an object to teleport."),
                World.ObjectType.PERSONA, World.ObjectType.THING, World.ObjectType.SCRIPT, World.ObjectType.ROOM)
                : object(connection, actor);
        String name = required(hasEquals ? second : first, "Specify a destination.");
        ObjectInfo destination = name.equalsIgnoreCase("HOME")
                ? object(connection, home(connection, target))
                : target.type().equals("THING") || target.type().equals("SCRIPT")
                        ? resolve(connection, actor, name,
                                World.ObjectType.ROOM, World.ObjectType.THING, World.ObjectType.PERSONA)
                        : resolve(connection, actor, name, World.ObjectType.ROOM);
        switch (target.type()) {
            case "PERSONA" -> requireType(destination, "ROOM");
            case "THING", "SCRIPT" -> requireType(destination, "ROOM", "THING", "PERSONA");
            case "ROOM" -> {
                requireType(destination, "ROOM");
                if (target.id().equals(setting(connection, "global_room_id"))) {
                    throw new IllegalArgumentException("The global environment cannot be moved.");
                }
            }
            default -> throw new IllegalArgumentException("Use @attach to move an exit; this object cannot be teleported.");
        }
        authorize(connection, authorization, actor, target.id(), "teleport");
        if (target.type().equals("PERSONA")) {
            authorize(connection, authorization, actor, target.location(), "teleport_destination");
        }
        authorize(connection, authorization, actor, destination.id(), "teleport_destination");
        ensureNoContainmentCycle(connection, target.id(), destination.id());
        updateLocation(connection, target.id(), destination.id());
        return target.type().equals("ROOM") ? "Parent set." : "Teleported.";
    }

    private static UUID home(Connection connection, ObjectInfo object) throws SQLException {
        return switch (object.type()) {
            case "ROOM" -> setting(connection, "global_room_id");
            case "PERSONA", "THING" -> {
                String table = object.type().equals("PERSONA") ? "personas" : "things";
                try (PreparedStatement query = connection.prepareStatement(
                        "SELECT home_id FROM " + table + " WHERE object_id=?")) {
                    query.setObject(1, object.id());
                    try (ResultSet rows = query.executeQuery()) {
                        if (!rows.next()) {
                            throw new SQLException("Object has no home row");
                        }
                        yield rows.getObject(1, UUID.class);
                    }
                }
            }
            case "SCRIPT" -> object.owner();
            default -> throw new IllegalArgumentException("That object has no supported home.");
        };
    }

    private static UUID defaultParent(Connection connection, UUID actor) throws SQLException {
        try (PreparedStatement query = connection.prepareStatement("""
                WITH RECURSIVE ancestors(id, location_id, flags, seen, depth) AS (
                    SELECT p.id, p.location_id, p.flags, ARRAY[p.id], 0
                    FROM objects a JOIN objects r ON r.id=a.location_id
                    JOIN objects p ON p.id=r.location_id AND p.object_type='ROOM' WHERE a.id=?
                    UNION ALL
                    SELECT p.id, p.location_id, p.flags, a.seen || p.id, a.depth + 1
                    FROM ancestors a JOIN objects p ON p.id=a.location_id AND p.object_type='ROOM'
                    WHERE NOT p.id=ANY(a.seen)
                )
                SELECT id FROM ancestors WHERE 'ABODE'::object_flag_enum=ANY(flags) ORDER BY depth LIMIT 1
                """)) {
            query.setObject(1, actor);
            try (ResultSet rows = query.executeQuery()) {
                if (rows.next()) {
                    return rows.getObject(1, UUID.class);
                }
            }
        }
        return setting(connection, "global_room_id");
    }

    private static UUID setting(Connection connection, String field) throws SQLException {
        try (PreparedStatement query = connection.prepareStatement(
                "SELECT " + field + " FROM world_settings WHERE singleton");
                ResultSet rows = query.executeQuery()) {
            if (!rows.next()) {
                throw new IllegalArgumentException("World settings are missing.");
            }
            return rows.getObject(1, UUID.class);
        }
    }

    private static void ensureNoContainmentCycle(Connection connection, UUID object, UUID destination)
            throws SQLException {
        try (PreparedStatement query = connection.prepareStatement("""
                WITH RECURSIVE ancestors(id, location_id) AS (
                    SELECT id, location_id FROM objects WHERE id=?
                    UNION
                    SELECT o.id, o.location_id FROM objects o JOIN ancestors a ON o.id=a.location_id
                ) SELECT EXISTS (SELECT 1 FROM ancestors WHERE id=?)
                """)) {
            query.setObject(1, destination);
            query.setObject(2, object);
            try (ResultSet rows = query.executeQuery()) {
                rows.next();
                if (rows.getBoolean(1)) {
                    throw new IllegalArgumentException("That would create a containment loop.");
                }
            }
        }
    }

    private static boolean exitReaches(Connection connection, UUID start, UUID target) throws SQLException {
        try (PreparedStatement query = connection.prepareStatement("""
                WITH RECURSIVE reachable(id) AS (
                    SELECT CAST(? AS uuid)
                    UNION
                    SELECT l.destination_id FROM reachable r JOIN exit_links l ON l.exit_id=r.id
                    WHERE l.destination_kind='OBJECT'
                ) SELECT EXISTS (SELECT 1 FROM reachable WHERE id=?)
                """)) {
            query.setObject(1, start);
            query.setObject(2, target);
            try (ResultSet rows = query.executeQuery()) {
                rows.next();
                return rows.getBoolean(1);
            }
        }
    }

    static UUID create(Connection connection, UUID actor, String type, String name, UUID location)
            throws SQLException {
        try (PreparedStatement insert = connection.prepareStatement("""
                INSERT INTO objects (object_type, name, owner_id, location_id)
                VALUES (CAST(? AS object_type_enum), ?, ?, ?) RETURNING id
                """)) {
            insert.setString(1, type);
            insert.setString(2, name);
            insert.setObject(3, actor);
            insert.setObject(4, location);
            try (ResultSet rows = insert.executeQuery()) {
                rows.next();
                return rows.getObject(1, UUID.class);
            }
        }
    }

    static void insertDetail(Connection connection, String table, UUID id, UUID home) throws SQLException {
        String columns = home == null ? "(object_id) VALUES (?)" : "(object_id, home_id) VALUES (?, ?)";
        try (PreparedStatement insert = connection.prepareStatement("INSERT INTO " + table + " " + columns)) {
            insert.setObject(1, id);
            if (home != null) {
                insert.setObject(2, home);
            }
            insert.executeUpdate();
        }
    }

    private static void updateReference(Connection connection, String table, String column, UUID id, UUID value)
            throws SQLException {
        try (PreparedStatement update = connection.prepareStatement(
                "UPDATE " + table + " SET " + column + "=? WHERE object_id=?")) {
            update.setObject(1, value);
            update.setObject(2, id);
            if (update.executeUpdate() != 1) {
                throw new SQLException("Object detail row is missing");
            }
        }
        touch(connection, id);
    }

    private static void updateLocation(Connection connection, UUID id, UUID destination) throws SQLException {
        try (PreparedStatement update = connection.prepareStatement(
                "UPDATE objects SET location_id=?, updated_at=clock_timestamp() WHERE id=?")) {
            update.setObject(1, destination);
            update.setObject(2, id);
            if (update.executeUpdate() != 1) {
                throw new SQLException("Object no longer exists");
            }
        }
    }

    private static void touch(Connection connection, UUID id) throws SQLException {
        try (PreparedStatement update = connection.prepareStatement(
                "UPDATE objects SET updated_at=clock_timestamp() WHERE id=?")) {
            update.setObject(1, id);
            update.executeUpdate();
        }
    }

    private static ObjectInfo resolve(Connection connection, UUID actor, String name, World.ObjectType... types)
            throws SQLException {
        ObjectExamination.Target target = ObjectExamination.resolve(connection, actor, name, Set.of(types));
        if (target.error() != null) {
            throw new IllegalArgumentException(target.error());
        }
        return object(connection, target.id());
    }

    private static ObjectInfo object(Connection connection, UUID id) throws SQLException {
        try (PreparedStatement query = connection.prepareStatement("""
                SELECT object_type, name, dbref, array_to_string(flags, ' '), location_id, owner_id
                FROM objects WHERE id=?
                """)) {
            query.setObject(1, id);
            try (ResultSet rows = query.executeQuery()) {
                if (!rows.next()) {
                    throw new IllegalArgumentException("Object no longer exists.");
                }
                return new ObjectInfo(id, rows.getString(1), rows.getString(2), rows.getLong(3),
                        rows.getString(4), rows.getObject(5, UUID.class), rows.getObject(6, UUID.class));
            }
        }
    }

    private static void authorize(Connection connection, WorldAuthorization authorization, UUID actor, UUID target,
            String action) throws SQLException {
        if (!authorization.allows(connection, actor, target, action)) {
            throw new IllegalArgumentException("Permission denied.");
        }
    }

    private static void requireType(ObjectInfo object, String... allowed) {
        if (!Set.of(allowed).contains(object.type())) {
            throw new IllegalArgumentException("Unsupported object type: " + object.type() + ".");
        }
    }

    private static String required(String value, String message) {
        if (value.isEmpty()) {
            throw new IllegalArgumentException(message);
        }
        return value;
    }

    static String validName(String name, boolean aliases) {
        required(name, "Specify an object name.");
        if (name.indexOf('=') >= 0 || name.indexOf('\r') >= 0) {
            throw new IllegalArgumentException("Invalid object name or exit alias.");
        }
        String[] parts = aliases ? name.split(";", -1) : new String[] {name};
        for (String part : parts) {
            String word = part.trim();
            if (word.isEmpty() || word.startsWith("#") || word.startsWith("$") || word.startsWith("*")
                    || word.startsWith("!") || word.equalsIgnoreCase("me") || word.equalsIgnoreCase("here")
                    || word.equalsIgnoreCase("home") || word.indexOf('&') >= 0 || word.indexOf('|') >= 0
                    || word.contains(" !")) {
                throw new IllegalArgumentException("Invalid object name or exit alias.");
            }
        }
        return name;
    }
}
