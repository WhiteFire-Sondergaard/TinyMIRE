package org.tinymire;

import java.io.Console;
import java.io.IOException;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.Arrays;
import java.util.Set;

public final class PasswordTool {
    private static final String USAGE = """
            Usage: PasswordTool [--database database.properties] user create|enable|disable|set-password|clear-password <login>
                   PasswordTool [--database database.properties] persona create <name> <owner-login>
                   PasswordTool [--database database.properties] persona enable|disable|set-password|clear-password <name>
                   PasswordTool <user-login> [database.properties] (existing password-reset syntax)
            """;

    record Command(String type, String action, String name, String owner, Path database) {
        boolean needsPassword() {
            return action.equals("set-password");
        }
    }

    private PasswordTool() { }

    static Command parse(String[] args) {
        int offset = 0;
        Path database = Path.of("database.properties");
        if (args.length > 0 && args[0].equals("--database")) {
            if (args.length < 3) throw new IllegalArgumentException(USAGE);
            database = Path.of(args[1]);
            offset = 2;
        }
        int count = args.length - offset;
        if (offset == 0 && count >= 1 && count <= 2 && !args[0].startsWith("--")) {
            return new Command("user", "set-password", required(args[0]), null,
                    count == 2 ? Path.of(args[1]) : database);
        }
        if (count < 3) throw new IllegalArgumentException(USAGE);
        String type = args[offset];
        String action = args[offset + 1];
        if (!Set.of("user", "persona").contains(type)
                || !Set.of("create", "enable", "disable", "set-password", "clear-password").contains(action)) {
            throw new IllegalArgumentException(USAGE);
        }
        boolean personaCreate = type.equals("persona") && action.equals("create");
        if (count != (personaCreate ? 4 : 3)) throw new IllegalArgumentException(USAGE);
        return new Command(type, action, required(args[offset + 2]),
                personaCreate ? required(args[offset + 3]) : null, database);
    }

    private static String required(String value) {
        if (value.isBlank()) throw new IllegalArgumentException("Names must not be empty.");
        return value;
    }

    public static void main(String[] args) {
        char[] password = null;
        char[] confirmation = null;
        byte[] bytes = null;
        boolean failed = false;
        try {
            Command command = parse(args);
            String hash = null;
            if (command.needsPassword()) {
                Console console = System.console();
                if (console == null) throw new IllegalArgumentException("A terminal is required to read passwords securely.");
                password = console.readPassword("New password: ");
                confirmation = console.readPassword("Confirm password: ");
                if (password == null || confirmation == null || !Arrays.equals(password, confirmation)) {
                    throw new IllegalArgumentException("Passwords do not match or input was cancelled.");
                }
                if (password.length == 0 || password.length > 72) {
                    throw new IllegalArgumentException("Password must contain 1 to 72 printable ASCII characters without spaces.");
                }
                bytes = new byte[password.length];
                for (int i = 0; i < password.length; i++) {
                    if (password[i] < 33 || password[i] > 126) {
                        throw new IllegalArgumentException("Password must contain printable ASCII characters without spaces.");
                    }
                    bytes[i] = (byte) password[i];
                }
                hash = PasswordHashes.bcrypt(bytes);
            }
            Database database = new Database(DatabaseConfig.load(command.database()));
            try (Connection connection = database.connect()) {
                connection.setAutoCommit(false);
                try {
                    execute(connection, command, hash);
                    connection.commit();
                } catch (SQLException | RuntimeException e) {
                    try {
                        connection.rollback();
                    } catch (SQLException rollbackError) {
                        e.addSuppressed(rollbackError);
                    }
                    throw e;
                }
            }
            System.out.println("Operation completed.");
        } catch (IOException | SQLException | IllegalArgumentException e) {
            System.err.println("Unable to manage account: " + e.getMessage());
            failed = true;
        } finally {
            if (password != null) Arrays.fill(password, '\0');
            if (confirmation != null) Arrays.fill(confirmation, '\0');
            if (bytes != null) Arrays.fill(bytes, (byte) 0);
        }
        if (failed) System.exit(1);
    }

    static void execute(Connection connection, Command command, String hash) throws SQLException {
        if (connection.getAutoCommit()) throw new IllegalArgumentException("An explicit transaction is required.");
        if (command.needsPassword() && hash == null) throw new IllegalArgumentException("Password hash is required.");
        if (command.action().equals("create")) {
            create(connection, command);
            return;
        }
        boolean user = command.type().equals("user");
        String column = switch (command.action()) {
            case "enable", "disable" -> "is_active";
            case "set-password", "clear-password" -> user ? "password_hash" : "legacy_password_hash";
            default -> throw new IllegalArgumentException("Unknown action.");
        };
        String sql = user
                ? "UPDATE users SET " + column + "=? WHERE lower(login_name::text)=lower(?)"
                : "UPDATE personas SET " + column + "=? FROM objects o WHERE o.id=personas.object_id AND lower(o.name)=lower(?)";
        try (PreparedStatement update = connection.prepareStatement(sql)) {
            switch (command.action()) {
                case "enable" -> update.setBoolean(1, true);
                case "disable" -> update.setBoolean(1, false);
                case "set-password" -> update.setString(1, hash);
                case "clear-password" -> update.setString(1, user ? PasswordHashes.LOCKED : null);
                default -> throw new IllegalArgumentException("Unknown action.");
            }
            update.setString(2, command.name());
            if (update.executeUpdate() != 1) throw new IllegalArgumentException(command.type() + " not found.");
        }
    }

    private static void create(Connection connection, Command command) throws SQLException {
        String sql = command.type().equals("user") ? """
                WITH created AS (
                    INSERT INTO objects (object_type, name) VALUES ('USER', ?) RETURNING id
                )
                INSERT INTO users (object_id, login_name, password_hash)
                SELECT id, ?, ? FROM created
                """ : """
                WITH created AS (
                    INSERT INTO objects (object_type, name, owner_id, location_id)
                    SELECT 'PERSONA', ?, u.object_id, w.player_start_id
                    FROM users u CROSS JOIN world_settings w
                    WHERE lower(u.login_name::text)=lower(?) AND w.singleton
                    RETURNING id, location_id
                )
                INSERT INTO personas (object_id, home_id) SELECT id, location_id FROM created
                """;
        try (PreparedStatement insert = connection.prepareStatement(sql)) {
            insert.setString(1, command.name());
            insert.setString(2, command.type().equals("user") ? command.name() : command.owner());
            if (command.type().equals("user")) insert.setString(3, PasswordHashes.LOCKED);
            if (insert.executeUpdate() != 1) {
                throw new IllegalArgumentException("Owner user not found or world settings are missing.");
            }
        }
    }
}
