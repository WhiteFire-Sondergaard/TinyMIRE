package org.tinymire;

import java.sql.SQLException;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;

final class MessagingService {
    record Text(String sender, String others) { }

    interface Recipient {
        void deliver(OutboundMessage message);

        default boolean deliverCritical(OutboundMessage message) {
            deliver(message);
            return true;
        }
    }

    private static final int MAX_MESSAGE_LENGTH = 16384;
    private final World world;
    private final Map<UUID, Set<Recipient>> sessions = new HashMap<>();
    private final Set<UUID> wizards = new HashSet<>();

    MessagingService(World world) {
        this.world = world;
    }

    synchronized void register(UUID persona, Recipient recipient) {
        sessions.computeIfAbsent(persona, ignored -> new HashSet<>()).add(recipient);
    }

    synchronized void unregister(UUID persona, Recipient recipient) {
        Set<Recipient> recipients = sessions.get(persona);
        if (recipients != null) {
            recipients.remove(recipient);
            if (recipients.isEmpty()) {
                sessions.remove(persona);
                wizards.remove(persona);
            }
        }
    }

    synchronized void wizardStatus(UUID persona, boolean wizard) {
        if (wizard && sessions.containsKey(persona)) wizards.add(persona);
        else wizards.remove(persona);
    }

    synchronized Set<UUID> connectedPersonas() {
        return Set.copyOf(sessions.keySet());
    }

    synchronized int critical(String text) {
        validate(text);
        OutboundMessage message = new OutboundMessage(OutboundMessage.Kind.CRITICAL, null, text);
        int attempted = 0;
        for (UUID wizard : wizards) {
            for (Recipient recipient : sessions.getOrDefault(wizard, Set.of())) {
                if (recipient.deliverCritical(message)) attempted++;
            }
        }
        return attempted;
    }

    void room(UUID actor, Text text) throws SQLException {
        room(actor, ignored -> text);
    }

    void room(UUID actor, Function<String, Text> format) throws SQLException {
        World.RoomAudience audience = world.roomAudience(actor);
        Text text = format.apply(audience.speaker());
        validate(text.sender());
        validate(text.others());
        String name = audience.speaker();
        validate(name);
        if (!text.others().startsWith(name)
                || (text.others().length() > name.length()
                    && (Character.isLetterOrDigit(text.others().charAt(name.length()))
                        || text.others().charAt(name.length()) == '_'))) {
            throw new IllegalArgumentException("Room messages must begin with the sender's name.");
        }
        synchronized (this) {
            for (UUID recipient : audience.recipients()) {
                deliver(recipient, new OutboundMessage(OutboundMessage.Kind.ROOM, actor,
                        recipient.equals(actor) ? text.sender() : text.others()));
            }
        }
    }

    void notify(UUID actor, UUID target, String text) throws SQLException {
        validate(text);
        world.authorizeNotification(actor, target);
        synchronized (this) {
            deliver(target, new OutboundMessage(OutboundMessage.Kind.DIRECT, null, text));
        }
    }

    synchronized void home(UUID actor, World.HomeMove move) {
        String departure = move.departure().speaker() + " goes home.";
        String arrival = move.arrival().speaker() + " has come home.";
        validate(departure);
        validate(arrival);
        for (UUID recipient : move.departure().recipients()) {
            if (!recipient.equals(actor)) {
                deliver(recipient, new OutboundMessage(OutboundMessage.Kind.ROOM, actor, departure));
            }
        }
        for (int i = 0; i < 3; i++) {
            deliver(actor, new OutboundMessage(OutboundMessage.Kind.DIRECT, null, "There's no place like home..."));
        }
        deliver(actor, new OutboundMessage(OutboundMessage.Kind.DIRECT, null, "You wake up back home."));
        for (UUID recipient : move.arrival().recipients()) {
            if (!recipient.equals(actor)) {
                deliver(recipient, new OutboundMessage(OutboundMessage.Kind.ROOM, actor, arrival));
            }
        }
    }

    private void deliver(UUID persona, OutboundMessage message) {
        for (Recipient recipient : sessions.getOrDefault(persona, Set.of())) {
            recipient.deliver(message);
        }
    }

    private static void validate(String text) {
        if (text == null || text.isEmpty() || text.length() > MAX_MESSAGE_LENGTH) {
            throw new IllegalArgumentException("Message must be nonempty and at most 16384 characters.");
        }
        if (text.codePoints().anyMatch(character -> Character.isISOControl(character)
                || Character.getType(character) == Character.LINE_SEPARATOR
                || Character.getType(character) == Character.PARAGRAPH_SEPARATOR)) {
            throw new IllegalArgumentException("Message must be a single line without control characters.");
        }
    }
}
