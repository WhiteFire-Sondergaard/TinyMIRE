package org.tinymire;

import java.nio.charset.StandardCharsets;
import java.sql.Array;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

final class ExperimentalPropertyTransfers {
    static final class Missing extends IllegalArgumentException { }
    static final class Conflict extends IllegalArgumentException { }
    private static final int MAX_VALUE_BYTES = 8 * 1024 * 1024;
    private static final int MAX_PATH = 64 * 1024;

    private record Mapping(String source, String destination) { }

    private ExperimentalPropertyTransfers() { }

    static int transfer(Connection connection, UUID principal, UUID source, UUID destination,
            String sourcePath, String destinationPath, boolean pattern, boolean move,
            WorldAuthorization authorization) throws SQLException {
        checkPathLength(sourcePath);
        checkPathLength(destinationPath);
        String targetPath = pattern && destinationPath.chars().allMatch(c -> c == '/')
                ? "/" : PropertyCommand.path(destinationPath);
        List<String> paths;
        if (pattern) {
            paths = ExperimentalPropertyDirectories.findValues(connection, principal, source, sourcePath, authorization);
        } else {
            String normalized = PropertyCommand.path(sourcePath);
            requirePermission(connection, principal, source, normalized, "read_property", authorization);
            try (PreparedStatement query = connection.prepareStatement("""
                    SELECT prop_path FROM object_properties WHERE object_id=? AND lower(prop_path)=lower(?)
                    """)) {
                query.setObject(1, source);
                query.setString(2, normalized);
                try (ResultSet rows = query.executeQuery()) {
                    if (!rows.next()) throw new Missing();
                    paths = List.of(rows.getString(1));
                }
            }
        }
        int prefix = pattern ? literalPrefixComponents(sourcePath) : 0;
        List<Mapping> mappings = new ArrayList<>();
        int sourceBytes = 0;
        int destinationBytes = 0;
        for (String path : paths) {
            String dest = pattern ? (targetPath.equals("/") ? "" : targetPath) + suffix(path, prefix) : targetPath;
            checkPathLength(dest);
            sourceBytes += bytes(path);
            destinationBytes += bytes(dest);
            if (sourceBytes > ExperimentalPropertyDirectories.MAX_PATH_BYTES
                    || destinationBytes > ExperimentalPropertyDirectories.MAX_PATH_BYTES) {
                throw new PropertyTree.LimitException();
            }
            if (move) requirePermission(connection, principal, source, path, "delete_property_value", authorization);
            requirePermission(connection, principal, destination, dest, "set_property", authorization);
            mappings.add(new Mapping(path, dest));
        }
        if (mappings.isEmpty()) return 0;
        validateMappings(connection, source, destination, mappings);
        try (PreparedStatement insert = connection.prepareStatement("""
                INSERT INTO object_properties
                    (object_id, prop_path, prop_type, prop_text, prop_integer, prop_float,
                     prop_boolean, prop_reference_id, prop_json)
                SELECT ?, ?, prop_type, prop_text, prop_integer, prop_float,
                       prop_boolean, prop_reference_id, prop_json
                FROM object_properties WHERE object_id=? AND prop_path=?
                """)) {
            for (Mapping mapping : mappings) {
                insert.setObject(1, destination);
                insert.setString(2, mapping.destination());
                insert.setObject(3, source);
                insert.setString(4, mapping.source());
                insert.addBatch();
            }
            insert.executeBatch();
        }
        if (move) {
            try (PreparedStatement delete = connection.prepareStatement(
                    "DELETE FROM object_properties WHERE object_id=? AND prop_path=?")) {
                for (Mapping mapping : mappings) {
                    delete.setObject(1, source);
                    delete.setString(2, mapping.source());
                    delete.addBatch();
                }
                delete.executeBatch();
            }
        }
        try (PreparedStatement update = connection.prepareStatement(
                "UPDATE objects SET updated_at=clock_timestamp() WHERE id=? OR id=?")) {
            update.setObject(1, destination);
            update.setObject(2, move ? source : destination);
            update.executeUpdate();
        }
        return mappings.size();
    }

    private static void validateMappings(Connection connection, UUID source, UUID destination, List<Mapping> mappings)
            throws SQLException {
        Array sources = connection.createArrayOf("text", mappings.stream().map(Mapping::source).toArray(String[]::new));
        Array destinations = connection.createArrayOf("text",
                mappings.stream().map(Mapping::destination).toArray(String[]::new));
        try {
            try (PreparedStatement query = connection.prepareStatement("""
                    SELECT lower(p.src), lower(p.dst),
                      EXISTS (SELECT 1 FROM object_properties d
                          WHERE d.object_id=? AND lower(d.prop_path)=lower(p.dst)),
                      CASE s.prop_type
                        WHEN 'STRING' THEN octet_length(s.prop_text)
                        WHEN 'ARRAY' THEN octet_length(s.prop_json::text)
                        WHEN 'DICTIONARY' THEN octet_length(s.prop_json::text)
                        WHEN 'REFERENCE' THEN 16
                        WHEN 'BOOLEAN' THEN 1
                        ELSE 8
                      END
                    FROM unnest(?::text[], ?::text[]) AS p(src, dst)
                    JOIN object_properties s ON s.object_id=? AND s.prop_path=p.src
                    """)) {
                query.setObject(1, destination);
                query.setArray(2, sources);
                query.setArray(3, destinations);
                query.setObject(4, source);
                Set<String> sourcePaths = new HashSet<>();
                Set<String> destinationPaths = new HashSet<>();
                boolean conflict = false;
                long valueBytes = 0;
                int count = 0;
                try (ResultSet rows = query.executeQuery()) {
                    while (rows.next()) {
                        sourcePaths.add(rows.getString(1));
                        if (!destinationPaths.add(rows.getString(2)) || rows.getBoolean(3)) conflict = true;
                        valueBytes += rows.getLong(4);
                        count++;
                    }
                }
                if (count != mappings.size()) throw new SQLException("Property source changed during transfer.");
                if (source.equals(destination) && sourcePaths.stream().anyMatch(destinationPaths::contains)) {
                    throw new Conflict();
                }
                if (conflict) throw new Conflict();
                if (valueBytes > MAX_VALUE_BYTES) throw new PropertyTree.LimitException();
            }
        } finally {
            try {
                sources.free();
            } finally {
                destinations.free();
            }
        }
    }

    private static int literalPrefixComponents(String pattern) {
        String expression = pattern.replaceFirst("^/+", "");
        if (expression.isEmpty()) return 0;
        String[] parts = expression.split("/+");
        int prefix = pattern.endsWith("/") ? parts.length : Math.max(0, parts.length - 1);
        for (int i = 0; i < parts.length; i++) {
            for (int j = 0; j < parts[i].length(); j++) {
                char c = parts[i].charAt(j);
                if (c == '\\') j++;
                else if (c == '*' || c == '?' || c == '[' || c == '{') return i;
            }
        }
        return prefix;
    }

    private static String suffix(String path, int prefix) {
        int offset = 0;
        for (int i = 0; i < prefix; i++) {
            offset = path.indexOf('/', offset + 1);
            if (offset < 0) throw new IllegalArgumentException("Invalid property pattern mapping.");
        }
        return path.substring(offset);
    }

    private static void requirePermission(Connection connection, UUID principal, UUID target, String path,
            String action, WorldAuthorization authorization) throws SQLException {
        if (!authorization.allowsProperty(connection, principal, target, path, action)) {
            throw new ScriptPermissionException("Property access denied.");
        }
    }

    private static int bytes(String path) {
        return path.getBytes(StandardCharsets.UTF_8).length;
    }

    private static void checkPathLength(String path) {
        if (bytes(path) > MAX_PATH) throw new IllegalArgumentException("Property path is too long.");
    }
}
