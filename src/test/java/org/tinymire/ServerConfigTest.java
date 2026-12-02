package org.tinymire;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class ServerConfigTest {
    @Rule
    public TemporaryFolder temp = new TemporaryFolder();

    @Test
    public void readsConfigurationAndDefaults() throws IOException {
        Path config = temp.newFile().toPath();
        Files.write(config, "port=4567\nmaxClients=2\n".getBytes(StandardCharsets.ISO_8859_1));
        ServerConfig result = ServerConfig.load(new String[] {config.toString()});
        assertEquals("127.0.0.1", result.listeners.get(0).host);
        assertEquals(4567, result.listeners.get(0).port);
        assertEquals(2, result.maxClients);
        assertEquals(ServerConfig.AuthenticationConfig.defaults(), result.authentication);
        assertEquals(ServerConfig.ScriptConfig.defaults(), result.scripting);
    }

    @Test
    public void readsAndValidatesScriptLimits() throws IOException {
        Path config = temp.newFile().toPath();
        Files.writeString(config, "script.maxConcurrent=3\nscript.wallSeconds=8\n");
        assertEquals(new ServerConfig.ScriptConfig(3, 8),
                ServerConfig.load(new String[] {config.toString()}).scripting);
        for (String invalid : new String[] {"script.maxConcurrent=0", "script.wallSeconds=-1",
                "script.wallSeconds=86401", "script.wallSeconds=abc", "script.wallSecond=4"}) {
            Files.writeString(config, invalid);
            try {
                ServerConfig.load(new String[] {config.toString()});
                fail("Expected invalid script setting");
            } catch (IllegalArgumentException expected) {
                assertTrue(expected.getMessage().contains("script."));
            }
        }
    }

    @Test
    public void luaLibraryIsOptionalAndResolvedRelativeToConfig() throws IOException {
        Path config = temp.newFile().toPath();
        Files.writeString(config, "script.luaLibrary=native/libtinymire-lua.so\n");
        assertEquals(temp.getRoot().toPath().resolve("native/libtinymire-lua.so"),
                ServerConfig.load(new String[] {config.toString()}).scripting.luaLibrary());
        Files.writeString(config, "script.luaLibrary=  \n");
        assertThrows(IllegalArgumentException.class, () -> ServerConfig.load(new String[] {config.toString()}));
    }

    @Test
    public void missingOrInvalidConfiguredLuaLibraryFailsInitialization() throws IOException {
        assertThrows(IllegalArgumentException.class,
                () -> new LuaNative(temp.getRoot().toPath().resolve("missing-lua-library.so")));
        Path invalidLibrary = temp.newFile("invalid-lua-library.so").toPath();
        Files.writeString(invalidLibrary, "not a native library");
        assertThrows(IllegalArgumentException.class, () -> new LuaNative(invalidLibrary));
    }

    @Test
    public void readsAndValidatesAuthenticationSettings() throws IOException {
        Path config = temp.newFile().toPath();
        Files.writeString(config, "auth.failureLimit=3\nauth.windowSeconds=20\nauth.lockSeconds=30\n"
                + "auth.maxConcurrentChecks=2\nauth.migrateToArgon2id=true\n");
        assertEquals(new ServerConfig.AuthenticationConfig(3, 20, 30, 2, true),
                ServerConfig.load(new String[] {config.toString()}).authentication);
        for (String invalid : new String[] {"auth.failureLimit=0", "auth.windowSeconds=-1",
                "auth.lockSeconds=abc", "auth.maxConcurrentChecks=0", "auth.migrateToArgon2id=yes",
                "auth.failuresLimit=4"}) {
            Files.writeString(config, invalid);
            try {
                ServerConfig.load(new String[] {config.toString()});
                fail("Expected invalid authentication setting");
            } catch (IllegalArgumentException expected) {
                assertTrue(expected.getMessage().contains("auth."));
            }
        }
    }

    @Test
    public void readsMultipleListenersAndTlsSettings() throws IOException {
        Path config = temp.newFile().toPath();
        Files.write(config, ("listeners=plain,secure\n"
                + "listener.plain.port=4000\n"
                + "listener.secure.host=localhost\n"
                + "listener.secure.port=4001\n"
                + "listener.secure.tls=true\n"
                + "listener.secure.keyStore=cert/server.p12\n"
                + "listener.secure.keyStorePasswordEnv=PATH\n").getBytes(StandardCharsets.ISO_8859_1));
        ServerConfig result = ServerConfig.load(new String[] {config.toString()});
        assertEquals(2, result.listeners.size());
        assertEquals("plain", result.listeners.get(0).name);
        assertEquals(4000, result.listeners.get(0).port);
        assertEquals(null, result.listeners.get(0).tls);
        assertEquals("localhost", result.listeners.get(1).host);
        assertEquals(4001, result.listeners.get(1).port);
        assertEquals(temp.getRoot().toPath().resolve("cert/server.p12"), result.listeners.get(1).tls.keyStore);
        assertEquals("PKCS12", result.listeners.get(1).tls.keyStoreType);
    }

    @Test
    public void rejectsInvalidListenerSettings() throws IOException {
        Path config = temp.newFile().toPath();
        for (String value : new String[] {
                "listeners=\n",
                "listeners=a,a\n",
                "listeners=a,\n",
                "listeners=a\nhost=localhost\nlistener.a.port=4000\n",
                "listeners=a\nlistener.a.port=4000\nlistener.a.tls=maybe\n",
                "listeners=a\nlistener.a.tls=true\nlistener.a.port=4000\n",
                "listeners=a\nlistener.a.tls=true\nlistener.a.port=4000\n"
                        + "listener.a.keyStore=test.p12\nlistener.a.keyStorePasswordEnv=TINYMIRE_TEST_UNSET_ENV\n",
                "listeners=a\nlistener.a.port=4000\nlistener.a.tls=truee\n",
                "listeners=a\nlistener.a.port=4000\nlistener.a.tsl=true\n",
                "listeners=a\nlistener.a.port=4000\nlistener.a.keyStore=test.p12\n",
                "listener.a.port=4000\n",
                "listeners=a\nlistener.a.port=0\n",
                "listeners=a\n"
        }) {
            Files.write(config, value.getBytes(StandardCharsets.ISO_8859_1));
            try {
                ServerConfig.load(new String[] {config.toString()});
                fail("Expected invalid configuration: " + value);
            } catch (IllegalArgumentException expected) {
                // Invalid configuration must fail at startup.
            }
        }
    }

    @Test
    public void rejectsInvalidValuesAndMissingExplicitFile() throws IOException {
        Path config = temp.newFile().toPath();
        for (String value : new String[] {"0", "65536", "abc", "-1"}) {
            Files.write(config, ("port=" + value).getBytes(StandardCharsets.ISO_8859_1));
            try {
                ServerConfig.load(new String[] {config.toString()});
                fail("Expected invalid port: " + value);
            } catch (IllegalArgumentException expected) {
                // Invalid configuration must fail at startup.
            }
        }
        try {
            ServerConfig.load(new String[] {temp.getRoot().toPath().resolve("missing").toString()});
            fail("Expected missing config error");
        } catch (IOException expected) {
            // Explicit configuration must exist.
        }
    }

    @Test
    public void rejectsObsoleteWorldModeSetting() throws IOException {
        Path config = temp.newFile().toPath();
        for (String value : new String[] {"experimentalWorld=true\n", "experimentalWorld=false\n"}) {
            Files.writeString(config, value);
            try {
                ServerConfig.load(new String[] {config.toString()});
                fail("Expected obsolete setting to be rejected");
            } catch (IllegalArgumentException expected) {
                assertEquals("experimentalWorld is no longer used; remove it from the configuration",
                        expected.getMessage());
            }
        }
    }
}
