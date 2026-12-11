package org.tinymire.mpi;

import java.util.Locale;
import java.util.Objects;

/**
 * Database seam: turning a name typed in MPI into an object.
 *
 * <p>This class handles the forms every world shares: {@code me}, {@code this},
 * {@code here}, {@code home}, {@code #dbref} and {@code *player}. A subclass supplies
 * the two searches that need the database.
 */
public abstract class ObjectMatcher {
    private final ObjectStore objects;

    protected ObjectMatcher(ObjectStore objects) {
        this.objects = Objects.requireNonNull(objects, "objects");
    }

    /**
     * Returns a dbref, {@link Dbref#HOME}, {@link Dbref#AMBIGUOUS} or {@link Dbref#UNKNOWN}.
     *
     * @param player the player running the code ({@code me})
     * @param trigger the object the code runs on ({@code this})
     */
    public final int match(String text, int player, int trigger) {
        String name = text.strip();
        if (name.isEmpty()) {
            return Dbref.UNKNOWN;
        }
        return switch (name.toLowerCase(Locale.ROOT)) {
            case "me" -> player;
            case "this" -> trigger;
            case "here" -> objects.location(player);
            case "home" -> Dbref.HOME;
            default -> {
                if (name.startsWith("#")) {
                    yield matchDbref(name.substring(1));
                }
                if (name.startsWith("*")) {
                    yield findPlayer(name.substring(1));
                }
                yield matchNearby(name, player);
            }
        };
    }

    /** The player with this name, ignoring case, or {@link Dbref#UNKNOWN}. */
    protected abstract int findPlayer(String name);

    /**
     * An object the player holds or is in the same room as, exits included, whose name
     * (or one of whose exit aliases) is {@code name}, ignoring case. Returns
     * {@link Dbref#AMBIGUOUS} if more than one matches and {@link Dbref#UNKNOWN} if none does.
     */
    protected abstract int matchNearby(String name, int player);

    private int matchDbref(String digits) {
        try {
            int dbref = Integer.parseInt(digits);
            return objects.exists(dbref) ? dbref : Dbref.UNKNOWN;
        } catch (NumberFormatException notADbref) {
            return Dbref.UNKNOWN;
        }
    }
}
