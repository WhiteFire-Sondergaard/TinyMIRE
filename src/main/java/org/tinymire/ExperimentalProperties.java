package org.tinymire;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.UUID;

final class ExperimentalProperties {
    private ExperimentalProperties() { }

    static String apply(Connection connection, UUID actor, PropertyCommand command,
            WorldAuthorization authorization) throws SQLException {
        ExperimentalExamine.Target target = ExperimentalExamine.resolve(connection, actor, command.target());
        if (target.error() != null) {
            return target.error();
        }
        return applyToTarget(connection, actor, target.id(), command, authorization);
    }

    static String applyToTarget(Connection connection, UUID actor, UUID target, PropertyCommand command,
            WorldAuthorization authorization) throws SQLException {
        String action = switch (command.operation()) {
            case SET -> "set_property";
            case DELETE -> "delete_property_tree";
            case DELETE_VALUE -> "delete_property_value";
            case CLEAR -> "clear_properties";
        };
        try (PreparedStatement lock = connection.prepareStatement("SELECT id FROM objects WHERE id=? FOR UPDATE")) {
            lock.setObject(1, target);
            try (ResultSet rows = lock.executeQuery()) {
                if (!rows.next()) {
                    return "I don't see that here.";
                }
            }
            if (!authorization.allowsProperty(connection, actor, target, command.path(), action)) {
                return "Permission denied.";
            }
            if (command.operation() == PropertyCommand.Operation.DELETE
                    || command.operation() == PropertyCommand.Operation.CLEAR) {
                String condition = command.operation() == PropertyCommand.Operation.CLEAR ? ""
                        : " AND (lower(prop_path)=lower(?) OR starts_with(lower(prop_path), lower(?) || '/'))";
                try (PreparedStatement query = connection.prepareStatement(
                        "SELECT prop_path FROM object_properties WHERE object_id=?" + condition)) {
                    query.setObject(1, target);
                    if (command.operation() == PropertyCommand.Operation.DELETE) {
                        query.setString(2, command.path());
                        query.setString(3, command.path());
                    }
                    try (ResultSet rows = query.executeQuery()) {
                        while (rows.next()) {
                            if (!authorization.allowsProperty(connection, actor, target, rows.getString(1), action)) {
                                return "Permission denied.";
                            }
                        }
                    }
                }
            }
        }
        int changed;
        if (command.operation() == PropertyCommand.Operation.SET) {
            changed = set(connection, actor, target, command);
        } else {
            String condition = switch (command.operation()) {
                case DELETE -> " AND (lower(prop_path)=lower(?) OR starts_with(lower(prop_path), lower(?) || '/'))";
                case DELETE_VALUE -> " AND lower(prop_path)=lower(?)";
                case CLEAR -> "";
                case SET -> throw new IllegalStateException("Unexpected set operation");
            };
            try (PreparedStatement delete = connection.prepareStatement(
                    "DELETE FROM object_properties WHERE object_id=?" + condition)) {
                delete.setObject(1, target);
                if (command.operation() != PropertyCommand.Operation.CLEAR) {
                    delete.setString(2, command.path());
                }
                if (command.operation() == PropertyCommand.Operation.DELETE) {
                    delete.setString(3, command.path());
                }
                changed = delete.executeUpdate();
            }
        }
        if (changed > 0) {
            try (PreparedStatement update = connection.prepareStatement(
                    "UPDATE objects SET updated_at=clock_timestamp() WHERE id=?")) {
                update.setObject(1, target);
                update.executeUpdate();
            }
        }
        return switch (command.operation()) {
            case SET -> "Property set.";
            case DELETE -> "Property tree removed.";
            case DELETE_VALUE -> "Property value cleared.";
            case CLEAR -> "All properties removed.";
        };
    }

    private static int set(Connection connection, UUID actor, UUID target, PropertyCommand command)
            throws SQLException {
        String column = switch (command.type()) {
            case STRING -> "prop_text";
            case INTEGER -> "prop_integer";
            case FLOAT -> "prop_float";
            case BOOLEAN -> "prop_boolean";
            case REFERENCE -> "prop_reference_id";
            case ARRAY, DICTIONARY -> "prop_json";
        };
        Object value = value(connection, actor, command);
        String valueExpression = command.type() == PropertyCommand.Type.ARRAY
                || command.type() == PropertyCommand.Type.DICTIONARY ? "CAST(? AS jsonb)" : "?";
        String sql = """
                INSERT INTO object_properties (object_id, prop_path, prop_type, %s)
                VALUES (?, ?, CAST(? AS property_type_enum), %s)
                ON CONFLICT (object_id, (lower(prop_path))) DO UPDATE SET
                    prop_type=EXCLUDED.prop_type, prop_text=EXCLUDED.prop_text,
                    prop_integer=EXCLUDED.prop_integer, prop_float=EXCLUDED.prop_float,
                    prop_boolean=EXCLUDED.prop_boolean, prop_reference_id=EXCLUDED.prop_reference_id,
                    prop_json=EXCLUDED.prop_json, updated_at=clock_timestamp()
                """.formatted(column, valueExpression);
        try (PreparedStatement insert = connection.prepareStatement(sql)) {
            insert.setObject(1, target);
            insert.setString(2, command.path());
            insert.setString(3, command.type().name());
            insert.setObject(4, value);
            return insert.executeUpdate();
        }
    }

    private static Object value(Connection connection, UUID actor, PropertyCommand command) throws SQLException {
        String value = command.value();
        return switch (command.type()) {
            case STRING -> value;
            case INTEGER -> integer(value);
            case FLOAT -> floating(value);
            case BOOLEAN -> bool(value);
            case REFERENCE -> reference(connection, actor, value);
            case ARRAY, DICTIONARY -> json(connection, command.type(), value);
        };
    }

    private static long integer(String value) {
        try {
            return Long.parseLong(value.trim());
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("Expected a 64-bit integer.", e);
        }
    }

    private static double floating(String value) {
        try {
            double number = Double.parseDouble(value.trim());
            if (Double.isFinite(number)) {
                return number;
            }
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("Expected a finite floating-point number.", e);
        }
        throw new IllegalArgumentException("Expected a finite floating-point number.");
    }

    private static boolean bool(String value) {
        if (value.trim().equalsIgnoreCase("true")) {
            return true;
        }
        if (value.trim().equalsIgnoreCase("false")) {
            return false;
        }
        throw new IllegalArgumentException("Expected true or false.");
    }

    private static UUID reference(Connection connection, UUID actor, String value) throws SQLException {
        if (value.trim().isEmpty()) {
            throw new IllegalArgumentException("Specify an object reference.");
        }
        ExperimentalExamine.Target target = ExperimentalExamine.resolve(connection, actor, value.trim());
        if (target.error() != null) {
            throw new IllegalArgumentException("Invalid reference: " + target.error());
        }
        return target.id();
    }

    private static String json(Connection connection, PropertyCommand.Type type, String value) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("SELECT jsonb_typeof(CAST(? AS jsonb))")) {
            statement.setString(1, value);
            try (ResultSet rows = statement.executeQuery()) {
                rows.next();
                String actual = rows.getString(1);
                String expected = type == PropertyCommand.Type.ARRAY ? "array" : "object";
                if (!expected.equals(actual)) {
                    throw new IllegalArgumentException("Expected a JSON " + expected + ".");
                }
            }
        } catch (SQLException e) {
            if ("22P02".equals(e.getSQLState())) {
                throw new IllegalArgumentException("Invalid JSON.", e);
            }
            throw e;
        }
        return value;
    }
}
