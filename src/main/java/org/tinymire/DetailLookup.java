package org.tinymire;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

final class DetailLookup {
    record Match(String path, boolean exact) { }
    private static final String THING = "/_thing/";
    private static final List<String> ALIAS_NAMESPACES = List.of("/_details/", "/_look/t-");

    private DetailLookup() { }

    static boolean approvedPath(String path) {
        return isEntry(path, THING) || ALIAS_NAMESPACES.stream().anyMatch(prefix -> isEntry(path, prefix));
    }

    private static boolean isEntry(String path, String prefix) {
        return path.regionMatches(true, 0, prefix, 0, prefix.length())
                && path.length() > prefix.length() && path.indexOf('/', prefix.length()) < 0;
    }

    static Optional<Match> match(Connection connection, UUID container, String name) throws SQLException {
        return match(connection, container, name, false);
    }

    static Optional<Match> match(Connection connection, UUID container, String name, boolean exactOnly)
            throws SQLException {
        if (name.isEmpty() || name.indexOf('/') >= 0
                || "#$*".indexOf(name.charAt(0)) >= 0) return Optional.empty();
        try (PreparedStatement query = connection.prepareStatement("""
                SELECT prop_path FROM object_properties
                WHERE object_id=? AND lower(prop_path)=lower(?)
                """)) {
            query.setObject(1, container);
            query.setString(2, THING + name);
            try (ResultSet rows = query.executeQuery()) {
                if (rows.next()) return Optional.of(new Match(rows.getString(1), true));
            }
        }
        for (String prefix : ALIAS_NAMESPACES) {
            Optional<Match> match = aliases(connection, container, prefix, name, exactOnly);
            if (match.isPresent()) return match;
        }
        return Optional.empty();
    }

    private static Optional<Match> aliases(Connection connection, UUID container, String prefix, String name,
            boolean exactOnly)
            throws SQLException {
        try (PreparedStatement query = connection.prepareStatement("""
                WITH candidates AS (
                  SELECT prop_path, substr(prop_path, ?) AS aliases
                  FROM object_properties
                  WHERE object_id=? AND starts_with(lower(prop_path), ?)
                    AND position('/' IN substr(prop_path, ?))=0
                ), matches AS (
                  SELECT prop_path,
                    CASE WHEN lower(aliases)=lower(?) OR EXISTS (
                      SELECT 1 FROM unnest(string_to_array(aliases, ';')) alias WHERE lower(alias)=lower(?)
                    ) THEN 0 ELSE 1 END AS rank
                  FROM candidates
                  WHERE lower(aliases)=lower(?) OR EXISTS (
                    SELECT 1 FROM unnest(string_to_array(aliases, ';')) alias
                    WHERE starts_with(lower(alias), lower(?))
                       OR position(' ' || lower(?) IN lower(alias)) > 0
                  )
                )
                SELECT prop_path, rank FROM matches WHERE NOT ? OR rank=0
                ORDER BY rank, lower(prop_path) LIMIT 2
                """)) {
            int start = prefix.length() + 1;
            query.setInt(1, start);
            query.setObject(2, container);
            query.setString(3, prefix);
            query.setInt(4, start);
            for (int i = 5; i <= 9; i++) query.setString(i, name);
            query.setBoolean(10, exactOnly);
            try (ResultSet rows = query.executeQuery()) {
                if (!rows.next()) return Optional.empty();
                String path = rows.getString(1);
                int rank = rows.getInt(2);
                if (rows.next() && rows.getInt(2) == rank) {
                    throw new IllegalArgumentException("I don't know which one you mean.");
                }
                return Optional.of(new Match(path, rank == 0));
            }
        }
    }
}
