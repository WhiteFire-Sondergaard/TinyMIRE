package org.tinymire;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

final class PolicyGates {
    private record Selector(String kind, UUID id) { }
    private record Rule(UUID id, String policy, String kind, String authority, Selector consumer, Selector source,
            String path, boolean subtree, String effect) { }

    private PolicyGates() { }

    static List<String> command(Connection connection, UUID actor, String option, String target, String argument,
            WorldAuthorization authorization) throws SQLException {
        return switch (option) {
            case "gatecreate" -> create(connection, actor, target, argument, authorization);
            case "gaterevoke" -> revoke(connection, actor, target, argument, authorization);
            case "gatelist" -> list(connection, actor, target, argument, authorization);
            default -> throw new IllegalArgumentException("Unknown policy gate option.");
        };
    }

    private static List<String> create(Connection connection, UUID actor, String policy, String argument,
            WorldAuthorization authorization) throws SQLException {
        String[] parts = argument.trim().split("\\s+");
        policy = policy.toLowerCase(Locale.ROOT);
        if (!List.of("envprop", "mpi.macro", "mpi.property").contains(policy) || parts.length != 7) {
            throw new IllegalArgumentException("Use @capability #gatecreate <envprop|mpi.macro|mpi.property>="
                    + "<publish|source|accept> <site|source|consumer> <consumer> <source> "
                    + "<exact|tree> <path> <allow|deny|mandatory_allow>.");
        }
        String kind = parts[0].toUpperCase(Locale.ROOT);
        String authority = parts[1].toUpperCase(Locale.ROOT);
        Selector consumer = selector(connection, actor, parts[2]);
        Selector source = selector(connection, actor, parts[3]);
        boolean subtree = switch (parts[4].toLowerCase(Locale.ROOT)) {
            case "exact" -> false;
            case "tree" -> true;
            default -> throw new IllegalArgumentException("Scope must be exact or tree.");
        };
        String path = parts[5].equals("/") && subtree ? "/" : PropertyCommand.path(parts[5]);
        String effect = parts[6].toLowerCase(Locale.ROOT);
        if (!List.of("allow", "deny", "mandatory_allow").contains(effect)) {
            throw new IllegalArgumentException("Effect must be allow, deny, or mandatory_allow.");
        }
        Rule rule = new Rule(null, policy, kind, authority, consumer, source, path, subtree, effect);
        validate(rule);
        requireAuthority(connection, actor, rule, authorization);
        if (authority.equals("SOURCE") && effect.equals("allow")) {
            if (policy.equals("envprop") && EnvironmentPropertyGate.wizardReadPath(path)) {
                throw new IllegalArgumentException("Only a site manager may approve wizard-read paths.");
            }
            if (!siteOpen(connection, policy, path, subtree)) {
                throw new IllegalArgumentException("That path and scope are not open to owner publication.");
            }
        }
        try (PreparedStatement insert = connection.prepareStatement("""
                INSERT INTO policy_gate_rules
                    (policy_name, rule_kind, authority, consumer_kind, consumer_id, source_kind, source_id,
                     prop_path, subtree, effect)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT (policy_name, rule_kind, authority, consumer_kind, consumer_id,
                             source_kind, source_id, prop_path, subtree)
                DO UPDATE SET effect=EXCLUDED.effect
                RETURNING id
                """)) {
            insert.setString(1, policy);
            insert.setString(2, kind);
            insert.setString(3, authority);
            insert.setString(4, consumer.kind());
            insert.setObject(5, consumer.id());
            insert.setString(6, source.kind());
            insert.setObject(7, source.id());
            insert.setString(8, path);
            insert.setBoolean(9, subtree);
            insert.setString(10, effect);
            try (ResultSet rows = insert.executeQuery()) {
                rows.next();
                return List.of(policyLabel(policy) + " gate rule " + rows.getObject(1, UUID.class)
                        + " saved.");
            }
        }
    }

    private static void validate(Rule rule) {
        if (!rule.policy().equals("envprop") && rule.effect().equals("mandatory_allow")) {
            throw new IllegalArgumentException("MPI execution gates do not support mandatory acceptance.");
        }
        boolean valid = switch (rule.kind()) {
            case "PUBLISH" -> rule.authority().equals("SITE") && rule.consumer().kind().equals("ANY")
                    && rule.source().kind().equals("ANY") && !rule.effect().equals("mandatory_allow");
            case "SOURCE" -> List.of("SITE", "SOURCE").contains(rule.authority())
                    && !rule.effect().equals("mandatory_allow")
                    && (!rule.authority().equals("SOURCE") || !rule.source().kind().equals("ANY"));
            case "ACCEPT" -> List.of("SITE", "CONSUMER").contains(rule.authority())
                    && (!rule.authority().equals("CONSUMER")
                        || (!rule.consumer().kind().equals("ANY") && !rule.effect().equals("mandatory_allow")));
            default -> false;
        };
        if (!valid) throw new IllegalArgumentException("Invalid gate rule kind, authority, selectors, or effect.");
    }

    private static Selector selector(Connection connection, UUID actor, String text) throws SQLException {
        if (text.equals("*")) return new Selector("ANY", null);
        int colon = text.indexOf(':');
        if (colon < 1 || colon == text.length() - 1) {
            throw new IllegalArgumentException("Selectors must be *, object:<target>, or owner:<target>.");
        }
        String kind = text.substring(0, colon).toUpperCase(Locale.ROOT);
        if (!List.of("OBJECT", "OWNER").contains(kind)) {
            throw new IllegalArgumentException("Selectors must be *, object:<target>, or owner:<target>.");
        }
        UUID id = CapabilityGrants.resolve(connection, actor, text.substring(colon + 1));
        if (kind.equals("OWNER")) {
            try (PreparedStatement query = connection.prepareStatement(
                    "SELECT 1 FROM objects WHERE id=? AND object_type IN ('PERSONA', 'GROUP')")) {
                query.setObject(1, id);
                try (ResultSet rows = query.executeQuery()) {
                    if (!rows.next()) throw new IllegalArgumentException("An owner selector requires a persona or group.");
                }
            }
        }
        return new Selector(kind, id);
    }

    private static boolean siteOpen(Connection connection, String policy, String path, boolean subtree) throws SQLException {
        try (PreparedStatement query = connection.prepareStatement("""
                SELECT EXISTS (
                    SELECT 1 FROM policy_gate_rules
                    WHERE policy_name=? AND rule_kind='PUBLISH' AND effect='allow'
                      AND ((prop_path=?::citext AND (subtree OR NOT ?))
                           OR (subtree AND (prop_path='/' OR
                               left(lower(?), char_length(prop_path::text)+1)
                                   =lower(prop_path::text)||'/'))))
                  AND NOT EXISTS (
                    SELECT 1 FROM policy_gate_rules
                    WHERE policy_name=? AND rule_kind='PUBLISH' AND effect='deny'
                      AND (prop_path=?::citext
                           OR (subtree AND (prop_path='/' OR
                               left(lower(?), char_length(prop_path::text)+1)
                                   =lower(prop_path::text)||'/'))
                           OR (? AND (?='/' OR
                               left(lower(prop_path::text), char_length(?)+1)=lower(?)||'/'))))
                """)) {
            query.setString(1, policy);
            query.setString(2, path);
            query.setBoolean(3, subtree);
            query.setString(4, path);
            query.setString(5, policy);
            query.setString(6, path);
            query.setString(7, path);
            query.setBoolean(8, subtree);
            query.setString(9, path);
            query.setString(10, path);
            query.setString(11, path);
            try (ResultSet rows = query.executeQuery()) {
                rows.next();
                return rows.getBoolean(1);
            }
        }
    }

    private static void requireAuthority(Connection connection, UUID actor, Rule rule,
            WorldAuthorization authorization) throws SQLException {
        if (authorization.hasCapability(connection, actor, "grant.manage", null)) return;
        UUID governed = switch (rule.authority()) {
            case "SOURCE" -> rule.source().id();
            case "CONSUMER" -> rule.consumer().id();
            default -> null;
        };
        if (governed == null || (!authorization.allows(connection, actor, governed, "flag.ordinary")
                && !authorization.hasCapability(connection, actor, "policy.manage", governed))) {
            throw new IllegalArgumentException("Permission denied.");
        }
    }

    private static List<String> revoke(Connection connection, UUID actor, String target, String argument,
            WorldAuthorization authorization) throws SQLException {
        if (!argument.isEmpty()) throw new IllegalArgumentException("Use @capability #gaterevoke <rule-id>.");
        UUID id;
        try {
            id = UUID.fromString(target);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("Specify a gate rule ID.");
        }
        Rule rule;
        try (PreparedStatement query = connection.prepareStatement("""
                SELECT id, rule_kind, authority, consumer_kind, consumer_id, source_kind, source_id,
                       prop_path::text, subtree, effect, policy_name FROM policy_gate_rules WHERE id=? FOR UPDATE
                """)) {
            query.setObject(1, id);
            try (ResultSet rows = query.executeQuery()) {
                if (!rows.next()) throw new IllegalArgumentException("Gate rule not found.");
                rule = rule(rows);
            }
        }
        requireAuthority(connection, actor, rule, authorization);
        try (PreparedStatement delete = connection.prepareStatement("DELETE FROM policy_gate_rules WHERE id=?")) {
            delete.setObject(1, id);
            delete.executeUpdate();
        }
        return List.of(policyLabel(rule.policy()) + " gate rule revoked.");
    }

    private static List<String> list(Connection connection, UUID actor, String target, String argument,
            WorldAuthorization authorization) throws SQLException {
        UUID object = CapabilityGrants.resolve(connection, actor, target);
        if (!authorization.hasCapability(connection, actor, "grant.manage", null)
                && !authorization.allows(connection, actor, object, "flag.ordinary")
                && !authorization.hasCapability(connection, actor, "policy.manage", object)) {
            throw new IllegalArgumentException("Permission denied.");
        }
        int offset = CapabilityGrants.offset(argument);
        List<String> result = relevant(connection, actor, object, false, offset, 50, false, authorization);
        if (result.isEmpty()) result.add("No matching gate rules.");
        else if (!result.getLast().startsWith("More gate rules:")) result.add("End of gate rules.");
        result.add("Live defaults and candidate eligibility are not evaluated by this listing.");
        return result;
    }

    static List<String> direct(Connection connection, UUID actor, UUID object, WorldAuthorization authorization)
            throws SQLException {
        return relevant(connection, actor, object, true, 0, 5, false, authorization);
    }

    static List<String> relevant(Connection connection, UUID actor, UUID object, boolean direct, int offset,
            int limit, boolean labelRelation, WorldAuthorization authorization) throws SQLException {
        boolean site = authorization.hasCapability(connection, actor, "grant.manage", null);
        ObjectInformation information = new ObjectInformation(connection, authorization, actor, actor);
        List<String> result = new ArrayList<>();
        try (PreparedStatement query = connection.prepareStatement("""
                SELECT r.id, r.rule_kind, r.authority, r.consumer_kind, r.consumer_id, r.source_kind, r.source_id,
                       r.prop_path::text, r.subtree, r.effect, r.policy_name,
                       (r.consumer_id=target.id OR r.source_id=target.id) AS directly_related
                FROM policy_gate_rules r JOIN objects target ON target.id=?
                LEFT JOIN objects target_owner ON target_owner.id=target.owner_id
                WHERE r.consumer_id=target.id OR r.source_id=target.id
                   OR (? AND (r.rule_kind='PUBLISH'
                       OR r.source_kind='ANY' OR r.consumer_kind='ANY'
                       OR (r.consumer_kind='OWNER' AND r.consumer_id=target.owner_id)
                       OR (r.source_kind='OWNER' AND r.source_id=target.owner_id)
                       OR (r.consumer_kind IN ('OBJECT', 'OWNER')
                           AND ((target.object_type='GROUP' AND r.consumer_id=target.owner_id)
                                OR (target_owner.object_type='GROUP'
                                    AND r.consumer_id=target_owner.owner_id)))))
                ORDER BY r.rule_kind, r.prop_path, r.id LIMIT ? OFFSET ?
                """)) {
            query.setObject(1, object);
            query.setBoolean(2, !direct);
            query.setInt(3, limit + 1);
            query.setInt(4, offset);
            try (ResultSet rows = query.executeQuery()) {
                while (rows.next()) {
                    if (result.size() == limit) {
                        result.add(direct ? "More direct rules; use @capability #gatelist."
                                : "More gate rules: use offset " + ((long) offset + limit) + ".");
                        return result;
                    }
                    Rule rule = rule(rows);
                    boolean consumerVisible = visible(information, rule.consumer(), site);
                    boolean sourceVisible = visible(information, rule.source(), site);
                    boolean pathVisible = consumerVisible && sourceVisible
                            && pathVisible(connection, actor, rule, site, authorization);
                    result.add((labelRelation ? (rows.getBoolean(12) ? "direct " : "indirect ") : "")
                            + rule.id() + " " + rule.policy() + " " + rule.kind().toLowerCase(Locale.ROOT) + " "
                            + rule.authority().toLowerCase(Locale.ROOT) + " "
                            + describe(connection, rule.consumer(), consumerVisible) + " "
                            + describe(connection, rule.source(), sourceVisible) + " "
                            + (rule.subtree() ? "tree " : "exact ") + (pathVisible ? rule.path() : "(hidden)")
                            + " " + rule.effect());
                }
            }
        }
        return result;
    }

    private static boolean pathVisible(Connection connection, UUID actor, Rule rule, boolean site,
            WorldAuthorization authorization) throws SQLException {
        if (site) return true;
        if (EnvironmentPropertyGate.wizardReadPath(rule.path())) return false;
        if (rule.source().id() == null) return true;
        if (rule.source().kind().equals("OBJECT")) {
            return authorization.allowsProperty(connection, actor, rule.source().id(), rule.path(), "read_property");
        }
        return authorization.allows(connection, actor, rule.source().id(), "flag.ordinary");
    }

    private static boolean visible(ObjectInformation information, Selector selector, boolean site) throws SQLException {
        return site || selector.id() == null || information.canIdentity(selector.id());
    }

    private static String describe(Connection connection, Selector selector, boolean visible) throws SQLException {
        if (selector.id() == null) return "*";
        if (!visible) return selector.kind().toLowerCase(Locale.ROOT) + ":(hidden)";
        try (PreparedStatement query = connection.prepareStatement("SELECT dbref FROM objects WHERE id=?")) {
            query.setObject(1, selector.id());
            try (ResultSet rows = query.executeQuery()) {
                if (!rows.next()) throw new SQLException("Gate selector no longer exists.");
                return selector.kind().toLowerCase(Locale.ROOT) + ":#" + rows.getLong(1);
            }
        }
    }

    private static Rule rule(ResultSet rows) throws SQLException {
        return new Rule(rows.getObject(1, UUID.class), rows.getString(11), rows.getString(2), rows.getString(3),
                new Selector(rows.getString(4), rows.getObject(5, UUID.class)),
                new Selector(rows.getString(6), rows.getObject(7, UUID.class)),
                rows.getString(8), rows.getBoolean(9), rows.getString(10));
    }

    private static String policyLabel(String policy) {
        return policy.equals("envprop") ? "Envprop" : policy;
    }
}
