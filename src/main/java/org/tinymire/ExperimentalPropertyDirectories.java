package org.tinymire;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.UUID;

final class ExperimentalPropertyDirectories {
    enum Operation { IS_DIR, FIND, LIST_DIR }
    record Result(boolean directory, List<String> paths) { }

    static final int MAX_VALUES = 4096;
    static final int MAX_PATH_BYTES = 256 * 1024;
    private static final int MAX_DEPTH = 128;
    private static final int MAX_PATTERN = 512;
    private static final int MAX_SEGMENT = 128;
    private static final long MATCH_WORK = 2_000_000;

    private ExperimentalPropertyDirectories() { }

    static Result query(Connection connection, UUID principal, UUID target, Operation operation,
            String path, String pattern, WorldAuthorization authorization) throws SQLException {
        String directory = operation == Operation.FIND ? null : directory(path);
        if (directory != null && !authorization.allowsProperty(
                connection, principal, target, directory, "read_property")) {
            throw new ScriptPermissionException("Property access denied.");
        }
        if (operation == Operation.IS_DIR) {
            return new Result(isDirectory(connection, principal, target, directory, authorization), List.of());
        }
        String match = operation == Operation.FIND ? path : pattern;
        validatePattern(match, operation == Operation.LIST_DIR);
        String canonicalDirectory;
        String canonicalPattern;
        try (PreparedStatement query = connection.prepareStatement("SELECT lower(?), lower(?)")) {
            query.setString(1, directory);
            query.setString(2, match);
            try (ResultSet rows = query.executeQuery()) {
                rows.next();
                canonicalDirectory = rows.getString(1);
                canonicalPattern = rows.getString(2);
            }
        }
        PropertyTree tree = visibleTree(connection, principal, target, authorization);
        List<PropertyTree.Entry> entries = operation == Operation.FIND
                ? tree.matchCanonical(canonicalPattern, MATCH_WORK, MAX_VALUES)
                : tree.listCanonical(canonicalDirectory, canonicalPattern, MATCH_WORK, MAX_VALUES);
        int bytes = 0;
        for (PropertyTree.Entry entry : entries) {
            bytes += entry.path().getBytes(StandardCharsets.UTF_8).length;
            if (bytes > MAX_PATH_BYTES) throw new PropertyTree.LimitException();
        }
        return new Result(false, entries.stream().map(PropertyTree.Entry::path).toList());
    }

    static List<String> findValues(Connection connection, UUID principal, UUID target, String pattern,
            WorldAuthorization authorization) throws SQLException {
        validatePattern(pattern, false);
        String canonical;
        try (PreparedStatement query = connection.prepareStatement("SELECT lower(?)")) {
            query.setString(1, pattern);
            try (ResultSet rows = query.executeQuery()) {
                rows.next();
                canonical = rows.getString(1);
            }
        }
        List<PropertyTree.Entry> entries = visibleTree(connection, principal, target, authorization)
                .matchCanonical(canonical, MATCH_WORK, MAX_VALUES);
        return entries.stream().filter(entry -> entry.value() != null)
                .map(entry -> entry.value().text()).toList();
    }

    private static String directory(String path) {
        if (path.chars().allMatch(c -> c == '/')) return "/";
        return PropertyCommand.path(path);
    }

    private static void validatePattern(String pattern, boolean singleComponent) {
        if (pattern.isEmpty() || pattern.length() > MAX_PATTERN ||
                (singleComponent && pattern.indexOf('/') >= 0)) {
            throw new IllegalArgumentException("Invalid property pattern");
        }
        String[] parts = pattern.split("/+", -1);
        int components = pattern.endsWith("/") ? 1 : 0;
        for (String part : parts) {
            if (part.length() > MAX_SEGMENT) throw new IllegalArgumentException("Property pattern component too long");
            if (!part.isEmpty()) components++;
        }
        if (components > MAX_DEPTH) throw new IllegalArgumentException("Property pattern too deep");
    }

    private static boolean isDirectory(Connection connection, UUID principal, UUID target, String directory,
            WorldAuthorization authorization) throws SQLException {
        String condition = directory.equals("/") ? "" : " AND starts_with(lower(prop_path), lower(?) || '/')";
        try (PreparedStatement query = connection.prepareStatement(
                "SELECT prop_path FROM object_properties WHERE object_id=?" + condition)) {
            query.setObject(1, target);
            if (!directory.equals("/")) query.setString(2, directory);
            try (ResultSet rows = query.executeQuery()) {
                while (rows.next()) {
                    if (authorization.allowsProperty(connection, principal, target, rows.getString(1), "read_property")) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    private static PropertyTree visibleTree(Connection connection, UUID principal, UUID target,
            WorldAuthorization authorization) throws SQLException {
        PropertyTree tree = new PropertyTree();
        try (PreparedStatement query = connection.prepareStatement("""
                SELECT prop_path, lower(prop_path) FROM object_properties
                WHERE object_id=? ORDER BY prop_path
                """)) {
            query.setObject(1, target);
            try (ResultSet rows = query.executeQuery()) {
                int count = 0;
                int bytes = 0;
                while (rows.next()) {
                    String path = rows.getString(1);
                    if (!authorization.allowsProperty(connection, principal, target, path, "read_property")) continue;
                    bytes += path.getBytes(StandardCharsets.UTF_8).length;
                    if (++count > MAX_VALUES || bytes > MAX_PATH_BYTES ||
                            path.chars().filter(c -> c == '/').count() > MAX_DEPTH) {
                        throw new PropertyTree.LimitException();
                    }
                    tree.add(path, rows.getString(2), new PropertyTree.Value("", path));
                }
            }
        }
        return tree;
    }
}
