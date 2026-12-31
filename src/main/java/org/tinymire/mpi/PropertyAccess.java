package org.tinymire.mpi;

import static org.tinymire.mpi.LegacyText.BUFFER_LEN;
import static org.tinymire.mpi.ListItems.MAX_LIST_LENGTH;

import java.util.List;
import java.util.Optional;

/**
 * Property reads and writes as the permission policy allows (safegetprop, safeputprop),
 * and numbered property lists.
 *
 * <p>A read that returns empty has already told the player why it failed.
 */
final class PropertyAccess {
    enum Join {
        LINES,
        SPACES,
        NOTHING
    }

    private static final int MAX_LIST_NAME_LENGTH = 512;
    private static final List<String> LIST_ITEM_FORMATS = List.of("%s#/%d", "%s/%d", "%s%d");

    private PropertyAccess() {
    }

    /** safegetprop_strict: the property on this object only. */
    static Optional<String> readStrict(Invocation mpi, Context ctx, int dbref, String name) {
        String propName = PropertyNames.normalized(name);
        if (propName.isEmpty()) {
            mpi.notify(ctx.player(), "PropFetch: Propname required.");
            return Optional.empty();
        }
        if (!mpi.permissions().mayReadProperty(ctx.perms(), dbref, propName)) {
            mpi.notify(ctx.player(), "PropFetch: Permission denied.");
            return Optional.empty();
        }
        return Optional.of(mpi.properties().get(dbref, propName));
    }

    /** safegetprop: the first non-empty value on the object or up its location chain. */
    static Optional<String> readInherited(Invocation mpi, Context ctx, int dbref, String name) {
        ObjectStore objects = mpi.objects();
        for (int holder = dbref; holder != Dbref.NOTHING && objects.exists(holder);
                holder = objects.location(holder)) {
            Optional<String> value = readStrict(mpi, ctx, holder, name);
            if (value.isEmpty() || !value.get().isEmpty()) {
                return value;
            }
        }
        return Optional.of("");
    }

    /** safeputprop: false when the name is invalid or the code may not write it. */
    static boolean write(Invocation mpi, Context ctx, int dbref, String name, String value) {
        String propName = mutationPath(name);
        if (propName.isEmpty() || !mpi.permissions().mayWrite(ctx.perms(), dbref)
                || !mpi.permissions().mayWriteProperty(ctx.perms(), dbref, propName)) {
            return false;
        }
        mpi.properties().set(dbref, propName, value);
        return true;
    }

    static boolean deleteTree(Invocation mpi, Context ctx, int dbref, String name) {
        String propName = mutationPath(name);
        if (propName.isEmpty() || !mpi.permissions().mayWrite(ctx.perms(), dbref)
                || !mpi.permissions().mayWriteProperty(ctx.perms(), dbref, propName)) return false;
        return mpi.properties().deleteTree(dbref, propName,
                path -> mpi.permissions().mayWriteProperty(ctx.perms(), dbref, path));
    }

    private static String mutationPath(String name) {
        String path = PropertyNames.normalized(name);
        return path.contains("\r") || path.contains(":") ? "" : path;
    }

    /** Item {@code position} of a list, trying name#/N, name/N, then nameN. */
    static Optional<String> listItem(Invocation mpi, Context ctx, int dbref, String listName, int position) {
        String base = listBase(listName);
        for (String format : LIST_ITEM_FORMATS) {
            Optional<String> value = readInherited(mpi, ctx, dbref, format.formatted(base, position));
            if (value.isEmpty() || !value.get().isEmpty()) {
                return value;
            }
        }
        return Optional.of("");
    }

    /** The count in name# or name/#, else the number of items before the first empty one. */
    static int listCount(Invocation mpi, Context ctx, int dbref, String listName) {
        String base = listBase(listName);
        for (String countProp : List.of(base + "#", base + "/#")) {
            Optional<String> value = readInherited(mpi, ctx, dbref, countProp);
            if (value.isPresent() && !value.get().isEmpty()) {
                return LegacyText.atoi(value.get());
            }
        }
        int position = 1;
        while (position < MAX_LIST_LENGTH) {
            Optional<String> item = listItem(mpi, ctx, dbref, listName, position);
            if (item.isEmpty()) {
                return 0;
            }
            if (item.get().isEmpty()) {
                break;
            }
            position++;
        }
        return position - 1;
    }

    /** get_concat_list: the whole list as one string; empty if the list has no items. */
    static Optional<String> joinList(Invocation mpi, Context ctx, int dbref, String listName, Join join) {
        int count = listCount(mpi, ctx, dbref, listName);
        if (count == 0) {
            return Optional.empty();
        }
        int maxChars = BUFFER_LEN - 2;
        StringBuilder out = new StringBuilder();
        for (int position = 1; position <= Math.min(count, MAX_LIST_LENGTH); position++) {
            if (out.length() >= maxChars - 1) {
                break;
            }
            Optional<String> read = listItem(mpi, ctx, dbref, listName, position);
            if (read.isEmpty()) {
                continue;
            }
            String item = join == Join.LINES ? read.get() : LegacyText.stripLeading(read.get());
            if (!out.isEmpty() && join == Join.LINES) {
                out.append('\r');
            } else if (!out.isEmpty() && join == Join.SPACES) {
                if (out.length() >= maxChars - 2) {
                    break;
                }
                out.append(endsSentence(out) ? "  " : " ");
            }
            out.append(item);
            out.setLength(Math.min(out.length(), maxChars - 1));
            if (join != Join.LINES) {
                out.replace(0, out.length(), LegacyText.stripTrailing(out.toString(), ' '));
            }
        }
        return Optional.of(out.toString());
    }

    private static String listBase(String listName) {
        return listName.length() <= MAX_LIST_NAME_LENGTH ? listName : listName.substring(0, MAX_LIST_NAME_LENGTH);
    }

    private static boolean endsSentence(CharSequence text) {
        char last = text.charAt(text.length() - 1);
        return last == '.' || last == '?' || last == '!';
    }
}
