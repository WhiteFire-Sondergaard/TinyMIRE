package org.tinymire.mpi;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/** MPI's separator-delimited lists (mfuns2.c), and the 512-item limit on lists and loops. */
final class ListItems {
    /** MAX_MFUN_LIST_LEN: list reads and loop iterations stop here. */
    static final int MAX_LIST_LENGTH = 512;
    static final String NEWLINE = "\r";

    private ListItems() {
    }

    /** The items {foreach}, {filter} and {parse} visit: none after a trailing separator. */
    static List<String> split(String text, String separator) {
        List<String> items = new ArrayList<>();
        int pos = 0;
        while (pos < text.length()) {
            int found = text.indexOf(separator, pos);
            if (found == -1) {
                items.add(text.substring(pos));
                break;
            }
            items.add(text.substring(pos, found));
            pos = found + separator.length();
        }
        return items;
    }

    /** countlitems: a trailing separator does count an empty last item. */
    static int count(String text, String separator) {
        return text.isEmpty() ? 0 : everyItem(text, separator).length;
    }

    /** getlitem: the 1-based item, or "" when there is no such item. */
    static String get(String text, String separator, int position) {
        String[] items = everyItem(text, separator);
        return position >= 1 && position <= items.length ? items[position - 1] : "";
    }

    /** Positions past the end become the last item; negative ones count from the end. */
    static int clampPosition(int position, int count) {
        int clamped = Math.min(position, count);
        if (clamped < 0) {
            clamped += count + 1;
        }
        return Math.max(clamped, 1);
    }

    static void checkIterations(Invocation mpi, Context ctx, String functionName, int done) {
        if (done >= MAX_LIST_LENGTH) {
            throw mpi.abort(ctx, functionName, "Iteration limit exceeded");
        }
    }

    /** The separator, unless an optional argument replaces it; an empty one aborts. */
    static String separatorArg(Invocation mpi, Context ctx, List<String> args, int position,
                               String functionName) {
        if (args.size() <= position) {
            return NEWLINE;
        }
        if (args.get(position).isEmpty()) {
            throw mpi.abort(ctx, functionName, "Can't use null seperator string.");
        }
        return args.get(position);
    }

    private static String[] everyItem(String text, String separator) {
        return text.split(Pattern.quote(separator), -1);
    }
}
