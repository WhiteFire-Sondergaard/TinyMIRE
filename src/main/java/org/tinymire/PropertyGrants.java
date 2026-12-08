package org.tinymire;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;

final class PropertyGrants {
    record Scope(String kind, UUID object, String type) { }
    private record Access(UUID id, UUID target, UUID recipient, String operation, String path,
            boolean subtree, boolean restricted) { }

    private PropertyGrants() { }

    static boolean allows(Connection connection, UUID actor, UUID script, UUID invoker, UUID target, String path,
            boolean read) throws SQLException {
        try (PreparedStatement query = connection.prepareStatement("""
                SELECT EXISTS (
                    SELECT 1 FROM property_access_grants g
                    WHERE g.operation=? AND
                      ((g.target_id=? AND (g.recipient_id IS NULL OR g.recipient_id=? OR g.recipient_id=?))
                       OR (g.invoker_script_id=? AND ?::uuid=?::uuid
                           AND EXISTS (SELECT 1 FROM personas p WHERE p.object_id=?)))
                      AND (lower(g.prop_path)=lower(?)
                        OR (g.subtree AND (g.prop_path='/' OR starts_with(lower(?), lower(g.prop_path) || '/'))))
                      AND (g.restricted OR NOT ?))
                """)) {
            query.setString(1, read ? "READ" : "WRITE");
            query.setObject(2, target);
            query.setObject(3, actor);
            query.setObject(4, script);
            query.setObject(5, script);
            query.setObject(6, invoker);
            query.setObject(7, target);
            query.setObject(8, target);
            query.setString(9, path);
            query.setString(10, path);
            query.setBoolean(11, restricted(path, read));
            try (ResultSet rows = query.executeQuery()) {
                rows.next();
                return rows.getBoolean(1) || TypeDefaults.allowsProperty(
                        connection, actor, script, target, path, read);
            }
        }
    }

    static void setActor(Connection connection, UUID actor) throws SQLException {
        try (PreparedStatement audit = connection.prepareStatement(
                "SELECT set_config('tinymire.property_grant_actor', ?, true)")) {
            audit.setString(1, actor.toString());
            audit.execute();
        }
    }

    static List<String> command(Connection connection, UUID actor, String option, String targetText, String argument,
            WorldAuthorization authorization) throws SQLException {
        setActor(connection, actor);
        return switch (option) {
            case "propgrant" -> grant(connection, actor, targetText, argument, authorization);
            case "proprevoke" -> revoke(connection, actor, targetText, argument, authorization);
            case "proplist" -> list(connection, actor, targetText, argument, authorization);
            case "propdelegate" -> delegate(connection, actor, targetText, argument, authorization);
            case "propundelegate" -> undelegate(connection, actor, targetText, argument, authorization);
            case "propdelegations" -> delegations(connection, actor, targetText, argument, authorization);
            case "propaudit" -> audit(connection, actor, targetText, argument, authorization);
            default -> throw new IllegalArgumentException("Unknown property grant option.");
        };
    }

    private static List<String> grant(Connection connection, UUID actor, String targetText, String argument,
            WorldAuthorization authorization) throws SQLException {
        boolean invoker = targetText.equalsIgnoreCase("invoker");
        UUID target = invoker ? null : resolve(connection, actor, targetText);
        if (!invoker) requireEligibleObject(connection, target);
        String[] parts = parts(argument, 4);
        String operation = operation(parts[0]);
        UUID recipient = parts[1].equals("*") ? null : resolve(connection, actor, parts[1],
                invoker ? Set.of(World.ObjectType.SCRIPT) : Set.of(World.ObjectType.values()));
        if (recipient != null) requireEligibleObject(connection, recipient);
        if (invoker) {
            if (recipient == null) throw new IllegalArgumentException("Invoker grants require a named script.");
            try (PreparedStatement query = connection.prepareStatement("SELECT 1 FROM scripts WHERE object_id=?")) {
                query.setObject(1, recipient);
                try (ResultSet rows = query.executeQuery()) {
                    if (!rows.next()) throw new IllegalArgumentException("Invoker grants require a named script.");
                }
            }
        }
        boolean subtree = subtree(parts[2]);
        String path = path(parts[3], subtree);
        boolean privileged = canManage(connection, actor, authorization)
                || delegated(connection, actor, target, recipient, operation, path, subtree, true);
        boolean allowed = privileged || (!restricted(path, operation.equals("READ"))
                && ((!invoker && controller(connection, actor, target, authorization))
                    || delegated(connection, actor, target, recipient, operation, path, subtree, false)));
        if (!allowed) throw new IllegalArgumentException("Permission denied.");
        try (PreparedStatement query = connection.prepareStatement("""
                SELECT 1 FROM property_access_grants WHERE target_id IS NOT DISTINCT FROM ?
                  AND recipient_id IS NOT DISTINCT FROM ? AND invoker_script_id IS NOT DISTINCT FROM ?
                  AND operation=? AND lower(prop_path)=lower(?) AND subtree=? AND restricted=?
                """)) {
            query.setObject(1, target);
            query.setObject(2, invoker ? null : recipient);
            query.setObject(3, invoker ? recipient : null);
            query.setString(4, operation);
            query.setString(5, path);
            query.setBoolean(6, subtree);
            query.setBoolean(7, privileged);
            try (ResultSet rows = query.executeQuery()) {
                if (rows.next()) throw new IllegalArgumentException("That property grant already exists.");
            }
        }
        try (PreparedStatement insert = connection.prepareStatement("""
                INSERT INTO property_access_grants
                  (target_id, recipient_id, invoker_script_id, operation, prop_path, subtree, restricted, granted_by)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?) RETURNING id
                """)) {
            insert.setObject(1, target);
            insert.setObject(2, invoker ? null : recipient);
            insert.setObject(3, invoker ? recipient : null);
            insert.setString(4, operation);
            insert.setString(5, path);
            insert.setBoolean(6, subtree);
            insert.setBoolean(7, privileged);
            insert.setObject(8, actor);
            try (ResultSet rows = insert.executeQuery()) {
                rows.next();
                return List.of("Property grant created: " + rows.getObject(1, UUID.class));
            }
        }
    }

    private static List<String> revoke(Connection connection, UUID actor, String text, String argument,
            WorldAuthorization authorization) throws SQLException {
        requireEmpty(argument);
        Access grant = access(connection, uuid(text));
        boolean protectedGrant = grant.restricted()
                && (grant.subtree() || restricted(grant.path(), grant.operation().equals("READ")));
        if (!canManage(connection, actor, authorization)
                && !(grant.target() != null && controller(connection, actor, grant.target(), authorization)
                        && !protectedGrant)
                && !delegated(connection, actor, grant.target(), grant.recipient(), grant.operation(), grant.path(),
                        grant.subtree(), protectedGrant)) {
            throw new IllegalArgumentException("Permission denied.");
        }
        try (PreparedStatement delete = connection.prepareStatement("DELETE FROM property_access_grants WHERE id=?")) {
            delete.setObject(1, grant.id());
            if (delete.executeUpdate() != 1) throw new SQLException("Property grant changed during revocation.");
        }
        return List.of("Property grant revoked.");
    }

    private static List<String> delegate(Connection connection, UUID actor, String text, String argument,
            WorldAuthorization authorization) throws SQLException {
        requireManager(connection, actor, authorization);
        UUID delegate = resolve(connection, actor, text);
        try (PreparedStatement query = connection.prepareStatement("SELECT 1 FROM personas WHERE object_id=?")) {
            query.setObject(1, delegate);
            try (ResultSet rows = query.executeQuery()) {
                if (!rows.next()) throw new IllegalArgumentException("Delegate must be a persona.");
            }
        }
        String[] parts = parts(argument, 6);
        String operation = operation(parts[0]);
        Scope target = scope(connection, actor, parts[1], false);
        Scope recipient = scope(connection, actor, parts[2], true);
        boolean subtree = subtree(parts[3]);
        boolean restricted = switch (parts[4].toLowerCase(Locale.ROOT)) {
            case "restricted" -> true;
            case "normal" -> false;
            default -> throw new IllegalArgumentException("Use normal or restricted.");
        };
        String path = path(parts[5], subtree);
        if (!restricted && restricted(path, operation.equals("READ"))) {
            throw new IllegalArgumentException("That path requires restricted delegation.");
        }
        try (PreparedStatement query = connection.prepareStatement("""
                SELECT 1 FROM property_grant_delegations
                WHERE delegate_id=? AND target_kind=? AND target_id IS NOT DISTINCT FROM ?
                  AND target_type IS NOT DISTINCT FROM ?::object_type_enum AND recipient_kind=?
                  AND recipient_id IS NOT DISTINCT FROM ? AND recipient_type IS NOT DISTINCT FROM ?::object_type_enum
                  AND operation=? AND lower(prop_path)=lower(?) AND subtree=? AND restricted=?
                """)) {
            query.setObject(1, delegate);
            query.setString(2, target.kind());
            query.setObject(3, target.object());
            query.setString(4, target.type());
            query.setString(5, recipient.kind());
            query.setObject(6, recipient.object());
            query.setString(7, recipient.type());
            query.setString(8, operation);
            query.setString(9, path);
            query.setBoolean(10, subtree);
            query.setBoolean(11, restricted);
            try (ResultSet rows = query.executeQuery()) {
                if (rows.next()) throw new IllegalArgumentException("That property delegation already exists.");
            }
        }
        try (PreparedStatement insert = connection.prepareStatement("""
                INSERT INTO property_grant_delegations
                  (delegate_id, target_kind, target_id, target_type, recipient_kind, recipient_id, recipient_type,
                   operation, prop_path, subtree, restricted, granted_by)
                VALUES (?, ?, ?, ?::object_type_enum, ?, ?, ?::object_type_enum, ?, ?, ?, ?, ?) RETURNING id
                """)) {
            insert.setObject(1, delegate);
            insert.setString(2, target.kind());
            insert.setObject(3, target.object());
            insert.setString(4, target.type());
            insert.setString(5, recipient.kind());
            insert.setObject(6, recipient.object());
            insert.setString(7, recipient.type());
            insert.setString(8, operation);
            insert.setString(9, path);
            insert.setBoolean(10, subtree);
            insert.setBoolean(11, restricted);
            insert.setObject(12, actor);
            try (ResultSet rows = insert.executeQuery()) {
                rows.next();
                return List.of("Property delegation created: " + rows.getObject(1, UUID.class));
            }
        }
    }

    private static List<String> undelegate(Connection connection, UUID actor, String text, String argument,
            WorldAuthorization authorization) throws SQLException {
        requireEmpty(argument);
        requireManager(connection, actor, authorization);
        try (PreparedStatement delete = connection.prepareStatement("DELETE FROM property_grant_delegations WHERE id=?")) {
            delete.setObject(1, uuid(text));
            if (delete.executeUpdate() != 1) throw new IllegalArgumentException("Delegation not found.");
        }
        return List.of("Property delegation revoked; issued grants remain active.");
    }

    private static boolean delegated(Connection connection, UUID actor, UUID target, UUID recipient, String operation,
            String path, boolean subtree, boolean restricted) throws SQLException {
        try (PreparedStatement query = connection.prepareStatement("""
                SELECT EXISTS (
                  SELECT 1 FROM property_grant_delegations d
                  LEFT JOIN objects t ON t.id=?
                  LEFT JOIN objects r ON r.id=?
                  WHERE d.delegate_id=? AND d.operation=?
                    AND ((?::uuid IS NULL AND d.target_kind='INVOKER')
                         OR (t.id IS NOT NULL AND (d.target_kind='GLOBAL'
                             OR (d.target_kind='OBJECT' AND d.target_id=t.id)
                             OR (d.target_kind='TYPE' AND d.target_type=t.object_type))))
                    AND (d.recipient_kind='ANY' OR (d.recipient_kind='PUBLIC' AND ?::uuid IS NULL)
                         OR (d.recipient_kind='OBJECT' AND d.recipient_id=r.id)
                         OR (d.recipient_kind='TYPE' AND d.recipient_type=r.object_type))
                    AND (lower(d.prop_path)=lower(?) OR (d.subtree
                         AND (d.prop_path='/' OR starts_with(lower(?), lower(d.prop_path) || '/'))))
                    AND (NOT ? OR d.subtree)
                    AND (NOT ? OR d.restricted))
                """)) {
            query.setObject(1, target);
            query.setObject(2, recipient);
            query.setObject(3, actor);
            query.setString(4, operation);
            query.setObject(5, target);
            query.setObject(6, recipient);
            query.setString(7, path);
            query.setString(8, path);
            query.setBoolean(9, subtree);
            query.setBoolean(10, restricted);
            try (ResultSet rows = query.executeQuery()) {
                rows.next();
                return rows.getBoolean(1);
            }
        }
    }

    private static List<String> list(Connection connection, UUID actor, String text, String argument,
            WorldAuthorization authorization) throws SQLException {
        UUID target = text.equalsIgnoreCase("invoker") ? null : resolve(connection, actor, text);
        int offset = offset(argument);
        boolean all = canManage(connection, actor, authorization)
                || (target != null && controller(connection, actor, target, authorization));
        List<String> result = new ArrayList<>();
        int visible = 0;
        int examined = 0;
        try (PreparedStatement query = connection.prepareStatement("""
                SELECT id, target_id, COALESCE(recipient_id, invoker_script_id), operation, prop_path,
                       subtree, restricted, granted_by
                FROM property_access_grants WHERE target_id IS NOT DISTINCT FROM ? ORDER BY granted_at, id
                """)) {
            query.setObject(1, target);
            try (ResultSet rows = query.executeQuery()) {
                while (rows.next()) {
                    if (++examined > 4096) throw new IllegalArgumentException("Property grant listing limit exceeded.");
                    Access grant = access(rows);
                    boolean protectedGrant = grant.restricted()
                            && (grant.subtree() || restricted(grant.path(), grant.operation().equals("READ")));
                    if (!all && !delegated(connection, actor, grant.target(), grant.recipient(), grant.operation(),
                            grant.path(), grant.subtree(), protectedGrant)) continue;
                    if (visible++ < offset) continue;
                    if (result.size() == 50) {
                        result.add("More property grants: use offset " + ((long) offset + 50) + ".");
                        return result;
                    }
                    result.add(format(grant) + " issued-by=" + rows.getObject(8, UUID.class));
                }
            }
        }
        result.add(result.isEmpty() ? "No visible property grants." : "End of property grants.");
        return result;
    }

    private static List<String> delegations(Connection connection, UUID actor, String text, String argument,
            WorldAuthorization authorization) throws SQLException {
        UUID delegate = resolve(connection, actor, text);
        if (!actor.equals(delegate)) requireManager(connection, actor, authorization);
        int offset = offset(argument);
        List<String> result = new ArrayList<>();
        try (PreparedStatement query = connection.prepareStatement("""
                SELECT id, target_kind, target_id, target_type::text, recipient_kind, recipient_id,
                       recipient_type::text, operation, prop_path, subtree, restricted, granted_by
                FROM property_grant_delegations WHERE delegate_id=? ORDER BY granted_at, id LIMIT 51 OFFSET ?
                """)) {
            query.setObject(1, delegate);
            query.setInt(2, offset);
            try (ResultSet rows = query.executeQuery()) {
                while (rows.next()) {
                    if (result.size() == 50) {
                        result.add("More delegations: use offset " + ((long) offset + 50) + ".");
                        return result;
                    }
                    result.add(rows.getObject(1, UUID.class) + " target=" + scopeText(rows, 2)
                            + " recipient=" + scopeText(rows, 5) + " " + rows.getString(8).toLowerCase(Locale.ROOT)
                            + " " + (rows.getBoolean(10) ? "tree " : "exact ") + rows.getString(9)
                            + " " + (rows.getBoolean(11) ? "restricted" : "normal")
                            + " issued-by=" + rows.getObject(12, UUID.class));
                }
            }
        }
        result.add(result.isEmpty() ? "No property delegations." : "End of property delegations.");
        return result;
    }

    private static List<String> audit(Connection connection, UUID actor, String text, String argument,
            WorldAuthorization authorization) throws SQLException {
        requireManager(connection, actor, authorization);
        UUID issuer;
        try {
            issuer = UUID.fromString(text);
        } catch (IllegalArgumentException e) {
            issuer = resolve(connection, actor, text);
        }
        int offset = offset(argument);
        List<String> result = new ArrayList<>();
        try (PreparedStatement query = connection.prepareStatement("""
                SELECT grant_kind, event, grant_id, changed_by, occurred_at, details::text
                FROM property_grant_history WHERE granted_by=? ORDER BY occurred_at, id LIMIT 51 OFFSET ?
                """)) {
            query.setObject(1, issuer);
            query.setInt(2, offset);
            try (ResultSet rows = query.executeQuery()) {
                while (rows.next()) {
                    if (result.size() == 50) {
                        result.add("More audit entries: use offset " + ((long) offset + 50) + ".");
                        return result;
                    }
                    result.add(rows.getString(1) + " " + rows.getString(2) + " " + rows.getObject(3, UUID.class)
                            + " actor=" + rows.getString(4) + " at=" + rows.getString(5) + " " + rows.getString(6));
                }
            }
        }
        result.add(result.isEmpty() ? "No property grant history." : "End of property grant history.");
        return result;
    }

    private static Access access(Connection connection, UUID id) throws SQLException {
        try (PreparedStatement query = connection.prepareStatement("""
                SELECT id, target_id, COALESCE(recipient_id, invoker_script_id), operation, prop_path, subtree, restricted
                FROM property_access_grants WHERE id=?
                """)) {
            query.setObject(1, id);
            try (ResultSet rows = query.executeQuery()) {
                if (!rows.next()) throw new IllegalArgumentException("Property grant not found.");
                return access(rows);
            }
        }
    }

    private static Access access(ResultSet rows) throws SQLException {
        return new Access(rows.getObject(1, UUID.class), rows.getObject(2, UUID.class), rows.getObject(3, UUID.class),
                rows.getString(4), rows.getString(5), rows.getBoolean(6), rows.getBoolean(7));
    }

    private static String format(Access grant) {
        return grant.id() + (grant.target() == null ? " target=invoker " : " ")
                + grant.operation().toLowerCase(Locale.ROOT) + " recipient="
                + (grant.recipient() == null ? "*" : grant.recipient())
                + (grant.subtree() ? " tree " : " exact ") + grant.path()
                + (grant.restricted() ? " restricted" : " normal");
    }

    private static String scopeText(ResultSet rows, int column) throws SQLException {
        return switch (rows.getString(column)) {
            case "OBJECT" -> "object:" + rows.getObject(column + 1, UUID.class);
            case "TYPE" -> "type:" + rows.getString(column + 2).toLowerCase(Locale.ROOT);
            case "PUBLIC" -> "*";
            case "GLOBAL" -> "global";
            case "INVOKER" -> "invoker";
            case "ANY" -> "any";
            default -> throw new SQLException("Invalid property delegation scope.");
        };
    }

    static Scope scope(Connection connection, UUID actor, String text, boolean recipient) throws SQLException {
        if (!recipient && text.equalsIgnoreCase("global")) return new Scope("GLOBAL", null, null);
        if (!recipient && text.equalsIgnoreCase("invoker")) return new Scope("INVOKER", null, null);
        if (recipient && text.equalsIgnoreCase("any")) return new Scope("ANY", null, null);
        if (recipient && text.equals("*")) return new Scope("PUBLIC", null, null);
        if (text.regionMatches(true, 0, "object:", 0, 7)) {
            UUID object = resolve(connection, actor, text.substring(7));
            requireEligibleObject(connection, object);
            return new Scope("OBJECT", object, null);
        }
        if (text.regionMatches(true, 0, "type:", 0, 5)) {
            String type = text.substring(5).toUpperCase(Locale.ROOT);
            if (!List.of("PERSONA", "GROUP", "ROOM", "THING", "EXIT", "SCRIPT").contains(type)) {
                throw new IllegalArgumentException("Invalid object type.");
            }
            return new Scope("TYPE", null, type);
        }
        throw new IllegalArgumentException("Invalid property delegation scope.");
    }

    private static boolean canManage(Connection connection, UUID actor, WorldAuthorization authorization)
            throws SQLException {
        return authorization.hasCapability(connection, actor, "grant.manage", null);
    }

    private static void requireManager(Connection connection, UUID actor, WorldAuthorization authorization)
            throws SQLException {
        if (!canManage(connection, actor, authorization)) throw new IllegalArgumentException("Permission denied.");
    }

    private static boolean controller(Connection connection, UUID actor, UUID target, WorldAuthorization authorization)
            throws SQLException {
        return authorization.allows(connection, actor, target, "property.write.owner");
    }

    static boolean restricted(String path, boolean read) {
        for (String part : path.split("/")) {
            if (!part.isEmpty() && (part.charAt(0) == '@' || (!read && part.charAt(0) == '~'))) return true;
        }
        return false;
    }

    private static UUID resolve(Connection connection, UUID actor, String text) throws SQLException {
        return resolve(connection, actor, text, Set.of(World.ObjectType.values()));
    }

    private static UUID resolve(Connection connection, UUID actor, String text, Set<World.ObjectType> types)
            throws SQLException {
        if (text.isBlank()) throw new IllegalArgumentException("Specify an object.");
        ObjectExamination.Target result = ObjectExamination.resolve(connection, actor, text, types);
        if (result.error() != null) throw new IllegalArgumentException(result.error());
        return result.id();
    }

    private static void requireEligibleObject(Connection connection, UUID object) throws SQLException {
        try (PreparedStatement query = connection.prepareStatement(
                "SELECT 1 FROM objects WHERE id=? AND object_type <> 'USER'")) {
            query.setObject(1, object);
            try (ResultSet rows = query.executeQuery()) {
                if (!rows.next()) throw new IllegalArgumentException("Object is unavailable.");
            }
        }
    }

    static String operation(String text) {
        String normalized = text.toUpperCase(Locale.ROOT);
        if (!normalized.equals("READ") && !normalized.equals("WRITE")) {
            throw new IllegalArgumentException("Use read or write.");
        }
        return normalized;
    }

    static boolean subtree(String text) {
        return switch (text.toLowerCase(Locale.ROOT)) {
            case "tree" -> true;
            case "exact" -> false;
            default -> throw new IllegalArgumentException("Use exact or tree.");
        };
    }

    static String path(String text, boolean subtree) {
        if (text.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > 64 * 1024 || text.indexOf('\0') >= 0) {
            throw new IllegalArgumentException("Invalid property path.");
        }
        if (subtree && text.chars().allMatch(c -> c == '/')) return "/";
        return PropertyCommand.path(text);
    }

    static String[] parts(String text, int count) {
        String[] result = text.trim().split("\\s+", count);
        if (result.length != count || result[count - 1].isBlank()) {
            throw new IllegalArgumentException("Missing property grant arguments.");
        }
        return result;
    }

    static UUID uuid(String text) {
        try {
            return UUID.fromString(text);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("Specify a grant UUID.", e);
        }
    }

    private static int offset(String text) {
        if (text.isEmpty()) return 0;
        try {
            int value = Integer.parseInt(text);
            if (value >= 0) return value;
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("Offset must be a nonnegative integer.", e);
        }
        throw new IllegalArgumentException("Offset must be a nonnegative integer.");
    }

    private static void requireEmpty(String text) {
        if (!text.isEmpty()) throw new IllegalArgumentException("Unexpected arguments.");
    }
}
