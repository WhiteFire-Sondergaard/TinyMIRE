package org.tinymire.mpi;

import static org.tinymire.mpi.LegacyText.BUFFER_LEN;
import static org.tinymire.mpi.LegacyText.atoi;

import java.util.List;
import java.util.Map;

/** Lengths, slicing, searching, case and padding. */
final class TextFunctions {
    private static final int DEFAULT_FIELD_WIDTH = 78;

    private TextFunctions() {
    }

    static void register(Map<String, MpiFunction> into) {
        into.put("STRLEN", (mpi, ctx, args) -> String.valueOf(args.get(0).length()));
        into.put("MIDSTR", TextFunctions::midstr);
        into.put("INSTR", TextFunctions::instr);
        into.put("SUBST", TextFunctions::subst);
        into.put("STRIP", (mpi, ctx, args) -> LegacyText.strip(args.get(0), ' ').stripTrailing());
        into.put("TOLOWER", (mpi, ctx, args) -> LegacyText.lower(args.get(0)));
        into.put("TOUPPER", (mpi, ctx, args) -> LegacyText.upper(args.get(0)));
        into.put("SMATCH", (mpi, ctx, args) ->
                MpiPattern.matches(mpi, ctx, args.get(0), args.get(1)) ? "1" : "0");
        into.put("RIGHT", (mpi, ctx, args) -> Padding.from(mpi, ctx, args, "RIGHT").right());
        into.put("LEFT", (mpi, ctx, args) -> Padding.from(mpi, ctx, args, "LEFT").left());
        into.put("CENTER", (mpi, ctx, args) -> Padding.from(mpi, ctx, args, "CENTER").center());
    }

    /** {midstr:text,first,last}: positions from 1; a reversed range comes out reversed. */
    private static String midstr(Invocation mpi, Context ctx, List<String> args) {
        String text = args.get(0);
        int first = atoi(args.get(1));
        int last = args.size() > 2 ? atoi(args.get(2)) : first;
        if (first == 0 || last == 0 || text.isEmpty()) {
            return "";
        }
        first = ListItems.clampPosition(first, text.length());
        last = ListItems.clampPosition(last, text.length());
        if (last >= first) {
            return text.substring(first - 1, last);
        }
        return new StringBuilder(text.substring(last - 1, first)).reverse().toString();
    }

    private static String instr(Invocation mpi, Context ctx, List<String> args) {
        if (args.get(1).isEmpty()) {
            throw mpi.abort(ctx, "INSTR", "Can't search for a null string.");
        }
        int found = LegacyText.lower(args.get(0)).indexOf(LegacyText.lower(args.get(1)));
        return String.valueOf(found + 1);
    }

    private static String subst(Invocation mpi, Context ctx, List<String> args) {
        String old = args.get(1);
        if (old.isEmpty()) return args.get(0);
        if (mpi.isDescription() && args.get(2).length() > old.length()) {
            long length = args.get(0).length();
            int position = 0;
            while ((position = args.get(0).indexOf(old, position)) >= 0) {
                length += args.get(2).length() - old.length();
                if (length >= BUFFER_LEN) throw mpi.abort(ctx, "SUBST", "Output limit exceeded.");
                position += old.length();
            }
        }
        return args.get(0).replace(old, args.get(2));
    }

    /** The arguments shared by {left}, {right} and {center}: text, width and fill. */
    private record Padding(String text, int width, String fill) {
        static Padding from(Invocation mpi, Context ctx, List<String> args, String name) {
            int width = args.size() > 1 ? atoi(args.get(1)) : DEFAULT_FIELD_WIDTH;
            if (width + 1 > BUFFER_LEN || width < 1) {
                throw mpi.abort(ctx, name, "Fieldwidth too large or small.");
            }
            String fill = args.size() > 2 ? args.get(2) : " ";
            if (fill.isEmpty()) {
                throw mpi.abort(ctx, name, "Null pad string.");
            }
            return new Padding(args.get(0), width, fill);
        }

        String right() {
            return fillTo(width - text.length()) + text;
        }

        String left() {
            return text + fillTo(width - text.length());
        }

        String center() {
            String leftHalf = fillTo(width / 2 - text.length() / 2) + text;
            return leftHalf + fillTo(width - leftHalf.length());
        }

        private String fillTo(int length) {
            if (length <= 0) {
                return "";
            }
            return fill.repeat(length / fill.length() + 1).substring(0, length);
        }
    }
}
