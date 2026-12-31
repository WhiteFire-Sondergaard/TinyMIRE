package org.tinymire;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.InetAddress;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.KeyStore;
import java.sql.SQLException;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManagerFactory;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class MudServerTest {
    @Rule
    public TemporaryFolder temp = new TemporaryFolder();

    @Test(timeout = 15000)
    public void databaseAlertsFollowWizardFlagChangesAndLastKnownStatus() throws Exception {
        TestWorld world = new TestWorld();
        AtomicLong clock = new AtomicLong();
        MudServer server = new MudServer(new ServerConfig("127.0.0.1", 0, 3), world, clock::get);
        Thread serverThread = new Thread(() -> {
            try {
                server.serve();
            } catch (IOException e) {
                throw new AssertionError(e);
            }
        });
        serverThread.start();
        try (Socket actor = connect(server); Socket first = connect(server); Socket second = connect(server)) {
            readUntil(actor, "Connect with: connect <persona> <password>\r\n");
            readUntil(first, "Connect with: connect <persona> <password>\r\n");
            readUntil(second, "Connect with: connect <persona> <password>\r\n");
            command(actor, "connect Test ignored");
            command(first, "connect Other ignored");
            command(second, "connect Other ignored");
            command(actor, "@set Other=WIZARD");
            world.failBuild = true;
            String response = command(actor, "@create thing");
            assertTrue(response.contains("Unable to execute building command"));
            assertFalse(response.contains("[System alert]"));
            String alert = readUntil(first, "see server log.\r\n");
            assertTrue(alert.contains("[System alert]"));
            assertFalse(alert.contains("synthetic SQL secret"));
            assertTrue(readUntil(second, "see server log.\r\n").contains("[System alert]"));

            clock.addAndGet(TimeUnit.MINUTES.toNanos(1));
            world.failWizardCheck = true;
            command(actor, "@set Other=!WIZARD");
            assertTrue(readUntil(first, "see server log.\r\n").contains("[System alert]"));
            assertTrue(readUntil(second, "see server log.\r\n").contains("[System alert]"));
            world.failWizardCheck = false;
            command(actor, "@set Other=!WIZARD");
            clock.addAndGet(TimeUnit.MINUTES.toNanos(1));
            command(actor, "@create thing");
            assertNoPendingOutput(first);
            assertNoPendingOutput(second);
        } finally {
            server.close();
            serverThread.join(3000);
        }
        assertFalse(serverThread.isAlive());
    }

    @Test
    public void clientsNegotiateConnectAndQuit() throws Exception {
        MudServer server = new MudServer(new ServerConfig("127.0.0.1", 0, 2), new TestWorld());
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread serverThread = new Thread(() -> {
            try {
                server.serve();
            } catch (Throwable e) {
                failure.set(e);
            }
        });
        serverThread.start();
        try (Socket first = connect(server); Socket second = connect(server)) {
            assertTrue(readUntil(first, "Connect with: connect <persona> <password>\r\n").contains("authorization is permissive"));
            assertTrue(readUntil(second, "Connect with: connect <persona> <password>\r\n").contains("authorization is permissive"));
            try (Socket rejected = connect(server)) {
                assertTrue(readUntil(rejected, "\r\n").contains("Server is full"));
            }
            OutputStream firstOutput = first.getOutputStream();
            firstOutput.write(new byte[] {(byte) 255, (byte) 253, 1});
            firstOutput.write("look\r\n".getBytes(StandardCharsets.UTF_8));
            firstOutput.flush();
            assertTrue(readUntil(first, "Connect first with: connect <persona> <password>\r\n").contains("Connect first"));
            firstOutput.write("con Test ignored\r\n".getBytes(StandardCharsets.UTF_8));
            firstOutput.flush();
            assertTrue(readUntil(first, "Test room\r\n").contains("Test room"));
            firstOutput.write(new byte[] {'l', 'o', 'o', 'x', '\b', 'k', '\r', '\n'});
            firstOutput.flush();
            assertTrue(readUntil(first, "Test room\r\n").contains("Test room"));
            second.getOutputStream().write("connect Test different\r\n".getBytes(StandardCharsets.UTF_8));
            assertTrue(readUntil(second, "Test room\r\n").contains("Test room"));
            second.getOutputStream().write("quit\r\n".getBytes(StandardCharsets.UTF_8));
            assertTrue(readUntil(second, "Goodbye!\r\n").contains("Goodbye!"));
            assertEquals(-1, second.getInputStream().read());
        } finally {
            server.close();
            serverThread.join(3000);
        }
        assertFalse("Server thread did not stop", serverThread.isAlive());
        assertEquals(null, failure.get());
    }

    @Test(timeout = 10000)
    public void lookPassesOriginalCommandContext() throws Exception {
        TestWorld world = new TestWorld();
        MudServer server = new MudServer(new ServerConfig("127.0.0.1", 0, 2), world);
        Thread serverThread = new Thread(() -> {
            try {
                server.serve();
            } catch (IOException e) {
                throw new AssertionError(e);
            }
        });
        serverThread.start();
        try (Socket client = connect(server)) {
            readUntil(client, "Connect with: connect <persona> <password>\r\n");
            command(client, "connect Test ignored");
            assertEquals(null, world.lastLookCommand);
            command(client, "LoOk  here");
            assertEquals(new World.LookCommand(new World.CommandInput("LoOk  here", false, false),
                    "LoOk", " here"), world.lastLookCommand);
        } finally {
            server.close();
            serverThread.join(3000);
        }
        assertFalse(serverThread.isAlive());
    }

    @Test(timeout = 10000)
    public void homeIsProtectedAndRejectsArguments() throws Exception {
        MudServer server = new MudServer(new ServerConfig("127.0.0.1", 0, 1), new TestWorld("home"));
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread serverThread = new Thread(() -> {
            try {
                server.serve();
            } catch (IOException e) {
                failure.set(e);
            }
        });
        serverThread.start();
        try (Socket client = connect(server)) {
            readUntil(client, "Connect with: connect <persona> <password>\r\n");
            assertTrue(command(client, "home").contains("Connect first"));
            command(client, "connect Test ignored");
            assertTrue(command(client, "h").contains("Ambiguous command"));
            String invalid = command(client, "home elsewhere");
            assertTrue(invalid.contains("Use home without arguments."));
            assertFalse(invalid.contains("You wake up"));
            String response = command(client, "HoM");
            String messages = "There's no place like home...\r\n".repeat(3) + "You wake up back home.\r\n";
            assertTrue(response.startsWith(messages));
            assertTrue(response.contains("Test room"));
            assertFalse(response.contains("Exit matched."));
        } finally {
            server.close();
            serverThread.join(3000);
        }
        assertFalse(serverThread.isAlive());
        assertEquals(null, failure.get());
    }

    @Test(timeout = 10000)
    public void punctuationShortcutsUseTheNormalSpeechCommands() throws Exception {
        MudServer server = new MudServer(new ServerConfig("127.0.0.1", 0, 2), new TestWorld());
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread serverThread = new Thread(() -> {
            try {
                server.serve();
            } catch (IOException e) {
                failure.set(e);
            }
        });
        serverThread.start();
        try (Socket first = connect(server); Socket second = connect(server)) {
            readUntil(first, "Connect with: connect <persona> <password>\r\n");
            readUntil(second, "Connect with: connect <persona> <password>\r\n");
            assertTrue(command(first, ":waves").contains("Connect first"));
            command(first, "connect Test ignored");
            command(second, "connect Test ignored");
            assertTrue(command(first, "  :waves: hello").contains("You waves: hello"));
            assertTrue(readUntil(second, "You waves: hello\r\n").contains("You waves: hello"));
            assertTrue(command(first, "s hello").contains("You say, \"hello\""));
            assertTrue(command(first, "\"hello \"there\"").contains("You say, \"hello \"there\"\""));
            assertTrue(readUntil(second, "You say, \"hello \"there\"\"\r\n").contains("You say, \"hello \"there\"\""));
            assertTrue(command(first, ":").contains("Pose what?"));
            assertTrue(command(first, "\"").contains("Say what?"));
            assertTrue(command(first, ".hello").contains("Unknown command"));
        } finally {
            server.close();
            serverThread.join(3000);
        }
        assertFalse(serverThread.isAlive());
        assertEquals(null, failure.get());
    }

    @Test(timeout = 10000)
    public void exitsTakePrecedenceAndBuiltinsAndGoRemainAvailable() throws Exception {
        MudServer server = new MudServer(new ServerConfig("127.0.0.1", 0, 2), new TestWorld("look"));
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread serverThread = new Thread(() -> {
            try {
                server.serve();
            } catch (IOException e) {
                failure.set(e);
            }
        });
        serverThread.start();
        try (Socket client = connect(server)) {
            readUntil(client, "Connect with: connect <persona> <password>\r\n");
            command(client, "connect Test ignored");
            assertTrue(command(client, "look").contains("Exit matched."));
            assertTrue(command(client, "help").contains("Commands: help, look, go"));
            assertTrue(command(client, "go north").contains("Test room"));
        } finally {
            server.close();
            serverThread.join(3000);
        }
        assertFalse(serverThread.isAlive());
        assertEquals(null, failure.get());
    }

    @Test(timeout = 10000)
    public void lookAliasesAndLocalPresentationUseTheSameCommand() throws Exception {
        MudServer server = new MudServer(new ServerConfig("127.0.0.1", 0, 1), new TestWorld());
        Thread serverThread = new Thread(() -> {
            try {
                server.serve();
            } catch (IOException e) {
                throw new AssertionError(e);
            }
        });
        serverThread.start();
        try (Socket client = connect(server)) {
            readUntil(client, "Connect with: connect <persona> <password>\r\n");
            command(client, "connect Test ignored");
            for (String verb : List.of("look", "lookat", "looat", "loat", "lat", "read", "rea", "re")) {
                String result = command(client, verb + " object");
                assertTrue(verb, result.startsWith("A useful object.\r\nContents:\r\nA coin\r\n"));
                assertFalse(result.startsWith("Test object"));
            }
            assertTrue(command(client, "look at object").startsWith("A useful object."));
            String missingRoomDescription = command(client, "look at");
            assertTrue(missingRoomDescription.startsWith("Test room\r\n"));
            assertFalse(missingRoomDescription.contains("You see nothing special."));
            assertTrue(command(client, "lookat").startsWith("Test room\r\n"));
            assertTrue(command(client, "look me")
                    .startsWith("You see nothing special.\r\nCarrying:\r\nA bag\r\n"));
            assertTrue(command(client, "look empty-object")
                    .startsWith("You see nothing special.\r\nContents:\r\nA coin\r\n"));
            assertTrue(command(client, "look empty-room")
                    .startsWith("Empty room\r\nYou see nothing special.\r\n"));
            assertTrue(command(client, "look empty-detail").startsWith("You see nothing special.\r\n"));
            assertTrue(command(client, "look whitespace").startsWith(" \r\n"));
            assertTrue(command(client, "look missing").contains("I don't see that here."));
        } finally {
            server.close();
            serverThread.join(3000);
        }
        assertFalse(serverThread.isAlive());
    }

    @Test(timeout = 10000)
    public void exactExitAliasBeatsAnEligibleBuiltinPrefixWithoutOverrideGrant() throws Exception {
        TestWorld world = new TestWorld("s");
        MudServer server = new MudServer(new ServerConfig("127.0.0.1", 0, 2), world);
        Thread serverThread = new Thread(() -> {
            try {
                server.serve();
            } catch (IOException e) {
                throw new AssertionError(e);
            }
        });
        serverThread.start();
        try (Socket client = connect(server)) {
            readUntil(client, "Connect with: connect <persona> <password>\r\n");
            command(client, "connect Test ignored");
            assertTrue(command(client, "s").contains("Exit matched."));
            assertFalse(world.sMoveRequiredBuiltinOverride);
        } finally {
            server.close();
            serverThread.join(3000);
        }
        assertFalse(serverThread.isAlive());
    }

    @Test(timeout = 10000)
    public void nonOverridableBuiltinsCannotBeCapturedByExits() throws Exception {
        MudServer server = new MudServer(new ServerConfig("127.0.0.1", 0, 2), new TestWorld("quit"));
        Thread serverThread = new Thread(() -> {
            try {
                server.serve();
            } catch (IOException e) {
                throw new AssertionError(e);
            }
        });
        serverThread.start();
        try (Socket client = connect(server)) {
            readUntil(client, "Connect with: connect <persona> <password>\r\n");
            command(client, "connect Test ignored");
            client.getOutputStream().write("quit\r\n".getBytes(StandardCharsets.UTF_8));
            client.getOutputStream().flush();
            String output = readUntil(client, "Goodbye!\r\n");
            assertFalse(output.contains("Exit matched."));
            assertEquals(-1, client.getInputStream().read());
        } finally {
            server.close();
            serverThread.join(3000);
        }
        assertFalse(serverThread.isAlive());
    }

    @Test(timeout = 10000)
    public void protectedBuiltinPrefixesCannotBeCapturedByExits() throws Exception {
        MudServer server = new MudServer(new ServerConfig("127.0.0.1", 0, 2), new TestWorld("q"));
        Thread serverThread = new Thread(() -> {
            try {
                server.serve();
            } catch (IOException e) {
                throw new AssertionError(e);
            }
        });
        serverThread.start();
        try (Socket client = connect(server)) {
            readUntil(client, "Connect with: connect <persona> <password>\r\n");
            command(client, "connect Test ignored");
            client.getOutputStream().write("q\r\n".getBytes(StandardCharsets.UTF_8));
            client.getOutputStream().flush();
            String output = readUntil(client, "Goodbye!\r\n");
            assertFalse(output.contains("Exit matched."));
            assertEquals(-1, client.getInputStream().read());
        } finally {
            server.close();
            serverThread.join(3000);
        }
        assertFalse(serverThread.isAlive());
    }

    @Test(timeout = 10000)
    public void emitsNoPromptAfterWelcomeCommandsOrMessages() throws Exception {
        MudServer server = new MudServer(new ServerConfig("127.0.0.1", 0, 2), new TestWorld());
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread serverThread = new Thread(() -> {
            try {
                server.serve();
            } catch (IOException e) {
                failure.set(e);
            }
        });
        serverThread.start();
        try (Socket first = connect(server); Socket second = connect(server)) {
            readUntil(first, "Connect with: connect <persona> <password>\r\n");
            readUntil(second, "Connect with: connect <persona> <password>\r\n");
            assertNoPendingOutput(first);
            command(first, "connect Test ignored");
            command(second, "connect Test ignored");
            assertNoPendingOutput(first);
            assertTrue(command(first, "say hello").contains("You say, \"hello\""));
            assertEquals("You say, \"hello\"\r\n", readUntil(second, "You say, \"hello\"\r\n"));
            assertNoPendingOutput(first);
            assertNoPendingOutput(second);
        } finally {
            server.close();
            serverThread.join(3000);
        }
        assertFalse(serverThread.isAlive());
        assertEquals(null, failure.get());
    }

    @Test(timeout = 15000)
    public void multiplePlainAndTlsListenersShareClientLimit() throws Exception {
        Path keyStore = temp.getRoot().toPath().resolve("server.p12");
        String password = "test-password";
        String keytool = Paths.get(System.getProperty("java.home"), "bin", "keytool").toString();
        Process generator = new ProcessBuilder(keytool, "-genkeypair", "-alias", "server",
                "-keyalg", "RSA", "-keysize", "2048", "-validity", "1",
                "-dname", "CN=localhost", "-ext", "SAN=dns:localhost,ip:127.0.0.1",
                "-storetype", "PKCS12", "-keystore", keyStore.toString(),
                "-storepass", password, "-keypass", password, "-noprompt")
                .redirectErrorStream(true).start();
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        try (InputStream input = generator.getInputStream()) {
            byte[] buffer = new byte[1024];
            int count;
            while ((count = input.read(buffer)) != -1) {
                output.write(buffer, 0, count);
            }
        }
        assertEquals(new String(output.toByteArray(), StandardCharsets.UTF_8), 0, generator.waitFor());

        ServerConfig.TlsConfig tls = new ServerConfig.TlsConfig(keyStore, "PKCS12", password);
        ServerConfig config = new ServerConfig(Arrays.asList(
                new ServerConfig.ListenerConfig("plain", "127.0.0.1", 0, null),
                new ServerConfig.ListenerConfig("other", "127.0.0.1", 0, null),
                new ServerConfig.ListenerConfig("secure", "127.0.0.1", 0, tls)), 4);
        MudServer server = new MudServer(config, new TestWorld());
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread serverThread = new Thread(() -> {
            try {
                server.serve();
            } catch (Throwable e) {
                failure.set(e);
            }
        });
        serverThread.start();
        try (Socket plain = connect(server.getPort(0));
             Socket other = connect(server.getPort(1));
             Socket stalledHandshake = connect(server.getPort(2))) {
            String warning = "WARNING: This connection is unencrypted. People outside the server's control\r\n"
                    + "may monitor your traffic and see your password in plaintext. Use TLS if possible.\r\n";
            String plainWelcome = readUntil(plain, "Connect with: connect <persona> <password>\r\n");
            String otherWelcome = readUntil(other, "Connect with: connect <persona> <password>\r\n");
            assertTrue(plainWelcome.contains(warning));
            assertTrue(otherWelcome.contains(warning));
            assertTrue(plainWelcome.contains("authorization is permissive"));
            assertTrue(otherWelcome.contains("authorization is permissive"));
            stalledHandshake.setSoTimeout(300);
            try {
                stalledHandshake.getInputStream().read();
                org.junit.Assert.fail("TLS listener must not send plaintext to a client");
            } catch (SocketTimeoutException expected) {
                // A TLS listener waits for a ClientHello before sending application data.
            }
            KeyStore trust = KeyStore.getInstance("PKCS12");
            try (InputStream input = Files.newInputStream(keyStore)) {
                trust.load(input, password.toCharArray());
            }
            TrustManagerFactory managers = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
            managers.init(trust);
            SSLContext context = SSLContext.getInstance("TLS");
            context.init(null, managers.getTrustManagers(), null);
            try (SSLSocket secure = (SSLSocket) context.getSocketFactory()
                    .createSocket("localhost", server.getPort(2))) {
                secure.setSoTimeout(3000);
                SSLParameters parameters = secure.getSSLParameters();
                parameters.setEndpointIdentificationAlgorithm("HTTPS");
                secure.setSSLParameters(parameters);
                secure.startHandshake();
                assertTrue(secure.getSession().getProtocol().startsWith("TLSv1."));
                String secureWelcome = readUntil(secure, "Connect with: connect <persona> <password>\r\n");
                assertTrue(secureWelcome.contains("authorization is permissive"));
                assertFalse(secureWelcome.contains("WARNING: This connection is unencrypted."));
                try (Socket rejected = connect(server.getPort(1))) {
                    assertTrue(readUntil(rejected, "\r\n").contains("Server is full"));
                }
                try (Socket rejected = connect(server.getPort(2))) {
                    assertEquals(-1, rejected.getInputStream().read());
                }
                secure.getOutputStream().write("connect Test ignored\r\n".getBytes(StandardCharsets.UTF_8));
                secure.getOutputStream().flush();
                assertTrue(readUntil(secure, "Test room\r\n").contains("Test room"));
            }
            server.close();
        } finally {
            server.close();
            serverThread.join(3000);
        }
        assertFalse(serverThread.isAlive());
        assertEquals(null, failure.get());
    }

    @Test
    public void startupFailureClosesPreviouslyOpenedListeners() throws Exception {
        try (ServerSocket occupied = new ServerSocket(0)) {
            int available;
            try (ServerSocket probe = new ServerSocket(0)) {
                available = probe.getLocalPort();
            }
            ServerConfig config = new ServerConfig(Arrays.asList(
                    new ServerConfig.ListenerConfig("first", "127.0.0.1", available, null),
                    new ServerConfig.ListenerConfig("occupied", "127.0.0.1", occupied.getLocalPort(), null)), 2);
            try {
                new MudServer(config, new TestWorld());
                org.junit.Assert.fail("Expected bind failure");
            } catch (IOException expected) {
                try (ServerSocket reopened = new ServerSocket(available)) {
                    assertEquals(available, reopened.getLocalPort());
                }
            }
        }
    }

    @Test
    public void missingTlsKeystoreFailsStartupAndClosesEarlierListener() throws Exception {
        int available;
        try (ServerSocket probe = new ServerSocket(0)) {
            available = probe.getLocalPort();
        }
        ServerConfig.TlsConfig tls = new ServerConfig.TlsConfig(
                temp.getRoot().toPath().resolve("missing.p12"), "PKCS12", "test-password");
        ServerConfig config = new ServerConfig(Arrays.asList(
                new ServerConfig.ListenerConfig("plain", "127.0.0.1", available, null),
                new ServerConfig.ListenerConfig("secure", "127.0.0.1", 0, tls)), 2);
        try {
            new MudServer(config, new TestWorld());
            org.junit.Assert.fail("Expected missing keystore failure");
        } catch (IOException expected) {
            try (ServerSocket reopened = new ServerSocket(available)) {
                assertEquals(available, reopened.getLocalPort());
            }
        }
    }

    @Test
    public void rejectsTransformedLoginAndKeepsConnection() throws Exception {
        MudServer server = new MudServer(new ServerConfig("127.0.0.1", 0, 2), new TestWorld());
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread serverThread = new Thread(() -> {
            try {
                server.serve();
            } catch (IOException e) {
                failure.set(e);
            }
        });
        serverThread.start();
        try (Socket oversized = connect(server); Socket idle = connect(server)) {
            readUntil(oversized, "Connect with: connect <persona> <password>\r\n");
            readUntil(idle, "Connect with: connect <persona> <password>\r\n");
            String prefix = "connect Test ignored";
            String line = prefix + " ".repeat(4096 - prefix.length()) + "discarded\r\n";
            oversized.getOutputStream().write(line.getBytes(StandardCharsets.US_ASCII));
            oversized.getOutputStream().flush();
            String response = readUntil(oversized, "Invalid persona or password.\r\n");
            assertTrue(response.contains("Warning: input line was truncated"));
            oversized.getOutputStream().write("connect Test\tignored\r\n".getBytes(StandardCharsets.US_ASCII));
            assertTrue(readUntil(oversized, "Invalid persona or password.\r\n").contains("Invalid persona"));
            oversized.getOutputStream().write("connect Test ignored\u00e9\r\n".getBytes(StandardCharsets.UTF_8));
            assertTrue(readUntil(oversized, "Invalid persona or password.\r\n").contains("Invalid persona"));
            oversized.getOutputStream().write("connect Test ign\r\0ored\r\n".getBytes(StandardCharsets.US_ASCII));
            assertTrue(readUntil(oversized, "Invalid persona or password.\r\n").contains("Invalid persona"));
            oversized.getOutputStream().write("connect Test ignored\r\n".getBytes(StandardCharsets.US_ASCII));
            response = readUntil(oversized, "Test room\r\n");
            assertTrue(response.contains("Test room"));
            oversized.getOutputStream().write(("look" + " ".repeat(4092) + "discarded\r\n")
                    .getBytes(StandardCharsets.US_ASCII));
            response = readUntil(oversized, "Test room\r\n");
            assertTrue(response.contains("Warning: input line was truncated"));
            assertTrue(response.contains("Test room"));
            server.close();
            while (idle.getInputStream().read() != -1) {
                // Drain pending output before EOF.
            }
        } finally {
            server.close();
            serverThread.join(3000);
        }
        assertFalse("Server thread did not stop", serverThread.isAlive());
        assertEquals(null, failure.get());
    }

    @Test(timeout = 10000)
    public void oversizedResponseReportsErrorAndKeepsConnection() throws Exception {
        MudServer server = new MudServer(new ServerConfig("127.0.0.1", 0, 1), new TestWorld());
        Thread serverThread = new Thread(() -> {
            try {
                server.serve();
            } catch (IOException e) {
                throw new AssertionError(e);
            }
        });
        serverThread.start();
        try (Socket client = connect(server)) {
            readUntil(client, "Connect with: connect <persona> <password>\r\n");
            client.getOutputStream().write("connect Test ignored\r\n".getBytes(StandardCharsets.US_ASCII));
            readUntil(client, "Test room\r\n");
            client.getOutputStream().write("examine large\r\n".getBytes(StandardCharsets.US_ASCII));
            assertTrue(readUntil(client, "Response exceeded the output limit.\r\n").contains("Response exceeded the output limit."));
            client.getOutputStream().write("look\r\n".getBytes(StandardCharsets.US_ASCII));
            assertTrue(readUntil(client, "Test room\r\n").contains("Test room"));
        } finally {
            server.close();
            serverThread.join(3000);
        }
        assertFalse(serverThread.isAlive());
    }

    @Test(timeout = 10000)
    public void scriptCapacityAndDeadlineFailuresAreReportedToClient() throws Exception {
        MudServer server = new MudServer(new ServerConfig("127.0.0.1", 0, 1), new TestWorld());
        Thread serverThread = new Thread(() -> {
            try {
                server.serve();
            } catch (IOException e) {
                throw new AssertionError(e);
            }
        });
        serverThread.start();
        try (Socket client = connect(server)) {
            readUntil(client, "Connect with: connect <persona> <password>\r\n");
            command(client, "connect Test ignored");
            assertTrue(command(client, "go busy").contains("script execution limit is reached"));
            assertTrue(command(client, "go timeout").contains("wall-clock deadline"));
            assertTrue(command(client, "look").contains("Test room"));
        } finally {
            server.close();
            serverThread.join(3000);
        }
        assertFalse(serverThread.isAlive());
    }

    private static final class TestWorld implements World {
        private final UUID persona = UUID.randomUUID();
        private final UUID other = UUID.randomUUID();
        private final String exitName;
        private volatile boolean sMoveRequiredBuiltinOverride;
        private volatile boolean otherWizard;
        private volatile boolean failWizardCheck;
        private volatile boolean failBuild;
        private volatile LookCommand lastLookCommand;

        private TestWorld() {
            this(null);
        }

        private TestWorld(String exitName) {
            this.exitName = exitName;
        }

        @Override
        public boolean isAddressBlocked(InetAddress address) {
            return false;
        }

        @Override
        public Optional<UUID> authenticate(String name, String password, InetAddress address) {
            if (name.equalsIgnoreCase("Test")) return Optional.of(persona);
            if (name.equalsIgnoreCase("Other")) return Optional.of(other);
            return Optional.empty();
        }

        @Override
        public boolean isWizard(UUID persona) throws SQLException {
            if (failWizardCheck) throw new SQLException("synthetic SQL secret");
            return persona.equals(other) && otherWizard;
        }

        @Override
        public Look look(UUID actor, String target) {
            return switch (target) {
                case "", "here" -> new Look("Test room", ObjectType.ROOM, null, List.of());
                case "object" -> new Look("Test object", ObjectType.THING, "A useful object.", List.of("A coin"));
                case "me" -> new Look("Test", ObjectType.PERSONA, null, List.of("A bag"));
                case "empty-object" -> new Look("Empty object", ObjectType.THING, "", List.of("A coin"));
                case "empty-room" -> new Look("Empty room", ObjectType.ROOM, "", List.of());
                case "empty-detail" -> new Look("Test room", ObjectType.ROOM, "", List.of(), true);
                case "whitespace" -> new Look("Space", ObjectType.THING, " ", List.of());
                default -> throw new IllegalArgumentException("I don't see that here.");
            };
        }

        @Override
        public Look look(UUID actor, String target, LookCommand command) {
            lastLookCommand = command;
            return look(actor, target);
        }

        @Override
        public HomeMove goHome(UUID actor) {
            RoomAudience audience = roomAudience(actor);
            return new HomeMove(audience, audience);
        }

        @Override
        public MoveOutcome move(UUID actor, String name) {
            if (name.equals(exitName)) {
                return new MoveOutcome(MoveResult.SCRIPT, "Exit matched.", "");
            }
            return new MoveOutcome(switch (name) {
                case "north" -> MoveResult.MOVED;
                case "busy" -> MoveResult.SCRIPT_BUSY;
                case "timeout" -> MoveResult.SCRIPT_TIMEOUT;
                default -> MoveResult.NOT_FOUND;
            });
        }

        @Override
        public MoveOutcome move(UUID actor, String name, boolean requireBuiltinOverride) {
            if (name.equals("s")) {
                sMoveRequiredBuiltinOverride = requireBuiltinOverride;
            }
            if (requireBuiltinOverride) {
                return name.equals(exitName)
                        ? new MoveOutcome(MoveResult.SCRIPT, "Exit matched.", "")
                        : new MoveOutcome(MoveResult.NOT_FOUND);
            }
            return move(actor, name);
        }

        @Override
        public List<String> examine(UUID actor, String target, String pattern) {
            return target.equals("large") ? List.of("x".repeat(ClientOutput.MAX_QUEUED_CHARS)) : List.of();
        }

        @Override
        public List<String> listObjects(UUID actor, String command, String argument) {
            return List.of("No objects.");
        }

        @Override
        public String changeProperty(UUID actor, PropertyCommand command) {
            return "Property set.";
        }

        @Override
        public String changeFlag(UUID actor, FlagCommand command) {
            if (command.target().equalsIgnoreCase("Other") && command.flag() == FlagCommand.Flag.WIZARD) {
                otherWizard = !command.clear();
            }
            return command.clear() ? "Flag reset." : "Flag set.";
        }

        @Override
        public String build(UUID actor, String command, String argument) throws SQLException {
            if (failBuild) throw new SQLException("synthetic SQL secret");
            return "Done.";
        }

        @Override
        public List<String> scriptCommand(UUID actor, String option, String target, String argument) {
            return List.of("Done.");
        }

        @Override
        public ScriptDraft openScript(UUID actor, String target) {
            return new ScriptDraft(UUID.randomUUID(), target, ScriptLanguage.JS, "");
        }

        @Override
        public void saveScript(UUID actor, UUID script, ScriptLanguage language, String source) { }

        @Override
        public List<String> capabilityCommand(UUID actor, String option, String principal, String argument) {
            return List.of("Done.");
        }

        @Override
        public RoomAudience roomAudience(UUID actor) {
            return new RoomAudience(persona, "Test", List.of(persona));
        }

        @Override
        public void authorizeNotification(UUID actor, UUID target) { }
    }

    private static Socket connect(MudServer server) throws IOException {
        return connect(server.getPort());
    }

    private static Socket connect(int port) throws IOException {
        Socket socket = new Socket("127.0.0.1", port);
        socket.setSoTimeout(3000);
        return socket;
    }

    private static String command(Socket socket, String text) throws IOException {
        String input = text.equals("help") ? "help\r\n" : text + "\r\nhelp\r\n";
        socket.getOutputStream().write(input.getBytes(StandardCharsets.US_ASCII));
        socket.getOutputStream().flush();
        return readUntil(socket, ", quit\r\n");
    }

    private static void assertNoPendingOutput(Socket socket) throws IOException {
        int timeout = socket.getSoTimeout();
        socket.setSoTimeout(200);
        try {
            int value = socket.getInputStream().read();
            org.junit.Assert.fail("Unexpected output byte: " + value);
        } catch (SocketTimeoutException expected) {
            // No prompt or other output was sent.
        } finally {
            socket.setSoTimeout(timeout);
        }
    }

    private static String readUntil(Socket socket, String marker) throws IOException {
        InputStream input = socket.getInputStream();
        ByteArrayOutputStream result = new ByteArrayOutputStream();
        while (true) {
            int value = input.read();
            if (value == -1) {
                throw new IOException("Connection closed before " + marker);
            }
            result.write(value);
            String text = new String(result.toByteArray(), StandardCharsets.UTF_8);
            if (text.endsWith(marker)) {
                return text;
            }
        }
    }
}
