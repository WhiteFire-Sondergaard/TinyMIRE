package org.tinymire.mpi;

/** Special legacy dbref values. Real objects have numbers 0 and up. */
public final class Dbref {
    public static final int NOTHING = -1;
    public static final int AMBIGUOUS = -2;
    public static final int HOME = -3;
    /** A match that found no object. */
    public static final int UNKNOWN = -88;
    /** A match that found an object the code may not write to. */
    public static final int PERMDENIED = -89;

    private Dbref() {
    }

    /** Legacy {@code #123} form. */
    public static String format(int dbref) {
        return "#" + dbref;
    }
}
