package org.tinymire;

import java.util.List;
import java.util.Locale;

record PropertyCommand(String target, String path, Operation operation, Type type, String value) {
    enum Operation { SET, DELETE, DELETE_VALUE, CLEAR }
    enum Type { STRING, INTEGER, FLOAT, BOOLEAN, REFERENCE, ARRAY, DICTIONARY }

    static PropertyCommand parseMessage(String argument, String path) {
        int equals = argument.indexOf('=');
        if (equals < 0) {
            throw new IllegalArgumentException("Specify an object and '='.");
        }
        return parse(argument.substring(0, equals + 1) + path + ":" + argument.substring(equals + 1), false);
    }

    static PropertyCommand parse(String argument, boolean typed) {
        int equals = argument.indexOf('=');
        if (equals < 0 || argument.substring(0, equals).trim().isEmpty()) {
            throw new IllegalArgumentException("Specify an object and '='.");
        }
        String target = argument.substring(0, equals).trim();
        String body = argument.substring(equals + 1).stripLeading();
        int separator = body.indexOf(':');
        if (separator < 0) {
            throw new IllegalArgumentException(typed
                    ? "Use @propset <object>=<type>:<property>:<value>."
                    : "Use @set <object>=<property>:<value>.");
        }
        if (!typed) {
            String name = body.substring(0, separator).trim();
            String value = body.substring(separator + 1);
            if (name.isEmpty()) {
                if (!value.trim().equalsIgnoreCase("clear")) {
                    throw new IllegalArgumentException("Use @set <object>=:clear to clear all properties.");
                }
                return new PropertyCommand(target, "", Operation.CLEAR, null, "");
            }
            String path = path(name);
            if (value.isEmpty()) {
                return new PropertyCommand(target, path, Operation.DELETE, null, "");
            }
            if (value.matches("\\^[+-]?[0-9]+")) {
                return new PropertyCommand(target, path, Operation.SET, Type.INTEGER, value.substring(1));
            }
            return new PropertyCommand(target, path, Operation.SET, Type.STRING, value);
        }

        String typeName = body.substring(0, separator).trim().toLowerCase(Locale.ROOT);
        String remainder = body.substring(separator + 1);
        int valueSeparator = remainder.indexOf(':');
        String name = (valueSeparator < 0 ? remainder : remainder.substring(0, valueSeparator)).trim();
        String value = valueSeparator < 0 ? "" : remainder.substring(valueSeparator + 1);
        String path = path(name);
        if (!typeName.isEmpty() && "erase".startsWith(typeName)) {
            if (!value.isEmpty()) {
                throw new IllegalArgumentException("Do not provide a value when erasing a property.");
            }
            return new PropertyCommand(target, path, Operation.DELETE, null, "");
        }
        if (!typeName.isEmpty() && "clear".startsWith(typeName)) {
            if (!value.isEmpty()) {
                throw new IllegalArgumentException("Do not provide a value when clearing a property value.");
            }
            return new PropertyCommand(target, path, Operation.DELETE_VALUE, null, "");
        }
        if (!typeName.isEmpty() && "lock".startsWith(typeName)) {
            throw new IllegalArgumentException("Lock properties are not implemented.");
        }
        if (valueSeparator < 0) {
            throw new IllegalArgumentException("Specify a value after the property name.");
        }
        Type type = parseType(typeName);
        return new PropertyCommand(target, path, Operation.SET, type, value);
    }

    private static Type parseType(String name) {
        if (name.isEmpty()) {
            return Type.STRING;
        }
        if (name.equals("d") || name.equals("ref") || "dbref".startsWith(name)
                || "reference".startsWith(name)) {
            return Type.REFERENCE;
        }
        for (Type type : List.of(Type.STRING, Type.INTEGER, Type.FLOAT,
                Type.BOOLEAN, Type.ARRAY, Type.DICTIONARY)) {
            if (type.name().toLowerCase(Locale.ROOT).startsWith(name)) {
                return type;
            }
        }
        throw new IllegalArgumentException("Unknown property type.");
    }

    static String path(String name) {
        if (name.indexOf(':') >= 0) {
            throw new IllegalArgumentException("Property names cannot contain ':'.");
        }
        String normalized = name.replaceAll("/+", "/");
        if (!normalized.startsWith("/")) {
            normalized = "/" + normalized;
        }
        if (normalized.endsWith("/")) {
            normalized = normalized.substring(0, normalized.length() - 1);
        }
        if (normalized.isEmpty()) {
            throw new IllegalArgumentException("Specify a property name.");
        }
        return normalized;
    }
}
