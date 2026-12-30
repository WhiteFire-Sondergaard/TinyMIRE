package org.tinymire.mpi;

import java.util.Objects;

/** Restricted MPI evaluation for a single description. */
public final class DescriptionMpi {
    @FunctionalInterface
    public interface Identity {
        String resolve(String operation, String target);
    }

    private DescriptionMpi() { }

    public static String evaluate(String source, Identity identity) {
        Objects.requireNonNull(source, "source");
        Objects.requireNonNull(identity, "identity");
        MpiEngine engine = MpiEngine.descriptionEngine();
        return new Invocation(engine, MpiRequest.of(source, 0, 1), identity).runDescription(source);
    }
}
