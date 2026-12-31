package org.tinymire.mpi;

import static org.tinymire.mpi.LegacyText.BUFFER_LEN;
import static org.tinymire.mpi.LegacyText.atoi;
import static org.tinymire.mpi.LegacyText.isTrue;
import static org.tinymire.mpi.LegacyText.truncate;
import static org.tinymire.mpi.ListItems.checkIterations;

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
        into.put("COMMAS", ListFunctions::commas);
        into.put("LREMOVE", (mpi, ctx, args) -> setOperation(mpi, ctx, args, "LREMOVE"));
        into.put("LCOMMON", (mpi, ctx, args) -> setOperation(mpi, ctx, args, "LCOMMON"));
        into.put("LUNION", (mpi, ctx, args) -> setOperation(mpi, ctx, args, "LUNION"));
        into.put("LUNIQUE", (mpi, ctx, args) -> setOperation(mpi, ctx, args, "LUNIQUE"));
        into.put("LSORT", ListFunctions::lsort);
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

    private static String commas(Invocation mpi, Context ctx, List<String> args) {
        if (args.size() == 3) throw mpi.abort(ctx, "COMMAS", "Takes 1, 2, or 4 arguments.");
        String text = mpi.parseArg(ctx, args.getFirst(), "COMMAS", "arg 1");
        int count = ListItems.count(text, ListItems.NEWLINE);
        if (count == 0) return "";
        String lastSeparator = args.size() > 1 ? mpi.parseArg(ctx, args.get(1), "COMMAS", "arg 2") : " and ";
        Invocation.Variable variable = null;
        if (args.size() == 4) {
            String name = mpi.parseArg(ctx, args.get(2), "COMMAS", "arg 3");
            variable = mpi.pushVariable(ctx, "COMMAS", name);
        }
        try {
            StringBuilder output = new StringBuilder();
            for (int i = 1; i <= count; i++) {
                String value = ListItems.get(text, ListItems.NEWLINE, i);
                if (variable != null) {
                    mpi.setVariable(variable, value);
                    value = mpi.parseArg(ctx, args.get(3), "COMMAS", "arg 4");
                }
                output.append(value);
                if (i < count) output.append(i == count - 1 ? lastSeparator : ", ");
                if (output.length() >= BUFFER_LEN) throw mpi.abort(ctx, "COMMAS", "Max string length exceeded.");
                mpi.boundedResult(output.toString(), ctx);
                checkIterations(mpi, ctx, "COMMAS", i);
            }
            return output.toString();
        } finally {
            if (variable != null) mpi.popVariable();
        }
    }

    private static String setOperation(Invocation mpi, Context ctx, List<String> args, String operation) {
        StringBuilder output = new StringBuilder();
        int visited = 0;
        List<String> source = ListItems.split(args.get(operation.equals("LCOMMON") ? 1 : 0), ListItems.NEWLINE);
        List<String> other = operation.equals("LUNIQUE") ? List.of()
                : ListItems.split(args.get(operation.equals("LCOMMON") ? 0 : 1), ListItems.NEWLINE);
        for (String item : source) {
            boolean inOther = contains(other, item);
            if ((operation.equals("LCOMMON") ? inOther : !operation.equals("LREMOVE") || !inOther)
                    && !contains(ListItems.split(output.toString(), ListItems.NEWLINE), item)) {
                if (operation.equals("LUNION") && output.length() + item.length() > BUFFER_LEN - 3) {
                    if (mpi.isDescription()) throw mpi.abort(ctx, operation, "Output limit exceeded.");
                    break;
                }
                appendSetItem(mpi, ctx, output, item);
            }
            checkIterations(mpi, ctx, operation, ++visited);
        }
        if (operation.equals("LUNION")) {
            for (String item : other) {
                if (!contains(ListItems.split(output.toString(), ListItems.NEWLINE), item)) {
                    if (output.length() + item.length() > BUFFER_LEN - 3) {
                        if (mpi.isDescription()) throw mpi.abort(ctx, operation, "Output limit exceeded.");
                        break;
                    }
                    appendSetItem(mpi, ctx, output, item);
                }
                checkIterations(mpi, ctx, operation, ++visited);
            }
        }
        return output.toString();
    }

    private static boolean contains(List<String> items, String value) {
        return items.stream().anyMatch(value::equalsIgnoreCase);
    }

    private static void appendSetItem(Invocation mpi, Context ctx, StringBuilder output, String item) {
        if (!output.isEmpty()) output.append(ListItems.NEWLINE);
        output.append(item);
        mpi.boundedResult(output.toString(), ctx);
    }

    private static String lsort(Invocation mpi, Context ctx, List<String> args) {
        if (args.size() != 1 && args.size() != 4) {
            throw mpi.abort(ctx, "LSORT", "Takes 1 or 4 arguments.");
        }
        String text = mpi.parseArg(ctx, args.getFirst(), "LSORT", "arg 1");
        Invocation.Variable first = null;
        Invocation.Variable second = null;
        try {
            if (args.size() == 4) {
                first = mpi.pushVariable(ctx, "LSORT", mpi.parseArg(ctx, args.get(1), "LSORT", "arg 2"));
                second = mpi.pushVariable(ctx, "LSORT", mpi.parseArg(ctx, args.get(2), "LSORT", "arg 3"));
            }
            List<String> items = ListItems.split(text, ListItems.NEWLINE);
            checkIterations(mpi, ctx, "LSORT", items.size());
            for (int i = 0; i < items.size(); i++) {
                for (int j = i + 1; j < items.size(); j++) {
                    boolean swap;
                    if (first == null) {
                        swap = LegacyText.alphanumericCompare(items.get(i), items.get(j)) > 0;
                    } else {
                        mpi.setVariable(first, items.get(i));
                        mpi.setVariable(second, items.get(j));
                        swap = isTrue(mpi.parseArg(ctx, args.get(3), "LSORT", "arg 4"));
                    }
                    if (swap) {
                        String previous = items.get(i);
                        items.set(i, items.get(j));
                        items.set(j, previous);
                    }
                }
            }
            StringBuilder output = new StringBuilder();
            for (String item : items) {
                if (!output.isEmpty()) output.append(ListItems.NEWLINE);
                output.append(item);
            }
            return mpi.boundedResult(output.toString(), ctx);
        } finally {
            if (second != null) mpi.popVariable();
            if (first != null) mpi.popVariable();
        }
    }
}
