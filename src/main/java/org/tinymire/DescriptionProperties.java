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
import org.tinymire.mpi.PropertyListFormat;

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
    private record ListFormat(int format, String executableMarker) { }
    record ListSource(UUID object, String base, List<String> array, String count, int format, boolean execution) { }
    record Executable(UUID target, String text) { }

    private final Connection connection;
    private final WorldAuthorization authorization;
    private final UUID principal;
    private final UUID requester;
    private final UUID receiver;
    private final Set<Read> reads = new LinkedHashSet<>();
    private final Set<Read> executions = new LinkedHashSet<>();
    private final Set<Read> macros = new LinkedHashSet<>();
    private UUID executionTarget;
    private int probeCount;

    DescriptionProperties(Connection connection, WorldAuthorization authorization,
            UUID principal, UUID requester, UUID receiver) {
        this.connection = connection;
        this.authorization = authorization;
        this.principal = principal;
        this.requester = requester;
        this.receiver = receiver;
        this.executionTarget = receiver;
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

    int listCount(ListSource source) throws SQLException {
        if (source.array() != null) return source.array().size();
        if (source.count() != null) return parseListCount(source.count());
        for (int position = 1; position <= MAX_LINES; position++) {
            if (listItem(source, position).isEmpty()) return position - 1;
        }
        if (!listItem(source, MAX_LINES + 1).isEmpty()) {
            throw new IllegalArgumentException("MPI property list limit exceeded.");
        }
        return MAX_LINES;
    }

    String listItem(ListSource source, int position) throws SQLException {
        if (source.array() != null) {
            List<String> elements = source.array();
            return position > 0 && position <= elements.size() ? elements.get(position - 1) : "";
        }
        if (source.object() == null || source.format() < 0) return "";
        String path = PropertyListFormat.path(source.base(), source.format(), position);
        return (source.execution() ? visibleForExecution(source.object(), path) : property(source.object(), path, true))
                .map(Value::text).orElse("");
    }

    String executeListItem(ListSource source, int position) throws SQLException {
        if (source.object() == null) return "";
        if (source.array() != null) {
            requireExecution(source.object(), source.base());
            return position > 0 && position <= source.array().size() ? source.array().get(position - 1) : "";
        }
        if (source.format() < 0) return "";
        String path = PropertyListFormat.path(source.base(), source.format(), position);
        probe();
        if (!mayExecute(source.object(), path)) {
            if (EnvironmentPropertyGate.allows(connection, principal, receiver, source.object(), path)) {
                reads.add(new Read(source.object(), path, true));
                Optional<Value> value = fetch(source.object(), path);
                if (value.isEmpty() || value.get().text().isEmpty()) return "";
            }
            throw new IllegalArgumentException("MPI property execution denied.");
        }
        executions.add(new Read(source.object(), path, true));
        return fetch(source.object(), path).map(Value::text).orElse("");
    }

    String listSelect(String path, String selector, int position) throws SQLException {
        ListSource source = resolveList(path, selector);
        if (source.array() != null) {
            List<String> elements = source.array();
            if (position <= 0) return "";
            int first = Math.min(position, elements.size());
            for (int index = first; index > 0 && (long) position - index < 1000; index--) {
                if (!elements.get(index - 1).isEmpty()) return elements.get(index - 1);
            }
            return "";
        }
        for (int attempts = 0; attempts < 1000; attempts++) {
            String item = listItem(source, position);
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
        return executable(object, destination, strict).map(Value::text).orElse("");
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
        for (Read read : executions) {
            if (!ExecutionPropertyGate.allows(connection, ExecutionPropertyGate.Policy.PROPERTY,
                    principal, receiver, read.object(), read.path())) {
                throw new IllegalArgumentException("Description property execution permission was revoked.");
            }
        }
        for (Read macro : macros) {
            if (!ExecutionPropertyGate.allows(connection, ExecutionPropertyGate.Policy.MACRO,
                    principal, receiver, macro.object(), macro.path())) {
                throw new IllegalArgumentException("Description macro execution permission was revoked.");
            }
        }
    }

    UUID executionTarget() { return executionTarget; }

    void executionTarget(UUID target) { executionTarget = target; }

    Optional<String> findMacro(String name) throws SQLException {
        String path = PropertyCommand.path("_msgmacs/" + name);
        if (!path.startsWith("/_msgmacs/")) return Optional.empty();
        UUID owner;
        try (PreparedStatement query = connection.prepareStatement(
                "SELECT CASE WHEN object_type='PERSONA' THEN id ELSE owner_id END"
                + " FROM objects WHERE id=? AND object_type <> 'USER'")) {
            query.setObject(1, executionTarget);
            try (ResultSet rows = query.executeQuery()) {
                if (!rows.next()) throw new SQLException("MPI macro lookup target is unavailable.");
                owner = rows.getObject(1, UUID.class);
                if (owner == null) throw new SQLException("MPI macro lookup owner is unavailable.");
            }
        }
        Set<UUID> visited = new HashSet<>();
        Optional<String> result = macroCandidate(owner, path, visited);
        if (result.isPresent()) return result;
        Set<UUID> ancestors = new HashSet<>();
        for (UUID current = executionTarget; current != null;) {
            if (!ancestors.add(current) || ancestors.size() > MAX_ANCESTORS) {
                throw new IllegalArgumentException("MPI macro inheritance limit or cycle.");
            }
            result = macroCandidate(current, path, visited);
            if (result.isPresent()) return result;
            current = location(current);
        }
        try (PreparedStatement query = connection.prepareStatement("SELECT global_room_id FROM world_settings");
                ResultSet rows = query.executeQuery()) {
            if (!rows.next()) throw new SQLException("Global environment is not configured.");
            UUID global = rows.getObject(1, UUID.class);
            if (global == null) throw new SQLException("Global environment is not configured.");
            return macroCandidate(global, path, visited);
        }
    }

    private Optional<String> macroCandidate(UUID object, String path, Set<UUID> visited) throws SQLException {
        if (!visited.add(object)) return Optional.empty();
        probe();
        if (!ExecutionPropertyGate.allows(connection, ExecutionPropertyGate.Policy.MACRO,
                principal, receiver, object, path)) return Optional.empty();
        Optional<Value> value = fetch(object, path);
        if (value.isEmpty()) return Optional.empty();
        Value selected = value.get();
        if ((selected.type() == PropertyCommand.Type.INTEGER && selected.text().equals("0"))
                || (selected.type() == PropertyCommand.Type.FLOAT && Double.parseDouble(selected.text()) == 0.0)
                || selected.text().isEmpty()) return Optional.empty();
        macros.add(new Read(object, path, true));
        return Optional.of(selected.text());
    }

    private UUID target(String selector) throws SQLException {
        String name = selector.strip();
        if (name.equalsIgnoreCase("this")) return executionTarget;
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
        return fetch(object, path);
    }

    private Optional<Value> fetch(UUID object, String path) throws SQLException {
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

    private boolean mayExecute(UUID object, String path) throws SQLException {
        return ExecutionPropertyGate.allows(connection, ExecutionPropertyGate.Policy.PROPERTY,
                principal, receiver, object, path);
    }

    private void requireExecution(UUID object, String path) throws SQLException {
        probe();
        if (!mayExecute(object, path)) throw new IllegalArgumentException("MPI property execution denied.");
        executions.add(new Read(object, path, true));
    }

    private Optional<Value> visibleForExecution(UUID object, String path) throws SQLException {
        probe();
        boolean readable = EnvironmentPropertyGate.allows(connection, principal, receiver, object, path);
        boolean executable = mayExecute(object, path);
        if (!readable && !executable) return Optional.empty();
        Optional<Value> value = fetch(object, path);
        if (value.isPresent()) {
            if (executable) executions.add(new Read(object, path, true));
            else reads.add(new Read(object, path, true));
        }
        return value;
    }

    private Optional<Value> executable(UUID object, String path, boolean strict) throws SQLException {
        Set<UUID> visited = new HashSet<>();
        for (UUID current = object; current != null;) {
            if (!visited.add(current) || visited.size() > MAX_ANCESTORS) {
                throw new IllegalArgumentException("MPI property inheritance limit or cycle.");
            }
            probe();
            boolean allowed = mayExecute(current, path);
            boolean readable = !strict && EnvironmentPropertyGate.allows(
                    connection, principal, receiver, current, path);
            if (strict && !allowed) throw new IllegalArgumentException("MPI property execution denied.");
            if (allowed || readable) {
                Optional<Value> value = fetch(current, path);
                if (value.isPresent()
                        && (value.get().type() == PropertyCommand.Type.ARRAY || !value.get().text().isEmpty())) {
                    if (!allowed) throw new IllegalArgumentException("MPI property execution denied.");
                    executions.add(new Read(current, path, true));
                    return value;
                }
            }
            if (strict) break;
            current = location(current);
        }
        return Optional.empty();
    }

    private UUID location(UUID object) throws SQLException {
        try (PreparedStatement query = connection.prepareStatement(
                "SELECT location_id FROM objects WHERE id=? AND object_type <> 'USER'")) {
            query.setObject(1, object);
            try (ResultSet rows = query.executeQuery()) {
                if (!rows.next()) throw new SQLException("MPI property holder is unavailable");
                return rows.getObject(1, UUID.class);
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
        ListSource source = resolveList(object, base);
        if (source.array() != null) {
            return join(List.of(String.join("\r", source.array()).split("\r", -1)), concat);
        }
        Integer count = source.count() == null ? null : parseListCount(source.count());
        List<String> lines = new ArrayList<>();
        for (int position = 1; count == null || position <= count; position++) {
            String item = listItem(source, position);
            if (count == null && item.isEmpty()) break;
            if (position > MAX_LINES) throw new IllegalArgumentException("MPI property list limit exceeded.");
            lines.add(item);
            bounded(String.join("\r", lines));
        }
        return join(lines, concat);
    }

    ListSource resolveList(String path, String selector) throws SQLException {
        return resolveList(target(selector), PropertyCommand.path(path), false);
    }

    ListSource resolveExecutionList(String path, String selector) throws SQLException {
        return resolveList(target(selector), PropertyCommand.path(path), true);
    }

    Executable resolveExecutable(String operation, String path, String selector) throws SQLException {
        UUID object = target(selector);
        String base = PropertyCommand.path(path);
        if (!operation.equals("LEXEC")) {
            return new Executable(object, executable(object, base, operation.equals("EXEC!"))
                    .map(Value::text).orElse(""));
        }
        ListSource source = resolveList(object, base, true);
        int count = listCount(source);
        if (count == 0) throw new IllegalArgumentException("MPI property list is empty.");
        StringBuilder text = new StringBuilder();
        for (int position = 1; position <= count; position++) {
            String item = executeListItem(source, position);
            int start = 0;
            while (start < item.length() && Character.isWhitespace(item.charAt(start))) start++;
            text.append(item, start, item.length());
            while (!text.isEmpty() && text.charAt(text.length() - 1) == ' ') text.setLength(text.length() - 1);
            bounded(text.toString());
        }
        return new Executable(object, text.toString());
    }

    private ListSource resolveList(UUID object, String base) throws SQLException {
        return resolveList(object, base, false);
    }

    private ListSource resolveList(UUID object, String base, boolean execution) throws SQLException {
        Set<UUID> visited = new HashSet<>();
        for (UUID current = object; current != null;) {
            if (!visited.add(current) || visited.size() > MAX_ANCESTORS) {
                throw new IllegalArgumentException("MPI property inheritance limit or cycle.");
            }
            Optional<Value> root = execution ? visibleForExecution(current, base) : property(current, base, true);
            if (root.isPresent() && root.get().type() == PropertyCommand.Type.ARRAY) {
                return new ListSource(current, base, root.get().elements(), null, -1, execution);
            }
            ListFormat detected = listFormat(current, base, execution);
            int format = detected.format();
            boolean internalCount = execution && detected.executableMarker() != null;
            if (internalCount) {
                executions.add(new Read(current, detected.executableMarker(), true));
            }
            String count = null;
            for (String path : List.of(base + "#", base + "/#")) {
                if (internalCount) probe();
                Optional<Value> value = internalCount ? fetch(current, path) : property(current, path, true);
                if (value.isPresent() && !value.get().text().isEmpty()) {
                    count = value.get().text();
                    break;
                }
            }
            if (count != null || format >= 0) return new ListSource(current, base, null, count, format, execution);
            current = location(current);
        }
        return new ListSource(null, base, null, null, -1, execution);
    }

    private ListFormat listFormat(UUID object, String base, boolean execution) throws SQLException {
        int format = -1;
        String marker = null;
        String executableMarker = null;
        boolean markerRead = false;
        try (PreparedStatement query = connection.prepareStatement("""
                SELECT prop_path, prop_type <> 'STRING' OR prop_text <> ''
                FROM object_properties WHERE object_id=? AND starts_with(lower(prop_path), lower(?))
                """)) {
            query.setObject(1, object);
            query.setString(2, base);
            try (ResultSet rows = query.executeQuery()) {
                while (rows.next()) {
                    String path = rows.getString(1);
                    int candidate = PropertyListFormat.format(base, path);
                    if (candidate < 0) continue;
                    boolean readable = EnvironmentPropertyGate.allows(connection, principal, receiver, object, path);
                    boolean executable = execution && mayExecute(object, path);
                    if (!readable && !executable) continue;
                    probe();
                    if (rows.getBoolean(2)) {
                        if (executable && executableMarker == null) executableMarker = path;
                        if (format < 0 || candidate < format) {
                            format = candidate;
                            marker = path;
                            markerRead = !executable;
                        }
                    }
                }
            }
        }
        if (marker != null) {
            if (markerRead) reads.add(new Read(object, marker, true));
            else executions.add(new Read(object, marker, true));
        }
        return new ListFormat(format, executableMarker);
    }

    private int parseListCount(String text) {
        int count;
        try {
            count = Integer.parseInt(text.strip());
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("MPI property list count is invalid.", e);
        }
        if (count < 0 || count > MAX_LINES) {
            throw new IllegalArgumentException("MPI property list limit exceeded.");
        }
        return count;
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
