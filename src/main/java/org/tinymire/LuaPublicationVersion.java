package org.tinymire;

import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

final class LuaPublicationVersion {
    private static final int MAX_LINES = 30;
    private static final Pattern COMMENT = Pattern.compile("^ *--+@version(?: +(.+?))? *$");
    private static final Pattern ASSIGNMENT = Pattern.compile("^ *(?:local +)?_VERSION *=(?!=).*");
    private static final Pattern LITERAL = Pattern.compile(
            "^ *(?:local +)?_VERSION *= *(?:\"([^\"\\\\]*)\"|'([^'\\\\]*)') *[,;]? *(?:--.*)?$");

    private LuaPublicationVersion() { }

    static String find(String source) {
        String version = "";
        String longEnd = null;
        char quote = 0;
        boolean skipWhitespace = false;
        List<String> lines = ScriptText.lines(source);
        for (int lineNumber = 0; lineNumber < Math.min(MAX_LINES, lines.size()); lineNumber++) {
            String line = lines.get(lineNumber);
            if (longEnd == null && quote == 0) {
                Matcher comment = COMMENT.matcher(line);
                Matcher literal = LITERAL.matcher(line);
                String found = null;
                if (comment.matches()) {
                    found = comment.group(1);
                    if (found == null || found.isBlank()) {
                        throw new IllegalArgumentException("Lua @version must have a version label.");
                    }
                } else if (literal.matches()) {
                    found = literal.group(1) != null ? literal.group(1) : literal.group(2);
                    if (found.isEmpty()) {
                        throw new IllegalArgumentException("Lua _VERSION must have a version label.");
                    }
                } else if (ASSIGNMENT.matcher(line).matches()) {
                    throw new IllegalArgumentException("Lua _VERSION must be a plain quoted version label.");
                }
                if (found != null) {
                    if (!version.isEmpty() && !version.equals(found)) {
                        throw new IllegalArgumentException("Lua version declarations do not match.");
                    }
                    version = found;
                }
            }

            for (int i = 0; i < line.length();) {
                if (longEnd != null) {
                    int end = line.indexOf(longEnd, i);
                    if (end < 0) break;
                    i = end + longEnd.length();
                    longEnd = null;
                } else if (quote != 0) {
                    char c = line.charAt(i++);
                    if (skipWhitespace && c == ' ') continue;
                    skipWhitespace = false;
                    if (c == '\\' && i < line.length()) {
                        skipWhitespace = line.charAt(i++) == 'z';
                    } else if (c == quote) {
                        quote = 0;
                    }
                } else if (line.startsWith("--", i)) {
                    int length = longOpenLength(line, i + 2);
                    if (length == 0) break;
                    longEnd = "]" + "=".repeat(length - 2) + "]";
                    i += 2 + length;
                } else {
                    char c = line.charAt(i);
                    int length = longOpenLength(line, i);
                    if (length != 0) {
                        longEnd = "]" + "=".repeat(length - 2) + "]";
                        i += length;
                    } else {
                        if (c == '"' || c == '\'') quote = c;
                        i++;
                    }
                }
            }
        }
        return version;
    }

    private static int longOpenLength(String line, int start) {
        if (start >= line.length() || line.charAt(start) != '[') return 0;
        int end = start + 1;
        while (end < line.length() && line.charAt(end) == '=') end++;
        return end < line.length() && line.charAt(end) == '[' ? end - start + 1 : 0;
    }
}
