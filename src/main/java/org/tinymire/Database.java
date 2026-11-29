package org.tinymire;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import org.postgresql.ds.PGSimpleDataSource;

final class Database {
    private final PGSimpleDataSource dataSource;

    Database(DatabaseConfig config) {
        this(config, null);
    }

    Database(DatabaseConfig config, String schema) {
        dataSource = new PGSimpleDataSource();
        dataSource.setServerNames(new String[] {config.host});
        dataSource.setPortNumbers(new int[] {config.port});
        dataSource.setDatabaseName(config.database);
        dataSource.setUser(config.user);
        dataSource.setPassword(config.password);
        dataSource.setSslMode(config.sslmode);
        dataSource.setConnectTimeout(5);
        if (schema != null) {
            dataSource.setCurrentSchema(schema);
        }
    }

    Connection connect() throws SQLException {
        return dataSource.getConnection();
    }

    void verifyConnection() throws SQLException {
        try (Connection connection = connect();
                Statement statement = connection.createStatement();
                ResultSet result = statement.executeQuery("SELECT 1")) {
            if (!result.next() || result.getInt(1) != 1) {
                throw new SQLException("PostgreSQL connection verification returned an unexpected result");
            }
        }
    }
}
