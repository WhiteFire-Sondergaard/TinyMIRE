package org.tinymire.mpi;

import java.util.List;

/**
 * Database seam: facts about objects. Objects are named by legacy dbref numbers.
 * Methods other than {@link #exists} are only called with a dbref that exists.
 */
public interface ObjectStore {
    boolean exists(int dbref);

    /** The full name; for an exit, every alias separated by {@code ;}. */
    String name(int dbref);

    ObjectType type(int dbref);

    int owner(int dbref);

    /** Where the object is, or {@link Dbref#NOTHING}. For an exit, the room it leads from. */
    int location(int dbref);

    /** Objects located in {@code dbref}, exits excluded, in the order a player would see them. */
    List<Integer> contents(int dbref);

    /** Exits attached to {@code dbref}. */
    List<Integer> exits(int dbref);
}
