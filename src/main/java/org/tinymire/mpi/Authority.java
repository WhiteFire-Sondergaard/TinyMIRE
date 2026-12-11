package org.tinymire.mpi;

/**
 * Database seam: who has power over what. MPI's own permission rules (which properties
 * code may read and write) are built on these two questions.
 */
public interface Authority {
    /** Whether the object carries wizard power; false if it doesn't exist. */
    boolean isWizard(int dbref);

    /** Whether {@code who} may control {@code dbref}; false if either doesn't exist. */
    boolean controls(int who, int dbref);
}
