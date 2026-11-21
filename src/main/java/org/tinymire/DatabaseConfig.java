package org.tinymire;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Properties;
import java.util.Set;

final class DatabaseConfig {
    final String host;
    final int port;
    final String database;
    final String user;
    final String password;
    final String sslmode;

    private DatabaseConfig(String host, int port, String database, String user,
            String password, String sslmode) {
        this.host = host;
        this.port = port;
        this.database = database;
        this.user = user;
        this.password = password;
        this.sslmode = sslmode;
    }

    static DatabaseConfig load(Path path) throws IOException {
        Properties properties = new Properties();
        try (InputStream input = Files.newInputStream(path)) {
            properties.load(input);
        }
        Set<String> allowed = new HashSet<>(Arrays.asList("host", "port", "database", "user", "password", "sslmode"));
        for (String key : properties.stringPropertyNames()) {
            if (!allowed.contains(key)) {
                throw new IllegalArgumentException("Unknown database setting: " + key);
            }
        }
        String portValue = required(properties, "port");
        int port;
        try {
            port = Integer.parseInt(portValue);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("Database port must be between 1 and 65535", e);
        }
        if (port < 1 || port > 65535) {
            throw new IllegalArgumentException("Database port must be between 1 and 65535");
        }
        String sslmode = properties.getProperty("sslmode", "verify-full").trim();
        if (!Arrays.asList("disable", "allow", "prefer", "require", "verify-ca", "verify-full").contains(sslmode)) {
            throw new IllegalArgumentException("Invalid PostgreSQL sslmode: " + sslmode);
        }
        String password = properties.getProperty("password");
        if (password == null) {
            throw new IllegalArgumentException("Database password property is required (it may be empty)");
        }
        return new DatabaseConfig(required(properties, "host"), port, required(properties, "database"),
                required(properties, "user"), password, sslmode);
    }

    private static String required(Properties properties, String name) {
        String value = properties.getProperty(name, "").trim();
        if (value.isEmpty()) {
            throw new IllegalArgumentException("Database " + name + " is required");
        }
        return value;
    }
}
