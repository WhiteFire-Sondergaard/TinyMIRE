package org.tinymire;

import java.util.UUID;

interface WorldAuthorization {
    boolean allows(UUID actor, UUID target, String action);
}
