package org.tinymire.mpi;

/**
 * Security seam: every decision about what MPI code may see and do.
 *
 * <p>The interpreter asks these questions and never answers them. The legacy
 * rules are in {@code org.tinymire.mpi.emulated.LegacyPermissions}; a server with its own
 * security model supplies its own policy.
 *
 * <p>{@code perms} is the object whose authority the permission policy judges code by:
 * the object the code is on, unless {@link #permsForStoredCode} chose another. Every
 * dbref passed in exists.
 */
public interface PermissionPolicy {
    /** Whether the code may read the object's facts and properties at all. */
    boolean mayRead(int perms, int dbref);

    /** Whether the code may change the object or send it messages. */
    boolean mayWrite(int perms, int dbref);

    /** Whether the code may read this property, once it may read the object. */
    boolean mayReadProperty(int perms, int dbref, String propName);

    /** Whether the code may set or remove this property, once it may write the object. */
    boolean mayWriteProperty(int perms, int dbref, String propName);

    /**
     * The authority for code read from a property by {exec} or {lexec}.
     *
     * @param holder the object the property is on
     * @param propName the property, without leading slashes
     * @param trigger the object the calling code runs on (mfn_exec gives unprotected code
     *     its authority)
     */
    int permsForStoredCode(int holder, String propName, int trigger);

    /**
     * Whether a message sent by {tell} or {otell} must start with the player's name, so
     * it can't pass for something the player didn't cause.
     *
     * @param target who the message goes to, or {@link Dbref#NOTHING} for a room ({@code otell})
     */
    boolean mustNameSpeaker(int player, int trigger, int target, String message);
}
