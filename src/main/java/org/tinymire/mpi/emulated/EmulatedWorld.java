package org.tinymire.mpi.emulated;

import org.tinymire.mpi.MpiWorld;

/** A complete in-memory world under the legacy permission rules. */
public final class EmulatedWorld {
    private EmulatedWorld() {
    }

    public static MpiWorld of(InMemoryObjects objects, InMemoryProperties properties) {
        return new MpiWorld(objects, new InMemoryMatcher(objects), objects, properties,
                new LegacyPermissions(objects, objects));
    }
}
