package org.tinymire;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.function.Predicate;

final class ObjectSearch {
    private static final int MAX_CANDIDATES = 100_000;
    private static final long WILDCARD_WORK = 1_000_000;

    enum Output { OBJECTS, OWNERS, LOCATIONS, LINKS, COUNT }

    record Options(String selector, World.ObjectType type, Set<World.ObjectType> excludedTypes,
            Set<FlagCommand.Flag> setFlags, Set<FlagCommand.Flag> clearFlags, Boolean linked, Output output) { }

    private ObjectSearch() { }

    static Options parse(String argument) {
        String[] parts = argument.split("=", -1);
        if (parts.length > 3) {
            throw new IllegalArgumentException("Use <name/object>[=<flags>[=<output>]].");
        }
        String selector = parts[0].trim();
        String flags = parts.length > 1 ? parts[1] : "";
        Output output = Output.OBJECTS;
        if (parts.length == 3 && !parts[2].isBlank()) {
            String name = parts[2].trim().toLowerCase(Locale.ROOT);
            output = List.of(Output.OWNERS, Output.LOCATIONS, Output.LINKS, Output.COUNT).stream()
                    .filter(candidate -> candidate.name().toLowerCase(Locale.ROOT).startsWith(name))
                    .findFirst().orElseThrow(() -> new IllegalArgumentException("Unsupported search output mode."));
        }
        World.ObjectType type = null;
        Set<World.ObjectType> excluded = EnumSet.noneOf(World.ObjectType.class);
        Set<FlagCommand.Flag> set = EnumSet.noneOf(FlagCommand.Flag.class);
        Set<FlagCommand.Flag> clear = EnumSet.noneOf(FlagCommand.Flag.class);
        Boolean linked = null;
        boolean negate = false;
        for (char raw : flags.toCharArray()) {
            char letter = Character.toUpperCase(raw);
            if (Character.isWhitespace(letter)) continue;
            if (letter == '!') {
                negate = !negate;
                continue;
            }
            World.ObjectType objectType = switch (letter) {
                case 'R' -> World.ObjectType.ROOM;
                case 'T' -> World.ObjectType.THING;
                case 'E' -> World.ObjectType.EXIT;
                case 'P' -> World.ObjectType.PERSONA;
                case 'F' -> World.ObjectType.SCRIPT;
                case 'G' -> World.ObjectType.GROUP;
                default -> null;
            };
            if (objectType != null) {
                if (negate) excluded.add(objectType);
                else type = objectType;
            } else if (letter == 'U') {
                linked = negate;
            } else {
                FlagCommand.Flag flag = switch (letter) {
                    case 'A' -> FlagCommand.Flag.ABODE;
                    case 'B' -> FlagCommand.Flag.BUILDER;
                    case 'C' -> FlagCommand.Flag.CHOWN_OK;
                    case 'D' -> FlagCommand.Flag.DARK;
                    case 'H' -> FlagCommand.Flag.HAVEN;
                    case 'J' -> FlagCommand.Flag.JUMP_OK;
                    case 'L' -> FlagCommand.Flag.LINK_OK;
                    case 'M' -> FlagCommand.Flag.MUCKER;
                    case 'Q' -> FlagCommand.Flag.QUELL;
                    case 'S' -> FlagCommand.Flag.STICKY;
                    case 'W' -> FlagCommand.Flag.WIZARD;
                    case 'Z' -> FlagCommand.Flag.ZONE;
                    default -> throw new IllegalArgumentException("Unsupported search filter: " + letter);
                };
                (negate ? clear : set).add(flag);
            }
            negate = false;
        }
        if (negate) throw new IllegalArgumentException("A search negation must be followed by a filter.");
        return new Options(selector, type, Set.copyOf(excluded), Set.copyOf(set), Set.copyOf(clear), linked, output);
    }

    static List<String> execute(Connection connection, UUID actor, String command, String argument,
            WorldAuthorization authorization) throws SQLException {
        Options options = parse(argument);
        ObjectInformation information = new ObjectInformation(connection, authorization, actor, actor);
        boolean global = authorization.allows(connection, actor, actor, "search.global");
        List<Object> parameters = new ArrayList<>();
        String scope = switch (command) {
            case "@find" -> global ? "true" : ownedScope(actor, parameters);
            case "@owned" -> {
                UUID owner = actor;
                if (!options.selector().isEmpty()) {
                    ObjectExamination.Target selected = ObjectExamination.resolve(connection, actor, options.selector(),
                            Set.of(World.ObjectType.PERSONA, World.ObjectType.GROUP));
                    if (global && "I don't see that here.".equals(selected.error())
                            && !options.selector().startsWith("#") && !options.selector().startsWith("$")
                            && !options.selector().startsWith("*")) {
                        selected = ObjectExamination.resolve(connection, actor, "*" + options.selector(),
                                Set.of(World.ObjectType.PERSONA));
                    }
                    if (selected.error() != null) throw new IllegalArgumentException(selected.error());
                    owner = selected.id();
                    if (!information.controls(owner)) throw new IllegalArgumentException("Permission denied.");
                }
                yield ownedScope(owner, parameters);
            }
            case "@contents", "@entrances" -> {
                ObjectExamination.Target selected = ObjectExamination.resolve(connection, actor, options.selector());
                if (selected.error() != null) throw new IllegalArgumentException(selected.error());
                if (!information.controls(selected.id())) throw new IllegalArgumentException("Permission denied.");
                parameters.add(selected.id());
                if (command.equals("@contents")) yield "o.location_id=?";
                parameters.add(selected.id());
                parameters.add(selected.id());
                parameters.add(selected.id());
                yield """
                        (EXISTS (SELECT 1 FROM exit_links l
                                 WHERE l.exit_id=o.id AND l.destination_kind='OBJECT' AND l.destination_id=?)
                         OR p.home_id=? OR t.home_id=? OR r.drop_to_id=?)
                        """;
            }
            default -> throw new IllegalArgumentException("Unknown object search command.");
        };
        StringBuilder sql = new StringBuilder("""
                SELECT o.id, lower(o.name), o.object_type::text
                FROM objects o
                LEFT JOIN objects owning_group ON owning_group.id=o.owner_id AND owning_group.object_type='GROUP'
                LEFT JOIN personas p ON p.object_id=o.id
                LEFT JOIN things t ON t.object_id=o.id
                LEFT JOIN rooms r ON r.object_id=o.id
                WHERE o.object_type <> 'USER' AND (
                """).append(scope).append(")");
        if (options.type() != null) sql.append(" AND o.object_type='").append(options.type().name()).append("'");
        for (World.ObjectType excluded : options.excludedTypes()) {
            sql.append(" AND o.object_type<>'").append(excluded.name()).append("'");
        }
        for (FlagCommand.Flag flag : options.setFlags()) {
            sql.append(" AND '").append(flag.name()).append("'::object_flag_enum=ANY(o.flags)");
        }
        for (FlagCommand.Flag flag : options.clearFlags()) {
            sql.append(" AND NOT '").append(flag.name()).append("'::object_flag_enum=ANY(o.flags)");
        }
        if (options.linked() != null) {
            sql.append("""
                     AND (CASE o.object_type
                        WHEN 'ROOM' THEN r.drop_to_id IS NOT NULL
                        WHEN 'EXIT' THEN EXISTS (SELECT 1 FROM exit_links l WHERE l.exit_id=o.id)
                        WHEN 'PERSONA' THEN true WHEN 'THING' THEN true ELSE false END)=?
                    """);
            parameters.add(options.linked());
        }
        sql.append(command.equals("@contents")
                ? " ORDER BY (o.object_type='EXIT'), o.location_order DESC, o.id" : " ORDER BY o.dbref");
        sql.append(" LIMIT ").append(MAX_CANDIDATES + 1);
        Predicate<String> nameMatches = null;
        if (command.equals("@find") && !options.selector().isEmpty()) {
            try (PreparedStatement query = connection.prepareStatement("SELECT lower(?)")) {
                query.setString(1, "*" + options.selector() + "*");
                try (ResultSet rows = query.executeQuery()) {
                    rows.next();
                    nameMatches = PropertyTree.wildcardMatcher(rows.getString(1), WILDCARD_WORK);
                }
            } catch (IllegalArgumentException e) {
                throw new IllegalArgumentException("Invalid object-name pattern: " + e.getMessage(), e);
            }
        }
        List<String> output = new ArrayList<>();
        long count = 0;
        int candidates = 0;
        int bytes = 0;
        try (PreparedStatement query = connection.prepareStatement(sql.toString())) {
            query.setQueryTimeout(5);
            query.setFetchSize(128);
            for (int i = 0; i < parameters.size(); i++) query.setObject(i + 1, parameters.get(i));
            try (ResultSet rows = query.executeQuery()) {
                while (rows.next()) {
                    if (++candidates > MAX_CANDIDATES) {
                        throw new IllegalArgumentException("Object search work limit exceeded.");
                    }
                    UUID id = rows.getObject(1, UUID.class);
                    if (command.equals("@contents") && !information.canSeeDark(id)) continue;
                    if ((options.type() != null || !options.excludedTypes().isEmpty() || nameMatches != null)
                            && !information.canIdentity(id)) continue;
                    if ((!options.setFlags().isEmpty() || !options.clearFlags().isEmpty())
                            && !information.canFlags(id)) continue;
                    if (options.linked() != null && !information.canRelationships(id)) continue;
                    if (nameMatches != null && !nameMatches.test(rows.getString(2))) {
                        continue;
                    }
                    count++;
                    if (options.output() == Output.COUNT) continue;
                    if (count > ObjectInformation.MAX_RESULTS) throw new ObjectInformation.Limit();
                    String line = format(connection, information, id, rows.getString(3), options.output());
                    bytes += line.getBytes(StandardCharsets.UTF_8).length;
                    if (bytes > ObjectInformation.MAX_BYTES) throw new ObjectInformation.Limit();
                    output.add(line);
                }
            }
        } catch (PropertyTree.LimitException e) {
            throw new IllegalArgumentException("Object search wildcard work limit exceeded.", e);
        }
        output.add("***End of List***");
        output.add(count + " objects found.");
        return output;
    }

    private static String ownedScope(UUID owner, List<Object> parameters) {
        parameters.add(owner);
        parameters.add(owner);
        return "(o.owner_id=? OR owning_group.owner_id=?)";
    }

    private static String format(Connection connection, ObjectInformation information, UUID id, String type,
            Output output) throws SQLException {
        String object = information.read(id, ObjectInformation.Operation.UNPARSE).orElseThrow().value();
        if (output == Output.OBJECTS) return object;
        String detail = switch (output) {
            case OWNERS -> type.equals("PERSONA") ? "(account hidden)"
                    : reference(information, id, ObjectInformation.Operation.OWNER);
            case LOCATIONS -> reference(information, id, ObjectInformation.Operation.LOCATION);
            case LINKS -> {
                if (!information.canRelationships(id)) yield "(hidden)";
                yield switch (type) {
                    case "ROOM" -> reference(information, id, ObjectInformation.Operation.DROP_TO);
                    case "THING", "PERSONA" -> reference(information, id, ObjectInformation.Operation.HOME);
                    case "EXIT" -> exitLink(connection, information, id);
                    default -> "N/A";
                };
            }
            default -> throw new IllegalArgumentException("Invalid object search output.");
        };
        return String.format(Locale.ROOT, "%-38s  %s", object, detail);
    }

    private static String reference(ObjectInformation information, UUID id, ObjectInformation.Operation operation)
            throws SQLException {
        try {
            var reference = information.read(id, operation);
            return reference.isEmpty() ? "*NOTHING*"
                    : information.read(UUID.fromString(reference.orElseThrow().value()),
                            ObjectInformation.Operation.UNPARSE).orElseThrow().value();
        } catch (ScriptPermissionException e) {
            return "(hidden)";
        }
    }

    private static String exitLink(Connection connection, ObjectInformation information, UUID id) throws SQLException {
        try (PreparedStatement query = connection.prepareStatement("""
                SELECT l.destination_kind, l.destination_id, d.object_type
                FROM exit_links l LEFT JOIN objects d ON d.id=l.destination_id
                WHERE l.exit_id=? ORDER BY l.link_order LIMIT 2
                """)) {
            query.setObject(1, id);
            try (ResultSet rows = query.executeQuery()) {
                if (!rows.next()) return "*UNLINKED*";
                boolean home = rows.getString(1).equals("HOME");
                UUID destination = rows.getObject(2, UUID.class);
                boolean account = "USER".equals(rows.getString(3));
                if (rows.next()) return "*METALINKED*";
                if (account) return "(account hidden)";
                return home ? "*HOME*" : information.read(destination, ObjectInformation.Operation.UNPARSE)
                        .orElseThrow().value();
            }
        }
    }
}
