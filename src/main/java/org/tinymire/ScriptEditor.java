package org.tinymire;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

final class ScriptEditor {
    enum Action { CONTINUE, SAVE, END, ABORT }
    record Result(Action action, List<String> lines) { }

    final UUID script;
    final String name;
    final World.ScriptLanguage language;
    private final List<String> lines;
    private boolean finalNewline;
    private int length;
    private int cursor;

    ScriptEditor(World.ScriptDraft draft) {
        ScriptText.validate(draft.source());
        script = draft.id();
        name = draft.name();
        language = draft.language();
        lines = ScriptText.lines(draft.source());
        finalNewline = draft.source().endsWith("\n");
        length = draft.source().length();
        cursor = lines.size();
    }

    String source() {
        if (lines.isEmpty()) {
            return "";
        }
        return String.join("\n", lines) + (finalNewline ? "\n" : "");
    }

    Result input(String text) {
        if (text.startsWith("..")) {
            return insert(text.substring(1));
        }
        if (!text.startsWith(".")) {
            return insert(text);
        }
        int separator = text.indexOf(' ');
        String command = (separator < 0 ? text : text.substring(0, separator)).toLowerCase(java.util.Locale.ROOT);
        String argument = separator < 0 ? "" : text.substring(separator + 1).trim();
        return switch (command) {
            case ".h", ".help" -> new Result(Action.CONTINUE, List.of(
                    "Editor: .i [line], .p [start [end]], .l [start [end]], .del [start [end]],",
                    ".save, .end, .abort. Enter .. for a literal leading dot; $ is the end."));
            case ".save" -> noArgument(argument, Action.SAVE);
            case ".end" -> noArgument(argument, Action.END);
            case ".abort" -> noArgument(argument, Action.ABORT);
            case ".i" -> {
                int position = argument.isEmpty() ? cursor + 1 : position(argument, true);
                if (position < 1 || position > lines.size() + 1) {
                    throw new IllegalArgumentException("Invalid insertion line.");
                }
                cursor = position - 1;
                yield new Result(Action.CONTINUE, List.of("Insert at line " + position + "."));
            }
            case ".p", ".l" -> new Result(Action.CONTINUE,
                    ScriptText.displayLines(lines, expandCurrent(argument), command.equals(".p")));
            case ".del" -> delete(argument);
            default -> throw new IllegalArgumentException("Unknown editor command; use .h for help.");
        };
    }

    private Result insert(String text) {
        int added = text.length() + 1;
        if (!lines.isEmpty() && cursor == lines.size() && !finalNewline) {
            added++;
        }
        if (length + added > ScriptText.MAX_BYTES) {
            throw new IllegalArgumentException("Script source would exceed 1 MiB.");
        }
        if (lines.isEmpty() || (cursor == lines.size() && !finalNewline)) {
            finalNewline = true;
        }
        lines.add(cursor++, text);
        length += added;
        return new Result(Action.CONTINUE, List.of());
    }

    private Result delete(String argument) {
        if (lines.isEmpty()) {
            throw new IllegalArgumentException("There are no lines to delete.");
        }
        String[] parts = argument.isEmpty() ? new String[0] : argument.split("\\s+");
        if (parts.length > 2) {
            throw new IllegalArgumentException("Use .del [start [end]].");
        }
        int first = parts.length == 0 ? Math.min(cursor + 1, lines.size()) : position(parts[0], false);
        int last = parts.length < 2 ? first : position(parts[1], false);
        if (first < 1 || last < first || last > lines.size()) {
            throw new IllegalArgumentException("Invalid line range.");
        }
        lines.subList(first - 1, last).clear();
        cursor = Math.min(first - 1, lines.size());
        if (lines.isEmpty()) {
            finalNewline = false;
        }
        length = source().length();
        return new Result(Action.CONTINUE, List.of("Deleted lines " + first + "-" + last + "."));
    }

    private String expandCurrent(String range) {
        if (range.isBlank()) {
            return "";
        }
        List<String> result = new ArrayList<>();
        for (String part : range.split("\\s+")) {
            result.add(part.equals(".") ? Integer.toString(Math.min(cursor + 1, lines.size())) : part);
        }
        return String.join(" ", result);
    }

    private int position(String text, boolean insertion) {
        if (text.equals(".")) {
            return cursor + 1;
        }
        if (text.equals("$") && insertion) {
            return lines.size() + 1;
        }
        return ScriptText.lineNumber(text, lines.size());
    }

    private static Result noArgument(String argument, Action action) {
        if (!argument.isEmpty()) {
            throw new IllegalArgumentException("That editor command takes no arguments.");
        }
        return new Result(action, List.of());
    }
}
