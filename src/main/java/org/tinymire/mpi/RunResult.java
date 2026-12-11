package org.tinymire.mpi;

import java.util.List;

/**
 * What one run of MPI produced.
 *
 * @param output the evaluated text; empty if the run aborted
 * @param notifications lines sent to objects, in order, including error reports
 * @param instructions function calls counted against the instruction limit
 * @param aborted whether an MPI error stopped the run
 */
public record RunResult(String output, List<Notification> notifications, int instructions,
                        boolean aborted) {
    public RunResult {
        notifications = List.copyOf(notifications);
    }

    /** The lines sent to one object, in order. */
    public List<String> linesFor(int dbref) {
        return notifications.stream()
                .filter(notification -> notification.target() == dbref)
                .map(Notification::text)
                .toList();
    }
}
