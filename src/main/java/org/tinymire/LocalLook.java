package org.tinymire;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

final class LocalLook {
    private record Selection(ObjectMethods.Frame frame, String detail, boolean remote, UUID container) { }

    private LocalLook() { }

    static World.Look look(Connection connection, WorldAuthorization authorization, UUID actor, String target)
            throws SQLException {
        return look(connection, authorization, actor, target, null);
    }

    static World.Look look(Connection connection, WorldAuthorization authorization, UUID actor, String target,
            World.LookCommand command) throws SQLException {
        ObjectMethods methods = new ObjectMethods(connection, authorization);
        Selection selection = methods.coordinated(() -> {
            DatabaseWorld.requirePersona(connection, actor, false);
            LookMatcher.Match found = LookMatcher.local(connection, authorization, actor, target);
            boolean missing = "I don't see that here.".equals(found.error());
            UUID deniedRoom = null;
            if (missing || found.partial()) {
                ObjectExamination.Target room = ObjectExamination.resolveLocal(connection, actor, "");
                if (room.error() != null) throw new IllegalArgumentException(room.error());
                if (authorization.allows(connection, actor, room.id(), "look")) {
                    ObjectMethods.Frame authorized = methods.authorize(actor, room.id(), null);
                    ObjectInformation information = new ObjectInformation(connection, authorization, actor, actor);
                    if (!information.canIdentity(room.id())) throw new IllegalArgumentException("I don't see that here.");
                    Optional<DetailLookup.Match> detail = DetailLookup.match(connection, room.id(), target,
                            found.partial());
                    if (detail.isPresent() && (missing || detail.orElseThrow().exact())) {
                        return new Selection(authorized, detail.orElseThrow().path(), false, null);
                    }
                } else if (missing && !ExplicitLook.hasSyntax(target)) {
                    deniedRoom = room.id();
                }
                if (found.partial()) {
                    Optional<ExplicitLook.Match> explicit = ExplicitLook.find(
                            connection, authorization, methods, actor, target, true);
                    if (explicit.isPresent()) {
                        ExplicitLook.Match match = explicit.orElseThrow();
                        return new Selection(match.frame(), match.path(), match.remote(), match.container());
                    }
                }
            }
            if (found.error() != null) {
                if (found.error().equals("I don't know which one you mean.")) {
                    throw new IllegalArgumentException(found.error());
                }
                Optional<ExplicitLook.Match> explicit = ExplicitLook.find(
                        connection, authorization, methods, actor, target);
                if (explicit.isPresent()) {
                    ExplicitLook.Match match = explicit.get();
                    return new Selection(match.frame(), match.path(), match.remote(), match.container());
                }
                if (deniedRoom != null) methods.authorize(actor, deniedRoom, null);
                throw new IllegalArgumentException(found.error());
            }
            if (!local(connection, actor, found.id())) {
                throw new IllegalArgumentException("I don't see that here.");
            }
            ObjectMethods.Frame authorized = methods.authorize(actor, found.id(), null);
            ObjectInformation information = new ObjectInformation(connection, authorization, actor, actor);
            if (!information.canIdentity(found.id())) {
                throw new IllegalArgumentException("I don't see that here.");
            }
            return new Selection(authorized, null, false, null);
        });
        ObjectMethods.Frame frame = selection.frame();
        Optional<String> description = selection.detail() != null
                ? Optional.of(methods.describeDetail(actor, frame.receiver(), selection.detail(), selection.remote(),
                        command))
                : selection.container() != null
                ? methods.describeRemote(actor, frame.receiver(), selection.container(), command)
                : methods.describe(actor, frame.receiver(), command);
        return methods.coordinated(() -> {
            if (selection.detail() == null) methods.authorize(actor, frame.receiver(), frame, selection.container());
            else methods.authorizeDetail(actor, frame.receiver(), frame, selection.remote());
            ObjectInformation information = new ObjectInformation(connection, authorization, actor, actor);
            if (selection.container() == null ? !information.canIdentity(frame.receiver())
                    : !information.canSeeDark(frame.receiver())) {
                throw new IllegalArgumentException("Look target is no longer visible.");
            }
            String name;
            World.ObjectType type;
            try (PreparedStatement query = connection.prepareStatement(
                    "SELECT name, object_type::text FROM objects WHERE id=?")) {
                query.setObject(1, frame.receiver());
                try (ResultSet rows = query.executeQuery()) {
                    if (!rows.next()) throw new SQLException("Look target is unavailable.");
                    name = rows.getString(1);
                    type = World.ObjectType.valueOf(rows.getString(2));
                }
            }
            if (selection.detail() != null) {
                return new World.Look(name, type, description.orElseThrow(), List.of(), true);
            }
            List<String> contents = new ArrayList<>();
            int bytes = 0;
            if (information.canCollection(frame.receiver(), true)) {
                try (PreparedStatement query = connection.prepareStatement("""
                        SELECT id FROM objects WHERE location_id=? AND id<>?
                          AND object_type NOT IN ('ROOM', 'EXIT', 'USER')
                        ORDER BY location_order DESC, id LIMIT 4097
                        """)) {
                    query.setObject(1, frame.receiver());
                    query.setObject(2, actor);
                    try (ResultSet rows = query.executeQuery()) {
                        int examined = 0;
                        while (rows.next()) {
                            if (++examined > ObjectInformation.MAX_RESULTS) throw new ObjectInformation.Limit();
                            UUID item = rows.getObject(1, UUID.class);
                            if (!information.canIdentity(item)
                                    || !information.locationVisible(item, frame.receiver())) continue;
                            String text = information.read(item, ObjectInformation.Operation.UNPARSE)
                                    .orElseThrow().value();
                            bytes += text.getBytes(StandardCharsets.UTF_8).length;
                            if (bytes > ObjectInformation.MAX_BYTES) throw new ObjectInformation.Limit();
                            contents.add(text);
                        }
                    }
                }
            }
            return new World.Look(name, type, description.orElse(null), List.copyOf(contents));
        });
    }

    static boolean local(Connection connection, UUID actor, UUID target) throws SQLException {
        try (PreparedStatement query = connection.prepareStatement("""
                SELECT EXISTS (
                  SELECT 1 FROM objects actor
                  JOIN objects room ON room.id=actor.location_id AND room.object_type='ROOM'
                  JOIN objects target ON target.id=?
                  WHERE actor.id=? AND (target.id IN (actor.id, room.id)
                    OR (target.object_type IN ('PERSONA', 'THING', 'SCRIPT', 'EXIT')
                        AND target.location_id IN (actor.id, room.id))))
                """)) {
            query.setObject(1, target);
            query.setObject(2, actor);
            try (ResultSet rows = query.executeQuery()) {
                rows.next();
                return rows.getBoolean(1);
            }
        }
    }

    static boolean currentRoom(Connection connection, UUID actor, UUID target) throws SQLException {
        try (PreparedStatement query = connection.prepareStatement("""
                SELECT EXISTS (
                  SELECT 1 FROM objects actor JOIN objects room ON room.id=actor.location_id
                  WHERE actor.id=? AND room.id=? AND room.object_type='ROOM')
                """)) {
            query.setObject(1, actor);
            query.setObject(2, target);
            try (ResultSet rows = query.executeQuery()) {
                rows.next();
                return rows.getBoolean(1);
            }
        }
    }
}
