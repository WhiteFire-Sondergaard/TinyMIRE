package org.tinymire;

import java.util.UUID;

record OutboundMessage(Kind kind, UUID sender, String text) {
    enum Kind { ROOM, DIRECT, CRITICAL }
}
