package org.tinymire.mpi;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/** The text-level parts of the parser: splitting arguments and filling in macros. */
final class MpiSyntax {
    static final char LEAD = '{';
    static final char ARG_START = ':';
    static final char ARG_SEPARATOR = ',';
    static final char ARG_END = '}';
    static final char LITERAL = '`';
    static final char ESCAPE = '\\';

    private MpiSyntax() {
    }

    /** The raw arguments of a call and where its closing brace is. */
    record SplitArgs(List<String> args, int closingBrace) {
    }

    /**
     * Port of mesg_args. Splits the text from {@code start} up to the brace that closes the
     * call. Commas past {@code maxArgs - 1} stay in the last argument. Empty if there is no
     * closing brace.
     */
    static Optional<SplitArgs> splitArgs(String buf, int start, int maxArgs) {
        List<String> args = new ArrayList<>();
        int depth = 0;
        boolean literal = false;
        int argStart = start;
        int pos = start;
        while (pos < buf.length()) {
            char ch = buf.charAt(pos);
            if (ch == ESCAPE) {
                pos += 2;
                continue;
            }
            if (ch == LITERAL) {
                literal = !literal;
            } else if (!literal && ch == LEAD) {
                depth++;
            } else if (!literal && ch == ARG_END) {
                depth--;
                if (depth < 0) {
                    args.add(buf.substring(argStart, pos));
                    return Optional.of(new SplitArgs(args, pos));
                }
            } else if (!literal && depth < 1 && ch == ARG_SEPARATOR && args.size() < maxArgs - 1) {
                args.add(buf.substring(argStart, pos));
                argStart = pos + 1;
            }
            pos++;
        }
        return Optional.empty();
    }

    /** Port of msg_unparse_macro: {:1} to {:9} become the raw argument text. */
    static String substituteMacroArgs(String macro, List<String> args) {
        return substituteMacroArgs(macro, args, Integer.MAX_VALUE);
    }

    static String substituteMacroArgs(String macro, List<String> args, int maxLength) {
        StringBuilder out = new StringBuilder();
        int pos = 0;
        while (pos < macro.length()) {
            char ch = macro.charAt(pos);
            if (ch == ESCAPE) {
                boolean isNewline = pos + 1 < macro.length() && macro.charAt(pos + 1) == 'r';
                out.append(isNewline ? "\r" : macro.substring(pos, Math.min(pos + 2, macro.length())));
                pos += 2;
            } else if (isArgReference(macro, pos)) {
                int index = macro.charAt(pos + 2) - '1';
                if (index >= 0 && index < args.size()) {
                    out.append(args.get(index));
                }
                pos += 4;
            } else {
                out.append(ch);
                pos++;
            }
            if (out.length() > maxLength) throw new IllegalArgumentException("Macro expansion limit exceeded.");
        }
        return out.toString();
    }

    private static boolean isArgReference(String macro, int pos) {
        return pos + 3 < macro.length()
                && macro.charAt(pos) == LEAD
                && macro.charAt(pos + 1) == ARG_START
                && macro.charAt(pos + 2) >= '0' && macro.charAt(pos + 2) <= '9'
                && macro.charAt(pos + 3) == ARG_END;
    }
}
