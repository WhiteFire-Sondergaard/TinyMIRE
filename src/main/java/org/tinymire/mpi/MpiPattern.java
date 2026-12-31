package org.tinymire.mpi;

import java.util.ArrayList;
import java.util.List;

/** Bounded matching for legacy MPI wildcard patterns. */
final class MpiPattern {
    private enum Kind { LITERAL, ANY, STAR, CLASS, WORD }
    private record Token(Kind kind, String value) { }

    private MpiPattern() { }

    static boolean matches(Invocation mpi, Context ctx, String text, String pattern) {
        List<Token> tokens = tokenize(mpi, ctx, pattern);
        return tokens != null && matches(mpi, ctx, text, tokens);
    }

    private static List<Token> tokenize(Invocation mpi, Context ctx, String pattern) {
        List<Token> tokens = new ArrayList<>();
        for (int i = 0; i < pattern.length(); i++) {
            mpi.patternStep(ctx);
            char ch = pattern.charAt(i);
            if (ch == '\\') {
                if (++i == pattern.length()) return null;
                tokens.add(new Token(Kind.LITERAL, pattern.substring(i, i + 1)));
            } else if (ch == '*' || ch == '?') {
                tokens.add(new Token(ch == '*' ? Kind.STAR : Kind.ANY, ""));
            } else if (ch == '[' || ch == '{') {
                int end = closing(pattern, i + 1, ch == '[' ? ']' : '}');
                if (end < 0) return null;
                tokens.add(new Token(ch == '[' ? Kind.CLASS : Kind.WORD, pattern.substring(i + 1, end)));
                i = end;
            } else {
                tokens.add(new Token(Kind.LITERAL, String.valueOf(ch)));
            }
        }
        return tokens;
    }

    private static int closing(String pattern, int start, char delimiter) {
        for (int i = start; i < pattern.length(); i++) {
            if (pattern.charAt(i) == '\\' && i + 1 < pattern.length()) i++;
            else if (pattern.charAt(i) == delimiter) return i;
        }
        return -1;
    }

    private static boolean matches(Invocation mpi, Context ctx, String text, List<Token> tokens) {
        boolean[] next = new boolean[text.length() + 1];
        next[text.length()] = true;
        int[] wordEnds = new int[text.length() + 1];
        int wordEnd = text.length();
        for (int i = text.length(); i >= 0; i--) {
            if (i < text.length() && text.charAt(i) == ' ') wordEnd = i;
            wordEnds[i] = wordEnd;
        }
        for (int t = tokens.size() - 1; t >= 0; t--) {
            Token token = tokens.get(t);
            boolean[] current = new boolean[next.length];
            for (int i = text.length(); i >= 0; i--) {
                mpi.patternStep(ctx);
                switch (token.kind()) {
                    case STAR -> {
                        boolean beforeWords = t + 1 < tokens.size() && tokens.get(t + 1).kind() == Kind.WORD;
                        if (beforeWords) {
                            current[i] = i == 0 && next[i] || i < text.length()
                                    && (current[i + 1] || text.charAt(i) == ' ' && next[i + 1]);
                        } else {
                            current[i] = next[i] || i < text.length() && current[i + 1];
                        }
                    }
                    case ANY -> current[i] = i < text.length() && next[i + 1];
                    case LITERAL -> current[i] = i < text.length()
                            && Character.toLowerCase(text.charAt(i)) == Character.toLowerCase(token.value().charAt(0))
                            && next[i + 1];
                    case CLASS -> current[i] = i < text.length()
                            && next[i + 1] && classMatches(mpi, ctx, token.value(), text.charAt(i));
                    case WORD -> {
                        if (i == 0 || text.charAt(i - 1) == ' ') {
                            int end = wordEnds[i];
                            current[i] = next[end] && wordMatches(mpi, ctx, token.value(), text.substring(i, end));
                        }
                    }
                }
            }
            next = current;
        }
        return next[0];
    }

    private static boolean classMatches(Invocation mpi, Context ctx, String expression, char candidate) {
        boolean negated = expression.startsWith("^");
        int i = negated ? 1 : 0;
        int firstPosition = i;
        boolean found = false;
        while (i < expression.length()) {
            mpi.patternStep(ctx);
            if (expression.charAt(i) == '\\' && i + 1 < expression.length()) i++;
            char current = expression.charAt(i);
            if (current == '-' && i > firstPosition && i + 1 < expression.length()) {
                char first = expression.charAt(i - 1);
                char last = expression.charAt(i + 1);
                if (first <= last) {
                    char lower = Character.toLowerCase(candidate);
                    char upper = Character.toUpperCase(candidate);
                    if (first <= lower && lower <= last || first <= upper && upper <= last) found = true;
                    i += 2;
                    continue;
                }
            }
            if (Character.toLowerCase(current) == Character.toLowerCase(candidate)) found = true;
            i++;
        }
        return negated != found;
    }

    private static boolean wordMatches(Invocation mpi, Context ctx, String expression, String word) {
        boolean negated = expression.startsWith("^");
        int start = negated ? 1 : 0;
        boolean found = false;
        for (int i = start; i <= expression.length(); i++) {
            mpi.patternStep(ctx);
            if (i < expression.length() && expression.charAt(i) == '\\' && i + 1 < expression.length()) {
                i++;
            } else if (i == expression.length() || expression.charAt(i) == '|') {
                List<Token> option = tokenize(mpi, ctx, expression.substring(start, i));
                if (option != null && matches(mpi, ctx, word, option)) {
                    found = true;
                    break;
                }
                start = i + 1;
            }
        }
        return negated != found;
    }
}
