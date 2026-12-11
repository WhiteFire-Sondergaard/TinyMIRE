package org.tinymire.mpi;

import java.util.Locale;
import java.util.Optional;

/** The legacy object types, with the names {type} returns. */
public enum ObjectType {
    ROOM("Room"), THING("Thing"), EXIT("Exit"), PLAYER("Player"), PROGRAM("Program");

    private final String displayName;

    ObjectType(String displayName) {
        this.displayName = displayName;
    }

    public String displayName() {
        return displayName;
    }

    /** The type named, ignoring case, as {contents} and {istype} accept it. */
    public static Optional<ObjectType> named(String name) {
        for (ObjectType type : values()) {
            if (type.displayName.toLowerCase(Locale.ROOT).equals(name.toLowerCase(Locale.ROOT))) {
                return Optional.of(type);
            }
        }
        return Optional.empty();
    }
}
