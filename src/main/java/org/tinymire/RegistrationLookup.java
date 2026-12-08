package org.tinymire;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;

final class RegistrationLookup {
    private RegistrationLookup() { }

    static ObjectExamination.Target object(Connection connection, UUID subject, UUID principal, String name)
            throws SQLException {
        return object(connection, subject, principal, name, true);
    }

    static ObjectExamination.Target object(Connection connection, UUID subject, UUID principal, String name,
            boolean wizardAuthority) throws SQLException {
        if (name.startsWith("#")) {
            int colon = name.indexOf(':');
            if (colon < 0) {
                return invalid();
            }
            ObjectExamination.Target group = ObjectExamination.resolve(connection, subject, name.substring(0, colon),
                    Set.of(World.ObjectType.GROUP));
            if (group.error() != null || !canUseGroup(connection, principal, group.id(), wizardAuthority)) {
                return new ObjectExamination.Target(null, "Group registration unavailable.");
            }
            return lookup(connection, List.of(group.id()), name.substring(colon + 1));
        }
        List<UUID> sources = sources(connection, subject, null, false);
        return lookup(connection, sources, name);
    }

    static ObjectExamination.Target library(Connection connection, UUID script, UUID owner, String name)
            throws SQLException {
        return lookup(connection, sources(connection, script, owner, true), "lib/" + name);
    }

    private static boolean canUseGroup(Connection connection, UUID subject, UUID group, boolean wizardAuthority)
            throws SQLException {
        try (PreparedStatement query = connection.prepareStatement("""
                SELECT EXISTS (
                    SELECT 1 FROM objects g
                    WHERE g.id=? AND g.object_type='GROUP'
                      AND (g.id=? OR g.owner_id=? OR EXISTS (
                          SELECT 1 FROM group_members m WHERE m.group_id=g.id AND m.persona_id=?)
                        OR (? AND EXISTS (
                          SELECT 1 FROM objects p WHERE p.id=? AND p.object_type='PERSONA'
                            AND 'WIZARD'::object_flag_enum=ANY(p.flags)
                            AND NOT 'QUELL'::object_flag_enum=ANY(p.flags)))
                        OR EXISTS (
                          SELECT 1 FROM capability_grants c WHERE c.principal_id=?
                            AND c.capability='grant.manage' AND c.scope_kind='GLOBAL')))
                """)) {
            query.setObject(1, group);
            query.setObject(2, subject);
            query.setObject(3, subject);
            query.setObject(4, subject);
            query.setBoolean(5, wizardAuthority);
            query.setObject(6, subject);
            query.setObject(7, subject);
            try (ResultSet rows = query.executeQuery()) {
                rows.next();
                return rows.getBoolean(1);
            }
        }
    }

    private static List<UUID> sources(Connection connection, UUID subject, UUID scriptOwner, boolean library)
            throws SQLException {
        List<UUID> result = new ArrayList<>();
        UUID owner;
        UUID location;
        try (PreparedStatement query = connection.prepareStatement("""
                SELECT CASE WHEN object_type IN ('PERSONA', 'GROUP') THEN NULL ELSE owner_id END, location_id
                FROM objects WHERE id=? AND object_type <> 'USER'
                """)) {
            query.setObject(1, subject);
            try (ResultSet rows = query.executeQuery()) {
                if (!rows.next()) {
                    throw new SQLException("Registration lookup subject no longer exists.");
                }
                UUID currentOwner = rows.getObject(1, UUID.class);
                if (library && !scriptOwner.equals(currentOwner)) {
                    throw new SQLException("Script owner changed during registration lookup.");
                }
                owner = library ? scriptOwner : currentOwner;
                location = rows.getObject(2, UUID.class);
            }
        }
        result.add(subject);
        if (owner != null && !result.contains(owner)) {
            result.add(owner);
        }
        if (library) {
            try (PreparedStatement query = connection.prepareStatement("""
                    SELECT w.global_room_id, EXISTS (
                      SELECT 1 FROM object_capability_policies p
                      WHERE p.object_id=w.global_room_id AND p.capability='registration.environment'
                        AND p.principal_id IS NULL)
                    FROM world_settings w
                    """)) {
                try (ResultSet rows = query.executeQuery()) {
                    if (!rows.next()) throw new SQLException("Global environment is not configured.");
                    UUID global = rows.getObject(1, UUID.class);
                    if (rows.getBoolean(2) && !result.contains(global)) result.add(global);
                }
            }
            return result;
        }
        UUID trustedOwner = owner == null ? subject : owner;
        try (PreparedStatement query = connection.prepareStatement("""
                WITH RECURSIVE ancestors(id, location_id, owner_id, object_type, path) AS (
                    SELECT id, location_id, owner_id, object_type, ARRAY[id]
                    FROM objects WHERE id=?
                    UNION ALL
                    SELECT o.id, o.location_id, o.owner_id, o.object_type, a.path || o.id
                    FROM ancestors a JOIN objects o ON o.id=a.location_id
                    WHERE NOT o.id=ANY(a.path) AND cardinality(a.path)<256
                )
                SELECT a.id FROM ancestors a
                WHERE a.object_type IN ('ROOM', 'THING') AND
                  (a.owner_id=? OR EXISTS (
                    SELECT 1 FROM object_capability_policies p
                    WHERE p.object_id=a.id AND p.capability='registration.environment'
                      AND p.principal_id IS NULL))
                ORDER BY cardinality(a.path)
                """)) {
            query.setObject(1, location);
            query.setObject(2, trustedOwner);
            try (ResultSet rows = query.executeQuery()) {
                while (rows.next()) {
                    UUID candidate = rows.getObject(1, UUID.class);
                    if (!result.contains(candidate)) result.add(candidate);
                }
            }
        }
        return result;
    }

    private static ObjectExamination.Target lookup(Connection connection, List<UUID> sources, String name)
            throws SQLException {
        if (name.isBlank() || name.startsWith("/") || name.endsWith("/") || name.contains("//")
                || name.indexOf(':') >= 0 || name.chars().anyMatch(Character::isWhitespace)) {
            return invalid();
        }
        try (PreparedStatement query = connection.prepareStatement("""
                SELECT p.prop_type::text, p.prop_reference_id, o.id
                FROM object_properties p LEFT JOIN objects o
                  ON o.id=p.prop_reference_id AND o.object_type <> 'USER'
                WHERE p.object_id=? AND lower(p.prop_path)=lower(?)
                """)) {
            for (UUID source : sources) {
                query.setObject(1, source);
                query.setString(2, "/_reg/" + name);
                try (ResultSet rows = query.executeQuery()) {
                    if (rows.next()) {
                        if (!"REFERENCE".equals(rows.getString(1)) || rows.getObject(3, UUID.class) == null) {
                            return new ObjectExamination.Target(null, "Registration target is invalid or missing.");
                        }
                        return new ObjectExamination.Target(rows.getObject(3, UUID.class), null);
                    }
                }
            }
        }
        return new ObjectExamination.Target(null, "I don't see that here.");
    }

    private static ObjectExamination.Target invalid() {
        return new ObjectExamination.Target(null, "Invalid registration name.");
    }
}
