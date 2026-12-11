package org.tinymire.mpi;

/** One line of text MPI sent to an object with {tell}, {otell} or an error report. */
public record Notification(int target, String text) {
}
