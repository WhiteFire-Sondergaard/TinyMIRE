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
    record Scope(String kind, UUID object, UUID group) { }
    record Definition(String name, String targetType, String principalType) { }

    private CapabilityGrants() { }

    static List<String> command(Connection connection, UUID actor, String option, String principal,
            String argument, WorldAuthorization authorization) throws SQLException {
        if (option.equals("requestname") || option.equals("requestdefault")) {
            return RequesterNamePolicy.command(connection, actor, option, principal, argument, authorization);
        }
        if (option.equals("remotelook")) {
            return RemoteLookPolicy.command(connection, actor, principal, argument, authorization);
        }
        if (option.equals("inspect")) {
            return PermissionInspection.command(connection, actor, principal, argument, authorization);
        }
        if (List.of("gatecreate", "gaterevoke", "gatelist").contains(option)) {
            return PolicyGates.command(connection, actor, option, principal, argument, authorization);
        }
        if (option.equals("policy") || option.equals("policydefault")) {
            return ObjectPolicies.command(connection, actor, option, principal, argument, authorization);
        }
        if (List.of("audit", "auditactor", "auditcap", "auditobject").contains(option)) {
            return CapabilityAudit.command(connection, actor, option, principal, argument, authorization);
        }
        if (List.of("propgrant", "proprevoke", "proplist", "propdelegate", "propundelegate",
                "propdelegations", "propaudit").contains(option)) {
            return PropertyGrants.command(connection, actor, option, principal, argument, authorization);
        }
        if (List.of("typegrant", "typerevoke", "typelist", "typeobjectgrant", "typeobjectrevoke",
                "typeobjectlist", "typepropgrant", "typeproprevoke", "typeproplist").contains(option)) {
            return TypeDefaults.command(connection, actor, option, principal, argument, authorization);
        }
        if (option.equals("catalog")) {
            if (!principal.isEmpty() || !argument.isEmpty()) {
                throw new IllegalArgumentException("Use @capability #catalog.");
            }
            requireCommandAuthorization(connection, actor, null, option, authorization);
            return catalog(connection);
        }
        if (List.of("objectgrant", "objectrevoke", "objectlist").contains(option)) {
            return objectPolicy(connection, actor, option, principal, argument, authorization);
        }
        if (!List.of("grant", "revoke", "list", "check").contains(option)) {
            throw new IllegalArgumentException("Unknown @capability option.");
        }
        UUID subject = resolve(connection, actor, principal);
        requireCommandAuthorization(connection, actor, subject, option, authorization);
        if (option.equals("grant") || option.equals("revoke")) {
            String[] parts = splitArgument(argument);
            Definition definition = definition(connection, parts[0]);
            if (List.of("exit.accept_arguments", "script.approved_library", "script.invoker_allowed",
                    "registration.environment",
                    "object.hide_contents")
                    .contains(definition.name())) {
                throw new IllegalArgumentException("Use an object policy for " + definition.name() + ".");
            }
            requirePrincipalType(connection, definition, subject);
            Scope scope = scope(connection, actor, definition, parts[1]);
            return option.equals("grant")
                    ? grant(connection, actor, subject, definition, scope)
                    : revoke(connection, subject, definition, scope);
        }
        return switch (option) {
            case "list" -> list(connection, subject, argument);
            case "check" -> check(connection, actor, subject, argument, authorization);
            default -> throw new IllegalArgumentException("Unknown @capability option.");
        };
    }

    static boolean canChangeFlag(Connection connection, UUID actor, UUID target, FlagCommand.Flag flag,
            boolean clear, String fallbackAction, WorldAuthorization authorization) throws SQLException {
        boolean mapped = false;
        try (PreparedStatement query = connection.prepareStatement("""
                SELECT f.capability, f.effect FROM capability_flag_effects f
                JOIN objects o ON o.object_type=f.object_type
                WHERE o.id=? AND f.flag=?::object_flag_enum
                """)) {
            query.setObject(1, target);
            query.setString(2, flag.name());
            try (ResultSet rows = query.executeQuery()) {
                while (rows.next()) {
                    mapped = true;
                    boolean allowed = rows.getString(2).equals("PUBLIC_OBJECT")
                            ? authorization.canManageObjectCapability(connection, actor, target, rows.getString(1))
                            : authorization.canManagePrincipalCapability(connection, actor, target,
                                    rows.getString(1), clear);
                    if (!allowed) {
                        return false;
                    }
                }
            }
        }
        return mapped || authorization.allows(connection, actor, target, fallbackAction);
    }

    private static List<String> objectPolicy(Connection connection, UUID actor, String option, String targetText,
            String argument, WorldAuthorization authorization) throws SQLException {
        UUID target = resolve(connection, actor, targetText);
        if (option.equals("objectlist")) {
            int offset = offset(argument);
            requireCommandAuthorization(connection, actor, target, "list", authorization);
            List<String> result = new ArrayList<>();
            try (PreparedStatement query = connection.prepareStatement("""
                    SELECT p.capability, o.dbref FROM object_capability_policies p
                    LEFT JOIN objects o ON o.id=p.principal_id WHERE p.object_id=?
                    ORDER BY p.capability, o.dbref NULLS FIRST LIMIT 51 OFFSET ?
                    """)) {
                query.setObject(1, target);
                query.setInt(2, offset);
                try (ResultSet rows = query.executeQuery()) {
                    while (rows.next()) {
                        if (result.size() == 50) {
                            result.add("More object policies: use offset " + ((long) offset + 50) + ".");
                            return result;
                        }
                        String capability = rows.getString(1);
                        long dbref = rows.getLong(2);
                        result.add(capability + " " + (rows.wasNull() ? "*" : "#" + dbref));
                    }
                }
            }
            result.add(result.isEmpty() ? "No object policies." : "End of object policies.");
            return result;
        }
        String[] parts = splitArgument(argument);
        Definition definition = definition(connection, parts[0]);
        if (List.of("script.approve_library", "script.approve_invoker", "exit.manage_invoker", "policy.manage")
                .contains(definition.name())) {
            throw new IllegalArgumentException("Use a principal grant for " + definition.name() + ".");
        }
        if (List.of("exit.accept_arguments", "script.approved_library", "script.invoker_allowed",
                "registration.environment",
                "object.hide_contents")
                .contains(definition.name())
                && !parts[1].equals("*")) {
            throw new IllegalArgumentException(definition.name() + " requires the public principal *.");
        }
        requireTargetType(connection, definition, target);
        if (definition.name().equals("object.hide_contents")) {
            try (PreparedStatement query = connection.prepareStatement(
                    "SELECT 1 FROM objects WHERE id=? AND object_type IN ('ROOM', 'THING', 'PERSONA')")) {
                query.setObject(1, target);
                try (ResultSet rows = query.executeQuery()) {
                    if (!rows.next()) {
                        throw new IllegalArgumentException("Hide contents requires a room, thing, or persona.");
                    }
                }
            }
        }
        if (definition.name().equals("registration.environment")) {
            try (PreparedStatement query = connection.prepareStatement(
                    "SELECT 1 FROM objects WHERE id=? AND object_type IN ('ROOM', 'THING')")) {
                query.setObject(1, target);
                try (ResultSet rows = query.executeQuery()) {
                    if (!rows.next()) {
                        throw new IllegalArgumentException("Registration environment must be a room or thing.");
                    }
                }
            }
        }
        scope(connection, actor, definition, "object:" + targetText);
        UUID subject = parts[1].equals("*") ? null : resolve(connection, actor, parts[1]);
        if (subject != null) {
            requirePrincipalType(connection, definition, subject);
        }
        if (!authorization.canManageObjectCapability(connection, actor, target, definition.name())
                && !(definition.name().equals("script.approved_library")
                    && authorization.hasCapability(connection, actor, "script.approve_library", target))
                && !(definition.name().equals("script.invoker_allowed")
                    && authorization.hasCapability(connection, actor, "script.approve_invoker", target))) {
            throw new IllegalArgumentException("Permission denied.");
        }
        boolean grant = option.equals("objectgrant");
        String sql = grant
                ? "INSERT INTO object_capability_policies (object_id, capability, principal_id, granted_by) "
                    + "VALUES (?, ?, ?, ?) ON CONFLICT DO NOTHING"
                : "DELETE FROM object_capability_policies WHERE object_id=? AND capability=? "
                    + "AND principal_id IS NOT DISTINCT FROM ?";
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setObject(1, target);
            statement.setString(2, definition.name());
            statement.setObject(3, subject);
            if (grant) {
                statement.setObject(4, actor);
            }
            if (statement.executeUpdate() == 0) {
                throw new IllegalArgumentException(grant ? "That object policy already exists."
                        : "That object policy does not exist.");
            }
        }
        return List.of(grant ? "Object policy granted." : "Object policy revoked.");
    }

    private static void requireCommandAuthorization(Connection connection, UUID actor, UUID subject, String action,
            WorldAuthorization authorization) throws SQLException {
        if (!authorization.allowsCapabilityCommand(connection, actor, subject, action)) {
            throw new IllegalArgumentException("Permission denied.");
        }
    }

    static void validateCapability(Connection connection, String name, UUID target) throws SQLException {
        Definition definition = definition(connection, name);
        if (target != null) {
            requireTargetType(connection, definition, target);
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

    static Definition definition(Connection connection, String name) throws SQLException {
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

    static Scope scope(Connection connection, UUID actor, Definition definition, String text)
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

    static void requirePrincipalType(Connection connection, Definition definition, UUID principal)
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

    static UUID resolve(Connection connection, UUID actor, String target) throws SQLException {
        if (target.isBlank()) {
            throw new IllegalArgumentException("Specify an object.");
        }
        ObjectExamination.Target result = ObjectExamination.resolve(connection, actor, target);
        if (result.error() != null) {
            throw new IllegalArgumentException(result.error());
        }
        return result.id();
    }

    static String[] splitArgument(String input) {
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
        int offset = offset(text);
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

    static int offset(String text) {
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
        return offset;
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
