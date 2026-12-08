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

final class ScriptCommands {
    private record Script(UUID id, String name, World.ScriptLanguage language, String source, UUID published) { }
    private record Revision(UUID id, String source, String language) { }

    private ScriptCommands() { }

    static List<String> command(Connection connection, UUID actor, String option, String target,
            String argument, WorldAuthorization authorization, LuaRuntime lua) throws SQLException {
        if (option.equals("create")) {
            World.ScriptLanguage language = parseLanguage(argument, "Use @program #create <name>=<JS|LUA>.");
            String name = Building.validName(target, false);
            authorize(connection, authorization, actor, actor, "build.create");
            UUID id = Building.create(connection, actor, "SCRIPT", name, actor);
            try (PreparedStatement insert = connection.prepareStatement(
                    "INSERT INTO scripts (object_id, language) VALUES (?, CAST(? AS script_language_enum))")) {
                insert.setObject(1, id);
                insert.setString(2, language.name());
                insert.executeUpdate();
            }
            try (PreparedStatement query = connection.prepareStatement("SELECT dbref FROM objects WHERE id=?")) {
                query.setObject(1, id);
                try (ResultSet rows = query.executeQuery()) {
                    rows.next();
                    return List.of("Script created: " + name + "(#" + rows.getLong(1) + "). Draft language: "
                            + language.name() + ".");
                }
            }
        }
        if (option.equals("authority")) {
            return authority(connection, actor, target, argument, authorization);
        }
        boolean modifies = option.equals("publish") || option.equals("publish-delegated")
                || option.equals("restore") || option.equals("drop")
                || option.equals("language");
        Script script = resolve(connection, actor, target, modifies);
        String action = switch (option) {
            case "list", "show", "versions" -> "read_script";
            case "restore", "language" -> "edit_script";
            case "publish", "publish-delegated" -> "publish_script";
            case "drop" -> "drop_script_revision";
            default -> throw new IllegalArgumentException("Unknown @program option.");
        };
        authorize(connection, authorization, actor, script.id(), action);
        if (option.equals("restore")) {
            authorize(connection, authorization, actor, script.id(), "read_script");
        }
        return switch (option) {
            case "list" -> ScriptText.display(script.source(), argument, true);
            case "versions" -> versions(connection, script, argument);
            case "show" -> {
                int equals = argument.indexOf('=');
                String version = (equals < 0 ? argument : argument.substring(0, equals)).trim();
                String range = equals < 0 ? "" : argument.substring(equals + 1).trim();
                yield ScriptText.display(revision(connection, script.id(), version).source(), range, true);
            }
            case "publish", "publish-delegated" -> {
                boolean delegated = option.equals("publish-delegated");
                if (delegated && !authorization.hasCapability(connection, actor, "script.publish_delegated", script.id())) {
                    throw new IllegalArgumentException("Permission denied.");
                }
                yield publish(connection, script, argument, delegated ? actor : null, lua);
            }
            case "restore" -> restore(connection, script, argument);
            case "drop" -> drop(connection, script, argument);
            case "language" -> language(connection, script, argument);
            default -> throw new IllegalArgumentException("Unknown @program option.");
        };
    }

    private static List<String> language(Connection connection, Script script, String argument) throws SQLException {
        World.ScriptLanguage language = parseLanguage(argument, "Use @program #language <script>=<JS|LUA>.");
        try (PreparedStatement update = connection.prepareStatement(
                "UPDATE scripts SET language=CAST(? AS script_language_enum) WHERE object_id=?")) {
            update.setString(1, language.name());
            update.setObject(2, script.id());
            update.executeUpdate();
        }
        return List.of("Draft language set to " + language.name() + ".");
    }

    private static World.ScriptLanguage parseLanguage(String argument, String usage) {
        return switch (argument.toUpperCase(Locale.ROOT)) {
            case "JS" -> World.ScriptLanguage.JS;
            case "LUA" -> World.ScriptLanguage.LUA;
            default -> throw new IllegalArgumentException(usage);
        };
    }

    static World.ScriptDraft open(Connection connection, UUID actor, String target,
            WorldAuthorization authorization) throws SQLException {
        Script script = resolve(connection, actor, target, false);
        authorize(connection, authorization, actor, script.id(), "read_script");
        authorize(connection, authorization, actor, script.id(), "edit_script");
        return new World.ScriptDraft(script.id(), script.name(), script.language(), script.source());
    }

    static void save(Connection connection, UUID actor, UUID id, World.ScriptLanguage language, String source,
            WorldAuthorization authorization) throws SQLException {
        ScriptText.validate(source);
        authorize(connection, authorization, actor, id, "edit_script");
        try (PreparedStatement update = connection.prepareStatement(
                "UPDATE scripts SET source_code=?, language=CAST(? AS script_language_enum) WHERE object_id=?")) {
            update.setString(1, source);
            update.setString(2, language.name());
            update.setObject(3, id);
            if (update.executeUpdate() != 1) {
                throw new IllegalArgumentException("Script no longer exists.");
            }
        }
    }

    private static Script resolve(Connection connection, UUID actor, String target, boolean lock) throws SQLException {
        if (target.isBlank()) {
            throw new IllegalArgumentException("Specify a script.");
        }
        ObjectExamination.Target resolved = ObjectExamination.resolve(connection, actor, target,
                Set.of(World.ObjectType.SCRIPT));
        if (resolved.error() != null) {
            throw new IllegalArgumentException(resolved.error());
        }
        String sql = "SELECT o.name, s.language::text, s.source_code, s.published_revision_id FROM scripts s "
                + "JOIN objects o ON o.id=s.object_id WHERE s.object_id=?" + (lock ? " FOR UPDATE OF s" : "");
        try (PreparedStatement query = connection.prepareStatement(sql)) {
            query.setObject(1, resolved.id());
            try (ResultSet rows = query.executeQuery()) {
                if (!rows.next()) {
                    throw new IllegalArgumentException("That object is not a script.");
                }
                return new Script(resolved.id(), rows.getString(1), World.ScriptLanguage.valueOf(rows.getString(2)),
                        rows.getString(3), rows.getObject(4, UUID.class));
            }
        }
    }

    private static List<String> authority(Connection connection, UUID actor, String target, String argument,
            WorldAuthorization authorization) throws SQLException {
        ObjectExamination.Target resolved = ObjectExamination.resolve(connection, actor, target,
                Set.of(World.ObjectType.EXIT));
        if (resolved.error() != null) throw new IllegalArgumentException(resolved.error());
        String mode = switch (argument.toLowerCase(Locale.ROOT)) {
            case "" -> null;
            case "script-owner" -> "SCRIPT_OWNER";
            case "exit-owner" -> "EXIT_OWNER";
            case "invoker" -> "INVOKER";
            default -> throw new IllegalArgumentException(
                    "Use @program #authority <exit>[=script-owner|exit-owner|invoker].");
        };
        if ("INVOKER".equals(mode) || mode == null) {
            if (!(mode == null && authorization.allows(connection, actor, resolved.id(), "link"))
                    && !authorization.hasCapability(connection, actor, "grant.manage", null)
                    && !authorization.hasCapability(connection, actor, "exit.manage_invoker", resolved.id())) {
                throw new IllegalArgumentException("Permission denied.");
            }
        } else {
            authorize(connection, authorization, actor, resolved.id(), "link");
        }
        if (mode == null) {
            try (PreparedStatement query = connection.prepareStatement(
                    "SELECT authority_mode FROM exits WHERE object_id=?")) {
                query.setObject(1, resolved.id());
                try (ResultSet rows = query.executeQuery()) {
                    if (!rows.next()) throw new IllegalArgumentException("That object is not an exit.");
                    return List.of("Exit authority: " + rows.getString(1).toLowerCase(Locale.ROOT).replace('_', '-') + ".");
                }
            }
        }
        try (PreparedStatement update = connection.prepareStatement(
                "UPDATE exits SET authority_mode=? WHERE object_id=?")) {
            update.setString(1, mode);
            update.setObject(2, resolved.id());
            if (update.executeUpdate() != 1) throw new IllegalArgumentException("That object is not an exit.");
        }
        return List.of("Exit authority set to " + argument.toLowerCase(Locale.ROOT) + ".");
    }

    private static List<String> publish(Connection connection, Script script, String label, UUID delegatedPublisher,
            LuaRuntime lua)
            throws SQLException {
        ScriptText.validate(script.source());
        if (label.isEmpty() && script.language() == World.ScriptLanguage.LUA) {
            label = LuaPublicationVersion.find(script.source());
        }
        if (label.indexOf('=') >= 0 || label.startsWith("#")) {
            throw new IllegalArgumentException("A version label cannot contain '=' or start with '#'.");
        }
        if (!label.equals(label.trim())) {
            throw new IllegalArgumentException("A version label cannot have surrounding spaces.");
        }
        for (int i = 0; i < label.length(); i++) {
            if (label.charAt(i) < 32 || label.charAt(i) > 126) {
                throw new IllegalArgumentException("A version label must use printable ASCII.");
            }
        }
        if (!label.isEmpty()) {
            try (PreparedStatement query = connection.prepareStatement(
                    "SELECT 1 FROM script_revisions WHERE script_id=? AND version_label=?")) {
                query.setObject(1, script.id());
                query.setString(2, label);
                try (ResultSet rows = query.executeQuery()) {
                    if (rows.next()) {
                        throw new IllegalArgumentException("That version label is already in use.");
                    }
                }
            }
        }
        if (script.language() == World.ScriptLanguage.LUA) {
            if (lua == null) {
                throw new IllegalArgumentException("Lua publication requires the Lua runtime for syntax checking.");
            }
            lua.validatePublication(script.source());
        }
        try (PreparedStatement query = connection.prepareStatement(delegatedPublisher == null
                ? "SELECT publish_script(?, ?)" : "SELECT publish_script(?, ?, ?)")) {
            query.setObject(1, script.id());
            query.setString(2, label.isEmpty() ? null : label);
            if (delegatedPublisher != null) query.setObject(3, delegatedPublisher);
            try (ResultSet rows = query.executeQuery()) {
                rows.next();
                return List.of("Published revision #" + rows.getObject(1, UUID.class) + ".",
                        label.isEmpty() ? "No version label set." : "Version label: " + label,
                        "Language: " + script.language().name());
            }
        }
    }

    private static List<String> versions(Connection connection, Script script, String offsetText) throws SQLException {
        int offset = 0;
        if (!offsetText.isEmpty()) {
            try {
                offset = Integer.parseInt(offsetText);
                if (offset < 0) {
                    throw new NumberFormatException();
                }
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException("Version offset must be a nonnegative integer.");
            }
        }
        List<String> output = new ArrayList<>();
        try (PreparedStatement query = connection.prepareStatement("""
                SELECT revision_id, version_label, published_at, delegated_publisher, language::text FROM script_revisions
                WHERE script_id=? ORDER BY published_at DESC, revision_id DESC LIMIT 51 OFFSET ?
                """)) {
            query.setObject(1, script.id());
            query.setInt(2, offset);
            try (ResultSet rows = query.executeQuery()) {
                while (rows.next()) {
                    if (output.size() == 50) {
                        output.add("More versions: use offset " + ((long) offset + 50) + ".");
                        return output;
                    }
                    UUID id = rows.getObject(1, UUID.class);
                    String label = rows.getString(2);
                    output.add("#" + id + (id.equals(script.published()) ? " [published]" : "")
                            + (rows.getObject(4, UUID.class) == null ? "" : " [delegated by " + rows.getObject(4, UUID.class) + "]")
                            + (label == null ? "" : " label=" + safeLabel(label))
                            + " language=" + rows.getString(5)
                            + " " + rows.getObject(3));
                }
            }
        }
        output.add(output.isEmpty() ? "No versions." : "End of versions.");
        return output;
    }

    private static String safeLabel(String label) {
        StringBuilder safe = new StringBuilder();
        for (int i = 0; i < label.length() && i < 120; i++) {
            char c = label.charAt(i);
            safe.append(c >= 32 && c <= 126 ? c : '?');
        }
        if (label.length() > 120) {
            safe.append("...");
        }
        return safe.toString();
    }

    private static Revision revision(Connection connection, UUID script, String reference) throws SQLException {
        if (reference.isEmpty()) {
            throw new IllegalArgumentException("Specify a version label or #UUID.");
        }
        boolean uuid = reference.startsWith("#");
        UUID id = null;
        if (uuid) {
            try {
                id = UUID.fromString(reference.substring(1));
                if (!id.toString().equalsIgnoreCase(reference.substring(1))) {
                    throw new IllegalArgumentException("Invalid revision UUID.");
                }
            } catch (IllegalArgumentException e) {
                throw new IllegalArgumentException("Invalid revision UUID.");
            }
        }
        String sql = "SELECT revision_id, source_code, language::text FROM script_revisions WHERE script_id=? AND "
                + (uuid ? "revision_id=?" : "version_label=?");
        try (PreparedStatement query = connection.prepareStatement(sql)) {
            query.setObject(1, script);
            if (uuid) {
                query.setObject(2, id);
            } else {
                query.setString(2, reference);
            }
            try (ResultSet rows = query.executeQuery()) {
                if (!rows.next()) {
                    throw new IllegalArgumentException("Version not found.");
                }
                return new Revision(rows.getObject(1, UUID.class), rows.getString(2), rows.getString(3));
            }
        }
    }

    private static List<String> restore(Connection connection, Script script, String reference) throws SQLException {
        Revision revision = revision(connection, script.id(), reference);
        ScriptText.validate(revision.source());
        try (PreparedStatement update = connection.prepareStatement(
                "UPDATE scripts SET source_code=?, language=CAST(? AS script_language_enum) WHERE object_id=?")) {
            update.setString(1, revision.source());
            update.setString(2, revision.language());
            update.setObject(3, script.id());
            update.executeUpdate();
        }
        return List.of("Revision restored to draft; it has not been published.");
    }

    private static List<String> drop(Connection connection, Script script, String reference) throws SQLException {
        Revision revision = revision(connection, script.id(), reference);
        if (revision.id().equals(script.published())) {
            throw new IllegalArgumentException("Cannot drop the currently published revision.");
        }
        try (PreparedStatement delete = connection.prepareStatement(
                "DELETE FROM script_revisions WHERE script_id=? AND revision_id=?")) {
            delete.setObject(1, script.id());
            delete.setObject(2, revision.id());
            if (delete.executeUpdate() != 1) {
                throw new SQLException("Script revision no longer exists");
            }
        }
        return List.of("Revision dropped.");
    }

    private static void authorize(Connection connection, WorldAuthorization authorization, UUID actor, UUID target,
            String action) throws SQLException {
        if (!authorization.allows(connection, actor, target, action)) {
            throw new IllegalArgumentException("Permission denied.");
        }
    }
}
