package org.tinymire;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.fail;

import java.io.IOException;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class DatabaseConfigTest {
    @Rule
    public TemporaryFolder temp = new TemporaryFolder();

    @Test
    public void readsRequiredSettingsAndDefaultsToVerifiedTls() throws IOException {
        Path config = write("host=localhost\nport=5432\ndatabase=testdb\nuser=testuser\npassword=secret value\n");
        DatabaseConfig result = DatabaseConfig.load(config);
        assertEquals("localhost", result.host);
        assertEquals(5432, result.port);
        assertEquals("testdb", result.database);
        assertEquals("testuser", result.user);
        assertEquals("secret value", result.password);
        assertEquals("verify-full", result.sslmode);
    }

    @Test
    public void rejectsInvalidSettingsAndMissingFile() throws IOException {
        for (String value : new String[] {
                "",
                "host=localhost\nport=0\ndatabase=test\nuser=test\npassword=x\n",
                "host=localhost\nport=65536\ndatabase=test\nuser=test\npassword=x\n",
                "host=localhost\nport=abc\ndatabase=test\nuser=test\npassword=x\n",
                "host=localhost\nport=5432\ndatabase=test\nuser=test\n",
                "host=localhost\nport=5432\ndatabase=test\nuser=test\npassword=x\nsslmode=typo\n",
                "host=localhost\nport=5432\ndatabase=test\nuser=test\npassword=x\nsslmod=disable\n"
        }) {
            try {
                DatabaseConfig.load(write(value));
                fail("Expected invalid database configuration");
            } catch (IllegalArgumentException expected) {
                // Invalid configuration must fail before opening a listener.
            }
        }
        try {
            DatabaseConfig.load(temp.getRoot().toPath().resolve("missing"));
            fail("Expected missing database configuration");
        } catch (IOException expected) {
            // A database configuration is required.
        }
    }

    @Test
    public void connectionFailureIsReported() throws IOException {
        int port;
        try (ServerSocket socket = new ServerSocket(0)) {
            port = socket.getLocalPort();
        }
        Database database = new Database(DatabaseConfig.load(write(
                "host=127.0.0.1\nport=" + port
                        + "\ndatabase=test\nuser=test\npassword=\nsslmode=disable\n")));
        try {
            database.verifyConnection();
            fail("Expected connection failure");
        } catch (SQLException expected) {
            // An unavailable database must not be treated as a successful connection.
        }
    }

    private Path write(String content) throws IOException {
        Path config = temp.newFile().toPath();
        Files.write(config, content.getBytes(StandardCharsets.ISO_8859_1));
        return config;
    }
}
