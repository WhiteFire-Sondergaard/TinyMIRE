package org.tinymire;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assume.assumeTrue;

import java.nio.file.Paths;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import org.junit.Test;

public class DatabaseIntegrationTest {
    @Test
    public void connectsToConfiguredPostgresqlDatabase() throws Exception {
        String path = System.getenv("TINYMIRE_TEST_DATABASE_CONFIG");
        assumeTrue("Set TINYMIRE_TEST_DATABASE_CONFIG to run PostgreSQL integration tests",
                path != null && !path.isEmpty());
        DatabaseConfig config = DatabaseConfig.load(Paths.get(path));
        Database database = new Database(config);
        database.verifyConnection();
        try (Connection connection = database.connect();
                Statement statement = connection.createStatement();
                ResultSet result = statement.executeQuery("SELECT current_database(), version()")) {
            assertTrue(result.next());
            assertEquals(config.database, result.getString(1));
            assertTrue(result.getString(2).startsWith("PostgreSQL "));
        }
    }
}
