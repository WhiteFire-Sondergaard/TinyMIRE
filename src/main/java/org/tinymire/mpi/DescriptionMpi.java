package org.tinymire.mpi;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/** Restricted MPI evaluation for a single description. */
public final class DescriptionMpi {
    public interface ListSource {
        int count();
        String item(int position);

        default String executableItem(int position) {
            throw new IllegalArgumentException("MPI property execution is unavailable.");
        }
    }

    public interface Executable extends AutoCloseable {
        String text();
        @Override void close();
    }

    @FunctionalInterface
    public interface Identity {
        String resolve(String operation, String target);
    }

    @FunctionalInterface
    public interface Property {
        String read(String operation, String path, String target);

        default Optional<String> findMacro(String name) {
            return Optional.empty();
        }

        default int listCount(String path, String target) {
            throw new IllegalArgumentException("MPI description property-list access is unavailable.");
        }

        default String listItem(String path, String target, int position) {
            throw new IllegalArgumentException("MPI description property-list access is unavailable.");
        }

        default ListSource openList(String path, String target) {
            return new ListSource() {
                public int count() { return listCount(path, target); }
                public String item(int position) { return listItem(path, target, position); }
            };
        }

        default ListSource openExecutionList(String path, String target) {
            throw new IllegalArgumentException("MPI property execution is unavailable.");
        }

        default Executable openExecutable(String operation, String path, String target) {
            throw new IllegalArgumentException("MPI property execution is unavailable.");
        }

        default String listSelect(String path, String target, int position) {
            for (int attempts = 0; attempts < 1000; attempts++) {
                String item = listItem(path, target, position);
                if (!item.isEmpty() || position <= 0) return item;
                position--;
            }
            return "";
        }

        default boolean isDirectory(String path, String target) {
            throw new IllegalArgumentException("MPI description property discovery is unavailable.");
        }

        default List<String> listDirectory(String path, String target) {
            throw new IllegalArgumentException("MPI description property discovery is unavailable.");
        }

        default void store(String value, String path, String target) {
            throw new IllegalArgumentException("MPI description property mutation is unavailable.");
        }

        default void delete(String path, String target) {
            throw new IllegalArgumentException("MPI description property mutation is unavailable.");
        }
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
