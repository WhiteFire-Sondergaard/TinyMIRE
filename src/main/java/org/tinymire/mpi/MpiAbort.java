package org.tinymire.mpi;

/**
 * An MPI error. The message has already been sent to the player, and the run's
 * output is discarded.
 */
final class MpiAbort extends RuntimeException {
    private static final long serialVersionUID = 1L;

    MpiAbort(String message) {
        super(message);
    }
}
