package org.tinymire;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Properties;
import java.util.Set;

final class ServerConfig {
    final List<ListenerConfig> listeners;
    final int maxClients;
    final AuthenticationConfig authentication;
    final ScriptConfig scripting;

    ServerConfig(String host, int port, int maxClients) {
        this(Collections.singletonList(new ListenerConfig("default", host, port, null)), maxClients);
    }

    ServerConfig(List<ListenerConfig> listeners, int maxClients) {
        this(listeners, maxClients, AuthenticationConfig.defaults());
    }

    ServerConfig(List<ListenerConfig> listeners, int maxClients, AuthenticationConfig authentication) {
        this(listeners, maxClients, authentication, ScriptConfig.defaults());
    }

    ServerConfig(List<ListenerConfig> listeners, int maxClients, AuthenticationConfig authentication,
            ScriptConfig scripting) {
        this.listeners = Collections.unmodifiableList(new ArrayList<>(listeners));
        this.maxClients = maxClients;
        this.authentication = authentication;
        this.scripting = scripting;
    }

    static ServerConfig load(String[] args) throws IOException {
        if (args.length > 2) {
            throw new IllegalArgumentException(
                    "Usage: java -jar tinymire.jar [server.properties [database.properties]]");
        }
        Properties properties = new Properties();
        Path path = Paths.get(args.length == 0 ? "server.properties" : args[0]).toAbsolutePath();
        if (args.length != 0 || Files.exists(path)) {
            try (InputStream input = Files.newInputStream(path)) {
                properties.load(input);
            }
        }
        int maxClients = positiveInt(properties, "maxClients", 100);
        AuthenticationConfig authentication = new AuthenticationConfig(
                positiveInt(properties, "auth.failureLimit", 5),
                positiveInt(properties, "auth.windowSeconds", 600),
                positiveInt(properties, "auth.lockSeconds", 900),
                positiveInt(properties, "auth.maxConcurrentChecks", 4),
                booleanValue(properties, "auth.migrateToArgon2id", false));
        Set<String> authKeys = Set.of("auth.failureLimit", "auth.windowSeconds", "auth.lockSeconds",
                "auth.maxConcurrentChecks", "auth.migrateToArgon2id");
        for (String key : properties.stringPropertyNames()) {
            if (key.startsWith("auth.") && !authKeys.contains(key)) {
                throw new IllegalArgumentException("Unknown authentication setting: " + key);
            }
        }
        Path luaLibrary = null;
        if (properties.containsKey("script.luaLibrary")) {
            luaLibrary = Paths.get(required(properties, "script.luaLibrary"));
            if (!luaLibrary.isAbsolute()) {
                luaLibrary = path.getParent().resolve(luaLibrary).normalize();
            }
        }
        ScriptConfig scripting = new ScriptConfig(
                positiveInt(properties, "script.maxConcurrent", 128),
                positiveInt(properties, "script.wallSeconds", 16), luaLibrary);
        Set<String> scriptKeys = Set.of("script.maxConcurrent", "script.wallSeconds", "script.luaLibrary");
        for (String key : properties.stringPropertyNames()) {
            if (key.startsWith("script.") && !scriptKeys.contains(key)) {
                throw new IllegalArgumentException("Unknown script setting: " + key);
            }
        }
        if (properties.containsKey("experimentalWorld")) {
            throw new IllegalArgumentException("experimentalWorld is no longer used; remove it from the configuration");
        }
        String names = properties.getProperty("listeners");
        if (names == null) {
            for (String key : properties.stringPropertyNames()) {
                if (key.startsWith("listener.")) {
                    throw new IllegalArgumentException("Listener settings require the listeners property: " + key);
                }
            }
            return new ServerConfig(Collections.singletonList(new ListenerConfig("default",
                    host(properties, "host"), port(properties, "port", 4000), null)),
                    maxClients, authentication, scripting);
        }
        if (properties.containsKey("host") || properties.containsKey("port")) {
            throw new IllegalArgumentException("Use either listeners or the legacy host/port settings, not both");
        }
        List<ListenerConfig> listeners = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (String part : names.split(",", -1)) {
            String name = part.trim();
            if (!name.matches("[A-Za-z0-9_-]+") || !seen.add(name)) {
                throw new IllegalArgumentException("Invalid or duplicate listener name: " + name);
            }
            String prefix = "listener." + name + ".";
            String tlsValue = properties.getProperty(prefix + "tls", "false").trim();
            if (!tlsValue.equalsIgnoreCase("true") && !tlsValue.equalsIgnoreCase("false")) {
                throw new IllegalArgumentException(prefix + "tls must be true or false");
            }
            TlsConfig tls = null;
            if (Boolean.parseBoolean(tlsValue)) {
                String keyStore = required(properties, prefix + "keyStore");
                String passwordEnv = required(properties, prefix + "keyStorePasswordEnv");
                String password = System.getenv(passwordEnv);
                if (password == null || password.isEmpty()) {
                    throw new IllegalArgumentException("Environment variable " + passwordEnv + " must be set and nonempty");
                }
                Path keyStorePath = Paths.get(keyStore);
                if (!keyStorePath.isAbsolute()) {
                    keyStorePath = path.getParent().resolve(keyStorePath).normalize();
                }
                String type = properties.getProperty(prefix + "keyStoreType", "PKCS12").trim();
                if (type.isEmpty()) {
                    throw new IllegalArgumentException(prefix + "keyStoreType must not be empty");
                }
                tls = new TlsConfig(keyStorePath, type, password);
            } else if (properties.containsKey(prefix + "keyStore")
                    || properties.containsKey(prefix + "keyStoreType")
                    || properties.containsKey(prefix + "keyStorePasswordEnv")) {
                throw new IllegalArgumentException(prefix + "tls must be true when TLS settings are provided");
            }
            listeners.add(new ListenerConfig(name, host(properties, prefix + "host"),
                    port(properties, prefix + "port", -1), tls));
        }
        Set<String> validKeys = new HashSet<>();
        for (String name : seen) {
            String prefix = "listener." + name + ".";
            for (String suffix : Arrays.asList("host", "port", "tls", "keyStore",
                    "keyStoreType", "keyStorePasswordEnv")) {
                validKeys.add(prefix + suffix);
            }
        }
        for (String key : properties.stringPropertyNames()) {
            if (key.startsWith("listener.") && !validKeys.contains(key)) {
                throw new IllegalArgumentException("Unknown listener setting: " + key);
            }
        }
        return new ServerConfig(listeners, maxClients, authentication, scripting);
    }

    private static boolean booleanValue(Properties properties, String name, boolean defaultValue) {
        String value = properties.getProperty(name, Boolean.toString(defaultValue)).trim();
        if (!value.equalsIgnoreCase("true") && !value.equalsIgnoreCase("false")) {
            throw new IllegalArgumentException(name + " must be true or false");
        }
        return Boolean.parseBoolean(value);
    }

    private static String required(Properties properties, String name) {
        String value = properties.getProperty(name, "").trim();
        if (value.isEmpty()) {
            throw new IllegalArgumentException(name + " is required");
        }
        return value;
    }

    private static String host(Properties properties, String name) {
        String host = properties.getProperty(name, "127.0.0.1").trim();
        if (host.isEmpty()) {
            throw new IllegalArgumentException(name + " must not be empty");
        }
        return host;
    }

    private static int port(Properties properties, String name, int defaultValue) {
        int result = positiveInt(properties, name, defaultValue);
        if (result > 65535) {
            throw new IllegalArgumentException(name + " must be between 1 and 65535");
        }
        return result;
    }

    private static int positiveInt(Properties properties, String name, int defaultValue) {
        String value = properties.getProperty(name, Integer.toString(defaultValue)).trim();
        try {
            int result = Integer.parseInt(value);
            if (result > 0) {
                return result;
            }
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(name + " must be a positive integer: " + value, e);
        }
        throw new IllegalArgumentException(name + " must be a positive integer: " + value);
    }

    static final class ListenerConfig {
        final String name;
        final String host;
        final int port;
        final TlsConfig tls;

        ListenerConfig(String name, String host, int port, TlsConfig tls) {
            this.name = name;
            this.host = host;
            this.port = port;
            this.tls = tls;
        }
    }

    record AuthenticationConfig(int failureLimit, int windowSeconds, int lockSeconds,
            int maxConcurrentChecks, boolean migrateToArgon2id) {
        static AuthenticationConfig defaults() {
            return new AuthenticationConfig(5, 600, 900, 4, false);
        }
    }

    record ScriptConfig(int maxConcurrent, int wallSeconds, Path luaLibrary) {
        ScriptConfig(int maxConcurrent, int wallSeconds) {
            this(maxConcurrent, wallSeconds, null);
        }

        ScriptConfig {
            if (maxConcurrent < 1 || wallSeconds < 1 || wallSeconds > 86400) {
                throw new IllegalArgumentException(
                        "script.maxConcurrent must be positive and script.wallSeconds must be between 1 and 86400");
            }
        }

        static ScriptConfig defaults() {
            return new ScriptConfig(128, 16);
        }
    }

    static final class TlsConfig {
        final Path keyStore;
        final String keyStoreType;
        final String password;

        TlsConfig(Path keyStore, String keyStoreType, String password) {
            this.keyStore = keyStore;
            this.keyStoreType = keyStoreType;
            this.password = password;
        }
    }
}
