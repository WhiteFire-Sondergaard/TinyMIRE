package org.tinymire;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

final class ObjectPolicies {
    private record Selection(String policy, String effect) { }
    private record Values(String object, String typeDefault) {
        String effective() {
            return object.equals("inherit") ? typeDefault : object;
        }
    }

    private ObjectPolicies() { }

    static List<String> command(Connection connection, UUID actor, String option, String target,
            String argument, WorldAuthorization authorization) throws SQLException {
        Selection selection = selection(argument);
        if (option.equals("policy")) {
            return objectCommand(connection, actor, target, selection.policy(), selection.effect(), authorization);
        }
        return typeCommand(connection, actor, target, selection, authorization);
    }

    static List<String> objectCommand(Connection connection, UUID actor, String targetText, String policy,
            String effect, WorldAuthorization authorization) throws SQLException {
        UUID target = CapabilityGrants.resolve(connection, actor, targetText);
        if (!authorization.allows(connection, actor, target, "flag.ordinary")
                && !authorization.hasCapability(connection, actor, "grant.manage", null)
                && !authorization.hasCapability(connection, actor, "policy.manage", target)) {
            throw new IllegalArgumentException("Permission denied.");
        }
        Values current = values(connection, target, policy);
        if (!effect.isEmpty()) {
            String choice = choice(effect);
            if (choice.equals("inherit")) {
                try (PreparedStatement delete = connection.prepareStatement(
                        "DELETE FROM object_policy_rules WHERE object_id=? AND policy_name=?")) {
                    delete.setObject(1, target);
                    delete.setString(2, policy);
                    delete.executeUpdate();
                }
            } else {
                try (PreparedStatement update = connection.prepareStatement("""
                        INSERT INTO object_policy_rules (object_id, policy_name, effect) VALUES (?, ?, ?)
                        ON CONFLICT (object_id, policy_name) DO UPDATE SET effect=EXCLUDED.effect
                        WHERE object_policy_rules.effect IS DISTINCT FROM EXCLUDED.effect
                        """)) {
                    update.setObject(1, target);
                    update.setString(2, policy);
                    update.setString(3, choice);
                    update.executeUpdate();
                }
            }
            current = values(connection, target, policy);
        }
        String label = policy.equals("look.remote") ? "Remote look" : "Object";
        return List.of(label + " policy: " + current.object() + ".",
                "Type default: " + current.typeDefault() + "; effective: " + current.effective() + ".");
    }

    private static List<String> typeCommand(Connection connection, UUID actor, String typeText,
            Selection selection, WorldAuthorization authorization) throws SQLException {
        if (!authorization.hasCapability(connection, actor, "grant.manage", null)) {
            throw new IllegalArgumentException("Permission denied.");
        }
        String type = typeText.toUpperCase(Locale.ROOT);
        String current = typeDefault(connection, type, selection.policy());
        if (!selection.effect().isEmpty()) {
            String choice = choice(selection.effect());
            if (choice.equals("inherit")) {
                try (PreparedStatement delete = connection.prepareStatement("""
                        DELETE FROM object_policy_type_defaults WHERE policy_name=? AND object_type::text=?
                        """)) {
                    delete.setString(1, selection.policy());
                    delete.setString(2, type);
                    delete.executeUpdate();
                }
            } else {
                try (PreparedStatement update = connection.prepareStatement("""
                        INSERT INTO object_policy_type_defaults (policy_name, object_type, effect)
                        SELECT policy_name, object_type, ? FROM policy_object_types
                        WHERE policy_name=? AND object_type::text=?
                        ON CONFLICT (policy_name, object_type) DO UPDATE SET effect=EXCLUDED.effect
                        WHERE object_policy_type_defaults.effect IS DISTINCT FROM EXCLUDED.effect
                        """)) {
                    update.setString(1, choice);
                    update.setString(2, selection.policy());
                    update.setString(3, type);
                    update.executeUpdate();
                }
            }
            current = typeDefault(connection, type, selection.policy());
        }
        return List.of("Policy " + selection.policy() + " type default for " + type + ": " + current + ".");
    }

    private static Values values(Connection connection, UUID target, String policy) throws SQLException {
        try (PreparedStatement query = connection.prepareStatement("""
                SELECT COALESCE(r.effect, 'inherit'), COALESCE(d.effect, 'inherit')
                FROM objects o JOIN policy_object_types t ON t.object_type=o.object_type AND t.policy_name=?
                LEFT JOIN object_policy_rules r ON r.object_id=o.id AND r.policy_name=t.policy_name
                LEFT JOIN object_policy_type_defaults d ON d.policy_name=t.policy_name AND d.object_type=o.object_type
                WHERE o.id=?
                """)) {
            query.setString(1, policy);
            query.setObject(2, target);
            try (ResultSet rows = query.executeQuery()) {
                if (!rows.next()) throw new IllegalArgumentException("Unknown policy or unsupported object type.");
                return new Values(rows.getString(1), rows.getString(2));
            }
        }
    }

    private static String typeDefault(Connection connection, String type, String policy) throws SQLException {
        try (PreparedStatement query = connection.prepareStatement("""
                SELECT COALESCE(d.effect, 'inherit') FROM policy_object_types t
                LEFT JOIN object_policy_type_defaults d ON d.policy_name=t.policy_name AND d.object_type=t.object_type
                WHERE t.policy_name=? AND t.object_type::text=?
                """)) {
            query.setString(1, policy);
            query.setString(2, type);
            try (ResultSet rows = query.executeQuery()) {
                if (!rows.next()) throw new IllegalArgumentException("Unknown policy or unsupported object type.");
                return rows.getString(1);
            }
        }
    }

    private static Selection selection(String argument) {
        String[] parts = argument.trim().split("\\s+", 2);
        if (parts[0].isEmpty()) throw new IllegalArgumentException("Specify a policy and optional effect.");
        return new Selection(parts[0].toLowerCase(Locale.ROOT), parts.length == 1 ? "" : parts[1]);
    }

    private static String choice(String effect) {
        String value = effect.toLowerCase(Locale.ROOT);
        if (!List.of("inherit", "allow", "deny").contains(value)) {
            throw new IllegalArgumentException("Use inherit, allow, or deny.");
        }
        return value;
    }
}
