package org.tinymire;

import java.io.IOException;
import java.nio.file.Paths;
import java.sql.SQLException;
import java.util.logging.Level;
import java.util.logging.Logger;

public final class Main {
    private static final Logger LOG = Logger.getLogger(Main.class.getName());

    private Main() {
    }

    public static void main(String[] args) {
        try {
            ServerConfig config = ServerConfig.load(args);
            DatabaseConfig databaseConfig = DatabaseConfig.load(
                    Paths.get(args.length == 2 ? args[1] : "database.properties"));
            Database database = new Database(databaseConfig);
            database.verifyConnection();
            LOG.info("PostgreSQL connection verified");
            ExperimentalWorld world = null;
            if (config.experimentalWorld) {
                world = new ExperimentalWorld(database, new ExperimentalAuthorization());
                world.verify();
                LOG.warning("Experimental world enabled: no authentication and permissive authorization");
            }
            final MudServer server = new MudServer(config, world);
            Runtime.getRuntime().addShutdownHook(new Thread(server::close, "shutdown"));
            for (int i = 0; i < config.listeners.size(); i++) {
                ServerConfig.ListenerConfig listener = config.listeners.get(i);
                LOG.info("Listening on " + listener.host + ":" + server.getPort(i)
                        + " (" + listener.name + (listener.tls == null ? ", plain" : ", TLS") + ")");
            }
            server.serve();
        } catch (IOException | SQLException | IllegalArgumentException e) {
            LOG.log(Level.SEVERE, "Unable to start or run the server", e);
            System.exit(1);
        }
    }
}
