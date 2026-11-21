package org.tinymire;

import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.List;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLServerSocket;

final class ListenerFactory {
    private ListenerFactory() {
    }

    static ServerSocket open(ServerConfig.ListenerConfig config) throws IOException {
        ServerSocket socket;
        if (config.tls == null) {
            socket = new ServerSocket();
        } else {
            socket = createTlsSocket(config.tls);
        }
        try {
            socket.bind(new InetSocketAddress(config.host, config.port));
            return socket;
        } catch (IOException | RuntimeException e) {
            try {
                socket.close();
            } catch (IOException closeError) {
                e.addSuppressed(closeError);
            }
            throw e;
        }
    }

    private static ServerSocket createTlsSocket(ServerConfig.TlsConfig config) throws IOException {
        char[] password = config.password.toCharArray();
        try {
            KeyStore store = KeyStore.getInstance(config.keyStoreType);
            try (InputStream input = Files.newInputStream(config.keyStore)) {
                store.load(input, password);
            }
            boolean hasKey = false;
            Enumeration<String> aliases = store.aliases();
            while (aliases.hasMoreElements()) {
                String alias = aliases.nextElement();
                if (store.isKeyEntry(alias) && store.getCertificateChain(alias) != null) {
                    hasKey = true;
                    break;
                }
            }
            if (!hasKey) {
                throw new IOException("TLS keystore contains no private key with a certificate chain: " + config.keyStore);
            }
            KeyManagerFactory managers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
            managers.init(store, password);
            SSLContext context = SSLContext.getInstance("TLS");
            context.init(managers.getKeyManagers(), null, null);
            SSLServerSocket socket = (SSLServerSocket) context.getServerSocketFactory().createServerSocket();
            List<String> protocols = new ArrayList<>();
            for (String protocol : socket.getEnabledProtocols()) {
                if (protocol.equals("TLSv1.2") || protocol.equals("TLSv1.3")) {
                    protocols.add(protocol);
                }
            }
            if (protocols.isEmpty()) {
                socket.close();
                throw new IOException("No enabled TLS 1.2 or 1.3 protocol available");
            }
            socket.setEnabledProtocols(protocols.toArray(new String[0]));
            return socket;
        } catch (GeneralSecurityException e) {
            throw new IOException("Unable to initialize TLS keystore " + config.keyStore, e);
        } finally {
            java.util.Arrays.fill(password, '\0');
        }
    }
}
