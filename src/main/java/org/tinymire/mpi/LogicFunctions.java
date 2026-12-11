package org.tinymire.mpi;

import static org.tinymire.mpi.LegacyText.atoi;
import static org.tinymire.mpi.LegacyText.compare;
import static org.tinymire.mpi.LegacyText.isNumber;
import static org.tinymire.mpi.LegacyText.isTrue;

import java.util.List;
import java.util.Map;
import java.util.function.IntBinaryOperator;
import java.util.function.IntPredicate;

/** Truth, comparison and integer arithmetic. All numbers go through C atoi and wrap at 32 bits. */
final class LogicFunctions {
    private static final int MAX_DICE = 8888;

    private LogicFunctions() {
    }

    static void register(Map<String, MpiFunction> into) {
        into.put("NOT", (mpi, ctx, args) -> bool(!isTrue(args.get(0))));
        into.put("AND", LogicFunctions::and);
        into.put("OR", LogicFunctions::or);
        into.put("XOR", (mpi, ctx, args) -> bool(isTrue(args.get(0)) != isTrue(args.get(1))));
        into.put("EQ", comparison(order -> order == 0));
        into.put("NE", comparison(order -> order != 0));
        into.put("GT", comparison(order -> order > 0));
        into.put("LT", comparison(order -> order < 0));
        into.put("GE", comparison(order -> order >= 0));
        into.put("LE", comparison(order -> order <= 0));
        into.put("MIN", (mpi, ctx, args) -> compare(args.get(0), args.get(1)) <= 0 ? args.get(0) : args.get(1));
        into.put("MAX", (mpi, ctx, args) -> compare(args.get(0), args.get(1)) >= 0 ? args.get(0) : args.get(1));
        into.put("ISNUM", (mpi, ctx, args) -> bool(!args.get(0).isEmpty() && isNumber(args.get(0))));
        into.put("ADD", fold(Integer::sum));
        into.put("SUBT", fold((total, next) -> total - next));
        into.put("MULT", fold((total, next) -> total * next));
        into.put("DIV", fold((total, next) -> next == 0 ? 0 : total / next));
        into.put("MOD", fold((total, next) -> next == 0 ? 0 : total % next));
        into.put("ABS", (mpi, ctx, args) -> String.valueOf(Math.abs(atoi(args.get(0)))));
        into.put("SIGN", (mpi, ctx, args) -> String.valueOf(Integer.signum(atoi(args.get(0)))));
        into.put("DIST", LogicFunctions::dist);
        into.put("DICE", LogicFunctions::dice);
    }

    static String bool(boolean value) {
        return value ? "1" : "0";
    }

    /** Evaluates arguments only until one is false. */
    private static String and(Invocation mpi, Context ctx, List<String> args) {
        for (int index = 0; index < args.size(); index++) {
            if (!isTrue(mpi.parseArg(ctx, args.get(index), "AND", "arg " + (index + 1)))) {
                return "0";
            }
        }
        return "1";
    }

    /** Evaluates arguments only until one is true. */
    private static String or(Invocation mpi, Context ctx, List<String> args) {
        for (int index = 0; index < args.size(); index++) {
            if (isTrue(mpi.parseArg(ctx, args.get(index), "OR", "arg " + (index + 1)))) {
                return "1";
            }
        }
        return "0";
    }

    private static MpiFunction comparison(IntPredicate test) {
        return (mpi, ctx, args) -> bool(test.test(compare(args.get(0), args.get(1))));
    }

    private static MpiFunction fold(IntBinaryOperator step) {
        return (mpi, ctx, args) -> {
            int total = atoi(args.getFirst());
            for (String arg : args.subList(1, args.size())) {
                total = step.applyAsInt(total, atoi(arg));
            }
            return String.valueOf(total);
        };
    }

    /** Distance from the origin (2 or 3 numbers) or between two points (4 or 6), rounded. */
    private static String dist(Invocation mpi, Context ctx, List<String> args) {
        int[] numbers = args.stream().mapToInt(LegacyText::atoi).toArray();
        int dimensions = switch (numbers.length) {
            case 2, 3 -> numbers.length;
            case 4, 6 -> numbers.length / 2;
            default -> throw mpi.abort(ctx, "DIST", "Takes 2,3,4, or 6 arguments.");
        };
        boolean fromOrigin = numbers.length == dimensions;
        double squares = 0;
        for (int axis = 0; axis < dimensions; axis++) {
            double other = fromOrigin ? 0 : numbers[axis + dimensions];
            double difference = numbers[axis] - other;
            squares += difference * difference;
        }
        return String.valueOf((int) Math.floor(Math.sqrt(squares) + 0.5));
    }

    /** {dice:sides,count,offset}: the sum of count rolls, plus the offset. */
    private static String dice(Invocation mpi, Context ctx, List<String> args) {
        int sides = atoi(args.get(0));
        int count = args.size() >= 2 ? atoi(args.get(1)) : 1;
        int offset = args.size() >= 3 ? atoi(args.get(2)) : 0;
        if (count > MAX_DICE) {
            throw mpi.abort(ctx, "DICE", "Too many dice!");
        }
        if (sides == 0) {
            return "0";
        }
        int total = 0;
        for (int roll = 0; roll < count; roll++) {
            total += (mpi.randomNumber() / 256) % sides + 1;
        }
        return String.valueOf(total + offset);
    }
}
