package org.tinymire;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/** Authorized, bounded property access for one description invocation. */
final class DescriptionProperties {
    private static final int MAX_PROBES = 2048;
    private static final int MAX_ANCESTORS = 256;
    private static final int MAX_LINES = 512;
    private static final int MAX_BYTES = 4095;
    private static final Set<World.ObjectType> MATCH_TYPES = Set.of(
            World.ObjectType.ROOM, World.ObjectType.THING, World.ObjectType.EXIT,
            World.ObjectType.PERSONA, World.ObjectType.GROUP, World.ObjectType.SCRIPT);

    private record Read(UUID object, String path, boolean inherited) { }
    private record Value(PropertyCommand.Type type, String text, List<String> elements) { }

    private final Connection connection;
    private final WorldAuthorization authorization;
    private final UUID principal;
    private final UUID requester;
    private final UUID receiver;
    private final Set<Read> reads = new LinkedHashSet<>();
    private int probeCount;

    DescriptionProperties(Connection connection, WorldAuthorization authorization,
            UUID principal, UUID requester, UUID receiver) {
        this.connection = connection;
        this.authorization = authorization;
        this.principal = principal;
        this.requester = requester;
        this.receiver = receiver;
    }

    String read(String operation, String path, String selector) throws SQLException {
        UUID object = target(selector);
        String normalized = PropertyCommand.path(path);
        return switch (operation) {
            case "PROP" -> inherited(object, normalized).map(Value::text).orElse("");
            case "PROP!" -> property(object, normalized).map(Value::text).orElse("");
            case "INDEX", "INDEX!" -> index(object, normalized, operation.equals("INDEX!"));
            case "LIST", "CONCAT" -> list(object, normalized, operation.equals("CONCAT"));
            default -> throw new IllegalArgumentException("Unknown MPI property operation.");
        };
    }

    int listCount(String path, String selector) throws SQLException {
        UUID object = target(selector);
        String base = PropertyCommand.path(path);
        Optional<Value> root = inherited(object, base);
        if (root.isPresent() && root.get().type() == PropertyCommand.Type.ARRAY) {
            return root.get().elements().size();
        }
        Optional<Integer> count = explicitListCount(object, base);
        if (count.isPresent()) return count.get();
        for (int position = 1; position <= MAX_LINES; position++) {
            if (numberedItem(object, base, position).isEmpty()) return position - 1;
        }
        if (numberedItem(object, base, MAX_LINES + 1).isPresent()) {
            throw new IllegalArgumentException("MPI property list limit exceeded.");
        }
        return MAX_LINES;
    }

    String listItem(String path, String selector, int position) throws SQLException {
        UUID object = target(selector);
        String base = PropertyCommand.path(path);
        Optional<Value> root = inherited(object, base);
        if (root.isPresent() && root.get().type() == PropertyCommand.Type.ARRAY) {
            List<String> elements = root.get().elements();
            return position > 0 && position <= elements.size() ? elements.get(position - 1) : "";
        }
        return numberedItem(object, base, position).map(Value::text).orElse("");
    }

    String listSelect(String path, String selector, int position) throws SQLException {
        UUID object = target(selector);
        String base = PropertyCommand.path(path);
        Optional<Value> root = inherited(object, base);
        if (root.isPresent() && root.get().type() == PropertyCommand.Type.ARRAY) {
            List<String> elements = root.get().elements();
            if (position <= 0) return "";
            int first = Math.min(position, elements.size());
            for (int index = first; index > 0 && (long) position - index < 1000; index--) {
                if (!elements.get(index - 1).isEmpty()) return elements.get(index - 1);
            }
            return "";
        }
        for (int attempts = 0; attempts < 1000; attempts++) {
            String item = numberedItem(object, base, position).map(Value::text).orElse("");
            if (!item.isEmpty() || position <= 0) return item;
            position--;
        }
        return "";
    }

    boolean isDirectory(String path, String selector) throws SQLException {
        return directory(path, selector, PropertyDirectories.Operation.IS_DIR).directory();
    }

    List<String> listDirectory(String path, String selector) throws SQLException {
        return directory(path, selector, PropertyDirectories.Operation.LIST_DIR).paths();
    }

    void store(String value, String path, String selector) throws SQLException {
        mutate(path, selector, value.isEmpty() ? PropertyCommand.Operation.DELETE_VALUE
                : PropertyCommand.Operation.SET, value);
    }

    void delete(String path, String selector) throws SQLException {
        mutate(path, selector, PropertyCommand.Operation.DELETE, "");
    }

    private void mutate(String path, String selector, PropertyCommand.Operation operation, String value)
            throws SQLException {
        if (path.indexOf('\r') >= 0) throw new IllegalArgumentException("Invalid MPI property path.");
        String normalized = PropertyCommand.path(path);
        UUID object = target(selector);
        WorldAuthorization methodAuthorization = new WorldAuthorization() {
            @Override
            public boolean allows(UUID actor, UUID target, String action) {
                throw new IllegalStateException("Property authorization requires a database connection.");
            }

            @Override
            public boolean allowsProperty(Connection connection, UUID actor, UUID target, String property, String action)
                    throws SQLException {
                probe();
                return authorization.forScript(false).allowsMethodProperty(
                        connection, principal, receiver, target, property, action);
            }
        };
        PropertyCommand command = new PropertyCommand("", normalized, operation, PropertyCommand.Type.STRING, value);
        String result = PropertyOperations.applyToTarget(connection, principal, object, command, methodAuthorization);
        String expected = switch (operation) {
            case SET -> "Property set.";
            case DELETE_VALUE -> "Property value cleared.";
            case DELETE -> "Property tree removed.";
            case CLEAR -> throw new IllegalArgumentException("Invalid MPI property operation.");
        };
        if (!result.equals(expected)) throw new IllegalArgumentException("MPI property access denied.");
    }

    private PropertyDirectories.Result directory(String path, String selector, PropertyDirectories.Operation operation)
            throws SQLException {
        UUID object = target(selector);
        Set<Read> authorizedDuringQuery = new HashSet<>();
        WorldAuthorization methodAuthorization = new WorldAuthorization() {
            @Override
            public boolean allows(UUID actor, UUID target, String action) {
                throw new IllegalStateException("Property authorization requires a database connection.");
            }

            @Override
            public boolean allowsProperty(Connection connection, UUID actor, UUID target, String property, String action)
                    throws SQLException {
                boolean allowed = authorization.forScript(false).allowsMethodProperty(
                        connection, principal, receiver, target, property, action);
                if (allowed) {
                    probe();
                    Read read = new Read(target, property, false);
                    reads.add(read);
                    authorizedDuringQuery.add(read);
                }
                return allowed;
            }
        };
        try {
            PropertyDirectories.Result result = PropertyDirectories.query(
                    connection, principal, object, operation, path, "*", methodAuthorization);
            if (operation != PropertyDirectories.Operation.LIST_DIR) return result;
            List<String> children = new ArrayList<>();
            for (String child : result.paths()) {
                if (authorizedDuringQuery.contains(new Read(object, child, false))
                        || methodAuthorization.allowsProperty(connection, principal, object, child, "read_property")) {
                    children.add(child);
                }
            }
            return new PropertyDirectories.Result(false, List.copyOf(children));
        } catch (ScriptPermissionException e) {
            throw new IllegalArgumentException("MPI property access denied.", e);
        }
    }

    private String index(UUID object, String path, boolean strict) throws SQLException {
        Optional<Value> pointer = strict ? property(object, path) : inherited(object, path);
        if (pointer.isEmpty() || pointer.get().text().isEmpty()) return "";
        String destination = PropertyCommand.path(pointer.get().text());
        return (strict ? property(object, destination) : inherited(object, destination)).map(Value::text).orElse("");
    }

    void recheck() throws SQLException {
        for (Read read : reads) {
            boolean allowed = read.inherited()
                    ? EnvironmentPropertyGate.allows(connection, principal, receiver, read.object(), read.path())
                    : authorization.forScript(false).allowsMethodProperty(
                            connection, principal, receiver, read.object(), read.path(), "read_property");
            if (!allowed) {
                throw new IllegalArgumentException("Description property access was revoked.");
            }
        }
    }

    private UUID target(String selector) throws SQLException {
        String name = selector.strip();
        if (name.equalsIgnoreCase("this")) return receiver;
        if (name.isEmpty()) throw new IllegalArgumentException("MPI property target is required.");
        ObjectExamination.Target found = ObjectExamination.resolve(
                connection, requester, principal, name, MATCH_TYPES, false);
        if (found.error() != null) {
            throw new IllegalArgumentException("MPI property target could not be matched.");
        }
        return found.id();
    }

    private Optional<Value> inherited(UUID object, String path) throws SQLException {
        Set<UUID> visited = new HashSet<>();
        UUID current = object;
        while (current != null) {
            if (!visited.add(current) || visited.size() > MAX_ANCESTORS) {
                throw new IllegalArgumentException("MPI property inheritance limit or cycle.");
            }
            Optional<Value> value = property(current, path, true);
            if (value.isPresent()
                    && (value.get().type() == PropertyCommand.Type.ARRAY || !value.get().text().isEmpty())) {
                return value;
            }
            try (PreparedStatement query = connection.prepareStatement(
                    "SELECT location_id FROM objects WHERE id=? AND object_type <> 'USER'")) {
                query.setObject(1, current);
                try (ResultSet rows = query.executeQuery()) {
                    if (!rows.next()) throw new SQLException("MPI property holder is unavailable");
                    current = rows.getObject(1, UUID.class);
                }
            }
        }
        return Optional.empty();
    }

    private Optional<Value> property(UUID object, String path) throws SQLException {
        return property(object, path, false);
    }

    private Optional<Value> property(UUID object, String path, boolean inherited) throws SQLException {
        probe();
        if (inherited && !EnvironmentPropertyGate.allows(connection, principal, receiver, object, path)) {
            return Optional.empty();
        }
        if (!inherited && !authorization.forScript(false).allowsMethodProperty(
                connection, principal, receiver, object, path, "read_property")) {
            throw new IllegalArgumentException("MPI property access denied.");
        }
        reads.add(new Read(object, path, inherited));
        try (PreparedStatement query = connection.prepareStatement("""
                SELECT prop_type::text,
                    CASE prop_type
                        WHEN 'STRING' THEN CASE WHEN octet_length(prop_text) <= 4095 THEN prop_text END
                        WHEN 'INTEGER' THEN prop_integer::text
                        WHEN 'FLOAT' THEN prop_float::text
                        WHEN 'BOOLEAN' THEN CASE WHEN prop_boolean THEN '1' ELSE '0' END
                        WHEN 'REFERENCE' THEN prop_reference_id::text
                    END,
                    CASE WHEN prop_type='ARRAY' THEN jsonb_array_length(prop_json) END
                FROM object_properties WHERE object_id=? AND lower(prop_path)=lower(?) FOR SHARE
                """)) {
            query.setObject(1, object);
            query.setString(2, path);
            try (ResultSet rows = query.executeQuery()) {
                if (!rows.next()) return Optional.empty();
                PropertyCommand.Type type = PropertyCommand.Type.valueOf(rows.getString(1));
                List<String> elements = List.of();
                String text = switch (type) {
                    case ARRAY -> {
                        if (rows.getInt(3) > MAX_LINES) {
                            throw new IllegalArgumentException("MPI property list limit exceeded.");
                        }
                        elements = array(object, path);
                        yield String.join("\r", elements);
                    }
                    case DICTIONARY -> throw new IllegalArgumentException("MPI cannot read dictionary properties.");
                    case REFERENCE -> reference(rows.getString(2));
                    default -> rows.getString(2);
                };
                if (text == null) throw new IllegalArgumentException("MPI property value limit exceeded.");
                return Optional.of(new Value(type, bounded(text), elements));
            }
        }
    }

    private List<String> array(UUID object, String path) throws SQLException {
        List<String> values = new ArrayList<>();
        try (PreparedStatement query = connection.prepareStatement("""
                SELECT jsonb_typeof(item),
                    CASE WHEN octet_length(item::text) <= 24578 THEN item #>> '{}' END
                FROM object_properties p, jsonb_array_elements(p.prop_json) WITH ORDINALITY AS e(item, position)
                WHERE p.object_id=? AND lower(p.prop_path)=lower(?)
                ORDER BY position LIMIT 513
                """)) {
            query.setObject(1, object);
            query.setString(2, path);
            try (ResultSet rows = query.executeQuery()) {
                while (rows.next()) {
                    if (values.size() >= MAX_LINES) {
                        throw new IllegalArgumentException("MPI property list limit exceeded.");
                    }
                    String type = rows.getString(1);
                    if (!type.equals("string") && !type.equals("number") && !type.equals("boolean")) {
                        throw new IllegalArgumentException("MPI cannot read nested or null list elements.");
                    }
                    String value = rows.getString(2);
                    if (value == null) throw new IllegalArgumentException("MPI property value limit exceeded.");
                    value = switch (type) {
                        case "string" -> referenceString(value);
                        case "number" -> value;
                        case "boolean" -> value.equals("true") ? "1" : "0";
                        default -> throw new IllegalArgumentException("MPI cannot read nested or null list elements.");
                    };
                    values.add(bounded(value));
                    bounded(String.join("\r", values));
                }
            }
        }
        return List.copyOf(values);
    }

    private String referenceString(String text) throws SQLException {
        if (text.length() != 37 || text.charAt(0) != '#') return text;
        String candidate = text.substring(1);
        UUID id;
        try {
            id = UUID.fromString(candidate);
        } catch (IllegalArgumentException e) {
            return text;
        }
        return id.toString().equalsIgnoreCase(candidate) ? reference(id.toString()) : text;
    }

    private String reference(String id) throws SQLException {
        try (PreparedStatement query = connection.prepareStatement(
                "SELECT dbref FROM objects WHERE id=? AND object_type <> 'USER'")) {
            query.setObject(1, UUID.fromString(id));
            try (ResultSet rows = query.executeQuery()) {
                if (!rows.next()) throw new IllegalArgumentException("MPI property reference is unavailable.");
                return "#" + rows.getLong(1);
            }
        }
    }

    private String list(UUID object, String base, boolean concat) throws SQLException {
        Optional<Value> root = inherited(object, base);
        if (root.isPresent() && root.get().type() == PropertyCommand.Type.ARRAY) {
            return join(List.of(root.get().text().split("\r", -1)), concat);
        }
        Integer count = explicitListCount(object, base).orElse(null);
        List<String> lines = new ArrayList<>();
        for (int position = 1; count == null || position <= count; position++) {
            Optional<Value> item = numberedItem(object, base, position);
            if (count == null && item.isEmpty()) break;
            if (position > MAX_LINES) throw new IllegalArgumentException("MPI property list limit exceeded.");
            lines.add(item.map(Value::text).orElse(""));
            bounded(String.join("\r", lines));
        }
        return join(lines, concat);
    }

    private Optional<Integer> explicitListCount(UUID object, String base) throws SQLException {
        Optional<Value> countValue = inherited(object, base + "#");
        if (countValue.isEmpty()) countValue = inherited(object, base + "/#");
        if (countValue.isPresent()) {
            int count;
            try {
                count = Integer.valueOf(countValue.get().text().strip());
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException("MPI property list count is invalid.", e);
            }
            if (count < 0 || count > MAX_LINES) {
                throw new IllegalArgumentException("MPI property list limit exceeded.");
            }
            return Optional.of(count);
        }
        return Optional.empty();
    }

    private Optional<Value> numberedItem(UUID object, String base, int position) throws SQLException {
        for (String path : List.of(base + "#/" + position, base + "/" + position, base + position)) {
            Optional<Value> item = inherited(object, path);
            if (item.isPresent()) return item;
        }
        return Optional.empty();
    }

    private static String join(List<String> lines, boolean concat) {
        if (!concat) return bounded(String.join("\r", lines));
        StringBuilder result = new StringBuilder();
        for (String line : lines) {
            String next = line.stripLeading().stripTrailing();
            if (!result.isEmpty()) {
                char last = result.charAt(result.length() - 1);
                result.append(last == '.' || last == '?' || last == '!' ? "  " : " ");
            }
            result.append(next);
            bounded(result.toString());
        }
        return result.toString();
    }

    private static String bounded(String text) {
        if (text.getBytes(StandardCharsets.UTF_8).length > MAX_BYTES) {
            throw new IllegalArgumentException("MPI property value limit exceeded.");
        }
        return text;
    }

    private void probe() {
        if (++probeCount > MAX_PROBES) throw new IllegalArgumentException("MPI property probe limit exceeded.");
    }
}
