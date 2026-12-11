package org.tinymire.mpi;

import java.util.Objects;

/**
 * The world as MPI sees it: four database seams, and the policy deciding what code may
 * see and do. Each can be replaced on its own: the emulated versions are in
 * {@code org.tinymire.mpi.emulated}, and a live server supplies its own.
 */
public record MpiWorld(ObjectStore objects, ObjectMatcher matcher, Authority authority,
                       PropertyStore properties, PermissionPolicy permissions) {
    public MpiWorld {
        Objects.requireNonNull(objects, "objects");
        Objects.requireNonNull(matcher, "matcher");
        Objects.requireNonNull(authority, "authority");
        Objects.requireNonNull(properties, "properties");
        Objects.requireNonNull(permissions, "permissions");
    }
}
