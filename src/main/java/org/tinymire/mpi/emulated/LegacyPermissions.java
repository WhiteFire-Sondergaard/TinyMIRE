package org.tinymire.mpi.emulated;

import java.util.Locale;
import org.tinymire.mpi.Authority;
import org.tinymire.mpi.ObjectStore;
import org.tinymire.mpi.ObjectType;
import org.tinymire.mpi.PermissionPolicy;

/**
 * The Tapestries legacy MPI permission rules (msgparse.c, mfuns.c), apart from may_read:
 * any object may be read.
 *
 * <p>Code has wizard power when both the object it runs with and that object's owner are
 * wizards. Wizard code may do anything. Other code may write only to objects owned by
 * its own owner. A property-name component that starts with a marker protects it:
 * {@code @} hides it, {@code .} hides it from other owners, and {@code ~} makes it
 * read-only.
 */
public final class LegacyPermissions implements PermissionPolicy {
    private static final char HIDDEN = '@';
    private static final char SEE_ONLY = '~';
    private static final char PRIVATE = '.';
    private static final char READ_ONLY = '_';
    private static final char WIZARD_READ_ONLY = '%';
    private static final String MACRO_DIRECTORY = "_msgmacs/";

    private final ObjectStore objects;
    private final Authority authority;

    public LegacyPermissions(ObjectStore objects, Authority authority) {
        this.objects = objects;
        this.authority = authority;
    }

    @Override
    public boolean mayRead(int perms, int dbref) {
        return true;
    }

    @Override
    public boolean mayWrite(int perms, int dbref) {
        return hasWizardPower(perms) || objects.owner(dbref) == objects.owner(perms);
    }

    @Override
    public boolean mayReadProperty(int perms, int dbref, String propName) {
        if (hasWizardPower(perms)) {
            return true;
        }
        boolean isOthersPrivate = hasMarker(propName, PRIVATE) && objects.owner(dbref) != objects.owner(perms);
        return !hasMarker(propName, HIDDEN) && !isOthersPrivate;
    }

    @Override
    public boolean mayWriteProperty(int perms, int dbref, String propName) {
        if (hasWizardPower(perms)) {
            return true;
        }
        boolean isMacro = propName.toLowerCase(Locale.ROOT).startsWith(MACRO_DIRECTORY);
        return !hasMarker(propName, HIDDEN) && !hasMarker(propName, SEE_ONLY) && !isMacro;
    }

    /** Code in a protected property runs with the authority of the object holding it. */
    @Override
    public int permsForStoredCode(int holder, String propName, int trigger) {
        boolean isProtected = hasMarker(propName, READ_ONLY) || hasMarker(propName, WIZARD_READ_ONLY)
                || hasMarker(propName, PRIVATE) || hasMarker(propName, SEE_ONLY);
        return isProtected ? holder : trigger;
    }

    /**
     * mfn_tell: no name is needed when the trigger is a room or an exit from one, when
     * the message goes to the player or to the trigger's owner, or when it already starts
     * with the player's name.
     */
    @Override
    public boolean mustNameSpeaker(int player, int trigger, int target, String message) {
        String speaker = objects.name(player);
        boolean alreadyNamed = message.toLowerCase(Locale.ROOT).startsWith(speaker.toLowerCase(Locale.ROOT));
        boolean isOwnAudience = objects.owner(trigger) == target || player == target;
        return !(alreadyNamed || isOwnAudience || isRoomOrRoomExit(trigger));
    }

    private boolean hasWizardPower(int perms) {
        return authority.isWizard(perms) && authority.isWizard(objects.owner(perms));
    }

    private boolean isRoomOrRoomExit(int trigger) {
        ObjectType type = objects.type(trigger);
        int location = objects.location(trigger);
        boolean isRoomExit = type == ObjectType.EXIT && objects.exists(location)
                && objects.type(location) == ObjectType.ROOM;
        return type == ObjectType.ROOM || isRoomExit;
    }

    /** Port of Prop_Check: does any path component start with the marker? */
    private static boolean hasMarker(String propName, char marker) {
        for (String part : propName.split("/", -1)) {
            if (!part.isEmpty() && part.charAt(0) == marker) {
                return true;
            }
        }
        return false;
    }
}
