package org.tinymire;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

final class ExplicitDetails {
    record Match(ObjectMethods.Frame frame, String path, boolean remote) { }

    private static final Pattern SEPARATOR = Pattern.compile("(?i)\\s+(?:in|on)\\s+|=|'s\\s+");
    private static final int MAX_SEPARATORS = 64;

    private ExplicitDetails() { }

    static boolean hasSyntax(String input) {
        return SEPARATOR.matcher(input).find();
    }

    static Optional<Match> find(Connection connection, WorldAuthorization authorization, ObjectMethods methods,
            UUID actor, String input) throws SQLException {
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
            ObjectExamination.Target found = ObjectExamination.resolveLocal(connection, actor, container);
            if (found.error() != null) {
                if (found.error().equals("I don't know which one you mean.")) {
                    throw new IllegalArgumentException(found.error());
                }
                continue;
            }
            if (!LocalLook.local(connection, actor, found.id()) || !information.canIdentity(found.id())
                    || possessive && !persona(connection, found.id())) continue;
            boolean remote = !LocalLook.currentRoom(connection, actor, found.id());
            if (remote && !authorization.allowsRemoteLook(connection, actor, found.id(), null)) {
                denied = true;
                continue;
            }
            ObjectMethods.Frame frame = methods.authorizeDetail(actor, found.id(), null, remote);
            Optional<String> path = DetailLookup.find(connection, found.id(), detail);
            if (path.isEmpty()) continue;
            Match match = new Match(frame, path.get(), remote);
            if (selected != null && (!selected.frame().receiver().equals(frame.receiver())
                    || !selected.path().equals(match.path()))) {
                throw new IllegalArgumentException("I don't know which one you mean.");
            }
            selected = match;
        }
        if (selected != null) return Optional.of(selected);
        if (denied) throw new IllegalArgumentException("Remote detail access denied.");
        return Optional.empty();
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
