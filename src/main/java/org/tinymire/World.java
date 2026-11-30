package org.tinymire;

import java.sql.SQLException;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

interface World {
    record Room(String persona, String name, String description, List<String> exits) { }
    record RoomAudience(UUID room, String speaker, List<UUID> recipients) { }
    enum MoveResult { MOVED, NOT_FOUND, AMBIGUOUS, UNAVAILABLE, DENIED }

    Optional<UUID> findPersona(String name) throws SQLException;
    Room look(UUID actor) throws SQLException;
    MoveResult move(UUID actor, String name) throws SQLException;
    List<String> examine(UUID actor, String target, String pattern) throws SQLException;
    String changeProperty(UUID actor, PropertyCommand command) throws SQLException;
    String build(UUID actor, String command, String argument) throws SQLException;
    RoomAudience roomAudience(UUID actor) throws SQLException;
    void authorizeNotification(UUID actor, UUID target) throws SQLException;
}
