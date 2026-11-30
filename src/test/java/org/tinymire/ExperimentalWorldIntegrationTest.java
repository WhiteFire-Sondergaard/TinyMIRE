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
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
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
    public void seedWorldIsUsableAndDeniesUnsupportedActions() throws Exception {
        world.verify();
        assertTrue(world.findPersona("Wizard").isPresent());
        assertTrue(world.findPersona("Explorer").isEmpty());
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
            world.look(actor());
            fail("A non-string description must be rejected");
        } catch (SQLException expected) {
            assertTrue(expected.getMessage().contains("STRING"));
        }
    }

    @Test
    public void refusesInvalidAmbiguousAndDeniedMovesWithoutChangingLocation() throws Exception {
        execute(admin, resource("/db/experimental-world.sql"));
        assertEquals(ExperimentalWorld.MoveResult.NOT_FOUND, world.move(actor(), "unknown"));
        ExperimentalWorld denied = new ExperimentalWorld(database, (actor, target, action) -> false);
        assertEquals(ExperimentalWorld.MoveResult.DENIED, denied.move(actor(), "north"));
        assertEquals("Start/Limbo", world.look(actor()).name());
        execute(admin, "DELETE FROM exit_links WHERE exit_id=(SELECT id FROM objects WHERE name='north')");
        assertEquals(ExperimentalWorld.MoveResult.UNAVAILABLE, world.move(actor(), "north"));
        execute(admin, """
            INSERT INTO exit_links (exit_id, destination_kind, link_order)
            SELECT id, 'HOME', 0 FROM objects WHERE name='north';
            INSERT INTO exit_links (exit_id, destination_kind, link_order)
            SELECT id, 'HOME', 1 FROM objects WHERE name='north';
            """);
        assertEquals(ExperimentalWorld.MoveResult.UNAVAILABLE, world.move(actor(), "north"));
        execute(admin, "DELETE FROM exit_links WHERE link_order=1");
        assertEquals(ExperimentalWorld.MoveResult.MOVED, world.move(actor(), "north"));
        assertEquals("Start/Limbo", world.look(actor()).name());
        execute(admin, """
            UPDATE exit_links SET destination_kind='OBJECT',
                destination_id=(SELECT id FROM objects WHERE name='Wizard')
            WHERE exit_id=(SELECT id FROM objects WHERE name='north');
            """);
        assertEquals(ExperimentalWorld.MoveResult.UNAVAILABLE, world.move(actor(), "north"));
        assertEquals("Start/Limbo", world.look(actor()).name());
        execute(admin, """
            BEGIN;
            INSERT INTO objects (object_type, name, owner_id, location_id)
            SELECT 'EXIT', 'north', owner_id, location_id FROM objects WHERE name='north';
            INSERT INTO exits (object_id)
            SELECT id FROM objects WHERE name='north' AND id NOT IN (SELECT object_id FROM exits);
            COMMIT;
            """);
        assertEquals(ExperimentalWorld.MoveResult.AMBIGUOUS, world.move(actor(), "north"));
        assertEquals(List.of("I don't know which one you mean."), world.examine(actor(), "north", ""));
        assertEquals("Start/Limbo", world.look(actor()).name());
    }

    @Test(timeout = 15000)
    public void socketLookAndMovementPersistAcrossConnections() throws Exception {
        execute(admin, resource("/db/experimental-world.sql"));
        execute(admin, "UPDATE objects SET name='Explorer Test' WHERE name='Explorer'");
        String roomId;
        try (Statement query = admin.createStatement();
                ResultSet rows = query.executeQuery("SELECT id FROM objects WHERE dbref=1")) {
            assertTrue(rows.next());
            roomId = rows.getString(1);
        }
        ServerConfig config = new ServerConfig(List.of(
                new ServerConfig.ListenerConfig("local", "127.0.0.1", 0, null)), 3);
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
            try (Socket client = connect(server); Socket other = connect(server);
                    Socket wizard = connect(server)) {
                String initial = readUntil(client, "\r\n> ");
                assertTrue(initial.contains("passwords are ignored"));
                readUntil(other, "\r\n> ");
                readUntil(wizard, "\r\n> ");
                assertTrue(command(client, "look").contains("Connect first"));
                assertTrue(command(client, "connect").contains("Usage:"));
                assertTrue(command(client, "connect Explorer").contains("Usage:"));
                assertTrue(command(client, "connect missing ignored").contains("Persona not found"));
                String connected = command(client, "connect explorer test arbitrary");
                assertTrue(connected.contains("Persona: Explorer Test"));
                assertTrue(connected.contains("Room: Start/Limbo"));
                assertTrue(connected.contains("A quiet starting room with a path north."));
                assertTrue(connected.contains("Exits: north"));
                assertTrue(command(other, "connect Explorer Test different").contains("Room: Start/Limbo"));
                assertTrue(command(wizard, "connect Wizard ignored").contains("Persona: Wizard"));
                assertTrue(command(client, "connect Wizard ignored").contains("Already connected"));
                assertTrue(command(client, "examine here").contains("Start/Limbo(#1RAL)"));
                assertTrue(command(client, "ex here").contains("Start/Limbo(#1RAL)"));
                assertTrue(command(client, "@e here").contains("Start/Limbo(#1RAL)"));
                assertTrue(command(client, "examine #1RAL").contains("Start/Limbo(#1RAL)"));
                assertTrue(command(client, "examine #" + roomId).contains("Start/Limbo(#1RAL)"));
                assertTrue(command(client, "examine north").contains("Destination: Garden(#5R)"));
                assertTrue(command(client, "@examine #1=/_/**").contains(
                        "str /_/desc:A quiet starting room with a path north."));
                assertTrue(command(client, "examine here=/[abc").contains("Invalid property pattern"));
                String garden = command(client, "go north");
                assertTrue(garden.contains("Room: Garden"));
                assertTrue(garden.contains("A small garden."));
                assertTrue(command(other, "look").contains("Room: Garden"));
                assertTrue(command(wizard, "look").contains("Room: Start/Limbo"));
                assertTrue(command(client, "look").contains("Exits: south"));
                assertTrue(command(client, "go nowhere").contains("No such exit"));
                assertTrue(command(client, "say hello").contains("Unknown command"));
                client.getOutputStream().write("quit\r\n".getBytes(StandardCharsets.UTF_8));
                assertTrue(readUntil(client, "Goodbye!\r\n").contains("Goodbye!"));
                assertEquals(-1, client.getInputStream().read());
                for (Socket remaining : List.of(other, wizard)) {
                    remaining.getOutputStream().write("quit\r\n".getBytes(StandardCharsets.UTF_8));
                    assertTrue(readUntil(remaining, "Goodbye!\r\n").contains("Goodbye!"));
                    assertEquals(-1, remaining.getInputStream().read());
                }
            }
            try (Socket client = connect(server)) {
                readUntil(client, "\r\n> ");
                assertTrue(command(client, "connect Explorer Test ignored").contains("Room: Garden"));
                assertTrue(command(client, "go south").contains("Room: Start/Limbo"));
            }
        } finally {
            server.close();
            serverThread.join(3000);
        }
        assertFalse(serverThread.isAlive());
        assertEquals(null, failure.get());
    }

    @Test(timeout = 15000)
    public void socketPropertyCommandsPreserveTypesValuesAndTreeBoundaries() throws Exception {
        execute(admin, resource("/db/experimental-world.sql"));
        MudServer server = new MudServer(new ServerConfig("127.0.0.1", 0, 1), world);
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread serverThread = new Thread(() -> {
            try {
                server.serve();
            } catch (Throwable e) {
                failure.set(e);
            }
        });
        serverThread.start();
        try (Socket client = connect(server)) {
            readUntil(client, "\r\n> ");
            assertTrue(command(client, "@set here=x:y").contains("Connect first"));
            command(client, "connect Explorer ignored");
            assertTrue(command(client, "@s here=Sample//Name/:  text:=  ").contains("Property set."));
            assertTrue(command(client, "ex here=/sample/name").contains("str /Sample/Name:  text:=  \r\n"));
            assertTrue(command(client, "@propset here=int:/SAMPLE/name:0").contains("Property set."));
            assertTrue(command(client, "ex here=/sample/name").contains("int /Sample/Name:0"));
            assertTrue(command(client, "@set here=zero:^0").contains("Property set."));
            assertTrue(command(client, "@propset here=boolean:enabled:false").contains("Property set."));
            assertTrue(command(client, "@propset here=float:rate:1.5").contains("Property set."));
            assertTrue(command(client, "@propset here=array:items:[1, \"two\"]").contains("Property set."));
            assertTrue(command(client, "@propset here=dict:data:{\"a\":\"b:c=d\"}").contains("Property set."));
            assertTrue(command(client, "@propset here=string:empty:").contains("Property set."));
            assertTrue(command(client, "@propset here=d:reference:#5R").contains("Property set."));
            String properties = command(client, "ex here=/**");
            assertTrue(properties.contains("int /zero:0"));
            assertTrue(properties.contains("bool /enabled:false"));
            assertTrue(properties.contains("flt /rate:1.5"));
            assertTrue(properties.contains("arr /items:[1, \"two\"]"));
            assertTrue(properties.contains("dict /data:{\"a\": \"b:c=d\"}"));
            assertTrue(properties.contains("str /empty:\r\n"));
            assertTrue(properties.contains("ref /reference:Garden(#5R)"));
            for (String invalid : List.of(
                    "@propset here=int:zero:not-a-number", "@propset here=int:zero:9223372036854775808",
                    "@propset here=float:rate:NaN", "@propset here=bool:enabled:maybe",
                    "@propset here=array:items:{}", "@propset here=dict:data:{bad}",
                    "@propset here=dbref:reference:#999", "@propset here=lock:x:me",
                    "@set here=WIZARD")) {
                assertTrue(invalid, command(client, invalid).contains("Invalid property:"));
            }
            assertTrue(command(client, "ex here=/zero").contains("int /zero:0"));
            assertTrue(command(client, "ex here=/reference").contains("Garden(#5R)"));
            command(client, "@set here=/Case:parent");
            command(client, "@set here=/case/child:child");
            command(client, "@set here=/case_more:sibling");
            command(client, "@propset here=clear:/case");
            assertTrue(command(client, "ex here=/case").toLowerCase(Locale.ROOT).contains("dir /case/:(no value)"));
            assertTrue(command(client, "ex here=/case/**").toLowerCase(Locale.ROOT)
                    .contains("str /case/child:child"));
            command(client, "@set here=/Case:parent");
            assertTrue(command(client, "@propset here=erase:/cAsE").contains("Property tree removed."));
            assertTrue(command(client, "ex here=/case/**").contains("0 properties listed."));
            assertTrue(command(client, "ex here=/case_more").contains("sibling"));
            command(client, "@set here=/a_b/child:remove");
            command(client, "@set here=/axb/child:keep");
            command(client, "@set here=/p%q/child:remove");
            command(client, "@set here=/pZq/child:keep");
            command(client, "@set here=/a_b:");
            command(client, "@propset here=erase:/p%q");
            assertTrue(command(client, "ex here=/axb/**").contains("keep"));
            assertTrue(command(client, "ex here=/pZq/**").contains("keep"));
            command(client, "@set here=/_/desc:");
            command(client, "@set here=/_/DESC:Changed room");
            assertTrue(command(client, "look").contains("Changed room"));
            assertTrue(command(client, "ex here").contains("Changed room"));
            command(client, "@set here=/@protected:value");
            assertTrue(command(client, "@set here=:clear").contains("All properties removed."));
            assertTrue(command(client, "ex here=/**").contains("0 properties listed."));
        } finally {
            server.close();
            serverThread.join(3000);
        }
        assertFalse(serverThread.isAlive());
        assertEquals(null, failure.get());
    }

    @Test
    public void propertyAuthorizationReceivesThePathAndOperation() throws Exception {
        execute(admin, resource("/db/experimental-world.sql"));
        UUID actor = actor();
        List<String> requests = new java.util.ArrayList<>();
        WorldAuthorization policy = new WorldAuthorization() {
            @Override
            public boolean allows(UUID subject, UUID target, String action) {
                return true;
            }

            @Override
            public boolean allowsProperty(UUID subject, UUID target, String path, String action) {
                requests.add(path + ":" + action);
                return false;
            }
        };
        ExperimentalWorld denied = new ExperimentalWorld(database, policy);
        for (String input : List.of("here=foo:value", "here=foo:", "here=:clear")) {
            assertEquals("Permission denied.", denied.changeProperty(actor, PropertyCommand.parse(input, false)));
        }
        assertEquals("Permission denied.",
                denied.changeProperty(actor, PropertyCommand.parse("here=clear:foo", true)));
        assertEquals(List.of("/foo:set_property", "/foo:delete_property_tree",
                ":clear_properties", "/foo:delete_property_value"), requests);
        assertEquals(List.of("0 properties listed."), world.examine(actor, "here", "/foo/**"));
    }

    @Test
    public void personaLookupRejectsInactiveAndAmbiguousNames() throws Exception {
        execute(admin, resource("/db/experimental-world.sql"));
        assertEquals(actor(), world.findPersona("eXpLoReR").orElseThrow());
        execute(admin, "UPDATE personas SET is_active=false WHERE object_id=(SELECT id FROM objects WHERE name='Explorer')");
        assertTrue(world.findPersona("Explorer").isEmpty());
        try {
            world.look(actor());
            fail("Inactive personas cannot use existing sessions");
        } catch (SQLException expected) {
            assertTrue(expected.getMessage().contains("inactive"));
        }
        execute(admin, "UPDATE personas SET is_active=true WHERE object_id=(SELECT id FROM objects WHERE name='Explorer')");
        execute(admin, "UPDATE users SET is_active=false WHERE object_id=(SELECT owner_id FROM objects WHERE name='Explorer')");
        assertTrue(world.findPersona("Explorer").isEmpty());
        try {
            world.move(actor(), "north");
            fail("Personas with inactive owners cannot use existing sessions");
        } catch (SQLException expected) {
            assertTrue(expected.getMessage().contains("inactive"));
        }
        execute(admin, "UPDATE users SET is_active=true WHERE object_id=(SELECT owner_id FROM objects WHERE name='Explorer')");
        execute(admin, """
            BEGIN;
            INSERT INTO objects (object_type, name, owner_id, location_id)
              SELECT 'PERSONA', 'explorer', owner_id, location_id FROM objects WHERE name='Explorer';
            INSERT INTO personas (object_id, home_id)
              SELECT id, location_id FROM objects WHERE name='explorer';
            COMMIT
            """);
        assertTrue(world.findPersona("Explorer").isEmpty());
    }

    @Test
    public void concurrentMovesFromSharedPersonaUseCurrentLocation() throws Exception {
        execute(admin, resource("/db/experimental-world.sql"));
        UUID actor = actor();
        CountDownLatch start = new CountDownLatch(1);
        try (var workers = Executors.newFixedThreadPool(2)) {
            Future<World.MoveResult> first = workers.submit(() -> {
                start.await();
                return world.move(actor, "north");
            });
            Future<World.MoveResult> second = workers.submit(() -> {
                start.await();
                return world.move(actor, "north");
            });
            start.countDown();
            List<World.MoveResult> results = List.of(first.get(), second.get());
            assertEquals(1, results.stream().filter(result -> result == World.MoveResult.MOVED).count());
            assertEquals(1, results.stream().filter(result -> result == World.MoveResult.NOT_FOUND).count());
            assertEquals("Garden", world.look(actor).name());
        }
    }

    @Test
    public void experimentalListenerRejectsNonLoopback() throws Exception {
        execute(admin, resource("/db/experimental-world.sql"));
        ServerConfig config = new ServerConfig(List.of(
                new ServerConfig.ListenerConfig("public", "0.0.0.0", 0, null)), 1);
        try {
            new MudServer(config, world);
            fail("Non-loopback listener must be rejected");
        } catch (IOException expected) {
            assertTrue(expected.getMessage().contains("loopback"));
        }
    }

    @Test
    public void examineShowsObjectAndLegacyStylePropertyListings() throws Exception {
        execute(admin, resource("/db/experimental-world.sql"));
        execute(admin, """
            UPDATE objects SET flags=ARRAY['LINK_OK','ABODE']::object_flag_enum[] WHERE name='Garden';
            UPDATE objects SET flags=ARRAY['WIZARD','DARK']::object_flag_enum[] WHERE name='north';
            INSERT INTO object_properties (object_id, prop_path, prop_type, prop_text)
              SELECT id, '/_prefs/color', 'STRING', 'blue' FROM objects WHERE dbref=1;
            INSERT INTO object_properties (object_id, prop_path, prop_type, prop_integer)
              SELECT id, '/_prefs/deep/count', 'INTEGER', 3 FROM objects WHERE dbref=1;
            INSERT INTO object_properties (object_id, prop_path, prop_type, prop_reference_id)
              SELECT id, '/target', 'REFERENCE', (SELECT id FROM objects WHERE name='Garden')
              FROM objects WHERE dbref=1;
            INSERT INTO object_properties (object_id, prop_path, prop_type, prop_text)
              SELECT id, '/both', 'STRING', 'parent value' FROM objects WHERE dbref=1;
            INSERT INTO object_properties (object_id, prop_path, prop_type, prop_text)
              SELECT id, '/both/child', 'STRING', 'child value' FROM objects WHERE dbref=1;
            """);
        List<String> details = world.examine(actor(), "here", "");
        assertTrue(details.get(0).contains("Start/Limbo(#1RAL)"));
        assertTrue(details.get(0).contains("Parent: Global Environment(#0R)"));
        assertTrue(details.contains("A quiet starting room with a path north."));
        assertTrue(details.contains("Exits:"));
        assertTrue(details.contains("north(#8EDW)"));
        assertTrue(details.contains("Explorer(#7P)"));
        assertTrue(details.stream().anyMatch(line -> line.startsWith("UUID: ")));
        assertEquals(details, world.examine(actor(), "#1", ""));
        String roomId;
        try (Statement query = admin.createStatement();
                ResultSet rows = query.executeQuery("SELECT id FROM objects WHERE dbref=1")) {
            assertTrue(rows.next());
            roomId = rows.getString(1);
        }
        assertEquals(details, world.examine(actor(), "#" + roomId, ""));
        assertEquals(List.of("I don't see that here."), world.examine(actor(), roomId, ""));
        assertTrue(world.examine(actor(), "me", "").get(0).contains("Owner: (account hidden)"));
        assertTrue(world.examine(actor(), "me", "").contains("Home: Start/Limbo(#1RAL)"));
        assertEquals(List.of("I don't see that here."), world.examine(actor(), "#3", ""));
        assertEquals(List.of("I don't see that here."), world.examine(actor(), "#99999", ""));
        assertTrue(world.examine(actor(), "north", "").contains("Destination: Garden(#5RAL)"));

        List<String> root = world.examine(actor(), "here", "/");
        assertTrue(root.contains("dir /_/:(no value)"));
        assertTrue(root.contains("dir /_prefs/:(no value)"));
        assertTrue(root.contains("ref /target:Garden(#5RAL)"));
        assertFalse(root.stream().anyMatch(line -> line.contains("color")));
        assertTrue(root.contains("str /both/:parent value"));
        assertEquals("4 properties listed.", root.getLast());

        assertEquals(List.of("str /_/desc:A quiet starting room with a path north.", "1 property listed."),
                world.examine(actor(), "#1", "/_/"));
        assertEquals(List.of("dir /_prefs/:(no value)", "1 property listed."),
                world.examine(actor(), "#1", "/_pref*"));
        assertEquals(List.of("str /_prefs/color:blue", "dir /_prefs/deep/:(no value)",
                "int /_prefs/deep/count:3", "3 properties listed."), world.examine(actor(), "#1", "/_prefs/**"));
        assertEquals(List.of("str /both/:parent value", "1 property listed."),
                world.examine(actor(), "#1", "/both"));
        assertEquals(List.of("0 properties listed."), world.examine(actor(), "#1", "/nope/**"));
        ExperimentalWorld denied = new ExperimentalWorld(database, (actor, target, action) -> false);
        assertEquals(List.of("Permission denied."), denied.examine(actor(), "#1", "/**"));
    }

    @Test
    public void examineDistinguishesPrefixedReferencesFromUuidShapedNames() throws Exception {
        execute(admin, resource("/db/experimental-world.sql"));
        String exitId;
        try (Statement query = admin.createStatement();
                ResultSet rows = query.executeQuery("SELECT id FROM objects WHERE name='north'")) {
            assertTrue(rows.next());
            exitId = rows.getString(1);
        }
        execute(admin, """
            BEGIN;
            INSERT INTO objects (object_type, name, owner_id, location_id)
              SELECT 'EXIT', id::text, owner_id, location_id FROM objects WHERE name='north';
            INSERT INTO objects (object_type, name, owner_id, location_id)
              SELECT 'EXIT', '#not-a-reference', owner_id, location_id FROM objects WHERE name='north';
            INSERT INTO objects (id, object_type, name, owner_id, location_id)
              SELECT '00000000-0000-0000-0000-000000000123'::uuid, 'EXIT',
                     'numeric uuid', owner_id, location_id FROM objects WHERE name='north';
            INSERT INTO exits (object_id)
              SELECT id FROM objects WHERE name IN
                ((SELECT id::text FROM objects WHERE name='north'), '#not-a-reference', 'numeric uuid');
            COMMIT
            """);
        assertEquals(world.examine(actor(), "north", ""), world.examine(actor(), "#" + exitId.toUpperCase(Locale.ROOT), ""));
        assertEquals(world.examine(actor(), "#8", ""), world.examine(actor(), "#" + exitId, ""));
        assertEquals(world.examine(actor(), "#1", ""), world.examine(actor(), "#1RAL", ""));
        assertEquals(world.examine(actor(), "#1", ""), world.examine(actor(), "#1WrongM2", ""));
        assertEquals(world.examine(actor(), "#0", ""), world.examine(actor(), "#0R", ""));
        assertEquals(List.of("I don't see that here."), world.examine(actor(), "#999999P", ""));
        assertTrue(world.examine(actor(), exitId, "").get(0).startsWith(exitId + "(#10E)"));
        assertTrue(world.examine(actor(), "#00000000-0000-0000-0000-000000000123", "")
                .get(0).startsWith("numeric uuid("));
        for (String invalid : List.of("#", "#not-a-reference", "#1-2-3-4-5", "#1RAL-",
                "#1_", "#9223372036854775808P")) {
            assertEquals(List.of("Invalid object reference."), world.examine(actor(), invalid, ""));
        }
        assertEquals(List.of("I don't see that here."),
                world.examine(actor(), "#00000000-0000-0000-0000-000000000000", ""));
    }

    @Test
    public void examineShowsTypedAndDanglingPropertiesWithoutExposingAccounts() throws Exception {
        execute(admin, resource("/db/experimental-world.sql"));
        String oldExit;
        try (Statement query = admin.createStatement();
                ResultSet rows = query.executeQuery("SELECT id FROM objects WHERE name='north'")) {
            assertTrue(rows.next());
            oldExit = rows.getString(1);
        }
        execute(admin, """
            INSERT INTO object_properties (object_id, prop_path, prop_type, prop_float)
              SELECT id, '/types/float', 'FLOAT', 1.5 FROM objects WHERE dbref=1;
            INSERT INTO object_properties (object_id, prop_path, prop_type, prop_boolean)
              SELECT id, '/types/boolean', 'BOOLEAN', false FROM objects WHERE dbref=1;
            INSERT INTO object_properties (object_id, prop_path, prop_type, prop_json)
              SELECT id, '/types/array', 'ARRAY', '[1, 2]'::jsonb FROM objects WHERE dbref=1;
            INSERT INTO object_properties (object_id, prop_path, prop_type, prop_json)
              SELECT id, '/types/map', 'DICTIONARY', '{"a": 1}'::jsonb FROM objects WHERE dbref=1;
            INSERT INTO object_properties (object_id, prop_path, prop_type, prop_reference_id)
              SELECT id, '/types/old', 'REFERENCE', (SELECT id FROM objects WHERE name='north')
              FROM objects WHERE dbref=1;
            INSERT INTO object_properties (object_id, prop_path, prop_type, prop_reference_id)
              SELECT id, '/types/account', 'REFERENCE', (SELECT id FROM objects WHERE dbref=3)
              FROM objects WHERE dbref=1;
            SELECT recycle_world_object((SELECT id FROM objects WHERE name='north'));
            """);
        assertEquals(List.of("ref /types/account:(account hidden)", "arr /types/array:[1, 2]",
                "bool /types/boolean:false", "flt /types/float:1.5", "dict /types/map:{\"a\": 1}",
                "ref /types/old:" + oldExit + " (missing)", "6 properties listed."),
                world.examine(actor(), "here", "/types/**"));
    }

    private static Socket connect(MudServer server) throws IOException {
        Socket socket = new Socket("127.0.0.1", server.getPort());
        socket.setSoTimeout(3000);
        return socket;
    }

    private UUID actor() throws SQLException {
        try (Statement query = admin.createStatement();
                ResultSet rows = query.executeQuery("SELECT id FROM objects WHERE name='Explorer'")) {
            if (!rows.next()) {
                throw new SQLException("Test persona is missing");
            }
            return rows.getObject(1, UUID.class);
        }
    }

    private static String command(Socket socket, String text) throws IOException {
        socket.getOutputStream().write((text + "\r\n").getBytes(StandardCharsets.UTF_8));
        socket.getOutputStream().flush();
        return readUntil(socket, "\r\n> ");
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
