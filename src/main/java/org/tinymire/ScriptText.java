package org.tinymire;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

final class ScriptText {
    static final int MAX_BYTES = 1024 * 1024;
    private static final int MAX_LINE = 4096;
    private static final int PAGE_LINES = 100;

    private ScriptText() { }

    static void validate(String source) {
        if (source.length() > MAX_BYTES) {
            throw new IllegalArgumentException("Script source exceeds 1 MiB.");
        }
        int length = 0;
        for (int i = 0; i < source.length(); i++) {
            char c = source.charAt(i);
            if (c == '\n') {
                length = 0;
            } else if (c < 32 || c > 126) {
                throw new IllegalArgumentException("Script source contains unsupported characters.");
            } else if (++length > MAX_LINE) {
                throw new IllegalArgumentException("Script source contains a line longer than 4096 characters.");
            }
        }
    }

    static List<String> lines(String source) {
        if (source.isEmpty()) {
            return new ArrayList<>();
        }
        List<String> lines = new ArrayList<>(Arrays.asList(source.split("\n", -1)));
        if (source.endsWith("\n")) {
            lines.removeLast();
        }
        return lines;
    }

    static List<String> display(String source, String range, boolean numbered) {
        validate(source);
        return displayLines(lines(source), range, numbered);
    }

    static List<String> displayLines(List<String> lines, String range, boolean numbered) {
        int first = 1;
        int last;
        String[] parts = range.isBlank() ? new String[0] : range.trim().split("\\s+");
        if (parts.length > 2) {
            throw new IllegalArgumentException("Use a start and optional end line.");
        }
        if (parts.length > 0) {
            first = lineNumber(parts[0], lines.size());
        }
        last = parts.length == 2 ? lineNumber(parts[1], lines.size())
                : parts.length == 1 ? first : Math.min(lines.size(), PAGE_LINES);
        if (lines.isEmpty() && parts.length == 0) {
            return List.of("No lines.");
        }
        if (first < 1 || first > lines.size() || last < first || last > lines.size()) {
            throw new IllegalArgumentException("Invalid line range.");
        }
        if (last - first + 1 > PAGE_LINES) {
            throw new IllegalArgumentException("List at most 100 lines at a time.");
        }
        List<String> result = new ArrayList<>();
        for (int i = first; i <= last; i++) {
            result.add(numbered ? i + ": " + lines.get(i - 1) : lines.get(i - 1));
        }
        result.add("Listed lines " + first + "-" + last + " of " + lines.size() + ".");
        return result;
    }

    static int lineNumber(String text, int last) {
        if (text.equals("$")) {
            return last;
        }
        if (text.equals("^")) {
            return 1;
        }
        try {
            return Integer.parseInt(text);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("Invalid line number: " + text);
        }
    }
}
