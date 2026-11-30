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
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.KeyStore;
import java.util.Arrays;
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

    @Test
    public void clientsNegotiateChatAndQuit() throws Exception {
        MudServer server = new MudServer(new ServerConfig("127.0.0.1", 0, 2));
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
            assertTrue(readUntil(first, "> ").contains("Welcome to TinyMIRE!"));
            assertTrue(readUntil(second, "> ").contains("Welcome to TinyMIRE!"));
            try (Socket rejected = connect(server)) {
                assertTrue(readUntil(rejected, "\r\n").contains("Server is full"));
            }
            OutputStream firstOutput = first.getOutputStream();
            firstOutput.write(new byte[] {(byte) 255, (byte) 253, 1});
            firstOutput.write("S hello\r\n".getBytes(StandardCharsets.UTF_8));
            firstOutput.flush();
            String firstReply = readUntil(first, "> ");
            assertTrue(firstReply.contains("You say: hello"));
            assertTrue(readUntil(second, "says: hello\r\n").contains("says: hello"));
            firstOutput.write("l\r\n".getBytes(StandardCharsets.UTF_8));
            firstOutput.flush();
            assertTrue(readUntil(first, "> ").contains("You are in the starting room."));
            firstOutput.write(new byte[] {'s', 'a', 'y', '\t', 't', 'e', 'x', '\b',
                    's', 'u', 127, 't', 1, (byte) 0xc3, (byte) 0xa9, '\r', '\n'});
            firstOutput.flush();
            assertTrue(readUntil(first, "> ").contains("You say: test"));
            assertTrue(readUntil(second, "says: test\r\n").contains("says: test"));
            second.getOutputStream().write("who\r\n".getBytes(StandardCharsets.UTF_8));
            String online = readUntil(second, "> ");
            assertTrue(online.contains("Players online:"));
            assertTrue(online.contains("Player1"));
            assertTrue(online.contains("Player2"));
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

    @Test(timeout = 15000)
    public void multiplePlainAndTlsListenersShareWorldAndClientLimit() throws Exception {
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
        MudServer server = new MudServer(config);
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
            assertTrue(readUntil(plain, "> ").contains("Welcome"));
            assertTrue(readUntil(other, "> ").contains("Welcome"));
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
                assertTrue(readUntil(secure, "> ").contains("Welcome"));
                try (Socket rejected = connect(server.getPort(1))) {
                    assertTrue(readUntil(rejected, "\r\n").contains("Server is full"));
                }
                try (Socket rejected = connect(server.getPort(2))) {
                    assertEquals(-1, rejected.getInputStream().read());
                }
                secure.getOutputStream().write("say across ports\r\n".getBytes(StandardCharsets.UTF_8));
                secure.getOutputStream().flush();
                assertTrue(readUntil(secure, "> ").contains("You say: across ports"));
                assertTrue(readUntil(plain, "says: across ports\r\n").contains("says: across ports"));
                assertTrue(readUntil(other, "says: across ports\r\n").contains("says: across ports"));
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
                new MudServer(config);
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
            new MudServer(config);
            org.junit.Assert.fail("Expected missing keystore failure");
        } catch (IOException expected) {
            try (ServerSocket reopened = new ServerSocket(available)) {
                assertEquals(available, reopened.getLocalPort());
            }
        }
    }

    @Test
    public void oversizedLineDisconnectsAndShutdownClosesIdleClients() throws Exception {
        MudServer server = new MudServer(new ServerConfig("127.0.0.1", 0, 2));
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
            readUntil(oversized, "> ");
            readUntil(idle, "> ");
            byte[] line = new byte[4097];
            Arrays.fill(line, (byte) 'a');
            oversized.getOutputStream().write(line);
            oversized.getOutputStream().flush();
            assertTrue(readUntil(oversized, "disconnecting.\r\n").contains("too long"));
            assertEquals(-1, oversized.getInputStream().read());
            server.close();
            while (idle.getInputStream().read() != -1) {
                // Drain any broadcast before EOF.
            }
        } finally {
            server.close();
            serverThread.join(3000);
        }
        assertFalse("Server thread did not stop", serverThread.isAlive());
        assertEquals(null, failure.get());
    }

    private static Socket connect(MudServer server) throws IOException {
        return connect(server.getPort());
    }

    private static Socket connect(int port) throws IOException {
        Socket socket = new Socket("127.0.0.1", port);
        socket.setSoTimeout(3000);
        return socket;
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
