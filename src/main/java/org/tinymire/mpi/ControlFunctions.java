package org.tinymire.mpi;

import static org.tinymire.mpi.LegacyText.BUFFER_LEN;
import static org.tinymire.mpi.LegacyText.atoi;
import static org.tinymire.mpi.LegacyText.isTrue;
import static org.tinymire.mpi.LegacyText.truncate;
import static org.tinymire.mpi.ListItems.checkIterations;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** Variables, {func}, conditionals, loops and evaluation control. */
final class ControlFunctions {
    private ControlFunctions() {
    }

    static void register(Map<String, MpiFunction> into) {
        into.put("V", ControlFunctions::v);
        into.put("SET", ControlFunctions::set);
        into.put("INC", (mpi, ctx, args) -> adjust(mpi, ctx, args, "INC", 1));
        into.put("DEC", (mpi, ctx, args) -> adjust(mpi, ctx, args, "DEC", -1));
        into.put("WITH", ControlFunctions::with);
        into.put("FUNC", ControlFunctions::func);
        into.put("IF", ControlFunctions::ifThenElse);
        into.put("DEFAULT", ControlFunctions::defaultTo);
        into.put("WHILE", ControlFunctions::whileLoop);
        into.put("FOR", ControlFunctions::forLoop);
        into.put("FOREACH", ControlFunctions::foreach);
        into.put("FILTER", ControlFunctions::filter);
        into.put("PARSE", ControlFunctions::parse);
        into.put("FOLD", ControlFunctions::fold);
        into.put("NULL", (mpi, ctx, args) -> "");
        into.put("LIT", (mpi, ctx, args) -> args.isEmpty() ? "" : args.getFirst());
        into.put("EVAL", (mpi, ctx, args) -> args.isEmpty() ? "" : args.getFirst());
        into.put("NL", (mpi, ctx, args) -> ListItems.NEWLINE);
    }

    private static String v(Invocation mpi, Context ctx, List<String> args) {
        return mpi.getVariable(args.get(0))
                .orElseThrow(() -> mpi.abort(ctx, "V", "No such variable defined."));
    }

    private static String set(Invocation mpi, Context ctx, List<String> args) {
        if (!mpi.trySetVariable(args.get(0), args.get(1))) {
            throw mpi.abort(ctx, "SET", "No such variable currently defined.");
        }
        return mpi.getVariable(args.get(0)).orElseThrow();
    }

    private static String adjust(Invocation mpi, Context ctx, List<String> args, String name, int sign) {
        String value = mpi.getVariable(args.get(0))
                .orElseThrow(() -> mpi.abort(ctx, name, "No such variable currently defined."));
        int step = args.size() > 1 ? atoi(args.get(1)) : 1;
        String result = String.valueOf(atoi(value) + sign * step);
        mpi.trySetVariable(args.get(0), result);
        return result;
    }

    private static String with(Invocation mpi, Context ctx, List<String> args) {
        String name = mpi.parseArg(ctx, args.get(0), "WITH", "arg 1");
        mpi.pushVariable(ctx, "WITH", name);
        mpi.trySetVariable(name, mpi.parseArg(ctx, args.get(1), "WITH", "arg 2"));
        String result = "";
        for (int index = 2; index < args.size(); index++) {
            result = mpi.parseArg(ctx, args.get(index), "WITH", "arg " + index);
        }
        mpi.popVariable();
        return result;
    }

    /** Each named parameter becomes a {with} around the body, filled in from {:N}. */
    private static String func(Invocation mpi, Context ctx, List<String> args) {
        String name = mpi.parseArg(ctx, args.get(0), "FUNC", "name argument (1)");
        String body = args.getLast();
        for (int index = 1; index < args.size() - 1; index++) {
            String parameter = mpi.parseArg(ctx, args.get(index), "FUNC", "variable name argument");
            String shortened = parameter.substring(0, Math.min(parameter.length(), Invocation.MAX_NAME_LENGTH));
            body = mpi.boundedResult("{with:" + shortened + ",{:" + index + "}," + body + "}", ctx);
        }
        mpi.defineFunction(ctx, name, body);
        return "";
    }

    private static String ifThenElse(Invocation mpi, Context ctx, List<String> args) {
        if (isTrue(mpi.parseArg(ctx, args.get(0), "IF", "arg 1"))) {
            return mpi.parseArg(ctx, args.get(1), "IF", "arg 2");
        }
        if (args.size() == 3 && !args.get(2).isEmpty()) {
            return mpi.parseArg(ctx, args.get(2), "IF", "arg 3");
        }
        return "";
    }

    private static String defaultTo(Invocation mpi, Context ctx, List<String> args) {
        String first = mpi.parseArg(ctx, args.get(0), "IF", "arg 1");
        return isTrue(first) ? first : mpi.parseArg(ctx, args.get(1), "IF", "arg 2");
    }

    private static String whileLoop(Invocation mpi, Context ctx, List<String> args) {
        String result = "";
        int done = 0;
        while (isTrue(mpi.parseArg(ctx, args.get(0), "WHILE", "arg 1"))) {
            result = mpi.parseArg(ctx, args.get(1), "WHILE", "arg 2");
            done++;
            checkIterations(mpi, ctx, "WHILE", done);
        }
        return result;
    }

    private static String forLoop(Invocation mpi, Context ctx, List<String> args) {
        String name = mpi.parseArg(ctx, args.get(0), "FOR", "arg 1 (varname)");
        mpi.pushVariable(ctx, "FOR", name);
        int start = atoi(mpi.parseArg(ctx, args.get(1), "FOR", "arg 2 (start num)"));
        int end = atoi(mpi.parseArg(ctx, args.get(2), "FOR", "arg 3 (end num)"));
        int step = atoi(mpi.parseArg(ctx, args.get(3), "FOR", "arg 4 (increment)"));
        String result = "";
        int done = 0;
        for (int i = start; step >= 0 ? i <= end : i >= end; i += step) {
            mpi.trySetVariable(name, String.valueOf(i));
            result = mpi.parseArg(ctx, args.get(4), "FOR", "arg 5 (repeated command)");
            done++;
            checkIterations(mpi, ctx, "FOR", done);
        }
        mpi.popVariable();
        return result;
    }

    /** The shared start of {foreach}, {filter} and {parse}. Pair with popVariable. */
    private record ListLoop(String variable, List<String> items, String separator) {
        static ListLoop begin(Invocation mpi, Context ctx, List<String> args, String name) {
            String variable = mpi.parseArg(ctx, args.get(0), name, "arg 1");
            mpi.pushVariable(ctx, name, variable);
            String text = mpi.parseArg(ctx, args.get(1), name, "arg 2");
            String separator = ListItems.NEWLINE;
            if (args.size() > 3) {
                separator = mpi.parseArg(ctx, args.get(3), name, "arg 4");
                if (separator.isEmpty()) {
                    throw mpi.abort(ctx, name, "Can't use Null seperator string");
                }
            }
            return new ListLoop(variable, ListItems.split(text, separator), separator);
        }

        String outputSeparator(Invocation mpi, Context ctx, List<String> args, String name) {
            return args.size() > 4 ? mpi.parseArg(ctx, args.get(4), name, "arg 5") : separator;
        }
    }

    private static String foreach(Invocation mpi, Context ctx, List<String> args) {
        ListLoop loop = ListLoop.begin(mpi, ctx, args, "FOREACH");
        String result = "";
        int done = 0;
        for (String item : loop.items()) {
            mpi.trySetVariable(loop.variable(), item);
            result = mpi.parseArg(ctx, args.get(2), "FOREACH", "arg 3");
            done++;
            checkIterations(mpi, ctx, "FOREACH", done);
        }
        mpi.popVariable();
        return result;
    }

    private static String filter(Invocation mpi, Context ctx, List<String> args) {
        ListLoop loop = ListLoop.begin(mpi, ctx, args, "FILTER");
        String outputSeparator = loop.outputSeparator(mpi, ctx, args, "FILTER");
        List<String> kept = new ArrayList<>();
        int done = 0;
        for (String item : loop.items()) {
            mpi.trySetVariable(loop.variable(), item);
            if (isTrue(mpi.parseArg(ctx, args.get(2), "FILTER", "arg 3"))) {
                kept.add(item);
            }
            done++;
            checkIterations(mpi, ctx, "FILTER", done);
        }
        mpi.popVariable();
        if (mpi.isDescription()) {
            StringBuilder output = new StringBuilder();
            boolean first = true;
            for (String item : kept) {
                if (!first) output.append(outputSeparator);
                output.append(item);
                mpi.boundedResult(output.toString(), ctx);
                first = false;
            }
            return output.toString();
        }
        return truncate(String.join(outputSeparator, kept));
    }

    private static String parse(Invocation mpi, Context ctx, List<String> args) {
        ListLoop loop = ListLoop.begin(mpi, ctx, args, "PARSE");
        String outputSeparator = loop.outputSeparator(mpi, ctx, args, "PARSE");
        StringBuilder out = new StringBuilder();
        int done = 0;
        for (String item : loop.items()) {
            mpi.trySetVariable(loop.variable(), item);
            String value = mpi.parseArg(ctx, args.get(2), "PARSE", "arg 3");
            if (!mpi.isDescription() && out.length() + value.length() + outputSeparator.length() > BUFFER_LEN - 3) {
                break;
            }
            if (!out.isEmpty()) {
                out.append(outputSeparator);
            }
            out.append(value);
            if (mpi.isDescription()) mpi.boundedResult(out.toString(), ctx);
            done++;
            checkIterations(mpi, ctx, "PARSE", done);
        }
        mpi.popVariable();
        return out.toString();
    }

    private static String fold(Invocation mpi, Context ctx, List<String> args) {
        String accumulatorName = mpi.parseArg(ctx, args.get(0), "FOLD", "arg 1");
        Invocation.Variable accumulator = mpi.pushVariable(ctx, "FOLD", accumulatorName);
        try {
            String itemName = mpi.parseArg(ctx, args.get(1), "FOLD", "arg 2");
            Invocation.Variable item = mpi.pushVariable(ctx, "FOLD", itemName);
            try {
                String separator = args.size() > 4 ? mpi.parseArg(ctx, args.get(4), "FOLD", "arg 5") : ListItems.NEWLINE;
                if (separator.isEmpty()) throw mpi.abort(ctx, "FOLD", "Can't use Null seperator string");
                String text = mpi.parseArg(ctx, args.get(2), "FOLD", "arg 3");
                List<String> items = ListItems.split(text, separator);
                String result = items.isEmpty() ? "" : items.getFirst();
                for (int i = 1; i < items.size(); i++) {
                    mpi.setVariable(accumulator, result);
                    mpi.setVariable(item, items.get(i));
                    result = mpi.parseArg(ctx, args.get(3), "FOLD", "arg 4");
                    checkIterations(mpi, ctx, "FOLD", i);
                }
                return result;
            } finally {
                mpi.popVariable();
            }
        } finally {
            mpi.popVariable();
        }
    }
}
