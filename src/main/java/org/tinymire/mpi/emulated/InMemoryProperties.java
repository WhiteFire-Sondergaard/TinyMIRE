package org.tinymire.mpi.emulated;

import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.function.Predicate;
import org.tinymire.mpi.PropertyStore;

/** Property values held in memory. Paths are stored lowercased. Not thread-safe. */
public final class InMemoryProperties extends PropertyStore {
    private final Map<Integer, Map<String, String>> byObject = new HashMap<>();

    @Override
    protected Optional<String> read(int dbref, String path) {
        return Optional.ofNullable(byObject.getOrDefault(dbref, Map.of()).get(key(path)));
    }

    @Override
    protected void write(int dbref, String path, String value) {
        byObject.computeIfAbsent(dbref, unused -> new HashMap<>()).put(key(path), value);
    }

    @Override
    protected void remove(int dbref, String path) {
        Map<String, String> props = byObject.get(dbref);
        if (props != null) {
            props.remove(key(path));
        }
    }

    @Override
    protected List<String> paths(int dbref) {
        return List.copyOf(byObject.getOrDefault(dbref, Map.of()).keySet());
    }

    @Override
    protected boolean removeTree(int dbref, String path, Predicate<String> mayWrite) {
        Map<String, String> props = byObject.get(dbref);
        if (props == null) return true;
        String root = key(path);
        String prefix = root + "/";
        for (String candidate : props.keySet()) {
            if ((candidate.equals(root) || candidate.startsWith(prefix)) && !mayWrite.test(candidate)) return false;
        }
        props.keySet().removeIf(candidate -> candidate.equals(root) || candidate.startsWith(prefix));
        return true;
    }

    private static String key(String path) {
        return path.toLowerCase(Locale.ROOT);
    }
}
