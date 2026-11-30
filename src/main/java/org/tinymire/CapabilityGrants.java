package org.tinymire;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

final class CapabilityGrants {
    private record Scope(String kind, UUID object, UUID group) { }
    private record Definition(String name, String targetType, String principalType) { }

    private CapabilityGrants() { }

    static List<String> command(Connection connection, UUID actor, String option, String principal,
            String argument, WorldAuthorization authorization) throws SQLException {
        if (option.equals("catalog")) {
            if (!principal.isEmpty() || !argument.isEmpty()) {
                throw new IllegalArgumentException("Use @capability #catalog.");
            }
            return catalog(connection);
        }
        UUID subject = resolve(connection, actor, principal);
        boolean manager = authorization.hasCapability(connection, actor, "grant.manage", null);
        if (option.equals("grant") || option.equals("revoke")) {
            if (!manager) {
                throw new IllegalArgumentException("Permission denied.");
            }
            String[] parts = splitArgument(argument);
            Definition definition = definition(connection, parts[0]);
            requirePrincipalType(connection, definition, subject);
            Scope scope = scope(connection, actor, definition, parts[1]);
            return option.equals("grant")
                    ? grant(connection, actor, subject, definition, scope)
                    : revoke(connection, subject, definition, scope);
        }
        if (!manager && !authorization.hasCapability(connection, actor, "grant.view", subject)) {
            throw new IllegalArgumentException("Permission denied.");
        }
        return switch (option) {
            case "list" -> list(connection, subject, argument);
            case "check" -> check(connection, actor, subject, argument, authorization);
            default -> throw new IllegalArgumentException("Unknown @capability option.");
        };
    }

    static boolean has(Connection connection, UUID principal, String name, UUID target) throws SQLException {
        Definition definition = definition(connection, name);
        if (target != null) {
            requireTargetType(connection, definition, target);
        }
        if (!activePrincipal(connection, principal)) {
            return false;
        }
        if (definition.name().equals("grant.manage") && wizard(connection, principal)) {
            return true;
        }
        if (definition.name().equals("grant.view")) {
            if (has(connection, principal, "grant.manage", null)) {
                return true;
            }
            if (target != null && owns(connection, principal, target)) {
                return true;
            }
        }
        try (PreparedStatement query = connection.prepareStatement("""
                SELECT EXISTS (
                    SELECT 1 FROM capability_grants g
                    WHERE g.principal_id=? AND g.capability=?
                      AND (
                        g.scope_kind='GLOBAL'
                        OR (g.scope_kind='OBJECT' AND g.scope_object_id=?)
                        OR (g.scope_kind='GROUP_OWNED' AND EXISTS (
                            SELECT 1 FROM objects target
                            WHERE target.id=? AND target.owner_id=g.scope_group_id
                              AND (g.capability <> 'grant.view' OR EXISTS (
                                SELECT 1 FROM group_members m
                                WHERE m.group_id=g.scope_group_id AND m.persona_id=g.principal_id
                              ))
                        ))
                      )
                )
                """)) {
            query.setObject(1, principal);
            query.setString(2, definition.name());
            query.setObject(3, target);
            query.setObject(4, target);
            try (ResultSet rows = query.executeQuery()) {
                rows.next();
                return rows.getBoolean(1);
            }
        }
    }

    private static boolean activePrincipal(Connection connection, UUID principal) throws SQLException {
        try (PreparedStatement query = connection.prepareStatement("""
                SELECT EXISTS (
                    SELECT 1 FROM objects o WHERE o.id=?
                      AND (o.object_type <> 'PERSONA' OR EXISTS (
                          SELECT 1 FROM personas p JOIN users u ON u.object_id=o.owner_id
                          WHERE p.object_id=o.id AND p.is_active AND u.is_active
                      ))
                )
                """)) {
            query.setObject(1, principal);
            try (ResultSet rows = query.executeQuery()) {
                rows.next();
                return rows.getBoolean(1);
            }
        }
    }

    private static boolean wizard(Connection connection, UUID principal) throws SQLException {
        try (PreparedStatement query = connection.prepareStatement("""
                SELECT EXISTS (
                    SELECT 1 FROM objects o JOIN personas p ON p.object_id=o.id
                    JOIN users u ON u.object_id=o.owner_id
                    WHERE o.id=? AND p.is_active AND u.is_active
                      AND 'WIZARD'::object_flag_enum=ANY(o.flags)
                )
                """)) {
            query.setObject(1, principal);
            try (ResultSet rows = query.executeQuery()) {
                rows.next();
                return rows.getBoolean(1);
            }
        }
    }

    private static boolean owns(Connection connection, UUID principal, UUID target) throws SQLException {
        try (PreparedStatement query = connection.prepareStatement("""
                SELECT EXISTS (
                    SELECT 1 FROM objects o
                    LEFT JOIN objects owner ON owner.id=o.owner_id AND owner.object_type='GROUP'
                    WHERE o.id=? AND (o.id=? OR o.owner_id=? OR owner.owner_id=?)
                )
                """)) {
            query.setObject(1, target);
            query.setObject(2, principal);
            query.setObject(3, principal);
            query.setObject(4, principal);
            try (ResultSet rows = query.executeQuery()) {
                rows.next();
                return rows.getBoolean(1);
            }
        }
    }

    private static List<String> catalog(Connection connection) throws SQLException {
        List<String> result = new ArrayList<>();
        try (PreparedStatement query = connection.prepareStatement("""
                SELECT d.name, d.description, string_agg(s.scope_kind, ', ' ORDER BY s.scope_kind)
                FROM capability_definitions d JOIN capability_allowed_scopes s ON s.capability=d.name
                GROUP BY d.name, d.description ORDER BY d.name
                """); ResultSet rows = query.executeQuery()) {
            while (rows.next()) {
                result.add(rows.getString(1) + ": " + rows.getString(2) + " [" + rows.getString(3) + "]");
            }
        }
        result.add("End of capability catalog.");
        return result;
    }

    private static Definition definition(Connection connection, String name) throws SQLException {
        String normalized = name.toLowerCase(Locale.ROOT);
        try (PreparedStatement query = connection.prepareStatement(
                "SELECT name, target_type::text, principal_type::text FROM capability_definitions WHERE name=?")) {
            query.setString(1, normalized);
            try (ResultSet rows = query.executeQuery()) {
                if (!rows.next()) {
                    throw new IllegalArgumentException("Unknown capability.");
                }
                return new Definition(rows.getString(1), rows.getString(2), rows.getString(3));
            }
        }
    }

    private static Scope scope(Connection connection, UUID actor, Definition definition, String text)
            throws SQLException {
        String kind;
        UUID object = null;
        UUID group = null;
        if (text.equalsIgnoreCase("global")) {
            kind = "GLOBAL";
        } else if (text.regionMatches(true, 0, "object:", 0, 7)) {
            kind = "OBJECT";
            object = resolve(connection, actor, text.substring(7).trim());
            requireTargetType(connection, definition, object);
        } else if (text.regionMatches(true, 0, "group:", 0, 6)) {
            kind = "GROUP_OWNED";
            group = resolve(connection, actor, text.substring(6).trim());
            try (PreparedStatement query = connection.prepareStatement("SELECT 1 FROM groups WHERE object_id=?")) {
                query.setObject(1, group);
                try (ResultSet rows = query.executeQuery()) {
                    if (!rows.next()) {
                        throw new IllegalArgumentException("Group scope must reference a group.");
                    }
                }
            }
        } else {
            throw new IllegalArgumentException("Use scope global, object:<object>, or group:<group>; zones are not supported.");
        }
        try (PreparedStatement query = connection.prepareStatement(
                "SELECT 1 FROM capability_allowed_scopes WHERE capability=? AND scope_kind=?")) {
            query.setString(1, definition.name());
            query.setString(2, kind);
            try (ResultSet rows = query.executeQuery()) {
                if (!rows.next()) {
                    throw new IllegalArgumentException("That scope is not allowed for this capability.");
                }
            }
        }
        return new Scope(kind, object, group);
    }

    private static void requireTargetType(Connection connection, Definition definition, UUID target)
            throws SQLException {
        try (PreparedStatement query = connection.prepareStatement("SELECT object_type::text FROM objects WHERE id=?")) {
            query.setObject(1, target);
            try (ResultSet rows = query.executeQuery()) {
                if (!rows.next()) {
                    throw new IllegalArgumentException("Target no longer exists.");
                }
                if (definition.targetType() != null && !definition.targetType().equals(rows.getString(1))) {
                    throw new IllegalArgumentException("Target has the wrong type for this capability.");
                }
            }
        }
    }

    private static void requirePrincipalType(Connection connection, Definition definition, UUID principal)
            throws SQLException {
        if (definition.principalType() == null) {
            return;
        }
        try (PreparedStatement query = connection.prepareStatement("SELECT object_type::text FROM objects WHERE id=?")) {
            query.setObject(1, principal);
            try (ResultSet rows = query.executeQuery()) {
                if (!rows.next() || !definition.principalType().equals(rows.getString(1))) {
                    throw new IllegalArgumentException("Principal has the wrong type for this capability.");
                }
            }
        }
    }

    private static UUID resolve(Connection connection, UUID actor, String target) throws SQLException {
        if (target.isBlank()) {
            throw new IllegalArgumentException("Specify an object.");
        }
        ExperimentalExamine.Target result = ExperimentalExamine.resolve(connection, actor, target);
        if (result.error() != null) {
            throw new IllegalArgumentException(result.error());
        }
        return result.id();
    }

    private static String[] splitArgument(String input) {
        int separator = input.indexOf(' ');
        if (separator <= 0 || input.substring(separator + 1).isBlank()) {
            throw new IllegalArgumentException("Specify a capability and scope or target.");
        }
        return new String[] {input.substring(0, separator), input.substring(separator + 1).trim()};
    }

    private static List<String> grant(Connection connection, UUID actor, UUID subject,
            Definition definition, Scope scope) throws SQLException {
        try (PreparedStatement insert = connection.prepareStatement("""
                INSERT INTO capability_grants
                  (principal_id, capability, scope_kind, scope_object_id, scope_group_id, granted_by)
                VALUES (?, ?, ?, ?, ?, ?) ON CONFLICT DO NOTHING
                """)) {
            insert.setObject(1, subject);
            insert.setString(2, definition.name());
            insert.setString(3, scope.kind());
            insert.setObject(4, scope.object());
            insert.setObject(5, scope.group());
            insert.setObject(6, actor);
            if (insert.executeUpdate() == 0) {
                throw new IllegalArgumentException("That grant already exists.");
            }
        }
        return List.of("Capability granted.");
    }

    private static List<String> revoke(Connection connection, UUID subject, Definition definition, Scope scope)
            throws SQLException {
        try (PreparedStatement delete = connection.prepareStatement("""
                DELETE FROM capability_grants WHERE principal_id=? AND capability=? AND scope_kind=?
                  AND scope_object_id IS NOT DISTINCT FROM ? AND scope_group_id IS NOT DISTINCT FROM ?
                """)) {
            delete.setObject(1, subject);
            delete.setString(2, definition.name());
            delete.setString(3, scope.kind());
            delete.setObject(4, scope.object());
            delete.setObject(5, scope.group());
            if (delete.executeUpdate() == 0) {
                throw new IllegalArgumentException("That grant does not exist.");
            }
        }
        return List.of("Capability grant revoked.");
    }

    private static List<String> list(Connection connection, UUID subject, String text) throws SQLException {
        int offset = 0;
        if (!text.isEmpty()) {
            try {
                offset = Integer.parseInt(text);
                if (offset < 0) {
                    throw new NumberFormatException();
                }
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException("Grant offset must be a nonnegative integer.");
            }
        }
        List<String> result = new ArrayList<>();
        try (PreparedStatement query = connection.prepareStatement("""
                SELECT g.capability, g.scope_kind, COALESCE(o.dbref, go.dbref)
                FROM capability_grants g
                LEFT JOIN objects o ON o.id=g.scope_object_id
                LEFT JOIN objects go ON go.id=g.scope_group_id
                WHERE g.principal_id=?
                ORDER BY g.capability, g.scope_kind, g.scope_object_id, g.scope_group_id
                LIMIT 51 OFFSET ?
                """)) {
            query.setObject(1, subject);
            query.setInt(2, offset);
            try (ResultSet rows = query.executeQuery()) {
                while (rows.next()) {
                    if (result.size() == 50) {
                        result.add("More grants: use offset " + ((long) offset + 50) + ".");
                        return result;
                    }
                    String scope = switch (rows.getString(2)) {
                        case "GLOBAL" -> "global";
                        case "OBJECT" -> "object:#" + rows.getLong(3);
                        case "GROUP_OWNED" -> "group:#" + rows.getLong(3);
                        default -> throw new SQLException("Invalid grant scope");
                    };
                    result.add(rows.getString(1) + " " + scope);
                }
            }
        }
        result.add(result.isEmpty() ? "No direct grants." : "End of direct grants.");
        return result;
    }

    private static List<String> check(Connection connection, UUID actor, UUID subject, String argument,
            WorldAuthorization authorization) throws SQLException {
        if (argument.isBlank()) {
            throw new IllegalArgumentException("Specify a capability and optionally a target.");
        }
        int separator = argument.indexOf(' ');
        String name = separator < 0 ? argument : argument.substring(0, separator);
        String targetText = separator < 0 ? "" : argument.substring(separator + 1).trim();
        if (separator >= 0 && targetText.isEmpty()) {
            throw new IllegalArgumentException("Specify a target after the capability.");
        }
        UUID target = targetText.isEmpty() ? null : resolve(connection, actor, targetText);
        boolean result = authorization.hasCapability(connection, subject, name.toLowerCase(Locale.ROOT), target);
        if (target == null) {
            return List.of(result ? "Global capability applies." : "No global capability; scoped grants may still apply.");
        }
        return List.of(result ? "Capability applies to target." : "Capability does not apply to target.");
    }
}
