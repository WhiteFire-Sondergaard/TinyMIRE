package org.tinymire.mpi;

import static org.tinymire.mpi.LegacyText.BUFFER_LEN;
import static org.tinymire.mpi.LegacyText.atoi;
import static org.tinymire.mpi.LegacyText.truncate;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** Building and reading separator-delimited lists. */
final class ListFunctions {
    private ListFunctions() {
    }

    static void register(Map<String, MpiFunction> into) {
        into.put("MKLIST", ListFunctions::mklist);
        into.put("COUNT", (mpi, ctx, args) ->
                String.valueOf(ListItems.count(args.get(0), ListItems.separatorArg(mpi, ctx, args, 1, "COUNT"))));
        into.put("SUBLIST", ListFunctions::sublist);
        into.put("LRAND", ListFunctions::lrand);
        into.put("LMEMBER", ListFunctions::lmember);
    }

    private static String mklist(Invocation mpi, Context ctx, List<String> args) {
        StringBuilder out = new StringBuilder();
        for (String arg : args) {
            if (out.length() + arg.length() + 2 >= BUFFER_LEN) {
                throw mpi.abort(ctx, "MKLIST", "Max string length exceeded.");
            }
            if (!out.isEmpty()) {
                out.append(ListItems.NEWLINE);
            }
            out.append(arg);
        }
        return out.toString();
    }

    /** {sublist:list,first,last,separator}; {&var:N} also comes here. */
    private static String sublist(Invocation mpi, Context ctx, List<String> args) {
        if (args.size() < 2) {
            return args.get(0);
        }
        String separator = ListItems.separatorArg(mpi, ctx, args, 3, "SUBLIST");
        int count = ListItems.count(args.get(0), separator);
        int first = atoi(args.get(1));
        if (first == 0) {
            return "";
        }
        first = ListItems.clampPosition(first, count);
        int last = args.size() > 2 ? atoi(args.get(2)) : first;
        if (last == 0) {
            return "";
        }
        last = ListItems.clampPosition(last, count);
        int step = last >= first ? 1 : -1;
        List<String> picked = new ArrayList<>();
        for (int position = first; position != last + step; position += step) {
            picked.add(ListItems.get(args.get(0), separator, position));
        }
        return truncate(String.join(separator, picked));
    }

    private static String lrand(Invocation mpi, Context ctx, List<String> args) {
        String separator = ListItems.separatorArg(mpi, ctx, args, 1, "LRAND");
        int count = ListItems.count(args.get(0), separator);
        if (count == 0) {
            return "";
        }
        return ListItems.get(args.get(0), separator, (mpi.randomNumber() / 256) % count + 1);
    }

    /** The 1-based position of the item, ignoring case, or 0. */
    private static String lmember(Invocation mpi, Context ctx, List<String> args) {
        String separator = args.size() > 2 ? args.get(2) : ListItems.NEWLINE;
        if (separator.isEmpty()) {
            throw mpi.abort(ctx, "LMEMBER", "List delimiter cannot be a null string.");
        }
        List<String> items = ListItems.split(args.get(0), separator);
        for (int index = 0; index < items.size(); index++) {
            if (items.get(index).equalsIgnoreCase(args.get(1))) {
                return String.valueOf(index + 1);
            }
        }
        return "0";
    }
}
