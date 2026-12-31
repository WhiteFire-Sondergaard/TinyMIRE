package org.tinymire.mpi;

import java.util.List;
import java.util.Optional;
import java.util.function.Predicate;

/**
 * Database seam: property values, as text.
 *
 * <p>This class keeps the legacy rules every store shares: leading slashes don't change
 * which property a name means, an unset property reads as "", and storing "" removes the
 * property. A subclass supplies plain reads and writes of paths without leading slashes.
 */
public abstract class PropertyStore {
    /** The property's value, or "" if it isn't set. */
    public final String get(int dbref, String name) {
        return read(dbref, path(name)).orElse("");
    }

    /** Sets the property; an empty value removes it. */
    public final void set(int dbref, String name, String value) {
        String path = path(name);
        if (value.isEmpty()) {
            remove(dbref, path);
        } else {
            write(dbref, path, value);
        }
    }

    /** Lists stored value paths without leading slashes, before permission filtering. */
    public final List<String> listPaths(int dbref) {
        return List.copyOf(paths(dbref));
    }

    /** Atomically removes a subtree only if every affected path passes the policy. */
    public final boolean deleteTree(int dbref, String name, Predicate<String> mayWrite) {
        return removeTree(dbref, path(name), mayWrite);
    }

    /** The value at {@code path}, looked up ignoring case. */
    protected abstract Optional<String> read(int dbref, String path);

    /**
     * Stores a non-empty value, replacing any property whose path differs only in case.
     * Integer and dbref properties are written by the server, not by MPI.
     */
    protected abstract void write(int dbref, String path, String value);

    /** Removes the property at {@code path}, ignoring case; nothing happens if it isn't set. */
    protected abstract void remove(int dbref, String path);

    /** Supplies stored paths when the store supports property discovery. */
    protected List<String> paths(int dbref) {
        throw new UnsupportedOperationException("Property discovery is unavailable for this store.");
    }

    /** Checks all affected paths and removes them together, or removes none on denial. */
    protected boolean removeTree(int dbref, String path, Predicate<String> mayWrite) {
        throw new UnsupportedOperationException("Atomic property tree deletion is unavailable for this store.");
    }

    private static String path(String name) {
        return PropertyNames.normalized(name);
    }
}
