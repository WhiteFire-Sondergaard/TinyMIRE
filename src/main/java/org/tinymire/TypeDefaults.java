package org.tinymire;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

final class TypeDefaults {
    private TypeDefaults() { }

    static boolean allowsProperty(Connection connection, UUID actor, UUID script, UUID target, String path,
            boolean read) throws SQLException {
        try (PreparedStatement query = connection.prepareStatement("""
                SELECT EXISTS (
                  SELECT 1 FROM property_type_defaults d
                  JOIN objects t ON t.id=? AND t.object_type=d.target_type
                  LEFT JOIN objects a ON a.id=?
                  LEFT JOIN objects s ON s.id=?
                  WHERE d.operation=?
                    AND (d.recipient_kind='PUBLIC'
                      OR (d.recipient_kind='OBJECT' AND d.recipient_id IN (a.id, s.id))
                      OR (d.recipient_kind='TYPE' AND d.recipient_type IN (a.object_type, s.object_type)))
                    AND (lower(d.prop_path)=lower(?) OR (d.subtree
                      AND (d.prop_path='/' OR starts_with(lower(?), lower(d.prop_path) || '/'))))
                    AND (d.restricted OR NOT ?))
                """)) {
            query.setObject(1, target);
            query.setObject(2, actor);
            query.setObject(3, script);
            query.setString(4, read ? "READ" : "WRITE");
            query.setString(5, path);
            query.setString(6, path);
            query.setBoolean(7, PropertyGrants.restricted(path, read));
            try (ResultSet rows = query.executeQuery()) {
                rows.next();
                return rows.getBoolean(1);
            }
        }
    }

    static List<String> command(Connection connection, UUID actor, String option, String text, String argument,
            WorldAuthorization authorization) throws SQLException {
        if (!authorization.hasCapability(connection, actor, "grant.manage", null)) {
            throw new IllegalArgumentException("Permission denied.");
        }
        return switch (option) {
            case "typegrant", "typerevoke" -> principal(connection, actor, option, text, argument);
            case "typelist" -> listCapabilities(connection, type(text), argument, false);
            case "typeobjectgrant", "typeobjectrevoke" -> object(connection, actor, option, text, argument);
            case "typeobjectlist" -> listCapabilities(connection, type(text), argument, true);
            case "typepropgrant" -> property(connection, actor, text, argument);
            case "typeproprevoke" -> revokeProperty(connection, actor, text, argument);
            case "typeproplist" -> listProperties(connection, type(text), argument);
            default -> throw new IllegalArgumentException("Unknown type default option.");
        };
    }

    private static List<String> principal(Connection connection, UUID actor, String option, String text,
            String argument) throws SQLException {
        String type = type(text);
        String[] parts = CapabilityGrants.splitArgument(argument);
        CapabilityGrants.Definition definition = CapabilityGrants.definition(connection, parts[0]);
        rejectIndividualTrust(definition.name());
        if (definition.name().equals("object.hide_contents")) {
            throw new IllegalArgumentException("Hide contents requires an individual object policy.");
        }
        if (definition.name().equals("exit.accept_arguments")) {
            throw new IllegalArgumentException("Use an object policy for exit.accept_arguments.");
        }
        if (definition.principalType() != null && !definition.principalType().equals(type)) {
            throw new IllegalArgumentException("Principal has the wrong type for this capability.");
        }
        CapabilityGrants.Scope scope = CapabilityGrants.scope(connection, actor, definition, parts[1]);
        boolean grant = option.equals("typegrant");
        String sql = grant ? """
                INSERT INTO principal_capability_type_defaults
                  (principal_type, capability, scope_kind, scope_object_id, scope_group_id, granted_by)
                VALUES (?::object_type_enum, ?, ?, ?, ?, ?) ON CONFLICT DO NOTHING
                """ : """
                DELETE FROM principal_capability_type_defaults
                WHERE principal_type=?::object_type_enum AND capability=? AND scope_kind=?
                  AND scope_object_id IS NOT DISTINCT FROM ? AND scope_group_id IS NOT DISTINCT FROM ?
                """;
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, type);
            statement.setString(2, definition.name());
            statement.setString(3, scope.kind());
            statement.setObject(4, scope.object());
            statement.setObject(5, scope.group());
            if (grant) statement.setObject(6, actor);
            if (statement.executeUpdate() == 0) {
                throw new IllegalArgumentException(grant ? "That type default already exists."
                        : "That type default does not exist.");
            }
        }
        return List.of(grant ? "Principal type default granted." : "Principal type default revoked.");
    }

    private static List<String> object(Connection connection, UUID actor, String option, String text,
            String argument) throws SQLException {
        String type = type(text);
        String[] parts = CapabilityGrants.splitArgument(argument);
        CapabilityGrants.Definition definition = CapabilityGrants.definition(connection, parts[0]);
        rejectIndividualTrust(definition.name());
        if (definition.name().equals("object.hide_contents")) {
            throw new IllegalArgumentException("Hide contents requires an individual object policy.");
        }
        if (List.of("script.approve_library", "script.approve_invoker", "exit.manage_invoker", "policy.manage")
                .contains(definition.name())) {
            throw new IllegalArgumentException("Use a principal grant for " + definition.name() + ".");
        }
        if (definition.targetType() != null && !definition.targetType().equals(type)) {
            throw new IllegalArgumentException("Target has the wrong type for this capability.");
        }
        if (definition.name().equals("exit.accept_arguments") && !parts[1].equals("*")) {
            throw new IllegalArgumentException("exit.accept_arguments requires the public principal *.");
        }
        try (PreparedStatement query = connection.prepareStatement("""
                SELECT 1 FROM capability_allowed_scopes WHERE capability=? AND scope_kind='OBJECT'
                """)) {
            query.setString(1, definition.name());
            try (ResultSet rows = query.executeQuery()) {
                if (!rows.next()) throw new IllegalArgumentException("Object scope is not allowed for this capability.");
            }
        }
        UUID subject = parts[1].equals("*") ? null : CapabilityGrants.resolve(connection, actor, parts[1]);
        if (subject != null) CapabilityGrants.requirePrincipalType(connection, definition, subject);
        boolean grant = option.equals("typeobjectgrant");
        String sql = grant ? """
                INSERT INTO object_capability_type_defaults (target_type, capability, principal_id, granted_by)
                VALUES (?::object_type_enum, ?, ?, ?) ON CONFLICT DO NOTHING
                """ : """
                DELETE FROM object_capability_type_defaults WHERE target_type=?::object_type_enum
                  AND capability=? AND principal_id IS NOT DISTINCT FROM ?
                """;
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, type);
            statement.setString(2, definition.name());
            statement.setObject(3, subject);
            if (grant) statement.setObject(4, actor);
            if (statement.executeUpdate() == 0) {
                throw new IllegalArgumentException(grant ? "That type default already exists."
                        : "That type default does not exist.");
            }
        }
        return List.of(grant ? "Object type default granted." : "Object type default revoked.");
    }

    private static List<String> property(Connection connection, UUID actor, String text, String argument)
            throws SQLException {
        String type = type(text);
        String[] parts = PropertyGrants.parts(argument, 5);
        String operation = PropertyGrants.operation(parts[0]);
        PropertyGrants.Scope recipient = PropertyGrants.scope(connection, actor, parts[1], true);
        if (recipient.kind().equals("ANY")) throw new IllegalArgumentException("Use a recipient object, type, or *.");
        boolean subtree = PropertyGrants.subtree(parts[2]);
        boolean restricted = switch (parts[3].toLowerCase(Locale.ROOT)) {
            case "normal" -> false;
            case "restricted" -> true;
            default -> throw new IllegalArgumentException("Use normal or restricted.");
        };
        String path = PropertyGrants.path(parts[4], subtree);
        if (!restricted && PropertyGrants.restricted(path, operation.equals("READ"))) {
            throw new IllegalArgumentException("That path requires restricted access.");
        }
        try (PreparedStatement query = connection.prepareStatement("""
                SELECT 1 FROM property_type_defaults
                WHERE target_type=?::object_type_enum AND recipient_kind=?
                  AND recipient_id IS NOT DISTINCT FROM ? AND recipient_type IS NOT DISTINCT FROM ?::object_type_enum
                  AND operation=? AND lower(prop_path)=lower(?) AND subtree=? AND restricted=?
                """)) {
            query.setString(1, type);
            query.setString(2, recipient.kind());
            query.setObject(3, recipient.object());
            query.setString(4, recipient.type());
            query.setString(5, operation);
            query.setString(6, path);
            query.setBoolean(7, subtree);
            query.setBoolean(8, restricted);
            try (ResultSet rows = query.executeQuery()) {
                if (rows.next()) throw new IllegalArgumentException("That property type default already exists.");
            }
        }
        auditActor(connection, actor);
        try (PreparedStatement insert = connection.prepareStatement("""
                INSERT INTO property_type_defaults
                  (target_type, recipient_kind, recipient_id, recipient_type, operation, prop_path, subtree,
                   restricted, granted_by)
                VALUES (?::object_type_enum, ?, ?, ?::object_type_enum, ?, ?, ?, ?, ?) RETURNING id
                """)) {
            insert.setString(1, type);
            insert.setString(2, recipient.kind());
            insert.setObject(3, recipient.object());
            insert.setString(4, recipient.type());
            insert.setString(5, operation);
            insert.setString(6, path);
            insert.setBoolean(7, subtree);
            insert.setBoolean(8, restricted);
            insert.setObject(9, actor);
            try (ResultSet rows = insert.executeQuery()) {
                rows.next();
                return List.of("Property type default created: " + rows.getObject(1, UUID.class));
            }
        }
    }

    private static List<String> revokeProperty(Connection connection, UUID actor, String text, String argument)
            throws SQLException {
        if (!argument.isEmpty()) throw new IllegalArgumentException("Unexpected arguments.");
        auditActor(connection, actor);
        try (PreparedStatement delete = connection.prepareStatement("DELETE FROM property_type_defaults WHERE id=?")) {
            delete.setObject(1, PropertyGrants.uuid(text));
            if (delete.executeUpdate() != 1) throw new IllegalArgumentException("Property type default not found.");
        }
        return List.of("Property type default revoked.");
    }

    private static List<String> listCapabilities(Connection connection, String type, String argument, boolean object)
            throws SQLException {
        int offset = CapabilityGrants.offset(argument);
        String sql = object ? """
                SELECT capability, COALESCE('#' || o.dbref::text, '*')
                FROM object_capability_type_defaults d LEFT JOIN objects o ON o.id=d.principal_id
                WHERE d.target_type=?::object_type_enum ORDER BY capability, principal_id NULLS FIRST LIMIT 51 OFFSET ?
                """ : """
                SELECT d.capability, CASE d.scope_kind WHEN 'GLOBAL' THEN 'global'
                    WHEN 'OBJECT' THEN 'object:#' || o.dbref::text
                    WHEN 'GROUP_OWNED' THEN 'group:#' || g.dbref::text END
                FROM principal_capability_type_defaults d
                LEFT JOIN objects o ON o.id=d.scope_object_id
                LEFT JOIN objects g ON g.id=d.scope_group_id
                WHERE d.principal_type=?::object_type_enum
                ORDER BY capability, scope_kind, scope_object_id, scope_group_id LIMIT 51 OFFSET ?
                """;
        List<String> result = new ArrayList<>();
        try (PreparedStatement query = connection.prepareStatement(sql)) {
            query.setString(1, type);
            query.setInt(2, offset);
            try (ResultSet rows = query.executeQuery()) {
                while (rows.next()) {
                    if (result.size() == 50) return more(result, offset);
                    result.add(rows.getString(1) + " " + rows.getString(2));
                }
            }
        }
        result.add(result.isEmpty() ? "No type defaults." : "End of type defaults.");
        return result;
    }

    private static List<String> listProperties(Connection connection, String type, String argument) throws SQLException {
        int offset = CapabilityGrants.offset(argument);
        List<String> result = new ArrayList<>();
        try (PreparedStatement query = connection.prepareStatement("""
                SELECT id, recipient_kind, recipient_id, recipient_type::text, operation, prop_path, subtree,
                       restricted, granted_by
                FROM property_type_defaults WHERE target_type=?::object_type_enum
                ORDER BY granted_at, id LIMIT 51 OFFSET ?
                """)) {
            query.setString(1, type);
            query.setInt(2, offset);
            try (ResultSet rows = query.executeQuery()) {
                while (rows.next()) {
                    if (result.size() == 50) return more(result, offset);
                    String recipient = switch (rows.getString(2)) {
                        case "OBJECT" -> "object:" + rows.getObject(3, UUID.class);
                        case "TYPE" -> "type:" + rows.getString(4).toLowerCase(Locale.ROOT);
                        case "PUBLIC" -> "*";
                        default -> throw new SQLException("Invalid property type default recipient.");
                    };
                    result.add(rows.getObject(1, UUID.class) + " " + rows.getString(5).toLowerCase(Locale.ROOT)
                            + " " + recipient + (rows.getBoolean(7) ? " tree " : " exact ")
                            + (rows.getBoolean(8) ? "restricted " : "normal ") + rows.getString(6)
                            + " issued-by=" + rows.getObject(9, UUID.class));
                }
            }
        }
        result.add(result.isEmpty() ? "No property type defaults." : "End of property type defaults.");
        return result;
    }

    private static List<String> more(List<String> result, int offset) {
        result.add("More type defaults: use offset " + ((long) offset + 50) + ".");
        return result;
    }

    private static String type(String text) {
        String type = text.toUpperCase(Locale.ROOT);
        if (!List.of("PERSONA", "GROUP", "ROOM", "THING", "EXIT", "SCRIPT").contains(type)) {
            throw new IllegalArgumentException("Invalid object type.");
        }
        return type;
    }

    private static void rejectIndividualTrust(String capability) {
        if (List.of("script.approved_library", "script.invoker_allowed", "registration.environment")
                .contains(capability)) {
            throw new IllegalArgumentException("That capability requires individual object trust.");
        }
    }

    private static void auditActor(Connection connection, UUID actor) throws SQLException {
        try (PreparedStatement query = connection.prepareStatement(
                "SELECT set_config('tinymire.property_grant_actor', ?, true)")) {
            query.setString(1, actor.toString());
            query.execute();
        }
    }
}
