package org.tinymire;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Predicate;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

final class PropertyTree {
    record Value(String type, String text) { }
    record Entry(String path, Value value, boolean directory) { }
    static final class LimitException extends IllegalArgumentException {
        LimitException() { super("Property query limit exceeded"); }
    }

    static Predicate<String> wildcardMatcher(String pattern, long workLimit) {
        Pattern expression = compileSegment(pattern);
        MatchBudget budget = new MatchBudget(workLimit);
        return text -> expression.matcher(new BudgetSequence(text, budget)).matches();
    }

    private static final class Node {
        final String name;
        final Map<String, Node> children = new TreeMap<>();
        Value value;

        Node(String name) {
            this.name = name;
        }
    }

    private final Node root = new Node("");

    void add(String path, Value value) throws SQLException {
        add(path, path.toLowerCase(Locale.ROOT), value);
    }

    void add(String path, String canonicalPath, Value value) throws SQLException {
        String normalized = path.replaceFirst("^/+", "");
        if (normalized.isEmpty()) {
            throw new SQLException("Property path has no name: " + path);
        }
        String[] parts = normalized.split("/+");
        String[] keys = canonicalPath.replaceFirst("^/+", "").split("/+");
        if (parts.length != keys.length) {
            throw new SQLException("Invalid canonical property path: " + path);
        }
        Node current = root;
        for (int i = 0; i < parts.length; i++) {
            String name = parts[i];
            current = current.children.computeIfAbsent(keys[i], ignored -> new Node(name));
        }
        if (current.value != null) {
            throw new SQLException("Duplicate property path: " + path);
        }
        current.value = value;
    }

    List<Entry> match(String pattern) {
        return matchCanonical(pattern.toLowerCase(Locale.ROOT));
    }

    List<Entry> matchCanonical(String pattern) {
        return matchCanonical(pattern, null, Integer.MAX_VALUE);
    }

    List<Entry> matchCanonical(String pattern, long workLimit, int resultLimit) {
        return matchCanonical(pattern, new MatchBudget(workLimit), resultLimit);
    }

    private List<Entry> matchCanonical(String pattern, MatchBudget budget, int resultLimit) {
        String expression = pattern;
        if (expression.endsWith("/")) {
            expression += "*";
        }
        String[] parts = expression.replaceFirst("^/+", "").split("/+", -1);
        if (parts.length == 0 || parts[0].isEmpty()) {
            throw new IllegalArgumentException("Empty property pattern");
        }
        Pattern[] segments = new Pattern[parts.length];
        for (int i = 0; i < parts.length; i++) {
            segments[i] = compileSegment(parts[i]);
        }
        List<Entry> entries = new ArrayList<>();
        collect(root, "", parts, segments, 0, entries, budget, resultLimit);
        return entries;
    }

    List<Entry> listCanonical(String directory, String pattern, long workLimit, int resultLimit) {
        if (pattern.indexOf('/') >= 0) {
            throw new IllegalArgumentException("Directory pattern must match one component");
        }
        Pattern segment = compileSegment(pattern);
        MatchBudget budget = new MatchBudget(workLimit);
        Node current = root;
        StringBuilder prefix = new StringBuilder();
        for (String part : directory.replaceFirst("^/+", "").split("/+")) {
            if (part.isEmpty()) continue;
            budget.step();
            current = current.children.get(part);
            if (current == null) return List.of();
            prefix.append('/').append(current.name);
        }
        List<Entry> entries = new ArrayList<>();
        for (Map.Entry<String, Node> child : current.children.entrySet()) {
            budget.step();
            if (segment.matcher(new BudgetSequence(child.getKey(), budget)).matches()) {
                if (entries.size() >= resultLimit) throw new LimitException();
                Node node = child.getValue();
                entries.add(new Entry(prefix + "/" + node.name, node.value, !node.children.isEmpty()));
            }
        }
        return entries;
    }

    private void collect(Node parent, String path, String[] parts, Pattern[] segments,
            int index, List<Entry> entries, MatchBudget budget, int resultLimit) {
        boolean recursive = index == parts.length - 1 && parts[index].equals("**");
        for (Map.Entry<String, Node> child : parent.children.entrySet()) {
            Node node = child.getValue();
            if (budget != null) budget.step();
            CharSequence name = budget == null ? child.getKey() : new BudgetSequence(child.getKey(), budget);
            if (!segments[index].matcher(name).matches()) {
                continue;
            }
            String childPath = path + "/" + node.name;
            if (index == parts.length - 1) {
                if (entries.size() >= resultLimit) throw new LimitException();
                entries.add(new Entry(childPath, node.value, !node.children.isEmpty()));
                if (recursive) {
                    collect(node, childPath, parts, segments, index, entries, budget, resultLimit);
                }
            } else {
                collect(node, childPath, parts, segments, index + 1, entries, budget, resultLimit);
            }
        }
    }

    private static final class MatchBudget {
        private long remaining;

        MatchBudget(long remaining) { this.remaining = remaining; }

        void step() {
            if (remaining-- <= 0) throw new LimitException();
        }
    }

    private record BudgetSequence(String text, int start, int end, MatchBudget budget) implements CharSequence {
        BudgetSequence(String text, MatchBudget budget) { this(text, 0, text.length(), budget); }
        @Override public int length() { budget.step(); return end - start; }
        @Override public char charAt(int index) {
            budget.step();
            if (index < 0 || index >= end - start) throw new IndexOutOfBoundsException(index);
            return text.charAt(start + index);
        }
        @Override public CharSequence subSequence(int from, int to) {
            budget.step();
            if (from < 0 || to < from || to > end - start) throw new IndexOutOfBoundsException();
            return new BudgetSequence(text, start + from, start + to, budget);
        }
        @Override public String toString() { return text.substring(start, end); }
    }

    private static Pattern compileSegment(String source) {
        if (source.isEmpty()) {
            throw new IllegalArgumentException("Empty property pattern component");
        }
        try {
            return Pattern.compile(regex(source), Pattern.DOTALL);
        } catch (PatternSyntaxException e) {
            throw new IllegalArgumentException("Invalid property wildcard", e);
        }
    }

    private static String regex(String source) {
        StringBuilder result = new StringBuilder();
        for (int i = 0; i < source.length(); i++) {
            char current = source.charAt(i);
            switch (current) {
                case '*' -> {
                    result.append(".*");
                    while (i + 1 < source.length() && source.charAt(i + 1) == '*') {
                        i++;
                    }
                }
                case '?' -> result.append(".");
                case '\\' -> {
                    if (++i == source.length()) {
                        throw new IllegalArgumentException("Trailing wildcard escape");
                    }
                    result.append(Pattern.quote(String.valueOf(source.charAt(i))));
                }
                case '[' -> {
                    int end = closing(source, i + 1, ']');
                    result.append(characterClass(source.substring(i + 1, end)));
                    i = end;
                }
                case '{' -> {
                    int end = closing(source, i + 1, '}');
                    result.append(wordChoices(source.substring(i + 1, end)));
                    i = end;
                }
                default -> result.append(Pattern.quote(String.valueOf(current)));
            }
        }
        return result.toString();
    }

    private static int closing(String source, int start, char delimiter) {
        for (int i = start; i < source.length(); i++) {
            if (source.charAt(i) == '\\') {
                i++;
            } else if (source.charAt(i) == delimiter) {
                return i;
            }
        }
        throw new IllegalArgumentException("Unclosed property wildcard");
    }

    private static String characterClass(String source) {
        if (source.isEmpty() || source.equals("^")) {
            throw new IllegalArgumentException("Empty character class");
        }
        StringBuilder result = new StringBuilder("[");
        int start = 0;
        if (source.charAt(0) == '^') {
            result.append('^');
            start = 1;
        }
        for (int i = start; i < source.length(); i++) {
            char current = source.charAt(i);
            boolean escaped = current == '\\';
            if (escaped) {
                if (++i == source.length()) {
                    throw new IllegalArgumentException("Trailing character class escape");
                }
                current = source.charAt(i);
            }
            if (current == '-' && !escaped && i > start && i + 1 < source.length()) {
                result.append('-');
            } else {
                result.append("\\x{").append(Integer.toHexString(current)).append('}');
            }
        }
        return result.append(']').toString();
    }

    private static String wordChoices(String source) {
        boolean negated = source.startsWith("^");
        String choices = negated ? source.substring(1) : source;
        if (choices.isEmpty()) {
            throw new IllegalArgumentException("Empty word alternatives");
        }
        List<String> alternatives = new ArrayList<>();
        int start = 0;
        for (int i = 0; i <= choices.length(); i++) {
            if (i < choices.length() && choices.charAt(i) == '\\') {
                if (i + 1 == choices.length()) {
                    throw new IllegalArgumentException("Trailing wildcard escape");
                }
                i++;
            } else if (i == choices.length() || choices.charAt(i) == '|') {
                alternatives.add(regex(choices.substring(start, i)));
                start = i + 1;
            }
        }
        String union = "(?:" + String.join("|", alternatives) + ")";
        return "(?<![^ ])" + (negated ? "(?!" + union + "(?= |$))[^ ]*" : union) + "(?= |$)";
    }
}
