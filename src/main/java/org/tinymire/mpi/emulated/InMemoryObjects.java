package org.tinymire.mpi.emulated;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.tinymire.mpi.Authority;
import org.tinymire.mpi.ObjectStore;
import org.tinymire.mpi.ObjectType;

/**
 * Objects held in memory, for tests and for trying MPI without a server. Control is
 * simplified: wizards control everything, and everyone else controls what they own.
 * Not thread-safe.
 */
public final class InMemoryObjects implements ObjectStore, Authority {
    private record StoredObject(String name, ObjectType type, int owner, int location) {
    }

    private final Map<Integer, StoredObject> objects = new LinkedHashMap<>();
    private final List<Integer> wizards = new ArrayList<>();

    /**
     * Adds an object. Objects are listed in the order they are added.
     *
     * @param location where it is, or {@code Dbref.NOTHING}; for an exit, its source room
     */
    public InMemoryObjects add(int dbref, String name, ObjectType type, int owner, int location) {
        if (dbref < 0) {
            throw new IllegalArgumentException("A real object's dbref is 0 or more, not " + dbref);
        }
        objects.put(dbref, new StoredObject(name, type, owner, location));
        return this;
    }

    public InMemoryObjects makeWizard(int dbref) {
        stored(dbref);
        wizards.add(dbref);
        return this;
    }

    @Override
    public boolean exists(int dbref) {
        return objects.containsKey(dbref);
    }

    @Override
    public String name(int dbref) {
        return stored(dbref).name();
    }

    @Override
    public ObjectType type(int dbref) {
        return stored(dbref).type();
    }

    @Override
    public int owner(int dbref) {
        return stored(dbref).owner();
    }

    @Override
    public int location(int dbref) {
        return stored(dbref).location();
    }

    @Override
    public List<Integer> contents(int dbref) {
        return locatedIn(dbref, false);
    }

    @Override
    public List<Integer> exits(int dbref) {
        return locatedIn(dbref, true);
    }

    @Override
    public boolean isWizard(int dbref) {
        return wizards.contains(dbref);
    }

    @Override
    public boolean controls(int who, int dbref) {
        if (!exists(who) || !exists(dbref)) {
            return false;
        }
        return isWizard(who) || owner(dbref) == who;
    }

    /** Every object, in the order added. */
    List<Integer> all() {
        return List.copyOf(objects.keySet());
    }

    private StoredObject stored(int dbref) {
        StoredObject found = objects.get(dbref);
        if (found == null) {
            throw new IllegalArgumentException("No object #" + dbref);
        }
        return found;
    }

    private List<Integer> locatedIn(int dbref, boolean wantExits) {
        List<Integer> found = new ArrayList<>();
        objects.forEach((candidate, object) -> {
            if (object.location() == dbref && (object.type() == ObjectType.EXIT) == wantExits) {
                found.add(candidate);
            }
        });
        return found;
    }
}
