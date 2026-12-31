package org.tinymire.mpi;

import java.util.Locale;

/** C library behaviour that MPI inherits: buffer sizes, atoi, number(), truth and comparison. */
final class LegacyText {
    static final int BUFFER_LEN = 4096;

    private LegacyText() {
    }

    /** Everything passes through BUFFER_LEN char buffers, one byte for the NUL. */
    static String truncate(String text) {
        return text.length() < BUFFER_LEN ? text : text.substring(0, BUFFER_LEN - 1);
    }

    /** C atoi: skip leading whitespace, optional sign, digits; ignore the rest. Wraps at 32 bits. */
    static int atoi(String text) {
        int pos = skipWhitespace(text, 0);
        boolean negative = false;
        if (pos < text.length() && (text.charAt(pos) == '+' || text.charAt(pos) == '-')) {
            negative = text.charAt(pos) == '-';
            pos++;
        }
        int value = 0;
        while (pos < text.length() && isDigit(text.charAt(pos))) {
            value = value * 10 + (text.charAt(pos) - '0');
            pos++;
        }
        return negative ? -value : value;
    }

    /** C atol-style prefix parsing with a checked 64-bit result. */
    static long atol(String text) {
        int pos = skipWhitespace(text, 0);
        boolean negative = false;
        if (pos < text.length() && (text.charAt(pos) == '+' || text.charAt(pos) == '-')) {
            negative = text.charAt(pos) == '-';
            pos++;
        }
        long value = 0;
        while (pos < text.length() && isDigit(text.charAt(pos))) {
            value = Math.subtractExact(Math.multiplyExact(value, 10), text.charAt(pos) - '0');
            pos++;
        }
        return negative ? value : Math.negateExact(value);
    }

    /**
     * db.c number(): optional leading whitespace and sign, then only digits.
     * Like the original, "" and "-" count as numbers; callers check for "" first.
     */
    static boolean isNumber(String text) {
        int pos = skipWhitespace(text, 0);
        if (pos < text.length() && (text.charAt(pos) == '+' || text.charAt(pos) == '-')) {
            pos++;
        }
        for (; pos < text.length(); pos++) {
            if (!isDigit(text.charAt(pos))) {
                return false;
            }
        }
        return true;
    }

    /** msgparse.c truestr(): false for "", whitespace, or a number equal to 0. */
    static boolean isTrue(String text) {
        String body = stripLeading(text);
        return !body.isEmpty() && !(isNumber(body) && atoi(body) == 0);
    }

    /** msg_compare: numeric if both are numbers, otherwise case-insensitive text. */
    static int compare(String first, String second) {
        if (!first.isEmpty() && !second.isEmpty() && isNumber(first) && isNumber(second)) {
            return Integer.compare(atoi(first), atoi(second));
        }
        return Integer.signum(lower(first).compareTo(lower(second)));
    }

    /** Legacy list sorting compares digit runs numerically with its historical zero rules. */
    static int alphanumericCompare(String first, String second) {
        int pos = 0;
        int common = Math.min(first.length(), second.length());
        while (pos < common && Character.toLowerCase(first.charAt(pos)) == Character.toLowerCase(second.charAt(pos))) {
            pos++;
        }
        if (pos == first.length() || pos == second.length()) return Integer.compare(first.length(), second.length());
        char a = first.charAt(pos);
        char b = second.charAt(pos);
        if (!isDigit(a) || !isDigit(b)) return Character.toLowerCase(a) - Character.toLowerCase(b);
        int start = pos;
        while (start > 0 && isDigit(first.charAt(start - 1))) start--;
        int endA = pos;
        int endB = pos;
        while (endA < first.length() && isDigit(first.charAt(endA))) endA++;
        while (endB < second.length() && isDigit(second.charAt(endB))) endB++;
        int lenA = endA - start;
        int lenB = endB - start;
        if (lenA > 8 || lenB > 8) {
            return lenA == lenB ? a - b : Integer.compare(lenA, lenB);
        }
        int numberA = Integer.parseInt(first.substring(start, endA));
        int numberB = Integer.parseInt(second.substring(start, endB));
        return numberA != 0 && numberB != 0 && numberA != numberB ? Integer.compare(numberA, numberB) : a - b;
    }

    static String lower(String text) {
        return text.toLowerCase(Locale.ROOT);
    }

    static String upper(String text) {
        return text.toUpperCase(Locale.ROOT);
    }

    static String stripLeading(String text) {
        return text.substring(skipWhitespace(text, 0));
    }

    /** Strips one particular character from both ends, as the parser strips spaces. */
    static String strip(String text, char unwanted) {
        int start = 0;
        int end = text.length();
        while (start < end && text.charAt(start) == unwanted) {
            start++;
        }
        while (end > start && text.charAt(end - 1) == unwanted) {
            end--;
        }
        return text.substring(start, end);
    }

    static String stripTrailing(String text, char unwanted) {
        int end = text.length();
        while (end > 0 && text.charAt(end - 1) == unwanted) {
            end--;
        }
        return text.substring(0, end);
    }

    private static int skipWhitespace(String text, int pos) {
        while (pos < text.length() && Character.isWhitespace(text.charAt(pos))) {
            pos++;
        }
        return pos;
    }

    private static boolean isDigit(char ch) {
        return ch >= '0' && ch <= '9';
    }
}
