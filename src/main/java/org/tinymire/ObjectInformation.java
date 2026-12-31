package org.tinymire;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

final class ObjectInformation {
    static final int MAX_RESULTS = 4096;
    static final int MAX_BYTES = 256 * 1024;
    static final class Limit extends IllegalArgumentException {
        Limit() {
            super("Object information limit exceeded.");
        }
    }

    enum Operation {
        NAME, TYPE, DBREF, OWNER, LOCATION, CONTENTS, EXITS, FLAGS, DESTINATIONS, HOME, DROP_TO, UNPARSE
    }

    private record ObjectData(UUID id, String type, String name, long dbref, UUID owner, UUID location,
            String flags, String flagsJson, UUID home, UUID dropTo) { }

    private final Connection connection;
    private final WorldAuthorization authorization;
    private final UUID principal;
    private final UUID origin;

    ObjectInformation(Connection connection, WorldAuthorization authorization, UUID principal, UUID origin) {
        this.connection = connection;
        this.authorization = authorization;
        this.principal = principal;
        this.origin = origin;
    }

    boolean controls(UUID target) throws SQLException {
        return target != null && authorization.allows(connection, principal, target, "flag.ordinary");
    }

    private boolean grant(String capability, UUID target) throws SQLException {
        return target != null && authorization.hasCapability(connection, principal, capability, target);
    }

    private ObjectData object(UUID id) throws SQLException {
        try (PreparedStatement query = connection.prepareStatement("""
                SELECT o.object_type::text, o.name, o.dbref, o.owner_id, o.location_id,
                       array_to_string(o.flags, ' '), to_json(o.flags)::text,
                       COALESCE(p.home_id, t.home_id), r.drop_to_id
                FROM objects o
                LEFT JOIN personas p ON p.object_id=o.id
                LEFT JOIN things t ON t.object_id=o.id
                LEFT JOIN rooms r ON r.object_id=o.id
                WHERE o.id=? AND o.object_type <> 'USER'
                """)) {
            query.setObject(1, id);
            try (ResultSet rows = query.executeQuery()) {
                if (!rows.next()) throw new ScriptPermissionException("Object access denied.");
                return new ObjectData(id, rows.getString(1), rows.getString(2), rows.getLong(3),
                        rows.getObject(4, UUID.class), rows.getObject(5, UUID.class),
                        rows.getString(6), rows.getString(7), rows.getObject(8, UUID.class),
                        rows.getObject(9, UUID.class));
            }
        }
    }

    private boolean local(ObjectData target) throws SQLException {
        if (target.id().equals(origin)) return true;
        ObjectData source = object(origin);
        if (target.id().equals(source.location()) || target.location() != null
                && (target.location().equals(origin) || target.location().equals(source.location()))) {
            return true;
        }
        return controls(target.location());
    }

    private boolean linkedFromControlled(UUID target) throws SQLException {
        try (PreparedStatement query = connection.prepareStatement("""
                SELECT EXISTS (
                  SELECT 1 FROM objects source
                  LEFT JOIN objects owning_group
                    ON owning_group.id=source.owner_id AND owning_group.object_type='GROUP'
                  LEFT JOIN rooms r ON r.object_id=source.id
                  LEFT JOIN personas p ON p.object_id=source.id
                  LEFT JOIN things t ON t.object_id=source.id
                  WHERE (source.id=? OR source.owner_id=? OR owning_group.owner_id=?)
                    AND ((source.object_type='ROOM' AND (source.location_id=? OR r.drop_to_id=?))
                      OR p.home_id=? OR t.home_id=?
                      OR EXISTS (SELECT 1 FROM exit_links l
                                 WHERE l.exit_id=source.id AND l.destination_kind='OBJECT'
                                   AND l.destination_id=?)))
                """)) {
            for (int i = 1; i <= 3; i++) query.setObject(i, principal);
            for (int i = 4; i <= 8; i++) query.setObject(i, target);
            try (ResultSet rows = query.executeQuery()) {
                rows.next();
                return rows.getBoolean(1);
            }
        }
    }

    boolean canIdentity(UUID id) throws SQLException {
        ObjectData target = object(id);
        return canSeeDark(target)
                && (controls(id) || local(target) || linkedFromControlled(id) || grant("object.read_identity", id));
    }

    boolean canSeeDark(UUID id) throws SQLException {
        return canSeeDark(object(id));
    }

    private boolean canSeeDark(ObjectData target) throws SQLException {
        if (!(target.type().equals("THING") || target.type().equals("EXIT"))
                || !List.of(target.flags().split(" ")).contains("DARK")) return true;
        if (principal.equals(target.owner()) || authorization.allows(connection, principal, target.id(), "search.global")) {
            return true;
        }
        try (PreparedStatement query = connection.prepareStatement(
                "SELECT 1 FROM objects WHERE id=? AND object_type='GROUP' AND owner_id=?")) {
            query.setObject(1, target.owner());
            query.setObject(2, principal);
            try (ResultSet rows = query.executeQuery()) {
                return rows.next();
            }
        }
    }

    private boolean canFlags(ObjectData target) throws SQLException {
        return controls(target.id()) || grant("object.read_flags", target.id());
    }

    boolean canFlags(UUID id) throws SQLException {
        return canFlags(object(id));
    }

    private boolean hidden(UUID container) throws SQLException {
        return container != null && grant("object.hide_contents", container);
    }

    boolean locationVisible(UUID target, UUID container) throws SQLException {
        return container == null || !hidden(container) || controls(target) || controls(container)
                || grant("object.read_relationships", container);
    }

    private boolean canLocation(ObjectData target) throws SQLException {
        return (controls(target.id()) || local(target) || grant("object.read_relationships", target.id()))
                && locationVisible(target.id(), target.location());
    }

    private boolean localRoom(ObjectData target) throws SQLException {
        if (!target.type().equals("ROOM")) return false;
        return target.id().equals(origin) || target.id().equals(object(origin).location());
    }

    private boolean canCollection(ObjectData target, boolean contents) throws SQLException {
        boolean permitted = controls(target.id()) || grant("object.read_relationships", target.id())
                || localRoom(target);
        return permitted && (!contents || !hidden(target.id()) || controls(target.id())
                || grant("object.read_relationships", target.id()));
    }

    boolean canCollection(UUID id, boolean contents) throws SQLException {
        return canCollection(object(id), contents);
    }

    boolean canRelationships(UUID id) throws SQLException {
        return controls(id) || grant("object.read_relationships", id);
    }

    private void requireRelationships(ObjectData target) throws SQLException {
        if (!canRelationships(target.id())) {
            throw new ScriptPermissionException("Object access denied.");
        }
    }

    private Optional<DatabaseWorld.ScriptProperty> reference(UUID id) throws SQLException {
        if (id == null) return Optional.empty();
        try (PreparedStatement query = connection.prepareStatement(
                "SELECT 1 FROM objects WHERE id=? AND object_type <> 'USER'")) {
            query.setObject(1, id);
            try (ResultSet rows = query.executeQuery()) {
                return rows.next() ? value(PropertyCommand.Type.REFERENCE, id.toString()) : Optional.empty();
            }
        }
    }

    private static Optional<DatabaseWorld.ScriptProperty> value(PropertyCommand.Type type, String value) {
        if (value.getBytes(StandardCharsets.UTF_8).length > MAX_BYTES) throw new Limit();
        return Optional.of(new DatabaseWorld.ScriptProperty(type, value));
    }

    private Optional<DatabaseWorld.ScriptProperty> collection(ObjectData target, Operation operation)
            throws SQLException {
        if (operation == Operation.CONTENTS || operation == Operation.EXITS) {
            String filter = operation == Operation.CONTENTS
                    ? "o.object_type NOT IN ('ROOM', 'EXIT', 'USER')" : "o.object_type='EXIT'";
            try (PreparedStatement query = connection.prepareStatement("""
                    SELECT count(*), COALESCE(jsonb_agg('#' || id::text ORDER BY location_order DESC, id),
                                              '[]'::jsonb)::text
                    FROM (SELECT o.id, o.location_order FROM objects o
                          LEFT JOIN objects g ON g.id=o.owner_id AND g.object_type='GROUP'
                          WHERE o.location_id=? AND %s
                            AND (o.object_type NOT IN ('THING', 'EXIT')
                              OR NOT 'DARK'::object_flag_enum=ANY(o.flags)
                              OR o.owner_id=? OR g.owner_id=? OR ?)
                          ORDER BY o.location_order DESC, o.id LIMIT 4097) entries
                    """.formatted(filter))) {
                query.setObject(1, target.id());
                query.setObject(2, principal);
                query.setObject(3, principal);
                query.setBoolean(4, authorization.allows(connection, principal, target.id(), "search.global"));
                try (ResultSet rows = query.executeQuery()) {
                    rows.next();
                    if (rows.getLong(1) > MAX_RESULTS) throw new Limit();
                    return value(PropertyCommand.Type.ARRAY, rows.getString(2));
                }
            }
        }
        String sql = switch (operation) {
            case DESTINATIONS -> """
                    SELECT count(*), COALESCE(jsonb_agg(value ORDER BY link_order), '[]'::jsonb)::text
                    FROM (SELECT CASE WHEN l.destination_kind='HOME' THEN 'HOME'
                                      ELSE '#' || l.destination_id::text END AS value, l.link_order
                          FROM exit_links l LEFT JOIN objects d ON d.id=l.destination_id
                          WHERE l.exit_id=? AND (l.destination_kind='HOME' OR d.object_type <> 'USER')
                          ORDER BY l.link_order LIMIT 4097) entries
                    """;
            default -> throw new IllegalArgumentException("Invalid object collection.");
        };
        try (PreparedStatement query = connection.prepareStatement(sql)) {
            query.setObject(1, target.id());
            try (ResultSet rows = query.executeQuery()) {
                rows.next();
                if (rows.getLong(1) > MAX_RESULTS) throw new Limit();
                return value(PropertyCommand.Type.ARRAY, rows.getString(2));
            }
        }
    }

    Optional<DatabaseWorld.ScriptProperty> read(UUID id, Operation operation) throws SQLException {
        ObjectData target = object(id);
        return switch (operation) {
            case DBREF -> value(PropertyCommand.Type.INTEGER, Long.toString(target.dbref()));
            case OWNER -> reference(target.owner());
            case NAME, TYPE -> {
                if (!canIdentity(id)) throw new ScriptPermissionException("Object access denied.");
                yield value(PropertyCommand.Type.STRING, operation == Operation.NAME ? target.name() : target.type());
            }
            case LOCATION -> {
                if (!canLocation(target)) throw new ScriptPermissionException("Object access denied.");
                yield reference(target.location());
            }
            case FLAGS -> {
                if (!canFlags(target)) throw new ScriptPermissionException("Object access denied.");
                yield value(PropertyCommand.Type.ARRAY, target.flagsJson());
            }
            case CONTENTS, EXITS -> {
                if (!canCollection(target, operation == Operation.CONTENTS)) {
                    throw new ScriptPermissionException("Object access denied.");
                }
                yield collection(target, operation);
            }
            case DESTINATIONS -> {
                requireRelationships(target);
                yield collection(target, operation);
            }
            case HOME, DROP_TO -> {
                requireRelationships(target);
                yield reference(operation == Operation.HOME ? target.home() : target.dropTo());
            }
            case UNPARSE -> {
                String result = "#" + target.dbref();
                if (canIdentity(id)) {
                    boolean details = canFlags(target) || grant("link.destination", id)
                            || grant("exit.destination", id)
                            || (target.type().equals("ROOM") && grant("room.parent", id));
                    result = details ? ObjectExamination.unparse(target.name(), target.dbref(), target.type(), target.flags())
                            : target.name();
                }
                yield value(PropertyCommand.Type.STRING, result);
            }
        };
    }
}
