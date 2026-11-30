package org.tinymire;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;
import static org.junit.Assume.assumeTrue;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Paths;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

public class ExperimentalWorldIntegrationTest {
    private Connection admin;
    private String schema;
    private Database database;
    private ExperimentalWorld world;

    @Before
    public void createWorld() throws Exception {
        String path = System.getenv("TINYMIRE_SCHEMA_TEST_DATABASE_CONFIG");
        assumeTrue("Set TINYMIRE_SCHEMA_TEST_DATABASE_CONFIG for disposable schema tests",
                path != null && !path.isEmpty());
        DatabaseConfig config = DatabaseConfig.load(Paths.get(path));
        admin = new Database(config).connect();
        schema = "tinymire_movement_" + UUID.randomUUID().toString().replace("-", "");
        execute(admin, "CREATE SCHEMA " + schema);
        execute(admin, "SET search_path TO " + schema + ", public");
        execute(admin, resource("/db/schema.sql"));
        execute(admin, resource("/db/seed-new-world.sql"));
        database = new Database(config, schema + ",public");
        world = new ExperimentalWorld(database, new ExperimentalAuthorization());
    }

    @After
    public void cleanup() throws Exception {
        if (admin != null) {
            try {
                if (schema != null) {
                    execute(admin, "DROP SCHEMA IF EXISTS " + schema + " CASCADE");
                }
            } finally {
                admin.close();
            }
        }
    }

    @Test
    public void requiresExplicitFixtureAndDeniesUnsupportedActions() throws Exception {
        try {
            world.verify();
            fail("Missing experimental fixture must fail startup");
        } catch (SQLException expected) {
            assertTrue(expected.getMessage().contains("experimental_world"));
        }
        execute(admin, resource("/db/experimental-world.sql"));
        world.verify();
        ExperimentalAuthorization authorization = new ExperimentalAuthorization();
        UUID id = UUID.randomUUID();
        assertTrue(authorization.allows(id, id, "move"));
        assertFalse(authorization.allows(id, id, "delete"));
        execute(admin, """
            UPDATE object_properties SET prop_type='INTEGER', prop_text=NULL, prop_integer=1
            WHERE prop_path='/_/desc' AND object_id=(SELECT id FROM objects WHERE dbref=1)
            """);
        try {
            world.look();
            fail("A non-string description must be rejected");
        } catch (SQLException expected) {
            assertTrue(expected.getMessage().contains("STRING"));
        }
    }

    @Test
    public void refusesInvalidAmbiguousAndDeniedMovesWithoutChangingLocation() throws Exception {
        execute(admin, resource("/db/experimental-world.sql"));
        assertEquals(ExperimentalWorld.MoveResult.NOT_FOUND, world.move("unknown"));
        ExperimentalWorld denied = new ExperimentalWorld(database, (actor, target, action) -> false);
        assertEquals(ExperimentalWorld.MoveResult.DENIED, denied.move("north"));
        assertEquals("Start/Limbo", world.look().name());
        execute(admin, "DELETE FROM exit_links WHERE exit_id=(SELECT id FROM objects WHERE name='north')");
        assertEquals(ExperimentalWorld.MoveResult.UNAVAILABLE, world.move("north"));
        execute(admin, """
            INSERT INTO exit_links (exit_id, destination_kind, link_order)
            SELECT id, 'HOME', 0 FROM objects WHERE name='north';
            INSERT INTO exit_links (exit_id, destination_kind, link_order)
            SELECT id, 'HOME', 1 FROM objects WHERE name='north';
            """);
        assertEquals(ExperimentalWorld.MoveResult.UNAVAILABLE, world.move("north"));
        execute(admin, "DELETE FROM exit_links WHERE link_order=1");
        assertEquals(ExperimentalWorld.MoveResult.MOVED, world.move("north"));
        assertEquals("Start/Limbo", world.look().name());
        execute(admin, """
            UPDATE exit_links SET destination_kind='OBJECT',
                destination_id=(SELECT id FROM objects WHERE name='Wizard')
            WHERE exit_id=(SELECT id FROM objects WHERE name='north');
            """);
        assertEquals(ExperimentalWorld.MoveResult.UNAVAILABLE, world.move("north"));
        assertEquals("Start/Limbo", world.look().name());
        execute(admin, """
            BEGIN;
            INSERT INTO objects (object_type, name, owner_id, location_id)
            SELECT 'EXIT', 'north', owner_id, location_id FROM objects WHERE name='north';
            INSERT INTO exits (object_id)
            SELECT id FROM objects WHERE name='north' AND id NOT IN (SELECT object_id FROM exits);
            COMMIT;
            """);
        assertEquals(ExperimentalWorld.MoveResult.AMBIGUOUS, world.move("north"));
        assertEquals("Start/Limbo", world.look().name());
    }

    @Test(timeout = 15000)
    public void socketLookAndMovementPersistAcrossConnections() throws Exception {
        execute(admin, resource("/db/experimental-world.sql"));
        ServerConfig config = new ServerConfig(List.of(
                new ServerConfig.ListenerConfig("local", "127.0.0.1", 0, null)), 1, true);
        MudServer server = new MudServer(config, world);
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread serverThread = new Thread(() -> {
            try {
                server.serve();
            } catch (Throwable e) {
                failure.set(e);
            }
        });
        serverThread.start();
        try {
            try (Socket client = connect(server)) {
                String initial = readUntil(client, "> ");
                assertTrue(initial.contains("Persona: Explorer"));
                assertTrue(initial.contains("Room: Start/Limbo"));
                assertTrue(initial.contains("A quiet starting room with a path north."));
                assertTrue(initial.contains("Exits: north"));
                String garden = command(client, "go north");
                assertTrue(garden.contains("Room: Garden"));
                assertTrue(garden.contains("A small garden."));
                assertTrue(command(client, "look").contains("Exits: south"));
                assertTrue(command(client, "go nowhere").contains("No such exit"));
                assertTrue(command(client, "say hello").contains("Chat is not available"));
                client.getOutputStream().write("quit\r\n".getBytes(StandardCharsets.UTF_8));
                assertTrue(readUntil(client, "Goodbye!\r\n").contains("Goodbye!"));
                assertEquals(-1, client.getInputStream().read());
            }
            try (Socket client = connect(server)) {
                assertTrue(readUntil(client, "> ").contains("Room: Garden"));
                assertTrue(command(client, "go south").contains("Room: Start/Limbo"));
            }
        } finally {
            server.close();
            serverThread.join(3000);
        }
        assertFalse(serverThread.isAlive());
        assertEquals(null, failure.get());
    }

    @Test
    public void experimentalListenerRejectsNonLoopback() throws Exception {
        execute(admin, resource("/db/experimental-world.sql"));
        ServerConfig config = new ServerConfig(List.of(
                new ServerConfig.ListenerConfig("public", "0.0.0.0", 0, null)), 1, true);
        try {
            new MudServer(config, world);
            fail("Non-loopback listener must be rejected");
        } catch (IOException expected) {
            assertTrue(expected.getMessage().contains("loopback"));
        }
    }

    private static Socket connect(MudServer server) throws IOException {
        Socket socket = new Socket("127.0.0.1", server.getPort());
        socket.setSoTimeout(3000);
        return socket;
    }

    private static String command(Socket socket, String text) throws IOException {
        socket.getOutputStream().write((text + "\r\n").getBytes(StandardCharsets.UTF_8));
        socket.getOutputStream().flush();
        return readUntil(socket, "> ");
    }

    private static String readUntil(Socket socket, String suffix) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        while (true) {
            int value = socket.getInputStream().read();
            if (value == -1) {
                throw new IOException("Connection closed before " + suffix);
            }
            bytes.write(value);
            String text = bytes.toString(StandardCharsets.UTF_8);
            if (text.endsWith(suffix)) {
                return text;
            }
        }
    }

    private static void execute(Connection connection, String sql) throws SQLException {
        try (Statement statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }

    private static String resource(String name) throws IOException {
        try (InputStream input = ExperimentalWorldIntegrationTest.class.getResourceAsStream(name)) {
            if (input == null) {
                throw new IOException("Missing resource " + name);
            }
            return new String(input.readAllBytes(), StandardCharsets.UTF_8);
        }
    }
}
