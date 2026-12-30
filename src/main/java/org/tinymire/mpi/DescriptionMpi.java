package org.tinymire.mpi;

import java.util.Objects;

/** Restricted MPI evaluation for a single description. */
public final class DescriptionMpi {
    @FunctionalInterface
    public interface Identity {
        String resolve(String operation, String target);
    }

    @FunctionalInterface
    public interface Property {
        String read(String operation, String path, String target);
    }

    private DescriptionMpi() { }

    public static String evaluate(String source, Identity identity) {
        return evaluate(source, identity, (operation, path, target) -> {
            throw new IllegalArgumentException("MPI description property access is unavailable.");
        });
    }

    public static String evaluate(String source, Identity identity, Property property) {
        Objects.requireNonNull(source, "source");
        Objects.requireNonNull(identity, "identity");
        Objects.requireNonNull(property, "property");
        MpiEngine engine = MpiEngine.descriptionEngine();
        return new Invocation(engine, MpiRequest.of(source, 0, 1), identity, property).runDescription(source);
    }
}
