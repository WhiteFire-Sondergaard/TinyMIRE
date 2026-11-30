package org.tinymire;

import java.io.Console;
import java.io.IOException;
import java.nio.file.Paths;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.Arrays;

public final class PasswordTool {
    private PasswordTool() { }

    public static void main(String[] args) {
        if (args.length < 1 || args.length > 2) {
            System.err.println("Usage: PasswordTool <user-login> [database.properties]");
            System.exit(1);
        }
        Console console = System.console();
        if (console == null) {
            System.err.println("A terminal is required to read passwords securely.");
            System.exit(1);
        }
        char[] password = null;
        char[] confirmation = null;
        byte[] bytes = null;
        boolean failed = false;
        try {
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
            Database database = new Database(DatabaseConfig.load(Paths.get(args.length == 2 ? args[1] : "database.properties")));
            String hash = PasswordHashes.bcrypt(bytes);
            try (Connection connection = database.connect();
                    PreparedStatement update = connection.prepareStatement(
                            "UPDATE users SET password_hash=? WHERE login_name=?")) {
                update.setString(1, hash);
                update.setString(2, args[0]);
                if (update.executeUpdate() != 1) {
                    throw new IllegalArgumentException("User not found.");
                }
            }
            console.printf("Password updated.%n");
        } catch (IOException | SQLException | IllegalArgumentException e) {
            System.err.println("Unable to set password: " + e.getMessage());
            failed = true;
        } finally {
            if (password != null) {
                Arrays.fill(password, '\0');
            }
            if (confirmation != null) {
                Arrays.fill(confirmation, '\0');
            }
            if (bytes != null) {
                Arrays.fill(bytes, (byte) 0);
            }
        }
        if (failed) {
            System.exit(1);
        }
    }
}
