package org.tinymire.mpi;

import java.util.Map;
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
        return evaluate(MpiRequest.of(source, 0, 1), identity, property, new MpiEnvironment(Map.of()));
    }

    public static String evaluate(MpiRequest request, Identity identity, Property property,
            MpiEnvironment environment) {
        Objects.requireNonNull(request, "request");
        Objects.requireNonNull(request.source(), "source");
        Objects.requireNonNull(identity, "identity");
        Objects.requireNonNull(property, "property");
        Objects.requireNonNull(environment, "environment");
        MpiEngine engine = MpiEngine.descriptionEngine();
        return new Invocation(engine, request, identity, property, environment).runDescription(request.source());
    }
}
