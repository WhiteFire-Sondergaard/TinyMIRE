package org.tinymire;

import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

final class CommandMatcher {
    record Command(String name, boolean fullNameRequired, List<String> aliases, boolean overridable) {
        Command {
            aliases = List.copyOf(aliases);
        }

        Command(String name, boolean fullNameRequired, List<String> aliases) {
            this(name, fullNameRequired, aliases, false);
        }
    }

    enum Status { MATCH, UNKNOWN, AMBIGUOUS, FULL_NAME_REQUIRED }
    record Result(Status status, String command) { }

    private final List<Command> commands;

    CommandMatcher(List<Command> commands) {
        this.commands = List.copyOf(commands);
        Set<String> names = new HashSet<>();
        for (Command command : commands) {
            validateName(command.name(), names);
            for (String alias : command.aliases()) {
                validateName(alias, names);
            }
        }
    }

    private static void validateName(String name, Set<String> names) {
        if (name.isEmpty() || !name.equals(name.toLowerCase(Locale.ROOT)) || !names.add(name)) {
            throw new IllegalArgumentException("Invalid or duplicate command name: " + name);
        }
    }

    Result match(String input) {
        String verb = input.toLowerCase(Locale.ROOT);
        if (verb.isEmpty()) {
            return new Result(Status.UNKNOWN, null);
        }
        for (Command command : commands) {
            if (command.name().equals(verb)) {
                return new Result(Status.MATCH, command.name());
            }
            if (command.aliases().contains(verb)) {
                return command.fullNameRequired()
                        ? new Result(Status.FULL_NAME_REQUIRED, command.name())
                        : new Result(Status.MATCH, command.name());
            }
        }
        Command match = null;
        for (Command command : commands) {
            if (command.name().startsWith(verb)
                    || command.aliases().stream().anyMatch(alias -> alias.startsWith(verb))) {
                if (match != null) {
                    return new Result(Status.AMBIGUOUS, null);
                }
                match = command;
            }
        }
        if (match == null) {
            return new Result(Status.UNKNOWN, null);
        }
        if (match.fullNameRequired()) {
            return new Result(Status.FULL_NAME_REQUIRED, match.name());
        }
        return new Result(Status.MATCH, match.name());
    }

    boolean overridable(String commandName) {
        return commands.stream().anyMatch(command -> command.name().equals(commandName) && command.overridable());
    }

    boolean hasProtectedCandidate(String input) {
        String verb = input.toLowerCase(Locale.ROOT);
        if (verb.isEmpty()) {
            return false;
        }
        for (Command command : commands) {
            if (command.name().equals(verb) || command.aliases().contains(verb)) {
                return !command.overridable();
            }
        }
        return commands.stream().anyMatch(command -> !command.overridable()
                && (command.name().startsWith(verb)
                        || command.aliases().stream().anyMatch(alias -> alias.startsWith(verb))));
    }

    boolean hasCandidate(String input) {
        String verb = input.toLowerCase(Locale.ROOT);
        if (verb.isEmpty()) {
            return false;
        }
        return commands.stream().anyMatch(command -> command.name().startsWith(verb)
                || command.aliases().stream().anyMatch(alias -> alias.startsWith(verb)));
    }
}
