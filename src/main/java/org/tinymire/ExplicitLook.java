package org.tinymire;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

final class ExplicitLook {
    record Match(ObjectMethods.Frame frame, String path, boolean remote, UUID container) { }

    private static final Pattern SEPARATOR = Pattern.compile("(?i)\\s+(?:in|on)\\s+|=|'s\\s+");
    private static final int MAX_SEPARATORS = 64;

    private ExplicitLook() { }

    static boolean hasSyntax(String input) {
        return SEPARATOR.matcher(input).find();
    }

    static Optional<Match> find(Connection connection, WorldAuthorization authorization, ObjectMethods methods,
            UUID actor, String input) throws SQLException {
        return find(connection, authorization, methods, actor, input, false);
    }

    static Optional<Match> find(Connection connection, WorldAuthorization authorization, ObjectMethods methods,
            UUID actor, String input, boolean exactDetailsOnly) throws SQLException {
        Matcher separators = SEPARATOR.matcher(input);
        int count = 0;
        while (separators.find()) {
            if (++count > MAX_SEPARATORS) throw new IllegalArgumentException("Too many look separators.");
        }
        separators.reset();
        Match selected = null;
        boolean denied = false;
        ObjectInformation information = new ObjectInformation(connection, authorization, actor, actor);
        while (separators.find()) {
            boolean possessive = separators.group().charAt(0) == '\'';
            String left = input.substring(0, separators.start()).strip();
            String right = input.substring(separators.end()).strip();
            String container = possessive ? left : right;
            String detail = possessive ? right : left;
            if (container.isEmpty() || detail.isEmpty()) continue;
            LookMatcher.Match found = LookMatcher.local(connection, authorization, actor, container);
            if (found.error() != null) {
                if (!exactDetailsOnly && found.error().equals("I don't know which one you mean.")) {
                    throw new IllegalArgumentException(found.error());
                }
                continue;
            }
            if (!LocalLook.local(connection, actor, found.id()) || !information.canIdentity(found.id())
                    || possessive && !persona(connection, found.id())) continue;
            Match match;
            try {
                match = select(connection, authorization, methods, actor, found.id(), detail, exactDetailsOnly);
            } catch (Denied e) {
                denied = true;
                continue;
            }
            if (match == null) continue;
            if (selected != null && (!selected.frame().receiver().equals(match.frame().receiver())
                    || !java.util.Objects.equals(selected.path(), match.path()))) {
                throw new IllegalArgumentException("I don't know which one you mean.");
            }
            selected = match;
        }
        int space = input.indexOf(' ');
        if (space > 0) {
            String first = input.substring(0, space);
            String rest = input.substring(space + 1).strip();
            LookMatcher.Match found = LookMatcher.localPersona(connection, authorization, actor, first);
            if (found.id() != null && !found.partial() && persona(connection, found.id())
                    && LocalLook.local(connection, actor, found.id()) && information.canIdentity(found.id())) {
                try {
                    Match match = select(connection, authorization, methods, actor, found.id(), rest, exactDetailsOnly);
                    if (match != null) {
                        if (selected != null && (!selected.frame().receiver().equals(match.frame().receiver())
                                || !java.util.Objects.equals(selected.path(), match.path()))) {
                            throw new IllegalArgumentException("I don't know which one you mean.");
                        }
                        selected = match;
                    }
                } catch (Denied e) {
                    denied = true;
                }
            }
        }
        if (selected != null) return Optional.of(selected);
        if (denied && !exactDetailsOnly) throw new IllegalArgumentException("Remote look access denied.");
        return Optional.empty();
    }

    private static final class Denied extends RuntimeException { }

    private static Match select(Connection connection, WorldAuthorization authorization, ObjectMethods methods,
            UUID actor, UUID container, String name, boolean exactDetailsOnly) throws SQLException {
        LookMatcher.Match object = LookMatcher.contained(connection, authorization, actor, container, name);
        boolean remote = !LocalLook.currentRoom(connection, actor, container);
        boolean detailAllowed = !remote || authorization.allowsRemoteLook(connection, actor, container, null);
        Optional<DetailLookup.Match> detail = Optional.empty();
        if (object.id() == null || object.partial()) {
            if (detailAllowed) detail = DetailLookup.match(connection, container, name,
                    object.partial() || exactDetailsOnly);
        }
        boolean noObject = "I don't see that here.".equals(object.error());
        if (detail.isPresent() && (noObject || object.partial() && detail.orElseThrow().exact())) {
            ObjectMethods.Frame frame = methods.authorizeDetail(actor, container, null, remote);
            return new Match(frame, detail.orElseThrow().path(), remote, null);
        }
        if (exactDetailsOnly) return null;
        if (object.error() != null) {
            if (object.error().contains("which one")) throw new IllegalArgumentException(object.error());
            if (!detailAllowed) throw new Denied();
            return null;
        }
        UUID childContainer = LocalLook.local(connection, actor, object.id()) ? null : container;
        if (childContainer != null && !authorization.allowsRemoteLook(connection, actor, container, object.id())) {
            throw new Denied();
        }
        ObjectMethods.Frame frame = methods.authorize(actor, object.id(), null, childContainer);
        return new Match(frame, null, false, childContainer);
    }

    private static boolean persona(Connection connection, UUID id) throws SQLException {
        try (PreparedStatement query = connection.prepareStatement(
                "SELECT object_type='PERSONA' FROM objects WHERE id=?")) {
            query.setObject(1, id);
            try (ResultSet rows = query.executeQuery()) {
                return rows.next() && rows.getBoolean(1);
            }
        }
    }
}
