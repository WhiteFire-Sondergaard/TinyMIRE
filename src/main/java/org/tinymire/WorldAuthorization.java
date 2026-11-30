package org.tinymire;

import java.util.UUID;

interface WorldAuthorization {
    boolean allows(UUID actor, UUID target, String action);

    default boolean allowsProperty(UUID actor, UUID target, String path, String action) {
        return allows(actor, target, action);
    }
}
