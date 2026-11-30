package org.tinymire;

import java.util.Arrays;
import java.util.List;
import java.util.Locale;

record FlagCommand(String target, Flag flag, boolean clear) {
    enum Flag {
        WIZARD, LINK_OK, DARK, STICKY, BUILDER, CHOWN_OK, JUMP_OK, HAVEN, ABODE, MUCKER, QUELL, ZONE
    }

    static FlagCommand parse(String input) {
        int equals = input.indexOf('=');
        if (equals < 1 || input.substring(0, equals).isBlank()) {
            throw new IllegalArgumentException("Use @set <object>=[!]<flag>.");
        }
        String value = input.substring(equals + 1).trim().toUpperCase(Locale.ROOT);
        boolean clear = value.startsWith("!");
        if (clear) {
            value = value.substring(1).trim();
        }
        if (value.isEmpty()) {
            throw new IllegalArgumentException("Specify a flag.");
        }
        String prefix = value;
        List<Flag> matches = Arrays.stream(Flag.values()).filter(flag -> flag.name().startsWith(prefix)).toList();
        if (matches.size() != 1) {
            throw new IllegalArgumentException(matches.isEmpty() ? "Unknown flag." : "Ambiguous flag.");
        }
        return new FlagCommand(input.substring(0, equals).trim(), matches.getFirst(), clear);
    }
}
