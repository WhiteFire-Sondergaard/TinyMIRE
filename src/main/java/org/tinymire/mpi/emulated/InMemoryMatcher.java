package org.tinymire.mpi.emulated;

import java.util.ArrayList;
import java.util.List;
import org.tinymire.mpi.Dbref;
import org.tinymire.mpi.ObjectMatcher;
import org.tinymire.mpi.ObjectType;

/** Matches exact names (or exit aliases) in an {@link InMemoryObjects}, ignoring case. */
public final class InMemoryMatcher extends ObjectMatcher {
    private final InMemoryObjects objects;

    public InMemoryMatcher(InMemoryObjects objects) {
        super(objects);
        this.objects = objects;
    }

    @Override
    protected int findPlayer(String name) {
        for (int dbref : objects.all()) {
            if (objects.type(dbref) == ObjectType.PLAYER && objects.name(dbref).equalsIgnoreCase(name)) {
                return dbref;
            }
        }
        return Dbref.UNKNOWN;
    }

    @Override
    protected int matchNearby(String name, int player) {
        List<Integer> candidates = new ArrayList<>(objectsAt(player));
        candidates.addAll(objectsAt(objects.location(player)));
        List<Integer> matches = candidates.stream().filter(dbref -> answersTo(dbref, name)).toList();
        if (matches.size() > 1) {
            return Dbref.AMBIGUOUS;
        }
        return matches.isEmpty() ? Dbref.UNKNOWN : matches.getFirst();
    }

    /** What is in a place, exits included; nothing if the place doesn't exist. */
    private List<Integer> objectsAt(int place) {
        if (!objects.exists(place)) {
            return List.of();
        }
        List<Integer> everything = new ArrayList<>(objects.contents(place));
        everything.addAll(objects.exits(place));
        return everything;
    }

    private boolean answersTo(int dbref, String name) {
        if (objects.type(dbref) != ObjectType.EXIT) {
            return objects.name(dbref).equalsIgnoreCase(name);
        }
        for (String alias : objects.name(dbref).split(";")) {
            if (alias.strip().equalsIgnoreCase(name)) {
                return true;
            }
        }
        return false;
    }
}
