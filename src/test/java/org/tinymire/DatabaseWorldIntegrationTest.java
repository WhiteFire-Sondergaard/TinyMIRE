package org.tinymire;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;
import static org.junit.Assume.assumeTrue;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.casbin.jcasbin.main.Enforcer;
import org.casbin.jcasbin.model.Model;
import org.graalvm.polyglot.PolyglotException;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

public class DatabaseWorldIntegrationTest {
    private Connection admin;
    private String schema;
    private Database database;
    private DatabaseWorld world;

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
        String luaLibrary = System.getProperty("tinymire.lua.testLibrary");
        ServerConfig.ScriptConfig scripting = luaLibrary == null || luaLibrary.isBlank()
                ? ServerConfig.ScriptConfig.defaults()
                : new ServerConfig.ScriptConfig(128, 16, Path.of(luaLibrary));
        world = new DatabaseWorld(database, new DatabaseAuthorization(),
                ServerConfig.AuthenticationConfig.defaults(), scripting);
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
        assertTrue(world.authenticate("Wizard", "anything", InetAddress.getByName("192.0.2.1")).isEmpty());
        assertTrue(world.findPersona("Wizard").isPresent());
        assertTrue(world.findPersona("Explorer").isEmpty());
        loadFixture();
        world.verify();
        DatabaseAuthorization authorization = new DatabaseAuthorization();
        UUID id = UUID.randomUUID();
        assertTrue(authorization.allows(id, id, "move"));
        assertFalse(authorization.allows(id, id, "delete"));
        execute(admin, """
            UPDATE object_properties SET prop_type='INTEGER', prop_text=NULL, prop_integer=1
            WHERE prop_path='/_/de' AND object_id=(SELECT id FROM objects WHERE dbref=1)
            """);
        try {
            world.look(actor());
            fail("A non-string description must be rejected");
        } catch (SQLException expected) {
            assertTrue(expected.getMessage().contains("STRING"));
        }
    }

    @Test
    public void permissionInspectionShowsDirectAndIndirectRulesWithRedaction() throws Exception {
        loadFixture();
        UUID wizard = objectId("Wizard");
        UUID explorer = actor();
        execute(admin, """
                INSERT INTO objects (dbref, object_type, name, owner_id)
                VALUES (50, 'GROUP', 'Inspection team', '%s');
                INSERT INTO groups (object_id) SELECT id FROM objects WHERE dbref=50;
                INSERT INTO objects (dbref, object_type, name, owner_id, flags)
                SELECT 51, 'THING', 'Inspection object', id, ARRAY['LINK_OK']::object_flag_enum[]
                FROM objects WHERE dbref=50;
                INSERT INTO things (object_id, home_id)
                SELECT id, (SELECT id FROM objects WHERE dbref=1) FROM objects WHERE dbref=51;
                """.formatted(explorer));
        world.capabilityCommand(wizard, "grant", "Explorer", "policy.manage group:#50");
        world.capabilityCommand(wizard, "grant", "Explorer", "script.publish_delegated global");
        world.capabilityCommand(wizard, "grant", "Wizard", "script.approve_library global");
        world.capabilityCommand(wizard, "objectgrant", "#51", "exit.destination Explorer");
        world.capabilityCommand(wizard, "typeobjectgrant", "THING", "link.destination *");
        world.capabilityCommand(wizard, "typegrant", "THING", "build.create global");
        world.capabilityCommand(wizard, "propgrant", "#51", "read Explorer exact /_sample");
        world.capabilityCommand(wizard, "propdelegate", "Explorer",
                "read object:#51 object:Explorer exact normal /_sample");
        world.capabilityCommand(wizard, "typepropgrant", "THING", "read * exact restricted /@secret");
        world.capabilityCommand(wizard, "propgrant", "#0", "read Explorer exact /_private");
        world.capabilityCommand(explorer, "remotelook", "#51", "deny");
        String ownerRule = world.capabilityCommand(explorer, "gatecreate", "envprop",
                "accept consumer object:me object:#51 exact /_weather deny").getFirst().split(" ")[3];

        List<String> capabilities = world.capabilityCommand(explorer, "inspect", "#51", "capability");
        assertTrue(capabilities.stream().anyMatch(line -> line.contains("indirect capability grant")
                && line.contains("group=#50")));
        assertTrue(capabilities.stream().anyMatch(line -> line.contains("indirect capability grant")
                && line.contains("script.publish_delegated") && line.contains("scope=global")));
        assertFalse(capabilities.stream().anyMatch(line -> line.contains("script.approve_library")));
        assertTrue(capabilities.stream().anyMatch(line -> line.contains("direct object capability")
                && line.contains("exit.destination")));
        assertTrue(capabilities.stream().anyMatch(line -> line.contains("indirect object type default")
                && line.contains("link.destination")));
        assertTrue(capabilities.stream().anyMatch(line -> line.contains("indirect principal type default")
                && line.contains("build.create")));
        assertTrue(capabilities.stream().anyMatch(line -> line.contains("direct flag mapping")
                && line.contains("LINK_OK")));
        assertTrue(world.capabilityCommand(wizard, "inspect", "#51", "capability").stream()
                .anyMatch(line -> line.contains("script.approve_library")));
        world.capabilityCommand(wizard, "typerevoke", "THING", "build.create global");
        assertFalse(world.capabilityCommand(explorer, "inspect", "#51", "capability").stream()
                .anyMatch(line -> line.contains("principal type default") && line.contains("build.create")));

        List<String> properties = world.capabilityCommand(explorer, "inspect", "#51", "property");
        assertTrue(properties.stream().anyMatch(line -> line.contains("direct property grant")
                && line.contains("/_sample")));
        assertTrue(properties.stream().anyMatch(line -> line.contains("direct property delegation")
                && line.contains("/_sample")));
        assertTrue(properties.stream().anyMatch(line -> line.contains("indirect property type default")
                && line.contains("path=(hidden)")));
        assertFalse(properties.stream().anyMatch(line -> line.contains("/@secret")));
        List<String> self = world.capabilityCommand(explorer, "inspect", "me", "property");
        assertTrue(self.stream().anyMatch(line -> line.contains("target=(hidden)") && line.contains("path=(hidden)")));
        assertFalse(self.stream().anyMatch(line -> line.contains("/_private")));
        assertTrue(world.capabilityCommand(wizard, "inspect", "#51", "property").stream()
                .anyMatch(line -> line.contains("/@secret")));

        List<String> groupGates = world.capabilityCommand(explorer, "inspect", "#50", "gate");
        assertTrue(groupGates.stream().anyMatch(line -> line.startsWith("indirect ") && line.contains(ownerRule)));
        List<String> gates = world.capabilityCommand(explorer, "inspect", "#51", "gate");
        assertTrue(gates.stream().anyMatch(line -> line.contains("direct object policy look.remote=deny")));
        assertTrue(gates.stream().anyMatch(line -> line.contains("Envprop defaults:")));
        assertTrue(gates.stream().anyMatch(line -> line.contains("not an access decision")));
        world.capabilityCommand(explorer, "requestname", "me", "deny");
        world.capabilityCommand(wizard, "requestdefault", "name", "deny");
        assertTrue(world.capabilityCommand(explorer, "inspect", "me", "gate").stream()
                .anyMatch(line -> line.contains("requester-name=deny site-default=deny")));
        List<String> examined = world.examine(explorer, "#51", "");
        assertTrue(examined.stream().anyMatch(line -> line.contains("direct object capability")));
        assertTrue(examined.stream().anyMatch(line -> line.contains("direct property grant")));
        assertTrue(examined.stream().anyMatch(line -> line.contains("look.remote=deny")));
        assertFalse(examined.stream().anyMatch(line -> line.contains("/@secret")));
        assertThrows(IllegalArgumentException.class, () -> world.capabilityCommand(explorer, "inspect", "#1", ""));
        execute(admin, "UPDATE objects SET owner_id='" + wizard + "' WHERE dbref=50");
        assertFalse(world.capabilityCommand(wizard, "inspect", "#50", "gate").stream()
                .anyMatch(line -> line.contains(ownerRule)));
    }

    @Test
    public void permissionInspectionPaginatesEachSection() throws Exception {
        loadFixture();
        UUID explorer = actor();
        execute(admin, """
                INSERT INTO policy_gate_rules
                  (policy_name, rule_kind, authority, consumer_kind, source_kind, prop_path, subtree, effect)
                SELECT 'envprop', 'PUBLISH', 'SITE', 'ANY', 'ANY', '/inspection/'||n, false, 'allow'
                FROM generate_series(1, 55) n;
                INSERT INTO property_type_defaults
                  (target_type, recipient_kind, operation, prop_path, subtree, restricted, granted_by)
                SELECT 'PERSONA', 'PUBLIC', 'READ', '/inspection/'||n, false, false, '%s'
                FROM generate_series(1, 55) n;
                INSERT INTO objects (dbref, object_type, name, owner_id)
                SELECT 1000+n, 'THING', 'Inspection recipient '||n, '%s' FROM generate_series(1, 55) n;
                INSERT INTO things (object_id, home_id)
                SELECT id, (SELECT id FROM objects WHERE dbref=1) FROM objects WHERE dbref BETWEEN 1001 AND 1055;
                INSERT INTO object_capability_policies (object_id, capability, principal_id)
                SELECT '%s', 'object.read_identity', id FROM objects WHERE dbref BETWEEN 1001 AND 1055;
                """.formatted(explorer, explorer, explorer));
        List<String> preview = world.capabilityCommand(explorer, "inspect", "me", "");
        assertEquals(5, preview.stream().filter(line -> line.contains("property type default")).count());
        assertTrue(preview.stream().anyMatch(line -> line.contains("offset 5")));
        for (String section : List.of("property", "gate")) {
            List<String> first = world.capabilityCommand(explorer, "inspect", "me", section);
            List<String> second = world.capabilityCommand(explorer, "inspect", "me", section + " 50");
            String marker = section.equals("gate") ? " publish site " : "property type default";
            assertEquals(50, first.stream().filter(line -> line.contains(marker)).count());
            assertEquals(5, second.stream().filter(line -> line.contains(marker)).count());
            assertTrue(first.stream().anyMatch(line -> line.contains("offset 50")));
            assertFalse(second.stream().anyMatch(line -> line.contains("offset 100")));
        }
        List<String> firstCapabilities = world.capabilityCommand(explorer, "inspect", "me", "capability");
        List<String> secondCapabilities = world.capabilityCommand(explorer, "inspect", "me", "capability 50");
        long firstRules = firstCapabilities.stream().filter(line -> line.contains("object capability")).count();
        long secondRules = secondCapabilities.stream().filter(line -> line.contains("object capability")).count();
        assertEquals(55, firstRules + secondRules);
        assertTrue(firstRules > 0 && secondRules > 0);
        assertTrue(firstCapabilities.stream().anyMatch(line -> line.contains("offset 50")));
        assertThrows(IllegalArgumentException.class, () -> world.capabilityCommand(explorer, "inspect", "me", "gate -1"));
    }

    @Test
    public void envpropGateManagementRequiresAuthorityAndAnOpenedPath() throws Exception {
        loadFixture();
        UUID wizard = objectId("Wizard");
        UUID explorer = actor();
        String sourceRule = "source source * object:me tree /_open/~managed allow";
        assertThrows(IllegalArgumentException.class,
                () -> world.capabilityCommand(explorer, "gatecreate", "envprop", sourceRule));
        assertThrows(IllegalArgumentException.class, () -> world.capabilityCommand(explorer, "gatecreate",
                "envprop", "publish site * * tree /_open allow"));
        String siteRule = world.capabilityCommand(wizard, "gatecreate", "envprop",
                "publish site * * tree /_open allow").getFirst().split(" ")[3];
        assertThrows(IllegalArgumentException.class,
                () -> world.capabilityCommand(explorer, "gaterevoke", siteRule, ""));
        assertThrows(IllegalArgumentException.class, () -> world.capabilityCommand(explorer, "gatecreate",
                "envprop", "source source * object:me tree /_openly allow"));
        world.capabilityCommand(wizard, "gatecreate", "envprop", "publish site * * exact /_exact allow");
        world.capabilityCommand(explorer, "gatecreate", "envprop",
                "source source * object:me exact /_EXACT allow");
        assertThrows(IllegalArgumentException.class, () -> world.capabilityCommand(explorer, "gatecreate",
                "envprop", "source source * object:me tree /_exact allow"));
        assertThrows(IllegalArgumentException.class, () -> world.capabilityCommand(explorer, "gatecreate",
                "envprop", "source source * object:me tree /_open/@private allow"));
        assertThrows(IllegalArgumentException.class, () -> world.capabilityCommand(explorer, "gatecreate",
                "envprop", "accept consumer object:me * tree /_open mandatory_allow"));
        world.capabilityCommand(wizard, "gatecreate", "envprop",
                "publish site * * exact /_open/blocked deny");
        assertThrows(IllegalArgumentException.class, () -> world.capabilityCommand(explorer, "gatecreate",
                "envprop", "source source * object:me exact /_open/blocked allow"));
        assertThrows(IllegalArgumentException.class, () -> world.capabilityCommand(explorer, "gatecreate",
                "envprop", "source source * object:me tree /_open allow"));
        String created = world.capabilityCommand(explorer, "gatecreate", "envprop", sourceRule).getFirst();
        String id = created.split(" ")[3];
        assertTrue(created.contains("saved"));
        assertTrue(world.capabilityCommand(explorer, "gatecreate", "envprop",
                "source source * object:me tree /_OPEN/~MANAGED allow").getFirst().contains(id));
        assertThrows(IllegalArgumentException.class, () -> world.capabilityCommand(explorer, "gatecreate",
                "envprop", "source source * object:#1 exact /_open/weather allow"));
        world.capabilityCommand(explorer, "gatecreate", "envprop",
                "accept consumer object:me object:#1 exact /_OPEN/weather deny");
        world.capabilityCommand(wizard, "gatecreate", "envprop",
                "accept site object:#" + dbref(explorer) + " * exact /_open/weather mandatory_allow");
        world.capabilityCommand(wizard, "gatecreate", "envprop",
                "accept site object:#" + dbref(explorer) + " object:#0 exact /_hiddenpath allow");
        List<String> listed = world.capabilityCommand(explorer, "gatelist", "me", "");
        assertTrue(listed.stream().anyMatch(line -> line.contains(id) && line.contains("/_open/~managed")));
        assertTrue(listed.stream().anyMatch(line -> line.contains("mandatory_allow")));
        assertTrue(listed.stream().anyMatch(line -> line.contains("object:(hidden)") && line.contains("(hidden)")));
        assertFalse(listed.stream().anyMatch(line -> line.contains("/_hiddenpath")));
        List<String> examined = world.examine(explorer, "me", "");
        assertTrue(examined.stream().anyMatch(line -> line.contains(id)));
        assertFalse(examined.stream().anyMatch(line -> line.contains("/_hiddenpath")));
        assertThrows(IllegalArgumentException.class,
                () -> world.capabilityCommand(explorer, "gatelist", "#1", ""));
        world.capabilityCommand(wizard, "grant", "#" + explorer, "policy.manage object:#1");
        String delegated = world.capabilityCommand(explorer, "gatecreate", "envprop",
                "source source * object:#1 exact /_open/weather allow").getFirst().split(" ")[3];
        assertTrue(world.capabilityCommand(explorer, "gatelist", "#1", "").stream()
                .anyMatch(line -> line.contains(delegated) && line.contains("(hidden)")));
        world.capabilityCommand(wizard, "revoke", "#" + explorer, "policy.manage object:#1");
        assertThrows(IllegalArgumentException.class,
                () -> world.capabilityCommand(explorer, "gaterevoke", delegated, ""));
        assertThrows(IllegalArgumentException.class,
                () -> world.capabilityCommand(wizard, "gaterevoke", id, "unexpected"));
        assertEquals(List.of("Envprop gate rule revoked."),
                world.capabilityCommand(explorer, "gaterevoke", id, ""));
        assertTrue(world.capabilityCommand(wizard, "auditobject", "Explorer", "").stream()
                .anyMatch(line -> line.contains(id) && line.contains("POLICY_GATE")));
        try (PreparedStatement query = admin.prepareStatement("""
                SELECT count(*) FROM capability_grant_history
                WHERE source_kind='POLICY_GATE' AND source_id=? AND event IN ('GRANT', 'REVOKE')
                """)) {
            query.setObject(1, UUID.fromString(id));
            try (ResultSet rows = query.executeQuery()) {
                rows.next();
                assertEquals(2, rows.getInt(1));
            }
        }
    }

    @Test
    public void mpiExecutionGatesSeparatePoliciesAndRequireBothSides() throws Exception {
        loadFixture();
        UUID wizard = objectId("Wizard");
        UUID explorer = actor();
        UUID room = objectId("Start/Limbo");
        long roomRef = dbref(room);
        assertTrue(ExecutionPropertyGate.allows(admin, ExecutionPropertyGate.Policy.PROPERTY,
                explorer, explorer, explorer, "/@private"));
        assertFalse(ExecutionPropertyGate.allows(admin, ExecutionPropertyGate.Policy.PROPERTY,
                explorer, explorer, room, "/code/@private"));
        assertThrows(IllegalArgumentException.class, () -> world.capabilityCommand(wizard, "gatecreate",
                "mpi.property", "source source * object:#" + roomRef + " tree /code allow"));
        world.capabilityCommand(wizard, "gatecreate", "mpi.property", "publish site * * tree /code allow");
        assertThrows(IllegalArgumentException.class, () -> world.capabilityCommand(explorer, "gatecreate",
                "mpi.property", "source source * object:#" + roomRef + " exact /code/delegated allow"));
        world.capabilityCommand(wizard, "grant", "#" + explorer, "policy.manage object:#" + roomRef);
        String delegated = world.capabilityCommand(explorer, "gatecreate", "mpi.property",
                "source source * object:#" + roomRef + " exact /code/delegated allow").getFirst().split(" ")[3];
        world.capabilityCommand(wizard, "revoke", "#" + explorer, "policy.manage object:#" + roomRef);
        assertThrows(IllegalArgumentException.class, () -> world.capabilityCommand(explorer, "gaterevoke",
                delegated, ""));
        world.capabilityCommand(wizard, "gaterevoke", delegated, "");
        world.capabilityCommand(wizard, "gatecreate", "mpi.property",
                "source source * object:#" + roomRef + " tree /code allow");
        assertFalse(ExecutionPropertyGate.allows(admin, ExecutionPropertyGate.Policy.PROPERTY,
                explorer, explorer, room, "/code/@private"));
        world.capabilityCommand(explorer, "gatecreate", "mpi.property",
                "accept consumer object:me object:#" + roomRef + " tree /code allow");
        assertTrue(ExecutionPropertyGate.allows(admin, ExecutionPropertyGate.Policy.PROPERTY,
                explorer, explorer, room, "/CODE/@private"));
        List<String> examined = world.examine(explorer, "me", "");
        assertTrue(examined.contains("Direct policy gate rules:"));
        assertTrue(examined.stream().anyMatch(line -> line.contains("mpi.property")));
        execute(admin, """
                INSERT INTO objects (dbref, object_type, name, owner_id)
                VALUES (52, 'THING', 'Scoped consumer', '%s');
                INSERT INTO things (object_id, home_id)
                SELECT id, (SELECT id FROM objects WHERE dbref=1) FROM objects WHERE dbref=52;
                """.formatted(explorer));
        UUID scopedConsumer = objectId("Scoped consumer");
        assertFalse(ExecutionPropertyGate.allows(admin, ExecutionPropertyGate.Policy.PROPERTY,
                explorer, scopedConsumer, room, "/code/@private"));
        world.capabilityCommand(explorer, "gatecreate", "mpi.property",
                "accept consumer owner:me object:#" + roomRef + " tree /code allow");
        assertTrue(ExecutionPropertyGate.allows(admin, ExecutionPropertyGate.Policy.PROPERTY,
                explorer, scopedConsumer, room, "/code/@private"));
        assertFalse(ExecutionPropertyGate.allows(admin, ExecutionPropertyGate.Policy.PROPERTY,
                explorer, explorer, room, "/codeball"));
        assertFalse(ExecutionPropertyGate.allows(admin, ExecutionPropertyGate.Policy.MACRO,
                explorer, explorer, room, "/code/@private"));
        assertThrows(IllegalArgumentException.class, () -> world.capabilityCommand(wizard, "gatecreate",
                "mpi.property", "accept site * * tree /code mandatory_allow"));
        String denied = world.capabilityCommand(explorer, "gatecreate", "mpi.property",
                "accept consumer object:me object:#" + roomRef + " exact /code/@private deny")
                .getFirst().split(" ")[3];
        world.capabilityCommand(wizard, "gatecreate", "mpi.property", "accept site * * tree /code allow");
        assertFalse(ExecutionPropertyGate.allows(admin, ExecutionPropertyGate.Policy.PROPERTY,
                explorer, explorer, room, "/code/@private"));
        assertTrue(world.capabilityCommand(explorer, "gatelist", "me", "").stream()
                .anyMatch(line -> line.contains(denied) && line.contains("mpi.property")));
        world.capabilityCommand(explorer, "gaterevoke", denied, "");
        assertTrue(ExecutionPropertyGate.allows(admin, ExecutionPropertyGate.Policy.PROPERTY,
                explorer, explorer, room, "/code/@private"));
        world.capabilityCommand(wizard, "gatecreate", "mpi.property",
                "publish site * * exact /code/@private deny");
        assertFalse(ExecutionPropertyGate.allows(admin, ExecutionPropertyGate.Policy.PROPERTY,
                explorer, explorer, room, "/code/@private"));
        assertTrue(ExecutionPropertyGate.allows(admin, ExecutionPropertyGate.Policy.PROPERTY,
                explorer, explorer, room, "/code/other"));
        world.capabilityCommand(wizard, "gatecreate", "mpi.macro",
                "source site * object:#" + roomRef + " tree /code allow");
        world.capabilityCommand(wizard, "gatecreate", "mpi.macro",
                "accept site object:#" + dbref(explorer) + " object:#" + roomRef + " tree /code allow");
        assertTrue(ExecutionPropertyGate.allows(admin, ExecutionPropertyGate.Policy.MACRO,
                explorer, explorer, room, "/code/@private"));
        String sourceDeny = world.capabilityCommand(wizard, "gatecreate", "mpi.macro",
                "source source object:#" + dbref(explorer) + " object:#" + roomRef + " tree /code deny")
                .getFirst().split(" ")[3];
        assertFalse(ExecutionPropertyGate.allows(admin, ExecutionPropertyGate.Policy.MACRO,
                explorer, explorer, room, "/code/@private"));
        world.capabilityCommand(wizard, "gaterevoke", sourceDeny, "");
        assertTrue(ExecutionPropertyGate.allows(admin, ExecutionPropertyGate.Policy.MACRO,
                explorer, explorer, room, "/code/@private"));
        assertTrue(world.capabilityCommand(wizard, "auditcap", "policy:mpi.macro", "").stream()
                .anyMatch(line -> line.contains(sourceDeny)));
    }

    @Test
    public void mpiExecutionGatesKeepDenialsAcrossGroupOwnershipTransfers() throws Exception {
        loadFixture();
        UUID wizard = objectId("Wizard");
        UUID explorer = actor();
        execute(admin, """
                INSERT INTO objects (dbref, object_type, name, owner_id)
                VALUES (50, 'GROUP', 'Execution team', '%s');
                INSERT INTO groups (object_id) SELECT id FROM objects WHERE dbref=50;
                INSERT INTO group_members (group_id, persona_id, role)
                SELECT id, '%s', 'member' FROM objects WHERE dbref=50;
                INSERT INTO objects (dbref, object_type, name, owner_id)
                SELECT 51, 'THING', 'Execution source', id FROM objects WHERE dbref=50;
                INSERT INTO things (object_id, home_id)
                SELECT id, (SELECT id FROM objects WHERE dbref=1) FROM objects WHERE dbref=51;
                """.formatted(explorer, wizard));
        UUID group = objectId("Execution team");
        UUID source = objectId("Execution source");
        assertTrue(ExecutionPropertyGate.allows(admin, ExecutionPropertyGate.Policy.MACRO,
                explorer, explorer, source, "/@private"));
        assertTrue(ExecutionPropertyGate.allows(admin, ExecutionPropertyGate.Policy.MACRO,
                group, source, source, "/@private"));
        assertFalse(ExecutionPropertyGate.allows(admin, ExecutionPropertyGate.Policy.MACRO,
                wizard, wizard, source, "/@private"));
        world.capabilityCommand(explorer, "gatecreate", "mpi.macro",
                "source source * object:#51 exact /@private deny");
        String positive = world.capabilityCommand(explorer, "gatecreate", "mpi.macro",
                "accept consumer object:#51 * exact /@private allow").getFirst().split(" ")[3];
        assertFalse(ExecutionPropertyGate.allows(admin, ExecutionPropertyGate.Policy.MACRO,
                explorer, explorer, source, "/@private"));
        execute(admin, "UPDATE objects SET owner_id='" + wizard + "' WHERE dbref=50");
        assertFalse(ExecutionPropertyGate.allows(admin, ExecutionPropertyGate.Policy.MACRO,
                group, source, source, "/@private"));
        assertFalse(ExecutionPropertyGate.allows(admin, ExecutionPropertyGate.Policy.MACRO,
                wizard, wizard, source, "/@private"));
        try (PreparedStatement query = admin.prepareStatement("""
                SELECT count(*) FROM policy_gate_rules
                WHERE policy_name='mpi.macro' AND id=?::uuid
                """)) {
            query.setString(1, positive);
            try (ResultSet rows = query.executeQuery()) {
                rows.next();
                assertEquals(0, rows.getInt(1));
            }
        }
        assertTrue(world.capabilityCommand(wizard, "auditcap", "policy:mpi.macro", "").stream()
                .anyMatch(line -> line.contains(positive) && line.contains("REVOKE")));
    }

    @Test
    public void executionGateAllowsOpenedWizardReadPathsWithoutGrantingReads() throws Exception {
        loadFixture();
        UUID wizard = objectId("Wizard");
        UUID explorer = actor();
        assertThrows(IllegalArgumentException.class, () -> world.capabilityCommand(explorer, "gatecreate",
                "mpi.property", "source source * object:me exact /@private allow"));
        world.capabilityCommand(wizard, "gatecreate", "mpi.property", "publish site * * exact /@private allow");
        world.capabilityCommand(explorer, "gatecreate", "mpi.property",
                "source source * object:me exact /@private allow");
        world.capabilityCommand(wizard, "gatecreate", "mpi.property",
                "accept consumer object:me object:#" + dbref(explorer) + " exact /@private allow");
        assertTrue(ExecutionPropertyGate.allows(admin, ExecutionPropertyGate.Policy.PROPERTY,
                wizard, wizard, explorer, "/@private"));
        assertFalse(EnvironmentPropertyGate.allows(admin, wizard, wizard, explorer, "/@private"));
    }

    @Test
    public void envpropGateGroupTransferRevokesPositiveRulesButKeepsDenials() throws Exception {
        loadFixture();
        UUID wizard = objectId("Wizard");
        UUID explorer = actor();
        execute(admin, """
                INSERT INTO objects (dbref, object_type, name, owner_id)
                VALUES (50, 'GROUP', 'Gate team', '%s');
                INSERT INTO groups (object_id) SELECT id FROM objects WHERE dbref=50;
                INSERT INTO objects (dbref, object_type, name, owner_id)
                SELECT 51, 'THING', 'Gate object', id FROM objects WHERE dbref=50;
                INSERT INTO things (object_id, home_id)
                SELECT id, (SELECT id FROM objects WHERE dbref=1) FROM objects WHERE dbref=51;
                """.formatted(explorer));
        world.capabilityCommand(wizard, "gatecreate", "envprop", "publish site * * tree /_open allow");
        String ownerRule = world.capabilityCommand(explorer, "gatecreate", "envprop",
                "source source * owner:#50 tree /_open allow").getFirst().split(" ")[3];
        world.capabilityCommand(explorer, "gatecreate", "envprop",
                "accept consumer object:#51 * exact /_open/deny deny");
        world.capabilityCommand(explorer, "gatecreate", "envprop",
                "accept consumer object:#51 * exact /_open/allow allow");
        assertTrue(world.capabilityCommand(explorer, "gatelist", "#51", "").stream()
                .anyMatch(line -> line.contains(ownerRule)));
        assertFalse(world.examine(explorer, "#51", "").stream().anyMatch(line -> line.contains(ownerRule)));
        execute(admin, "UPDATE objects SET owner_id=owner_id WHERE dbref=50");
        try (Statement query = admin.createStatement();
             ResultSet rows = query.executeQuery("SELECT count(*) FROM policy_gate_rules WHERE authority<>'SITE'")) {
            rows.next();
            assertEquals(3, rows.getInt(1));
        }
        execute(admin, "UPDATE objects SET owner_id='" + wizard + "' WHERE dbref=50");
        try (Statement query = admin.createStatement();
             ResultSet rows = query.executeQuery("SELECT effect FROM policy_gate_rules WHERE authority<>'SITE'")) {
            assertTrue(rows.next());
            assertEquals("deny", rows.getString(1));
            assertFalse(rows.next());
        }
    }

    @Test
    public void envpropGateResolvesOwnershipPublicationAndDenial() throws Exception {
        loadFixture();
        UUID wizard = objectId("Wizard");
        UUID explorer = actor();
        UUID room = objectId("Start/Limbo");
        execute(admin, """
                INSERT INTO objects (dbref, object_type, name, owner_id)
                VALUES (50, 'GROUP', 'Env team', '%s');
                INSERT INTO groups (object_id) SELECT id FROM objects WHERE dbref=50;
                INSERT INTO group_members (group_id, persona_id, role)
                SELECT id, '%s', 'member' FROM objects WHERE dbref=50;
                INSERT INTO objects (dbref, object_type, name, owner_id)
                SELECT 51, 'THING', 'Env source', id FROM objects WHERE dbref=50;
                INSERT INTO things (object_id, home_id)
                SELECT id, (SELECT id FROM objects WHERE dbref=1) FROM objects WHERE dbref=51;
                """.formatted(explorer, wizard));
        UUID group = objectId("Env team");
        UUID groupSource = objectId("Env source");
        assertTrue(EnvironmentPropertyGate.allows(admin, explorer, null, groupSource, "/_weather"));
        assertTrue(EnvironmentPropertyGate.allows(admin, group, null, groupSource, "/_weather"));
        assertFalse(EnvironmentPropertyGate.allows(admin, wizard, null, groupSource, "/_weather"));
        assertFalse(EnvironmentPropertyGate.allows(admin, explorer, null, groupSource, "/_weather/@hidden"));
        assertFalse(EnvironmentPropertyGate.allows(admin, explorer, null, room, "/_weather"));

        String denied = world.capabilityCommand(explorer, "gatecreate", "envprop",
                "accept consumer object:me object:#51 tree /_weather deny").getFirst().split(" ")[3];
        assertFalse(EnvironmentPropertyGate.allows(admin, explorer, null, groupSource, "/_WEATHER/today"));
        assertFalse(EnvironmentPropertyGate.allows(admin, group, null, groupSource, "/_weather/today"));
        assertTrue(EnvironmentPropertyGate.allows(admin, group, null, groupSource, "/_weatherball"));
        world.capabilityCommand(explorer, "gaterevoke", denied, "");

        String open = world.capabilityCommand(wizard, "gatecreate", "envprop",
                "publish site * * tree /_userenv allow").getFirst().split(" ")[3];
        world.capabilityCommand(explorer, "gatecreate", "envprop",
                "source source * owner:#50 tree /_userenv allow");
        assertTrue(EnvironmentPropertyGate.allows(admin, wizard, null, groupSource, "/_USERENV/~weather"));
        assertFalse(EnvironmentPropertyGate.allows(admin, wizard, null, groupSource, "/_userenv/@hidden"));
        String closed = world.capabilityCommand(wizard, "gatecreate", "envprop",
                "publish site * * tree /_userenv/private deny").getFirst().split(" ")[3];
        assertFalse(EnvironmentPropertyGate.allows(admin, wizard, null, groupSource, "/_userenv/private/item"));
        assertTrue(EnvironmentPropertyGate.allows(admin, wizard, null, groupSource, "/_userenv/public"));
        world.capabilityCommand(wizard, "gaterevoke", closed, "");
        world.capabilityCommand(wizard, "gaterevoke", open, "");
        assertFalse(EnvironmentPropertyGate.allows(admin, wizard, null, groupSource, "/_userenv/public"));
        world.capabilityCommand(wizard, "gatecreate", "envprop",
                "source site * object:#51 exact /_userenv/@hidden allow");
        assertTrue(EnvironmentPropertyGate.allows(admin, wizard, null, groupSource, "/_userenv/@hidden"));
        world.capabilityCommand(explorer, "gatecreate", "envprop",
                "source source * owner:#50 exact /_survives deny");
        execute(admin, "UPDATE objects SET owner_id='" + wizard + "' WHERE id='" + group + "'");
        assertFalse(EnvironmentPropertyGate.allows(admin, explorer, null, groupSource, "/_weather"));
        assertTrue(EnvironmentPropertyGate.allows(admin, wizard, null, groupSource, "/_weather"));
        assertTrue(EnvironmentPropertyGate.allows(admin, group, null, groupSource, "/_weather"));
        assertFalse(EnvironmentPropertyGate.allows(admin, group, null, groupSource, "/_survives"));
        assertFalse(EnvironmentPropertyGate.allows(admin, wizard, null, groupSource, "/_userenv/@hidden"));
    }

    @Test(timeout = 30000)
    public void luaAndMpiShareEnvpropGatesButKeepLanguageLookupSemantics() throws Exception {
        String library = System.getProperty("tinymire.lua.testLibrary");
        assumeTrue("Set tinymire.lua.testLibrary for Lua integration tests", library != null && !library.isBlank());
        loadFixture();
        UUID wizard = objectId("Wizard");
        UUID explorer = actor();
        UUID garden = objectId("Garden");
        UUID room = objectId("Start/Limbo");
        execute(admin, """
                UPDATE objects SET owner_id='%s' WHERE id='%s';
                UPDATE objects SET location_id='%s' WHERE id='%s';
                INSERT INTO object_properties (object_id, prop_path, prop_type, prop_text)
                VALUES ('%s', '/_shared', 'STRING', 'remote');
                UPDATE object_properties SET prop_text='{prop:_shared}'
                WHERE object_id='%s' AND lower(prop_path)='/_/de';
                INSERT INTO object_properties (object_id, prop_path, prop_type, prop_text)
                VALUES ('%s', '/_details/gate', 'STRING', '{prop:_shared}');
                """.formatted(explorer, garden, garden, explorer, room, garden, garden));
        UUID script = publishJavaScript("SharedEnvprop", explorer, wizard, "").frame().revision().script();
        world.saveScript(explorer, script, World.ScriptLanguage.LUA, """
                local value=world:object('%s'):prop_env('/_shared')
                print(value == nil and 'missing' or value)
                """.formatted(garden));
        world.scriptCommand(explorer, "publish", "#" + script, "");
        ExecutionContext context = world.startScript(wizard, script, null);
        ServerConfig.ScriptConfig config = new ServerConfig.ScriptConfig(2, 10, Path.of(library));
        DatabaseWorld enabled = new DatabaseWorld(database, new DatabaseAuthorization(),
                ServerConfig.AuthenticationConfig.defaults(), config);
        LuaRuntime runtime = new LuaRuntime(enabled, new ScriptExecutionCoordinator(config), Path.of(library));
        assertEquals("missing\n", runtime.execute(context).standard());
        assertEquals("", world.look(explorer).description());
        assertEquals("", world.look(explorer, "gate").description());
        world.capabilityCommand(wizard, "gatecreate", "envprop",
                "source site * object:#" + dbref(room) + " exact /_shared allow");
        assertEquals("remote\n", runtime.execute(context).standard());
        assertEquals("remote", world.look(explorer).description());
        assertEquals("remote", world.look(explorer, "gate").description());
        assertThrows(ScriptPermissionException.class,
                () -> enabled.readScriptProperty(context, room, "/_shared"));

        world.capabilityCommand(explorer, "gatecreate", "envprop",
                "accept consumer object:#" + dbref(garden) + " object:#" + dbref(room)
                        + " exact /_shared deny");
        assertEquals("remote\n", runtime.execute(context).standard());
        assertEquals("", world.look(explorer).description());
        assertEquals("", world.look(explorer, "gate").description());
        world.capabilityCommand(wizard, "gatecreate", "envprop",
                "accept site object:#" + dbref(garden) + " object:#" + dbref(room)
                        + " exact /_shared mandatory_allow");
        assertEquals("remote", world.look(explorer).description());
        String sourceDeny = world.capabilityCommand(wizard, "gatecreate", "envprop",
                "source source object:#" + dbref(explorer) + " object:#" + dbref(room)
                        + " exact /_shared deny").getFirst().split(" ")[3];
        assertEquals("missing\n", runtime.execute(context).standard());
        assertEquals("", world.look(explorer).description());
        world.capabilityCommand(wizard, "gaterevoke", sourceDeny, "");

        execute(admin, """
                INSERT INTO object_properties (object_id, prop_path, prop_type, prop_text)
                VALUES ('%s', '/_shared', 'STRING', 'near');
                """.formatted(garden));
        String nearDeny = world.capabilityCommand(explorer, "gatecreate", "envprop",
                "accept consumer object:me object:#" + dbref(garden)
                        + " exact /_shared deny").getFirst().split(" ")[3];
        assertEquals("remote\n", runtime.execute(context).standard());
        assertEquals("remote", world.look(explorer).description());
        world.capabilityCommand(explorer, "gaterevoke", nearDeny, "");
        execute(admin, "UPDATE object_properties SET prop_text='' WHERE object_id='" + garden
                + "' AND prop_path='/_shared'");
        assertEquals("\n", runtime.execute(context).standard());
        assertEquals("remote", world.look(explorer).description());
        execute(admin, """
                UPDATE object_properties SET prop_text='{prop!:_shared,#%d}'
                WHERE object_id='%s' AND lower(prop_path)='/_/de';
                """.formatted(dbref(room), garden));
        assertTrue(assertThrows(IllegalArgumentException.class, () -> world.look(explorer))
                .getMessage().contains("denied"));
    }

    @Test
    public void mpiRechecksInheritedGateBeforeReturning() throws Exception {
        loadFixture();
        UUID wizard = objectId("Wizard");
        UUID explorer = actor();
        UUID room = objectId("Start/Limbo");
        world.changeProperty(wizard, PropertyCommand.parse("#" + room + "=/private:secret", false));
        String rule = world.capabilityCommand(wizard, "gatecreate", "envprop",
                "source site * object:#" + dbref(room) + " exact /private allow").getFirst().split(" ")[3];
        DescriptionProperties properties = new DescriptionProperties(admin, new DatabaseAuthorization(),
                explorer, explorer, explorer);
        assertEquals("secret", properties.read("PROP", "/private", "#" + dbref(room)));
        world.capabilityCommand(wizard, "gaterevoke", rule, "");
        assertTrue(assertThrows(IllegalArgumentException.class, properties::recheck).getMessage().contains("revoked"));
    }

    @Test(timeout = 30000)
    public void luaEnvpropUsesSelectedPrincipalRatherThanStartingObject() throws Exception {
        String library = System.getProperty("tinymire.lua.testLibrary");
        assumeTrue("Set tinymire.lua.testLibrary for Lua integration tests", library != null && !library.isBlank());
        loadFixture();
        UUID wizard = objectId("Wizard");
        UUID explorer = actor();
        UUID garden = objectId("Garden");
        execute(admin, """
                UPDATE objects SET owner_id='%s' WHERE id='%s';
                INSERT INTO object_properties (object_id, prop_path, prop_type, prop_text)
                VALUES ('%s', '/_owned', 'STRING', 'own');
                """.formatted(explorer, garden, garden));
        UUID script = publishJavaScript("PrincipalEnvprop", wizard, wizard, "").frame().revision().script();
        world.saveScript(wizard, script, World.ScriptLanguage.LUA, """
                local value=world:object('%s'):prop_env('/_owned')
                print(value == nil and 'missing' or value)
                """.formatted(garden));
        world.scriptCommand(wizard, "publish", "#" + script, "");
        world.build(wizard, "@open", "principal-env=#" + script);
        UUID exit = objectId("principal-env");
        ServerConfig.ScriptConfig config = new ServerConfig.ScriptConfig(2, 10, Path.of(library));
        DatabaseWorld enabled = new DatabaseWorld(database, new DatabaseAuthorization(),
                ServerConfig.AuthenticationConfig.defaults(), config);
        LuaRuntime runtime = new LuaRuntime(enabled, new ScriptExecutionCoordinator(config), Path.of(library));
        assertEquals("missing\n", runtime.execute(world.startScript(explorer, script, null)).standard());
        world.capabilityCommand(wizard, "objectgrant", "#" + script, "script.invoker_allowed *");
        world.scriptCommand(wizard, "authority", "#" + exit, "invoker");
        ExecutionContext invoker = ExecutionContext.start(admin, explorer, script, exit, null, true);
        assertEquals("own\n", runtime.execute(invoker).standard());
    }

    @Test
    public void describeEvaluatesMpiWithoutGrantingPropertyAccess() throws Exception {
        loadFixture();
        UUID explorer = actor();
        UUID room = objectId("Start/Limbo");
        DatabaseAuthorization authorization = new DatabaseAuthorization();
        ObjectMethods methods = new ObjectMethods(admin, authorization);
        String text = "  A room with {add:2,3} left as text.  ";
        String evaluated = "  A room with 5 left as text.  ";
        execute(admin, """
                UPDATE object_properties SET prop_path='/_/DE', prop_text='%s'
                WHERE object_id='%s' AND lower(prop_path)='/_/de'
                """.formatted(text, room));

        assertFalse(authorization.allowsProperty(admin, explorer, room, "/_/de", "read_property"));
        assertEquals(Optional.of(evaluated), methods.describe(explorer, room));
        assertEquals(new World.Look("Start/Limbo", World.ObjectType.ROOM, evaluated, List.of("Wizard")),
                world.look(explorer));
        assertFalse(authorization.allowsProperty(admin, explorer, room, "/_/de", "read_property"));

        execute(admin, "UPDATE object_properties SET prop_text='' WHERE object_id='" + room
                + "' AND lower(prop_path)='/_/de'");
        assertEquals(Optional.of(""), methods.describe(explorer, room));
        assertEquals("", world.look(explorer).description());

        execute(admin, "DELETE FROM object_properties WHERE object_id='" + room
                + "' AND lower(prop_path)='/_/de'");
        assertEquals(Optional.empty(), methods.describe(explorer, room));
        assertEquals(null, world.look(explorer).description());
    }

    @Test
    public void localLookMatchesObjectsAndUsesExistingContentsVisibility() throws Exception {
        loadFixture();
        UUID explorer = actor();
        UUID wizard = objectId("Wizard");
        execute(admin, """
                INSERT INTO objects (dbref, object_type, name, owner_id, location_id) VALUES
                  (60, 'THING', 'Lantern', '%s', '%s'),
                  (61, 'THING', 'Lantern case', '%s', (SELECT id FROM objects WHERE dbref=1)),
                  (62, 'THING', 'Hidden token', '%s', '%s'),
                  (63, 'THING', 'Far thing', '%s', (SELECT id FROM objects WHERE name='Garden')),
                  (67, 'THING', 'Mosaic panel', '%s', (SELECT id FROM objects WHERE dbref=1)),
                  (65, 'EXIT', 'mosaic', '%s', (SELECT id FROM objects WHERE dbref=0)),
                  (66, 'EXIT', 'mosaic', '%s', (SELECT id FROM objects WHERE dbref=0)),
                  (69, 'EXIT', 'worn;alias', '%s', '%s');
                INSERT INTO objects (dbref, object_type, name, owner_id, location_id)
                SELECT 64, 'THING', 'Coin', '%s', id FROM objects WHERE dbref=60;
                INSERT INTO objects (dbref, object_type, name, owner_id, location_id)
                SELECT 68, 'THING', 'Case note', '%s', id FROM objects WHERE dbref=61;
                INSERT INTO things (object_id, home_id)
                SELECT id, (SELECT id FROM objects WHERE dbref=1) FROM objects
                WHERE dbref BETWEEN 60 AND 64 OR dbref IN (67, 68);
                INSERT INTO exits (object_id) SELECT id FROM objects WHERE dbref IN (65, 66, 69);
                INSERT INTO object_properties (object_id, prop_path, prop_type, prop_text)
                SELECT id, '/_/de', 'STRING', 'A {add:1,2} lamp.' FROM objects WHERE dbref=60;
                """.formatted(explorer, explorer, wizard, wizard, wizard, explorer, explorer,
                        wizard, wizard, explorer, explorer, explorer, wizard));

        World.Look room = world.look(explorer);
        assertEquals(World.ObjectType.ROOM, room.type());
        assertEquals("Start/Limbo", room.name());
        assertTrue(room.contents().stream().anyMatch(line -> line.contains("Wizard")));
        assertTrue(room.contents().stream().anyMatch(line -> line.contains("Lantern case")));
        assertFalse(room.contents().stream().anyMatch(line -> line.equals("Explorer") || line.contains("north")));
        assertEquals(room, world.look(explorer, "here"));

        World.Look lantern = world.look(explorer, "Lantern");
        assertEquals(World.ObjectType.THING, lantern.type());
        assertEquals("A 3 lamp.", lantern.description());
        assertTrue(lantern.contents().stream().anyMatch(line -> line.contains("Coin")));
        assertEquals(lantern, world.look(explorer, "#60"));
        assertEquals(lantern, world.look(explorer, "#" + objectId("Lantern")));
        assertTrue(world.look(explorer, "me").contents().stream().anyMatch(line -> line.contains("Lantern")));
        assertEquals(World.ObjectType.PERSONA, world.look(explorer, "Wizard").type());
        assertEquals(World.ObjectType.EXIT, world.look(explorer, "north").type());
        assertEquals(World.ObjectType.EXIT, world.look(explorer, "alias").type());
        assertEquals("Mosaic panel", world.look(explorer, "mosaic").name());
        assertEquals(null, world.look(explorer, "Lantern case").description());
        assertTrue(world.look(explorer, "Lantern case").contents().isEmpty());
        world.capabilityCommand(wizard, "objectgrant", "#61", "object.read_relationships Explorer");
        assertTrue(world.look(explorer, "Lantern case").contents().isEmpty());
        world.capabilityCommand(wizard, "objectgrant", "#68", "object.read_identity Explorer");
        assertTrue(world.look(explorer, "Lantern case").contents().stream()
                .anyMatch(line -> line.contains("Case note")));
        assertTrue(assertThrows(IllegalArgumentException.class, () -> world.look(explorer, "#68"))
                .getMessage().contains("don't see"));
        assertTrue(assertThrows(IllegalArgumentException.class, () -> world.look(explorer, "lan"))
                .getMessage().contains("which one"));
        for (String inaccessible : List.of("#0", "#62", "#63", "Hidden token", "not present")) {
            assertTrue(assertThrows(IllegalArgumentException.class, () -> world.look(explorer, inaccessible))
                    .getMessage().contains("don't see"));
        }

        execute(admin, "UPDATE objects SET flags=flags || ARRAY['DARK']::object_flag_enum[] WHERE dbref=1");
        assertTrue(world.look(explorer).contents().isEmpty());
        assertEquals("Lantern case", world.look(explorer, "Lantern case").name());
        assertFalse(world.look(wizard).contents().isEmpty());
    }

    @Test
    public void localLookMatchesRoomDetailsAndResolvesAmbiguity() throws Exception {
        loadFixture();
        UUID explorer = actor();
        UUID room = objectId("Start/Limbo");
        execute(admin, """
                INSERT INTO object_properties (object_id, prop_path, prop_type, prop_text) VALUES
                  ('%1$s', '/_thing/old', 'STRING', 'legacy first'),
                  ('%1$s', '/_details/old', 'STRING', 'modern second'),
                  ('%1$s', '/_details/Stained Glass;Window', 'STRING', 'A {add:1,2} pane.'),
                  ('%1$s', '/_details/window box;box', 'STRING', 'box'),
                  ('%1$s', '/_details/blue door;portal', 'STRING', 'door'),
                  ('%1$s', '/_details/red door;PORTAL', 'STRING', 'other door'),
                  ('%1$s', '/_details/archway', 'STRING', 'modern partial'),
                  ('%1$s', '/_details/repeated;repeated', 'STRING', 'one detail'),
                  ('%1$s', '/_details/mir', 'STRING', 'shadowed by objects'),
                  ('%1$s', '/_look/t-arch', 'STRING', 'legacy exact'),
                  ('%1$s', '/_look/t-mural;painting', 'STRING', 'a mural'),
                  ('%1$s', '/_details/nested/secret', 'STRING', 'not a detail'),
                  ('%1$s', '/@secret', 'STRING', 'private');
                INSERT INTO objects (dbref, object_type, name, owner_id, location_id) VALUES
                  (60, 'THING', 'Mirror one', '%2$s', '%1$s'),
                  (61, 'THING', 'Mirror two', '%2$s', '%1$s');
                INSERT INTO things (object_id, home_id)
                SELECT id, '%1$s' FROM objects WHERE dbref IN (60, 61);
                """.formatted(room, explorer));

        assertEquals("legacy first", world.look(explorer, "OLD").description());
        assertEquals("A 3 pane.", world.look(explorer, "wInDoW").description());
        assertEquals("A 3 pane.", world.look(explorer, "GLAS").description());
        assertEquals("modern partial", world.look(explorer, "arch").description());
        assertEquals("a mural", world.look(explorer, "PAINT").description());
        assertEquals("one detail", world.look(explorer, "repeated").description());
        World.Look detail = world.look(explorer, "window");
        assertTrue(detail.detail());
        assertTrue(detail.contents().isEmpty());
        assertEquals("shadowed by objects", world.look(explorer, "mir").description());
        for (String ambiguous : List.of("portal", "door", "win")) {
            assertTrue(assertThrows(IllegalArgumentException.class, () -> world.look(explorer, ambiguous))
                    .getMessage().contains("which one"));
        }
        for (String missing : List.of("secret", "/@secret", "/_details/window", "nested/secret", "not present")) {
            assertTrue(assertThrows(IllegalArgumentException.class, () -> world.look(explorer, missing))
                    .getMessage().contains("don't see"));
        }
        assertFalse(new DatabaseAuthorization().allowsProperty(admin, explorer, room,
                "/_details/Stained Glass;Window", "read_property"));
        assertTrue(assertThrows(IllegalArgumentException.class,
                () -> new ObjectMethods(admin, new DatabaseAuthorization()).describeDetail(explorer, room, "/@secret"))
                .getMessage().contains("Invalid detail path"));
        assertTrue(assertThrows(IllegalArgumentException.class,
                () -> new ObjectMethods(admin, new DatabaseAuthorization())
                        .describeDetail(explorer, room, "/_details/nested/secret"))
                .getMessage().contains("Invalid detail path"));
    }

    @Test
    public void localDetailsUseObjectPrecedenceAndDescriptionPolicy() throws Exception {
        loadFixture();
        UUID explorer = actor();
        UUID room = objectId("Start/Limbo");
        execute(admin, """
                INSERT INTO object_properties (object_id, prop_path, prop_type, prop_text) VALUES
                  ('%1$s', '/_details/Wizard', 'STRING', 'not the object'),
                  ('%1$s', '/_details/fault', 'STRING', '{prop!:/@secret,this}'),
                  ('%1$s', '/_details/empty', 'STRING', ''),
                  ('%1$s', '/@secret', 'STRING', 'private');
                INSERT INTO object_properties (object_id, prop_path, prop_type, prop_integer)
                VALUES ('%1$s', '/_details/wrongtype', 'INTEGER', 42);
                """.formatted(room));
        assertFalse(world.look(explorer, "Wizard").detail());
        assertEquals("", world.look(explorer, "empty").description());
        assertTrue(assertThrows(IllegalArgumentException.class, () -> world.look(explorer, "fault"))
                .getMessage().contains("access denied"));
        assertTrue(assertThrows(SQLException.class, () -> world.look(explorer, "wrongtype"))
                .getMessage().contains("STRING"));
        WorldAuthorization denied = (requester, receiver, action) -> !action.equals("look");
        assertTrue(assertThrows(SQLException.class,
                () -> new DatabaseWorld(database, denied).look(explorer, "empty"))
                .getMessage().contains("Policy denied"));
    }

    @Test
    public void explicitDetailsUseLocalContainersAndRemoteLookPolicy() throws Exception {
        loadFixture();
        UUID explorer = actor();
        UUID wizard = objectId("Wizard");
        UUID room = objectId("Start/Limbo");
        UUID garden = objectId("Garden");
        execute(admin, """
                INSERT INTO objects (dbref, object_type, name, owner_id, location_id) VALUES
                  (60, 'THING', 'Box', '%2$s', '%1$s'),
                  (61, 'THING', 'Box on Wizard', '%2$s', '%1$s'),
                  (62, 'THING', 'Far box', '%2$s', '%3$s'),
                  (63, 'THING', 'Treasure', '%2$s', '%2$s');
                INSERT INTO things (object_id, home_id)
                SELECT id, '%1$s' FROM objects WHERE dbref IN (60, 61, 62, 63);
                INSERT INTO object_properties (object_id, prop_path, prop_type, prop_text) VALUES
                  ('%2$s', '/_details/Blue Hair;locks', 'STRING', '{name:this} has blue hair.'),
                  ('%2$s', '/_details/hair on Box', 'STRING', 'wizard match'),
                  ('%2$s', '/_details/private', 'STRING', '{prop!:/@secret,this}'),
                  ('%2$s', '/@secret', 'STRING', 'not visible'),
                  ('%1$s', '/_details/mural on Box', 'STRING', 'room match'),
                  ('%3$s', '/_details/secret', 'STRING', 'far room'),
                  ((SELECT id FROM objects WHERE dbref=60), '/_details/mural', 'STRING', 'box match'),
                  ((SELECT id FROM objects WHERE dbref=60), '/_details/label', 'STRING', 'box label'),
                  ((SELECT id FROM objects WHERE dbref=61), '/_details/hair', 'STRING', 'other match'),
                  ((SELECT id FROM objects WHERE dbref=62), '/_details/secret', 'STRING', 'far box');
                """.formatted(room, wizard, garden));

        for (String expression : List.of("locks on Wizard", "LOCKS in Wizard", "locks=Wizard",
                "Wizard's locks", "#" + wizard + "'s locks")) {
            World.Look detail = world.look(explorer, expression);
            assertTrue(detail.detail());
            assertEquals(World.ObjectType.PERSONA, detail.type());
            assertEquals("Wizard has blue hair.", detail.description());
            assertTrue(detail.contents().isEmpty());
        }
        assertEquals("box label", world.look(explorer, "label on Box").description());
        assertEquals("room match", world.look(explorer, "mural on Box").description());
        assertEquals("room match", world.look(explorer, "mural on Box on here").description());
        assertTrue(assertThrows(IllegalArgumentException.class,
                () -> world.look(explorer, "hair on Box on Wizard")).getMessage().contains("which one"));
        assertTrue(assertThrows(IllegalArgumentException.class,
                () -> world.look(explorer, "secret on Far box")).getMessage().contains("don't see"));
        assertTrue(assertThrows(IllegalArgumentException.class,
                () -> world.look(explorer, "Treasure on Wizard")).getMessage().contains("denied"));
        assertTrue(assertThrows(IllegalArgumentException.class,
                () -> world.look(explorer, "private on Wizard")).getMessage().contains("access denied"));

        world.capabilityCommand(wizard, "remotelook", "#" + wizard, "deny");
        assertTrue(assertThrows(IllegalArgumentException.class,
                () -> world.look(explorer, "locks on Wizard")).getMessage().contains("denied"));
        assertTrue(assertThrows(IllegalArgumentException.class,
                () -> world.look(explorer, "missing on Wizard")).getMessage().contains("denied"));
        assertFalse(world.look(explorer, "Wizard").detail());
        assertEquals("Wizard has blue hair.", world.look(wizard, "locks on me").description());
        world.capabilityCommand(wizard, "remotelook", "#" + wizard, "allow");
        assertEquals("Wizard has blue hair.", world.look(explorer, "locks on Wizard").description());
        world.capabilityCommand(wizard, "remotelook", "#" + wizard, "inherit");
        world.capabilityCommand(wizard, "policydefault", "PERSONA", "look.remote deny");
        assertTrue(assertThrows(IllegalArgumentException.class,
                () -> world.look(explorer, "locks on Wizard")).getMessage().contains("denied"));
        world.capabilityCommand(wizard, "remotelook", "#" + wizard, "allow");
        assertEquals("Wizard has blue hair.", world.look(explorer, "locks on Wizard").description());
        assertFalse(new DatabaseAuthorization().allowsProperty(admin, explorer, wizard,
                "/_details/Blue Hair;locks", "read_property"));

        DatabaseAuthorization delegate = new DatabaseAuthorization();
        WorldAuthorization roomDenied = new WorldAuthorization() {
            @Override
            public boolean allows(UUID actor, UUID target, String action) {
                return delegate.allows(actor, target, action);
            }

            @Override
            public boolean allows(Connection connection, UUID actor, UUID target, String action) throws SQLException {
                return !(target.equals(room) && action.equals("look"))
                        && delegate.allows(connection, actor, target, action);
            }

            @Override
            public boolean allowsRemoteLook(Connection connection, UUID actor, UUID container, UUID target)
                    throws SQLException {
                return delegate.allowsRemoteLook(connection, actor, container, target);
            }

            @Override
            public boolean hasCapability(Connection connection, UUID principal, String capability, UUID target)
                    throws SQLException {
                return delegate.hasCapability(connection, principal, capability, target);
            }

            @Override
            public WorldAuthorization forScript(boolean wizardAuthority) {
                return delegate.forScript(wizardAuthority);
            }
        };
        assertEquals("Wizard has blue hair.",
                new DatabaseWorld(database, roomDenied).look(explorer, "locks on Wizard").description());
        assertEquals("Wizard has blue hair.",
                new DatabaseWorld(database, roomDenied).look(explorer, "Wizard locks").description());
    }

    @Test
    public void containedLooksChooseDescriptionsAndMatchDetailsBeforePartialObjects() throws Exception {
        loadFixture();
        UUID explorer = actor();
        UUID wizard = objectId("Wizard");
        UUID room = objectId("Start/Limbo");
        execute(admin, """
                INSERT INTO objects (dbref, object_type, name, owner_id, location_id) VALUES
                  (60, 'THING', 'Book', '%2$s', '%2$s'),
                  (61, 'THING', 'Button one', '%2$s', '%2$s'),
                  (62, 'THING', 'Button two', '%2$s', '%2$s'),
                  (63, 'THING', 'Box', '%1$s', '%3$s'),
                  (64, 'THING', 'Local book', '%1$s', '%3$s'),
                  (66, 'THING', 'Wizard button banner', '%1$s', '%3$s'),
                  (67, 'THING', 'button on Wizard banner', '%1$s', '%3$s');
                INSERT INTO objects (dbref, object_type, name, owner_id, location_id)
                SELECT 65, 'THING', 'Coin', '%1$s', id FROM objects WHERE dbref=63;
                INSERT INTO things (object_id, home_id)
                SELECT id, '%3$s' FROM objects WHERE dbref BETWEEN 60 AND 67;
                INSERT INTO object_properties (object_id, prop_path, prop_type, prop_text) VALUES
                  ((SELECT id FROM objects WHERE dbref=60), '/_/de', 'STRING', 'ordinary'),
                  ((SELECT id FROM objects WHERE dbref=60), '/_/rde', 'STRING', 'remote {add:1,2}'),
                  ((SELECT id FROM objects WHERE dbref=60), '/_remote_desc', 'STRING', 'legacy should not run'),
                  ((SELECT id FROM objects WHERE dbref=64), '/_/de', 'STRING', 'local'),
                  ((SELECT id FROM objects WHERE dbref=64), '/_/rde', 'STRING', 'wrong source'),
                  ((SELECT id FROM objects WHERE dbref=65), '/_/de', 'STRING', 'coin'),
                  ('%2$s', '/_details/button', 'STRING', 'detail wins'),
                  ('%2$s', '/_details/book', 'STRING', 'object wins');
                """.formatted(explorer, wizard, room));
        assertEquals("detail wins", world.look(explorer, "button on Wizard").description());
        assertEquals("detail wins", world.look(explorer, "Wizard button").description());
        assertTrue(assertThrows(IllegalArgumentException.class, () -> world.look(explorer, "Book on Wizard"))
                .getMessage().contains("denied"));
        world.capabilityCommand(wizard, "remotelook", "#60", "allow");
        for (String target : List.of("Book on Wizard", "Book in Wizard", "Book=Wizard", "Wizard's Book",
                "Wizard Book", "#60 on Wizard")) {
            assertEquals("remote 3", world.look(explorer, target).description());
        }
        assertTrue(world.examine(wizard, "#60", "").contains("Remote description: remote {add:1,2}"));
        assertFalse(world.examine(explorer, "#60", "").stream().anyMatch(line -> line.contains("remote {add")));
        world.capabilityCommand(wizard, "objectgrant", "#" + wizard, "object.hide_contents *");
        assertTrue(world.look(explorer, "Wizard").contents().isEmpty());
        assertEquals("remote 3", world.look(explorer, "Book on Wizard").description());
        assertEquals("local", world.look(explorer, "Local book").description());
        assertEquals("coin", world.look(explorer, "Coin on Box").description());
        assertFalse(new DatabaseAuthorization().allowsProperty(admin, explorer, objectId("Book"),
                "/_/rde", "read_property"));

        execute(admin, "UPDATE object_properties SET prop_text='' WHERE object_id=(SELECT id FROM objects "
                + "WHERE dbref=60) AND prop_path='/_/rde'");
        assertEquals("ordinary", world.look(explorer, "Book on Wizard").description());
        execute(admin, "UPDATE object_properties SET prop_text='{null:test}' WHERE object_id=(SELECT id FROM objects "
                + "WHERE dbref=60) AND prop_path='/_/rde'");
        assertEquals("", world.look(explorer, "Book on Wizard").description());
        execute(admin, "DELETE FROM object_properties WHERE object_id=(SELECT id FROM objects "
                + "WHERE dbref=60) AND prop_path='/_/rde'");
        assertEquals("ordinary", world.look(explorer, "Book on Wizard").description());
        execute(admin, """
                INSERT INTO object_properties (object_id, prop_path, prop_type, prop_integer)
                SELECT id, '/_/rde', 'INTEGER', 1 FROM objects WHERE dbref=60
                """);
        assertTrue(assertThrows(SQLException.class, () -> world.look(explorer, "Book on Wizard"))
                .getMessage().contains("STRING"));
        execute(admin, "DELETE FROM object_properties WHERE object_id=(SELECT id FROM objects "
                + "WHERE dbref=60) AND prop_path='/_/rde'");
        world.capabilityCommand(wizard, "remotelook", "#" + wizard, "deny");
        assertTrue(assertThrows(IllegalArgumentException.class, () -> world.look(explorer, "Book on Wizard"))
                .getMessage().contains("denied"));
        world.capabilityCommand(wizard, "remotelook", "#" + wizard, "allow");
        world.capabilityCommand(wizard, "remotelook", "#60", "deny");
        assertEquals("ordinary", world.look(explorer, "Book on Wizard").description());
        execute(admin, """
                INSERT INTO objects (dbref, object_type, name, owner_id, location_id)
                VALUES (68, 'THING', 'Wizard', '%1$s', '%2$s');
                INSERT INTO things (object_id, home_id)
                SELECT id, '%2$s' FROM objects WHERE dbref=68;
                """.formatted(explorer, room));
        assertEquals("ordinary", world.look(explorer, "Wizard Book").description());
    }

    @Test
    public void examineRemoteDescriptionRespectsItsOwnPropertyReadPermission() throws Exception {
        loadFixture();
        UUID wizard = objectId("Wizard");
        execute(admin, """
                INSERT INTO object_properties (object_id, prop_path, prop_type, prop_text)
                VALUES ('%s', '/_/rde', 'STRING', 'secret {add:1,2}');
                """.formatted(wizard));
        DatabaseAuthorization delegate = new DatabaseAuthorization();
        WorldAuthorization denied = new WorldAuthorization() {
            @Override
            public boolean allows(UUID actor, UUID target, String action) {
                return delegate.allows(actor, target, action);
            }

            @Override
            public boolean allows(Connection connection, UUID actor, UUID target, String action) throws SQLException {
                return delegate.allows(connection, actor, target, action);
            }

            @Override
            public boolean allowsProperty(Connection connection, UUID actor, UUID target, String path, String action)
                    throws SQLException {
                return !path.equalsIgnoreCase("/_/rde")
                        && delegate.allowsProperty(connection, actor, target, path, action);
            }

            @Override
            public boolean hasCapability(Connection connection, UUID principal, String capability, UUID target)
                    throws SQLException {
                return delegate.hasCapability(connection, principal, capability, target);
            }
        };
        assertFalse(new DatabaseWorld(database, denied).examine(wizard, "me", "").stream()
                .anyMatch(line -> line.contains("secret") || line.contains("Remote description")));
    }

    @Test
    public void darkThingsAndExitsAreFilteredWithoutHidingOtherContents() throws Exception {
        loadFixture();
        UUID explorer = actor();
        UUID wizard = objectId("Wizard");
        UUID room = objectId("Start/Limbo");
        execute(admin, """
                INSERT INTO objects (dbref, object_type, name, owner_id) VALUES
                  (60, 'GROUP', 'Dark owners', '%2$s'),
                  (64, 'GROUP', 'Explorer owners', '%1$s');
                INSERT INTO groups (object_id) SELECT id FROM objects WHERE dbref IN (60, 64);
                INSERT INTO objects (dbref, object_type, name, owner_id, location_id, flags) VALUES
                  (61, 'THING', 'Secret thing', (SELECT id FROM objects WHERE dbref=60), '%3$s',
                   ARRAY['DARK']::object_flag_enum[]),
                  (62, 'EXIT', 'secret exit', '%2$s', '%3$s', ARRAY['DARK']::object_flag_enum[]),
                  (63, 'THING', 'Secret thing longer', '%1$s', '%3$s', ARRAY[]::object_flag_enum[]),
                  (65, 'THING', 'Group secret', (SELECT id FROM objects WHERE dbref=64), '%3$s',
                   ARRAY['DARK']::object_flag_enum[]);
                INSERT INTO things (object_id, home_id) SELECT id, '%3$s' FROM objects WHERE dbref IN (61, 63, 65);
                INSERT INTO exits (object_id) SELECT id FROM objects WHERE dbref=62;
                INSERT INTO object_properties (object_id, prop_path, prop_type, prop_text) VALUES
                  ('%3$s', '/_details/secret thing', 'STRING', 'visible detail');
                """.formatted(explorer, wizard, room));
        UUID hidden = objectId("Secret thing");
        UUID hiddenExit = objectId("secret exit");
        world.capabilityCommand(wizard, "objectgrant", "#61", "object.read_identity Explorer");
        ObjectInformation info = new ObjectInformation(admin, new DatabaseAuthorization(), explorer, explorer);
        assertFalse(info.canIdentity(hidden));
        assertFalse(info.canIdentity(hiddenExit));
        assertTrue(info.read(hidden, ObjectInformation.Operation.UNPARSE).orElseThrow().value().startsWith("#"));
        assertFalse(info.read(room, ObjectInformation.Operation.CONTENTS).orElseThrow().value().contains(hidden.toString()));
        assertFalse(info.read(room, ObjectInformation.Operation.EXITS).orElseThrow().value().contains(hiddenExit.toString()));
        assertTrue(ObjectExamination.listObjects(admin, explorer, "@exits", "here", new DatabaseAuthorization())
                .stream().noneMatch(line -> line.contains("secret exit") || line.contains(hiddenExit.toString())));
        assertTrue(info.canIdentity(objectId("Group secret")));
        assertTrue(world.look(explorer).contents().stream().noneMatch(line -> line.equals("Secret thing")));
        assertTrue(world.look(explorer).contents().stream().anyMatch(line -> line.contains("Group secret")));
        assertEquals("visible detail", world.look(explorer, "Secret thing").description());
        assertTrue(assertThrows(IllegalArgumentException.class, () -> world.look(explorer, "#61"))
                .getMessage().contains("don't see"));
        assertTrue(assertThrows(IllegalArgumentException.class, () -> world.look(explorer, "secret exit"))
                .getMessage().contains("don't see"));
        assertTrue(world.look(wizard, "Secret thing").name().equals("Secret thing"));
        assertTrue(new ObjectInformation(admin, new DatabaseAuthorization(), wizard, wizard).canIdentity(hiddenExit));
        assertFalse(new ObjectInformation(admin, new DatabaseAuthorization().forScript(false), wizard, wizard)
                .canIdentity(objectId("Group secret")));
        world.changeFlag(wizard, FlagCommand.parse("me=QUELL"));
        assertFalse(new ObjectInformation(admin, new DatabaseAuthorization(), wizard, wizard)
                .canIdentity(objectId("Group secret")));
        assertFalse(new ObjectInformation(admin, new DatabaseAuthorization().forScript(false), explorer, explorer)
                .canIdentity(hidden));
    }

    @Test
    public void containedLookRechecksRemoteGateDuringDescription() throws Exception {
        loadFixture();
        UUID explorer = actor();
        UUID wizard = objectId("Wizard");
        execute(admin, """
                INSERT INTO objects (dbref, object_type, name, owner_id, location_id)
                VALUES (60, 'THING', 'Remote book', '%1$s', '%1$s');
                INSERT INTO things (object_id, home_id)
                SELECT id, (SELECT id FROM objects WHERE dbref=1) FROM objects WHERE dbref=60;
                INSERT INTO object_properties (object_id, prop_path, prop_type, prop_text)
                SELECT id, '/_/rde', 'STRING', '{name:this}' FROM objects WHERE dbref=60;
                """.formatted(wizard));
        world.capabilityCommand(wizard, "remotelook", "#60", "allow");
        DatabaseAuthorization delegate = new DatabaseAuthorization();
        AtomicInteger checks = new AtomicInteger();
        WorldAuthorization changing = new WorldAuthorization() {
            @Override
            public boolean allows(UUID actor, UUID target, String action) {
                return delegate.allows(actor, target, action);
            }

            @Override
            public boolean allows(Connection connection, UUID actor, UUID target, String action) throws SQLException {
                return delegate.allows(connection, actor, target, action);
            }

            @Override
            public boolean allowsRemoteLook(Connection connection, UUID actor, UUID container, UUID target)
                    throws SQLException {
                return checks.incrementAndGet() < 4
                        && delegate.allowsRemoteLook(connection, actor, container, target);
            }

            @Override
            public boolean hasCapability(Connection connection, UUID principal, String capability, UUID target)
                    throws SQLException {
                return delegate.hasCapability(connection, principal, capability, target);
            }

            @Override
            public WorldAuthorization forScript(boolean wizardAuthority) {
                return delegate.forScript(wizardAuthority);
            }
        };
        assertTrue(assertThrows(IllegalArgumentException.class,
                () -> new DatabaseWorld(database, changing).look(explorer, "Remote book on Wizard"))
                .getMessage().contains("denied"));
        assertEquals(4, checks.get());
    }

    @Test
    public void explicitDetailsRecheckRemoteLookPolicyBeforeReturning() throws Exception {
        loadFixture();
        UUID explorer = actor();
        UUID wizard = objectId("Wizard");
        execute(admin, """
                INSERT INTO object_properties (object_id, prop_path, prop_type, prop_text)
                VALUES ('%s', '/_details/hair', 'STRING', '{name:this}');
                """.formatted(wizard));
        DatabaseAuthorization delegate = new DatabaseAuthorization();
        AtomicInteger checks = new AtomicInteger();
        WorldAuthorization changing = new WorldAuthorization() {
            @Override
            public boolean allows(UUID actor, UUID target, String action) {
                return delegate.allows(actor, target, action);
            }

            @Override
            public boolean allows(Connection connection, UUID actor, UUID target, String action) throws SQLException {
                return delegate.allows(connection, actor, target, action);
            }

            @Override
            public boolean allowsRemoteLook(Connection connection, UUID actor, UUID container, UUID target)
                    throws SQLException {
                return checks.incrementAndGet() < 6
                        && delegate.allowsRemoteLook(connection, actor, container, target);
            }

            @Override
            public boolean hasCapability(Connection connection, UUID principal, String capability, UUID target)
                    throws SQLException {
                return delegate.hasCapability(connection, principal, capability, target);
            }

            @Override
            public WorldAuthorization forScript(boolean wizardAuthority) {
                return delegate.forScript(wizardAuthority);
            }
        };
        assertTrue(assertThrows(IllegalArgumentException.class,
                () -> new DatabaseWorld(database, changing).look(explorer, "hair on Wizard"))
                .getMessage().contains("denied"));
        assertEquals(6, checks.get());
    }

    @Test
    public void localDetailRechecksRoomBeforeReturning() throws Exception {
        loadFixture();
        UUID explorer = actor();
        UUID room = objectId("Start/Limbo");
        UUID garden = objectId("Garden");
        execute(admin, """
                INSERT INTO object_properties (object_id, prop_path, prop_type, prop_text)
                VALUES ('%s', '/_details/window', 'STRING', '{name:this}');
                """.formatted(room));
        DatabaseAuthorization delegate = new DatabaseAuthorization();
        AtomicInteger checks = new AtomicInteger();
        WorldAuthorization moving = new WorldAuthorization() {
            @Override
            public boolean allows(UUID actor, UUID target, String action) {
                return delegate.allows(actor, target, action);
            }

            @Override
            public boolean allows(Connection connection, UUID actor, UUID target, String action) throws SQLException {
                if (action.equals("look") && checks.incrementAndGet() == 4) {
                    try (PreparedStatement update = connection.prepareStatement(
                            "UPDATE objects SET location_id=? WHERE id=?")) {
                        update.setObject(1, garden);
                        update.setObject(2, actor);
                        update.executeUpdate();
                    }
                }
                return delegate.allows(connection, actor, target, action);
            }

            @Override
            public boolean hasCapability(Connection connection, UUID principal, String capability, UUID target)
                    throws SQLException {
                return delegate.hasCapability(connection, principal, capability, target);
            }

            @Override
            public WorldAuthorization forScript(boolean wizardAuthority) {
                return delegate.forScript(wizardAuthority);
            }
        };
        assertTrue(assertThrows(IllegalArgumentException.class,
                () -> new DatabaseWorld(database, moving).look(explorer, "window"))
                .getMessage().contains("current room"));
    }

    @Test
    public void localPersonaDescriptionsDoNotInheritWizardAuthority() throws Exception {
        loadFixture();
        UUID explorer = actor();
        UUID wizard = objectId("Wizard");
        execute(admin, """
                INSERT INTO object_properties (object_id, prop_path, prop_type, prop_text) VALUES
                  ('%s', '/_/de', 'STRING', '{prop!:/@secret,this}'),
                  ('%s', '/@secret', 'STRING', 'not visible');
                """.formatted(wizard, wizard));
        assertTrue(assertThrows(IllegalArgumentException.class, () -> world.look(explorer, "Wizard"))
                .getMessage().contains("access denied"));
    }

    @Test
    public void localLookRechecksReceiverLocationAfterDescription() throws Exception {
        loadFixture();
        UUID explorer = actor();
        UUID garden = objectId("Garden");
        execute(admin, """
                INSERT INTO objects (dbref, object_type, name, owner_id, location_id)
                VALUES (60, 'THING', 'Moving object', '%s', '%s');
                INSERT INTO things (object_id, home_id)
                SELECT id, (SELECT id FROM objects WHERE dbref=1) FROM objects WHERE dbref=60;
                INSERT INTO object_properties (object_id, prop_path, prop_type, prop_text)
                SELECT id, '/_/de', 'STRING', 'Visible before moving.' FROM objects WHERE dbref=60;
                """.formatted(explorer, explorer));
        DatabaseAuthorization delegate = new DatabaseAuthorization();
        AtomicInteger checks = new AtomicInteger();
        WorldAuthorization moving = new WorldAuthorization() {
            @Override
            public boolean allows(UUID actor, UUID target, String action) {
                return delegate.allows(actor, target, action);
            }

            @Override
            public boolean allows(Connection connection, UUID actor, UUID target, String action) throws SQLException {
                if (action.equals("look") && checks.incrementAndGet() == 2) {
                    try (PreparedStatement update = connection.prepareStatement(
                            "UPDATE objects SET location_id=? WHERE id=?")) {
                        update.setObject(1, garden);
                        update.setObject(2, target);
                        update.executeUpdate();
                    }
                }
                return delegate.allows(connection, actor, target, action);
            }

            @Override
            public boolean hasCapability(Connection connection, UUID principal, String capability, UUID target)
                    throws SQLException {
                return delegate.hasCapability(connection, principal, capability, target);
            }

            @Override
            public WorldAuthorization forScript(boolean wizardAuthority) {
                return delegate.forScript(wizardAuthority);
            }
        };
        assertTrue(assertThrows(SQLException.class,
                () -> new DatabaseWorld(database, moving).look(explorer, "#60")).getMessage()
                .contains("local receiver"));
    }

    @Test
    public void describeEvaluatesIdentityAndRejectsUnsupportedWorldOperations() throws Exception {
        loadFixture();
        UUID explorer = actor();
        UUID room = objectId("Start/Limbo");
        execute(admin, """
                UPDATE object_properties SET prop_text='A{print:B}C{print:D}E {name:me}/{name:this} {ref:me}/{ref:this}'
                WHERE object_id='%s' AND lower(prop_path)='/_/de'
                """.formatted(room));
        long explorerRef = dbref(explorer);
        long roomRef = dbref(room);
        assertEquals("BDACE Explorer/Start/Limbo #" + explorerRef + "/#" + roomRef,
                world.look(explorer).description());
        execute(admin, """
                UPDATE object_properties SET prop_text='{print:discard}{tell:secret}'
                WHERE object_id='%s' AND lower(prop_path)='/_/de'
                """.formatted(room));
        assertTrue(assertThrows(IllegalArgumentException.class, () -> world.look(explorer))
                .getMessage().contains("unavailable"));
        execute(admin, """
                UPDATE object_properties SET prop_text='{ref:here}'
                WHERE object_id='%s' AND lower(prop_path)='/_/de'
                """.formatted(room));
        assertTrue(assertThrows(IllegalArgumentException.class, () -> world.look(explorer))
                .getMessage().contains("me or this"));
    }

    @Test
    public void descriptionsEvaluateListAndPatternFunctions() throws Exception {
        loadFixture();
        UUID room = objectId("Start/Limbo");
        execute(admin, """
                UPDATE object_properties SET prop_text=
                  '{commas:{mklist:coat,hat}, and ,item,{toupper:{&item}}}|'
                  || '{fold:a,b,{mklist:1,2,3},{add:{&a},{&b}}}|{smatch:cat,c?t}|'
                  || '{ftime:%%Y,0,0}|{ltimestr:61}'
                WHERE object_id='%s' AND lower(prop_path)='/_/de'
                """.formatted(room));
        assertEquals("COAT and HAT|6|1|1970|1 min, 1 sec", world.look(actor()).description());
    }

    @Test
    public void descriptionReceivesCommandContextAndLegacyVariables() throws Exception {
        loadFixture();
        UUID explorer = actor();
        UUID room = objectId("Start/Limbo");
        execute(admin, """
                UPDATE object_properties SET prop_text='{exenv:origin.kind,status}|{exenv:invocation.kind}|'
                  || '{exenv:initiator}|{exenv:receiver}|{exenv:command.line}|'
                  || '{exenv:command.arguments,status}|{&how}|{&cmd}|{&arg}'
                WHERE object_id='%s' AND lower(prop_path)='/_/de'
                """.formatted(room));
        String identities = "|description|#" + dbref(explorer) + "|#" + dbref(room) + "|";
        assertEquals("unavailable" + identities + "|unavailable|(@Desc)||",
                world.look(explorer).description());
        World.LookCommand command = new World.LookCommand(new World.CommandInput("LoOk  here", false, false),
                "LoOk", " here");
        assertEquals("available" + identities + "LoOk  here|available|(@Desc)|LoOk| here",
                world.look(explorer, "here", command).description());
        World.LookCommand truncated = new World.LookCommand(new World.CommandInput("look here", true, false),
                "look", "here");
        assertEquals("available" + identities + "|unavailable|(@Desc)||",
                world.look(explorer, "here", truncated).description());
        World.LookCommand rejected = new World.LookCommand(new World.CommandInput("look here", false, true),
                "look", "here");
        assertEquals("available" + identities + "|unavailable|(@Desc)||",
                world.look(explorer, "here", rejected).description());
        execute(admin, """
                INSERT INTO object_properties (object_id, prop_path, prop_type, prop_text)
                VALUES ('%s', '/_details/gate', 'STRING', '{&how}');
                """.formatted(room));
        assertEquals("(@detail)", world.look(explorer, "gate", command).description());
    }

    @Test
    public void descriptionContextChecksAndRechecksPrincipalDisclosure() throws Exception {
        loadFixture();
        UUID explorer = actor();
        UUID room = objectId("Start/Limbo");
        execute(admin, "UPDATE object_properties SET prop_text='{exenv:authority.principal,status}'"
                + " WHERE object_id='" + room + "' AND lower(prop_path)='/_/de'");
        DatabaseAuthorization delegate = new DatabaseAuthorization();
        AtomicInteger checks = new AtomicInteger();
        WorldAuthorization changing = new WorldAuthorization() {
            @Override
            public boolean allows(UUID actor, UUID target, String action) {
                return delegate.allows(actor, target, action);
            }

            @Override
            public boolean allows(Connection connection, UUID actor, UUID target, String action) throws SQLException {
                return delegate.allows(connection, actor, target, action);
            }

            @Override
            public WorldAuthorization forScript(boolean wizardAuthority) {
                assertFalse(wizardAuthority);
                WorldAuthorization scoped = delegate.forScript(false);
                return new WorldAuthorization() {
                    @Override
                    public boolean allows(UUID actor, UUID target, String action) {
                        return scoped.allows(actor, target, action);
                    }

                    @Override
                    public boolean allows(Connection connection, UUID actor, UUID target, String action)
                            throws SQLException {
                        if (target.equals(room) && action.equals("flag.ordinary")) {
                            return checks.incrementAndGet() == 1;
                        }
                        return scoped.allows(connection, actor, target, action);
                    }
                };
            }
        };
        assertTrue(assertThrows(IllegalArgumentException.class,
                () -> new ObjectMethods(admin, changing).describe(explorer, room))
                .getMessage().contains("principal access was revoked"));
        assertEquals(2, checks.get());
        checks.set(0);
        execute(admin, "UPDATE object_properties SET prop_text="
                + "'{exenv:authority.principal,status}{store:changed,destination}'"
                + " WHERE object_id='" + room + "' AND lower(prop_path)='/_/de'");
        assertTrue(assertThrows(IllegalArgumentException.class,
                () -> new ObjectMethods(admin, changing).describe(explorer, room))
                .getMessage().contains("principal access was revoked"));
        assertEquals(Optional.empty(), storedPropertyText(room, "/destination"));
        execute(admin, "UPDATE object_properties SET prop_text='{exenv:authority.principal,status}'"
                + " WHERE object_id='" + room + "' AND lower(prop_path)='/_/de'");
        checks.set(1);
        assertEquals(Optional.of("withheld"), new ObjectMethods(admin, changing).describe(explorer, room));
    }

    @Test(timeout = 10000)
    public void descriptionContextWorksThroughTelnet() throws Exception {
        loadFixture();
        UUID room = objectId("Start/Limbo");
        execute(admin, """
                UPDATE object_properties SET prop_text='{exenv:command.line,status}|{&cmd}|{&arg}'
                WHERE object_id='%s' AND lower(prop_path)='/_/de'
                """.formatted(room));
        MudServer server = new MudServer(new ServerConfig("127.0.0.1", 0, 1), world);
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
            assertTrue(command(client, "connect Wizard ignored").contains("unavailable||\r\n"));
            assertTrue(command(client, "LoOk  here").contains("available|LoOk| here\r\n"));
        } finally {
            server.close();
            serverThread.join(3000);
        }
        assertFalse(serverThread.isAlive());
        assertEquals(null, failure.get());
    }

    @Test
    public void descriptionMacrosUsePrecedenceRawArgumentsAndTypedValues() throws Exception {
        loadFixture();
        UUID wizard = objectId("Wizard");
        UUID room = objectId("Start/Limbo");
        UUID global = objectId("Global Environment");
        execute(admin, """
                INSERT INTO object_properties (object_id, prop_path, prop_type, prop_text) VALUES
                    ('%s', '/_msgmacs/greet', 'STRING', 'Owner {:1} {:1}'),
                    ('%s', '/_msgmacs/greet', 'STRING', 'room'),
                    ('%s', '/_msgmacs/fallback', 'STRING', 'global'),
                    ('%s', '/_msgmacs/num', 'STRING', 'fallback'),
                    ('%s', '/_msgmacs/arr', 'STRING', 'fallback');
                INSERT INTO object_properties (object_id, prop_path, prop_type, prop_integer) VALUES
                    ('%s', '/_msgmacs/num', 'INTEGER', 0);
                INSERT INTO object_properties (object_id, prop_path, prop_type, prop_boolean) VALUES
                    ('%s', '/_msgmacs/bool', 'BOOLEAN', false);
                INSERT INTO object_properties (object_id, prop_path, prop_type, prop_json) VALUES
                    ('%s', '/_msgmacs/arr', 'ARRAY', '["", ""]');
                UPDATE object_properties SET prop_text=
                    '{greet:{print:P}{add:2,3}}|{fallback}|{num}|{bool}|{arr}|'
                    || '{func:greet,x,local {&x}}{greet:ok}'
                    WHERE object_id='%s' AND lower(prop_path)='/_/de'
                """.formatted(wizard, room, global, room, room, wizard, wizard, wizard, room));
        assertEquals("PPOwner 5 5|global|fallback|0|\r|local ok", world.look(actor()).description());

        execute(admin, """
                UPDATE object_properties SET prop_json='[null]'::jsonb
                    WHERE object_id='%s' AND prop_path='/_msgmacs/arr';
                UPDATE object_properties SET prop_text='{arr}'
                    WHERE object_id='%s' AND lower(prop_path)='/_/de'
                """.formatted(wizard, room));
        assertThrows(IllegalArgumentException.class, () -> world.look(actor()));

        execute(admin, """
                INSERT INTO object_properties (object_id, prop_path, prop_type, prop_float)
                    VALUES ('%s', '/_msgmacs/float', 'FLOAT', 0);
                INSERT INTO object_properties (object_id, prop_path, prop_type, prop_text) VALUES
                    ('%s', '/_msgmacs/float', 'STRING', 'nonzero fallback'),
                    ('%s', '/_msgmacs/mut', 'STRING', '{store:after,_msgmacs/mut}{print:before}');
                INSERT INTO object_properties (object_id, prop_path, prop_type, prop_reference_id)
                    VALUES ('%s', '/_msgmacs/refval', 'REFERENCE', '%s');
                UPDATE object_properties SET prop_text='{float}|{refval}|{mut}{mut}'
                    WHERE object_id='%s' AND lower(prop_path)='/_/de'
                """.formatted(wizard, room, room, wizard, global, room));
        assertEquals("beforenonzero fallback|#" + dbref(global) + "|afterafter", world.look(actor()).description());
    }

    @Test
    public void descriptionMacrosUseSeparateGatesAndRetainConsumerAuthority() throws Exception {
        loadFixture();
        UUID wizard = objectId("Wizard");
        UUID explorer = actor();
        UUID room = objectId("Start/Limbo");
        String source = "#" + dbref(explorer);
        String consumer = "#" + dbref(room);
        execute(admin, """
                INSERT INTO object_properties (object_id, prop_path, prop_type, prop_text) VALUES
                    ('%s', '/_msgmacs/choice', 'STRING', 'outer'),
                    ('%s', '/_msgmacs/choice', 'STRING', 'outer'),
                    ('%s', '/_msgmacs/choice', 'STRING', 'nested'),
                    ('%s', '/code', 'STRING', '{choice}'),
                    ('%s', '/_msgmacs/write', 'STRING', '{store:x,secret}');
                UPDATE object_properties SET prop_text='{choice}|{exec!:code,%s}|{choice}'
                    WHERE object_id='%s' AND lower(prop_path)='/_/de'
                """.formatted(wizard, room, explorer, explorer, explorer, source, room));
        world.capabilityCommand(wizard, "gatecreate", "mpi.property", "publish site * * exact /code allow");
        world.capabilityCommand(explorer, "gatecreate", "mpi.property",
                "source source * object:me exact /code allow");
        world.capabilityCommand(wizard, "gatecreate", "mpi.property",
                "accept consumer object:" + consumer + " object:" + source + " exact /code allow");
        assertEquals("outer|outer|outer", world.look(explorer).description());

        world.capabilityCommand(wizard, "gatecreate", "mpi.macro", "publish site * * tree /_msgmacs allow");
        String sourceGrant = world.capabilityCommand(explorer, "gatecreate", "mpi.macro",
                "source source * object:me tree /_msgmacs allow").getFirst().split(" ")[3];
        assertEquals("outer|outer|outer", world.look(explorer).description());
        world.capabilityCommand(wizard, "gatecreate", "mpi.macro",
                "accept consumer object:" + consumer + " object:" + source + " tree /_msgmacs allow");
        assertEquals("outer|nested|outer", world.look(explorer).description());
        execute(admin, """
                UPDATE object_properties SET prop_text='{prop:_msgmacs/choice,%s}|{exec!:code,%s}'
                    WHERE object_id='%s' AND lower(prop_path)='/_/de'
                """.formatted(source, source, room));
        assertEquals("outer|nested", world.look(explorer).description());
        execute(admin, """
                UPDATE object_properties SET prop_text='{choice}|{exec!:code,%s}|{choice}'
                    WHERE object_id='%s' AND lower(prop_path)='/_/de'
                """.formatted(source, room));

        String denied = world.capabilityCommand(wizard, "gatecreate", "mpi.macro",
                "accept consumer object:" + consumer + " object:" + source + " exact /_msgmacs/choice deny")
                .getFirst().split(" ")[3];
        assertEquals("outer|outer|outer", world.look(explorer).description());
        world.capabilityCommand(wizard, "gaterevoke", denied, "");

        execute(admin, """
                UPDATE object_properties SET prop_text='{write}'
                    WHERE object_id='%s' AND prop_path='/code'
                """.formatted(explorer));
        assertThrows(IllegalArgumentException.class, () -> world.look(explorer));
        try (PreparedStatement query = admin.prepareStatement(
                "SELECT count(*) FROM object_properties WHERE object_id=? AND prop_path='/secret'")) {
            query.setObject(1, explorer);
            try (ResultSet rows = query.executeQuery()) {
                assertTrue(rows.next());
                assertEquals(0, rows.getInt(1));
            }
        }

        DescriptionProperties properties = new DescriptionProperties(admin, new DatabaseAuthorization(),
                wizard, explorer, room);
        properties.executionTarget(explorer);
        assertEquals("nested", properties.findMacro("choice").orElseThrow());
        String siteGrant = world.capabilityCommand(wizard, "gatecreate", "mpi.macro",
                "source site * object:" + source + " exact /_msgmacs/choice allow")
                .getFirst().split(" ")[3];
        world.capabilityCommand(explorer, "gaterevoke", sourceGrant, "");
        properties.recheck();
        world.capabilityCommand(wizard, "gaterevoke", siteGrant, "");
        assertThrows(IllegalArgumentException.class, properties::recheck);
        execute(admin, "UPDATE object_properties SET prop_text='{choice}' WHERE object_id='"
                + explorer + "' AND prop_path='/code'");
        assertEquals("outer|outer|outer", world.look(explorer).description());
    }

    @Test
    public void descriptionMacrosUseConfiguredGlobalAndRespectBuiltinAndWorkLimits() throws Exception {
        loadFixture();
        UUID wizard = objectId("Wizard");
        UUID room = objectId("Start/Limbo");
        execute(admin, """
                INSERT INTO objects (dbref, object_type, name, owner_id)
                    VALUES (61, 'ROOM', 'Other Global', '%s');
                INSERT INTO rooms (object_id) SELECT id FROM objects WHERE dbref=61;
                UPDATE world_settings SET global_room_id=(SELECT id FROM objects WHERE dbref=61);
                INSERT INTO object_properties (object_id, prop_path, prop_type, prop_text) VALUES
                    ((SELECT id FROM objects WHERE dbref=61), '/_msgmacs/globalonly', 'STRING', 'configured'),
                    ('%s', '/_msgmacs/again', 'STRING', '{again}'),
                    ('%s', '/_msgmacs/tell', 'STRING', 'not a builtin');
                UPDATE object_properties SET prop_text='{globalonly}'
                    WHERE object_id='%s' AND lower(prop_path)='/_/de'
                """.formatted(wizard, room, room, room));
        assertEquals("configured", world.look(actor()).description());
        execute(admin, "UPDATE object_properties SET prop_text='{tell}' WHERE object_id='"
                + room + "' AND lower(prop_path)='/_/de'");
        assertThrows(IllegalArgumentException.class, () -> world.look(actor()));
        execute(admin, "UPDATE object_properties SET prop_text='{again}' WHERE object_id='"
                + room + "' AND lower(prop_path)='/_/de'");
        assertThrows(IllegalArgumentException.class, () -> world.look(actor()));
    }

    @Test
    public void descriptionExecutesPropertiesWithNestedTargetsAndPinnedLists() throws Exception {
        loadFixture();
        UUID room = objectId("Start/Limbo");
        long roomRef = dbref(room);
        execute(admin, """
                UPDATE objects SET owner_id=(SELECT owner_id FROM objects WHERE id='%s') WHERE dbref=0;
                INSERT INTO object_properties (object_id, prop_path, prop_type, prop_text) VALUES
                    ('%s', '/outer', 'STRING', '{ref:this}/{exec!:inner,#0}/{ref:this}'),
                    ((SELECT id FROM objects WHERE dbref=0), '/inner', 'STRING', '{print:P}{ref:this}'),
                    ((SELECT id FROM objects WHERE dbref=0), '/inherited', 'STRING', '{ref:this}'),
                    ('%s', '/block#', 'STRING', '3'),
                    ('%s', '/block#/1', 'STRING', '{toupper:'),
                    ('%s', '/block#/3', 'STRING', 'hello}');
                INSERT INTO object_properties (object_id, prop_path, prop_type, prop_json)
                    VALUES ('%s', '/array', 'ARRAY', '["{add:", "2,3}"]');
                UPDATE object_properties SET prop_text=
                    '{ref:this}|{exec!:outer}|{ref:this}|{exec:inherited}|{exec!:inherited}|'
                    || '{lexec:block}|{lexec:array}'
                    WHERE object_id='%s' AND lower(prop_path)='/_/de'
                """.formatted(room, room, room, room, room, room, room));
        String ref = "#" + roomRef;
        assertEquals("P" + ref + "|" + ref + "/#0/" + ref + "|" + ref + "|" + ref + "||HELLO|5",
                world.look(actor()).description());
    }

    @Test
    public void descriptionPropertyExecutionRequiresBothGatesWithoutGrantingReads() throws Exception {
        loadFixture();
        UUID wizard = objectId("Wizard");
        UUID explorer = actor();
        UUID room = objectId("Start/Limbo");
        String source = "#" + dbref(explorer);
        String consumer = "#" + dbref(room);
        execute(admin, """
                INSERT INTO object_properties (object_id, prop_path, prop_type, prop_text) VALUES
                    ('%s', '/code', 'STRING', '{add:2,3}'),
                    ('%s', '/pointer', 'STRING', 'code'),
                    ('%s', '/single#', 'STRING', '1'),
                    ('%s', '/single#/1', 'STRING', '{add:3,4}'),
                    ('%s', '/block#', 'STRING', '2'),
                    ('%s', '/block#/1', 'STRING', '{toupper:'),
                    ('%s', '/block#/2', 'STRING', 'hello}'),
                    ('%s', '/selected#', 'STRING', '2'),
                    ('%s', '/selected#/1', 'STRING', '{add:4,5}'),
                    ('%s', '/selected#/2', 'STRING', '{tell:unselected}'),
                    ('%s', '/write', 'STRING', '{store:x,private}'),
                    ('%s', '/context', 'STRING', '{ref:this}');
                UPDATE object_properties SET prop_text='{exec!:code,%s}'
                    WHERE object_id='%s' AND lower(prop_path)='/_/de'
                """.formatted(explorer, explorer, explorer, explorer, explorer, explorer, explorer,
                        explorer, explorer, explorer, explorer, explorer, source, room));
        assertThrows(IllegalArgumentException.class, () -> world.look(explorer));
        world.capabilityCommand(wizard, "gatecreate", "mpi.property", "publish site * * tree / allow");
        String sourceGrant = world.capabilityCommand(explorer, "gatecreate", "mpi.property",
                "source source * object:me tree / allow").getFirst().split(" ")[3];
        assertThrows(IllegalArgumentException.class, () -> world.look(explorer));
        world.capabilityCommand(wizard, "gatecreate", "mpi.property",
                "accept consumer object:" + consumer + " object:" + source + " tree / allow");
        assertEquals("5", world.look(explorer).description());

        execute(admin, """
                UPDATE object_properties SET prop_text=
                    '{prop:code,%s}|{exec:code,%s}|{rand:single,%s}|'
                    || '{timesub:1,0,single,%s}|{lexec:block,%s}|{timesub:1,0,selected,%s}'
                    WHERE object_id='%s' AND lower(prop_path)='/_/de'
                """.formatted(source, source, source, source, source, source, room));
        assertEquals("|5|7|7|HELLO|9", world.look(explorer).description());

        String deniedLine = world.capabilityCommand(wizard, "gatecreate", "mpi.property",
                "accept consumer object:" + consumer + " object:" + source + " exact /block#/2 deny")
                .getFirst().split(" ")[3];
        assertThrows(IllegalArgumentException.class, () -> world.look(explorer));
        world.capabilityCommand(wizard, "gaterevoke", deniedLine, "");

        String readMarker = world.capabilityCommand(wizard, "gatecreate", "envprop",
                "source site * object:" + source + " exact /block#/1 allow").getFirst().split(" ")[3];
        DescriptionProperties listProperties = new DescriptionProperties(admin, new DatabaseAuthorization(),
                wizard, explorer, room);
        DescriptionProperties.ListSource list = listProperties.resolveExecutionList("block", source);
        assertEquals(2, listProperties.listCount(list));
        assertEquals("{toupper:", listProperties.executeListItem(list, 1));
        world.capabilityCommand(wizard, "gaterevoke", readMarker, "");
        listProperties.recheck();

        execute(admin, """
                UPDATE object_properties SET prop_text='3' WHERE object_id='%s' AND prop_path='/block#';
                UPDATE object_properties SET prop_path='/block#/3' WHERE object_id='%s' AND prop_path='/block#/2';
                UPDATE object_properties SET prop_text='{lexec:block,%s}'
                    WHERE object_id='%s' AND lower(prop_path)='/_/de'
                """.formatted(explorer, explorer, source, room));
        String deniedGap = world.capabilityCommand(wizard, "gatecreate", "mpi.property",
                "accept consumer object:" + consumer + " object:" + source + " exact /block#/2 deny")
                .getFirst().split(" ")[3];
        String readGap = world.capabilityCommand(wizard, "gatecreate", "envprop",
                "source site * object:" + source + " exact /block#/2 allow").getFirst().split(" ")[3];
        assertEquals("HELLO", world.look(explorer).description());
        world.capabilityCommand(wizard, "gaterevoke", readGap, "");
        assertThrows(IllegalArgumentException.class, () -> world.look(explorer));
        world.capabilityCommand(wizard, "gaterevoke", deniedGap, "");

        execute(admin, """
                UPDATE object_properties SET prop_text='{exec!:write,%s}'
                    WHERE object_id='%s' AND lower(prop_path)='/_/de'
                """.formatted(source, room));
        assertThrows(IllegalArgumentException.class, () -> world.look(explorer));
        try (PreparedStatement query = admin.prepareStatement(
                "SELECT count(*) FROM object_properties WHERE object_id=? AND prop_path='/private'")) {
            query.setObject(1, explorer);
            try (ResultSet rows = query.executeQuery()) {
                assertTrue(rows.next());
                assertEquals(0, rows.getInt(1));
            }
        }

        world.capabilityCommand(wizard, "gatecreate", "envprop",
                "source site * object:" + source + " exact /pointer allow");
        execute(admin, """
                UPDATE object_properties SET prop_text='{index:pointer,%s}'
                    WHERE object_id='%s' AND lower(prop_path)='/_/de'
                """.formatted(source, room));
        assertEquals("5", world.look(explorer).description());
        execute(admin, """
                UPDATE object_properties SET prop_text='context'
                    WHERE object_id='%s' AND prop_path='/pointer';
                UPDATE object_properties SET prop_text='{index:pointer,%s}|{ref:this}'
                    WHERE object_id='%s' AND lower(prop_path)='/_/de'
                """.formatted(explorer, source, room));
        assertEquals(consumer + "|" + consumer, world.look(explorer).description());

        DescriptionProperties properties = new DescriptionProperties(admin, new DatabaseAuthorization(),
                wizard, explorer, room);
        assertEquals("{add:2,3}", properties.resolveExecutable("EXEC!", "code", source).text());
        world.capabilityCommand(explorer, "gaterevoke", sourceGrant, "");
        assertThrows(IllegalArgumentException.class, properties::recheck);
        execute(admin, """
                UPDATE object_properties SET prop_text='{exec!:code,%s}'
                    WHERE object_id='%s' AND lower(prop_path)='/_/de'
                """.formatted(source, room));
        assertThrows(IllegalArgumentException.class, () -> world.look(explorer));
    }

    @Test
    public void descriptionReadsAndEvaluatesLegacyAndNativePropertyLists() throws Exception {
        loadFixture();
        UUID room = objectId("Start/Limbo");
        execute(admin, """
                UPDATE object_properties SET prop_text=
                    '{eval:{list:_descs/clothing/{prop:_wearing}/}}|{list:_descs/accessory/ring/}|{list:_flat}|{eval:{list:_native}}'
                WHERE object_id='%s' AND lower(prop_path)='/_/de';
                INSERT INTO object_properties (object_id, prop_path, prop_type, prop_text) VALUES
                    ('%s', '/_wearing', 'STRING', 'coat'),
                    ('%s', '/_descs/clothing/coat/1', 'STRING', '{toupper:blue}'),
                    ('%s', '/_descs/clothing/coat/2', 'STRING', 'A coat.'),
                    ('%s', '/_descs/clothing/coat/#', 'STRING', '2'),
                    ('%s', '/_descs/accessory/ring#/1', 'STRING', 'silver'),
                    ('%s', '/_descs/accessory/ring#/3', 'STRING', 'ring'),
                    ('%s', '/_descs/accessory/ring#', 'STRING', '3'),
                    ('%s', '/_flat1', 'STRING', 'flat one'),
                    ('%s', '/_flat2', 'STRING', 'flat two'),
                    ('%s', '/_pointer', 'STRING', '_fragment'),
                    ('%s', '/_fragment', 'STRING', '{add:3,4}');
                INSERT INTO object_properties (object_id, prop_path, prop_type, prop_json)
                    VALUES ('%s', '/_native', 'ARRAY', '["native", "{add:2,3}", ""]');
                """.formatted(room, room, room, room, room, room, room, room, room, room, room, room, room));
        assertEquals("BLUE\rA coat.|silver\r\rring|flat one\rflat two|native\r5\r",
                world.look(actor()).description());
        execute(admin, "UPDATE object_properties SET prop_text='{index!:_pointer}' WHERE object_id='"
                + room + "' AND lower(prop_path)='/_/de'");
        assertEquals("7", world.look(actor()).description());
        execute(admin, "UPDATE object_properties SET prop_text='{concat:_flat}' WHERE object_id='"
                + room + "' AND lower(prop_path)='/_/de'");
        assertEquals("flat one flat two", world.look(actor()).description());
    }

    @Test
    public void descriptionSelectsLegacyAndNativePropertyListEntries() throws Exception {
        loadFixture();
        UUID room = objectId("Start/Limbo");
        execute(admin, """
                INSERT INTO object_properties (object_id, prop_path, prop_type, prop_text) VALUES
                    ('%s', '/_sparse#/0', 'STRING', 'zero'),
                    ('%s', '/_sparse#/-3', 'STRING', 'negative'),
                    ('%s', '/_sparse#/1', 'STRING', 'one'),
                    ('%s', '/_sparse/5', 'STRING', '{add:2,3}'),
                    ('%s', '/_native#/0', 'STRING', 'not an array element'),
                    ('%s', '/_native#/-1', 'STRING', 'not an array element'),
                    ('%s', '/_single#', 'STRING', '1'),
                    ('%s', '/_single#/1', 'STRING', '{add:2,3}');
                INSERT INTO object_properties (object_id, prop_path, prop_type, prop_json)
                    VALUES ('%s', '/_native', 'ARRAY',
                        jsonb_build_array('first' || chr(13) || 'line', '', '{add:2,3}', 'last'));
                UPDATE object_properties SET prop_text=
                    '{select:8,_sparse}|{select:0,_sparse}|{select:-3,_sparse}|'
                    || '{select:1,_native}|{select:2,_native}|{select:3,_native}|'
                    || '{select:20,_native}|{select:0,_native}|{select:-1,_native}|'
                    || '{rand:_single}|{timesub:1,0,_single,this}'
                    WHERE object_id='%s' AND lower(prop_path)='/_/de'
                """.formatted(room, room, room, room, room, room, room, room, room, room));
        assertEquals("one|zero|negative|first\rline|first\rline|{add:2,3}|last|||5|5",
                world.look(actor()).description());
        execute(admin, "UPDATE object_properties SET prop_text='{select:1003,_native}|{select:1004,_native}'"
                + " WHERE object_id='" + room + "' AND lower(prop_path)='/_/de'");
        assertEquals("last|", world.look(actor()).description());

        execute(admin, """
                UPDATE object_properties SET prop_text='{tell:bad}'
                    WHERE object_id='%s' AND prop_path='/_single#/1';
                UPDATE object_properties SET prop_text='{select:1,_single}'
                    WHERE object_id='%s' AND lower(prop_path)='/_/de'
                """.formatted(room, room));
        assertEquals("{tell:bad}", world.look(actor()).description());
        execute(admin, "UPDATE object_properties SET prop_text='{rand:_single}' WHERE object_id='"
                + room + "' AND lower(prop_path)='/_/de'");
        assertTrue(assertThrows(IllegalArgumentException.class, () -> world.look(actor()))
                .getMessage().contains("unavailable"));

        execute(admin, """
                UPDATE object_properties SET prop_json='[]'::jsonb
                    WHERE object_id='%s' AND prop_path='/_native';
                UPDATE object_properties SET prop_text='{rand:_native}'
                    WHERE object_id='%s' AND lower(prop_path)='/_/de'
                """.formatted(room, room));
        assertTrue(assertThrows(IllegalArgumentException.class, () -> world.look(actor()))
                .getMessage().contains("Failed list read"));
    }

    @Test
    public void descriptionListsPinEligibleSourceAndFormatsIncludingArrays() throws Exception {
        loadFixture();
        UUID room = objectId("Start/Limbo");
        execute(admin, """
                UPDATE objects SET owner_id=(SELECT owner_id FROM objects WHERE id='%s') WHERE dbref=0;
                INSERT INTO object_properties (object_id, prop_path, prop_type, prop_text) VALUES
                    ('%s', '/mixed/#', 'STRING', '3'),
                    ('%s', '/mixed#/1', 'STRING', 'near one'),
                    ('%s', '/mixed#/3', 'STRING', 'near three'),
                    ('%s', '/mixed/2', 'STRING', 'wrong format'),
                    ((SELECT id FROM objects WHERE dbref=0), '/mixed#/2', 'STRING', 'wrong ancestor'),
                    ('%s', '/sparse#/5', 'STRING', 'new format'),
                    ('%s', '/sparse/1', 'STRING', 'old format'),
                    ('%s', '/countonly#', 'STRING', '2'),
                    ((SELECT id FROM objects WHERE dbref=0), '/countonly#/1', 'STRING', 'ancestor'),
                    ('%s', '/near#/1', 'STRING', 'near numbered'),
                    ('%s', '/emptyline#/1', 'STRING', ''),
                    ((SELECT id FROM objects WHERE dbref=0), '/emptyline#/1', 'STRING', 'ancestor line'),
                    ((SELECT id FROM objects WHERE dbref=0), '/empty#/1', 'STRING', 'ancestor');
                INSERT INTO object_properties (object_id, prop_path, prop_type, prop_json) VALUES
                    ('%s', '/empty', 'ARRAY', '[]'),
                    ((SELECT id FROM objects WHERE dbref=0), '/near', 'ARRAY', '["ancestor array"]');
                UPDATE object_properties SET prop_text=
                    '{list:mixed}|{concat:mixed}|{select:2,mixed}|{timesub:1,0,mixed}|'
                    || '{select:5,sparse}|{select:1,sparse}|{list:countonly}|'
                    || '{select:1,countonly}|{list:empty}|{list:near}|{list:emptyline}'
                    WHERE object_id='%s' AND lower(prop_path)='/_/de'
                """.formatted(room, room, room, room, room, room, room, room, room, room, room, room));
        assertEquals("near one\r\rnear three|near one  near three|near one|near one|"
                + "new format||\r|||near numbered|ancestor line", world.look(actor()).description());
        execute(admin, """
                INSERT INTO object_properties (object_id, prop_path, prop_type, prop_text)
                    VALUES ('%s', '/mixed#', 'STRING', '1');
                UPDATE object_properties SET prop_text='{list:mixed}'
                    WHERE object_id='%s' AND lower(prop_path)='/_/de'
                """.formatted(room, room));
        assertEquals("near one", world.look(actor()).description());
    }

    @Test
    public void descriptionListFormatDetectionFiltersAndRechecksAuthorization() throws Exception {
        loadFixture();
        UUID wizard = objectId("Wizard");
        UUID explorer = actor();
        UUID room = objectId("Start/Limbo");
        execute(admin, """
                INSERT INTO object_properties (object_id, prop_path, prop_type, prop_text) VALUES
                    ('%s', '/choice#/5', 'STRING', 'higher'),
                    ('%s', '/choice/1', 'STRING', 'lower'),
                    ('%s', '/fallback#/1', 'STRING', 'denied near'),
                    ((SELECT id FROM objects WHERE dbref=0), '/fallback#/1', 'STRING', 'eligible ancestor')
                """.formatted(room, room, room));
        String higher = world.capabilityCommand(wizard, "gatecreate", "envprop",
                "source site * object:#" + dbref(room) + " exact /choice#/5 allow").getFirst().split(" ")[3];
        world.capabilityCommand(wizard, "gatecreate", "envprop",
                "source site * object:#" + dbref(room) + " exact /choice/1 allow");
        world.capabilityCommand(wizard, "gatecreate", "envprop",
                "source site * object:#0 exact /fallback#/1 allow");
        DescriptionProperties properties = new DescriptionProperties(admin, new DatabaseAuthorization(),
                explorer, explorer, explorer);
        assertEquals("higher", properties.listSelect("choice", "#" + dbref(room), 5));
        DescriptionProperties markerOnly = new DescriptionProperties(admin, new DatabaseAuthorization(),
                explorer, explorer, explorer);
        assertEquals("", markerOnly.listSelect("choice", "#" + dbref(room), 1));
        world.capabilityCommand(wizard, "gaterevoke", higher, "");
        assertTrue(assertThrows(IllegalArgumentException.class, properties::recheck).getMessage().contains("revoked"));
        assertTrue(assertThrows(IllegalArgumentException.class, markerOnly::recheck).getMessage().contains("revoked"));
        DescriptionProperties afterRevocation = new DescriptionProperties(admin, new DatabaseAuthorization(),
                explorer, explorer, explorer);
        assertEquals("lower", afterRevocation.listSelect("choice", "#" + dbref(room), 5));
        assertEquals("eligible ancestor", afterRevocation.listSelect("fallback", "#" + dbref(room), 1));
    }

    @Test
    public void descriptionListSourceAndFormatRemainPinnedBetweenSelectorReads() throws Exception {
        loadFixture();
        UUID wizard = objectId("Wizard");
        UUID room = objectId("Start/Limbo");
        execute(admin, """
                UPDATE objects SET owner_id='%s' WHERE dbref=0;
                INSERT INTO object_properties (object_id, prop_path, prop_type, prop_text) VALUES
                    ((SELECT id FROM objects WHERE dbref=0), '/pinned/#', 'STRING', '1'),
                    ((SELECT id FROM objects WHERE dbref=0), '/pinned/1', 'STRING', 'selected')
                """.formatted(wizard));
        DescriptionProperties properties = new DescriptionProperties(admin, new DatabaseAuthorization(),
                wizard, actor(), room);
        DescriptionProperties.ListSource list = properties.resolveList("pinned", "this");
        execute(admin, """
                INSERT INTO object_properties (object_id, prop_path, prop_type, prop_text) VALUES
                    ('%s', '/pinned#', 'STRING', '2'),
                    ('%s', '/pinned#/1', 'STRING', 'nearer'),
                    ((SELECT id FROM objects WHERE dbref=0), '/pinned#', 'STRING', '2'),
                    ((SELECT id FROM objects WHERE dbref=0), '/pinned#/1', 'STRING', 'newer')
                """.formatted(room, room));
        assertEquals(1, properties.listCount(list));
        assertEquals("selected", properties.listItem(list, 1));
    }

    @Test
    public void descriptionPropertyReadsUseMatchingInheritanceAndNonWizardAuthority() throws Exception {
        loadFixture();
        UUID room = objectId("Start/Limbo");
        UUID explorer = actor();
        UUID wizard = objectId("Wizard");
        execute(admin, """
                INSERT INTO object_properties (object_id, prop_path, prop_type, prop_text) VALUES
                    ((SELECT id FROM objects WHERE dbref=0), '/weather', 'STRING', 'rain'),
                    ('%s', '/public', 'STRING', 'available'),
                    ('%s', '/_secret', 'STRING', 'private'),
                    ('%s', '/@hidden', 'STRING', 'hidden');
                UPDATE object_properties SET prop_text='{prop:weather}|{prop!:weather}|{prop!:public,me}|{prop!:public,#%d}'
                WHERE object_id='%s' AND lower(prop_path)='/_/de';
                """.formatted(explorer, explorer, room, dbref(explorer), room));
        assertEquals("rain||available|available", world.look(explorer).description());
        execute(admin, "UPDATE object_properties SET prop_text='{prop!:_secret,me}' WHERE object_id='"
                + room + "' AND lower(prop_path)='/_/de'");
        assertTrue(assertThrows(IllegalArgumentException.class, () -> world.look(explorer))
                .getMessage().contains("denied"));
        execute(admin, """
                INSERT INTO property_access_grants (target_id, recipient_id, operation, prop_path, subtree,
                    restricted, granted_by) VALUES ('%s', '%s', 'READ', '/_secret', false, false, '%s')
                """.formatted(explorer, room, wizard));
        assertEquals("private", world.look(explorer).description());
        execute(admin, "UPDATE object_properties SET prop_text='{prop!:@hidden,this}' WHERE object_id='"
                + room + "' AND lower(prop_path)='/_/de'");
        assertTrue(assertThrows(IllegalArgumentException.class, () -> world.look(explorer))
                .getMessage().contains("denied"));
        execute(admin, """
                INSERT INTO property_access_grants (target_id, recipient_id, operation, prop_path, subtree,
                    restricted, granted_by) VALUES ('%s', '%s', 'READ', '/@hidden', false, true, '%s')
                """.formatted(room, room, wizard));
        assertEquals("hidden", world.look(explorer).description());
        execute(admin, "UPDATE object_properties SET prop_text='{prop!:public,#999999999999}' WHERE object_id='"
                + room + "' AND lower(prop_path)='/_/de'");
        assertTrue(assertThrows(IllegalArgumentException.class, () -> world.look(explorer))
                .getMessage().contains("matched"));
    }

    @Test
    public void descriptionMutationsPreserveLegacyValueAndSubtreeSemantics() throws Exception {
        loadFixture();
        UUID room = objectId("Start/Limbo");
        execute(admin, """
                INSERT INTO object_properties (object_id, prop_path, prop_type, prop_text) VALUES
                    ('%s', '/outfit', 'STRING', 'old'),
                    ('%s', '/outfit/color', 'STRING', 'blue'),
                    ('%s', '/outfit/accessory/1', 'STRING', 'scarf'),
                    ('%s', '/outfit1', 'STRING', 'flat'),
                    ('%s', '/outfit#/1', 'STRING', 'numbered');
                INSERT INTO object_properties (object_id, prop_path, prop_type, prop_json)
                    VALUES ('%s', '/native', 'ARRAY', '["old"]');
                UPDATE object_properties SET prop_text=
                    '{store:new,outfit}|{store:,outfit}|{prop!:outfit/color}|'
                    || '{delprop:/OUTFIT//}|{prop!:outfit/color}|{delprop:missing}|{store:text,native}'
                    WHERE object_id='%s' AND lower(prop_path)='/_/de'
                """.formatted(room, room, room, room, room, room, room));
        assertEquals("new||blue||||text", world.look(actor()).description());
        assertEquals(Optional.empty(), storedPropertyText(room, "/outfit"));
        assertEquals(Optional.empty(), storedPropertyText(room, "/outfit/color"));
        assertEquals(Optional.empty(), storedPropertyText(room, "/outfit/accessory/1"));
        assertEquals(Optional.of("flat"), storedPropertyText(room, "/outfit1"));
        assertEquals(Optional.of("numbered"), storedPropertyText(room, "/outfit#/1"));
        assertEquals(Optional.of("text"), storedPropertyText(room, "/native"));
    }

    @Test
    public void descriptionDeletionIsAtomicAndUsesReceiverGrantsWithoutWizardAuthority() throws Exception {
        loadFixture();
        UUID room = objectId("Start/Limbo");
        UUID wizard = objectId("Wizard");
        execute(admin, """
                INSERT INTO object_properties (object_id, prop_path, prop_type, prop_text) VALUES
                    ('%s', '/tree', 'STRING', 'root'),
                    ('%s', '/tree/public', 'STRING', 'visible'),
                    ('%s', '/tree/@hidden', 'STRING', 'protected');
                UPDATE object_properties SET prop_text='{delprop:tree}done'
                    WHERE object_id='%s' AND lower(prop_path)='/_/de'
                """.formatted(room, room, room, room));
        assertTrue(assertThrows(IllegalArgumentException.class, () -> world.look(actor()))
                .getMessage().contains("denied"));
        assertEquals(Optional.of("root"), storedPropertyText(room, "/tree"));
        assertEquals(Optional.of("visible"), storedPropertyText(room, "/tree/public"));
        assertEquals(Optional.of("protected"), storedPropertyText(room, "/tree/@hidden"));
        execute(admin, """
                INSERT INTO property_access_grants (target_id, recipient_id, operation, prop_path, subtree,
                    restricted, granted_by) VALUES ('%s', '%s', 'WRITE', '/tree/@hidden', false, true, '%s')
                """.formatted(room, room, wizard));
        assertEquals("done", world.look(actor()).description());
        assertEquals(Optional.empty(), storedPropertyText(room, "/tree"));
        assertEquals(Optional.empty(), storedPropertyText(room, "/tree/public"));
        assertEquals(Optional.empty(), storedPropertyText(room, "/tree/@hidden"));
    }

    @Test
    public void descriptionWritesRequireGrantsAndSuccessfulEffectsSurviveLaterErrors() throws Exception {
        loadFixture();
        UUID room = objectId("Start/Limbo");
        UUID explorer = actor();
        UUID wizard = objectId("Wizard");
        execute(admin, """
                UPDATE object_properties SET prop_text='{store:gift,gift,me}'
                    WHERE object_id='%s' AND lower(prop_path)='/_/de'
                """.formatted(room));
        assertTrue(assertThrows(IllegalArgumentException.class, () -> world.look(explorer))
                .getMessage().contains("denied"));
        assertEquals(Optional.empty(), storedPropertyText(explorer, "/gift"));
        execute(admin, """
                INSERT INTO property_access_grants (target_id, recipient_id, operation, prop_path, subtree,
                    restricted, granted_by) VALUES ('%s', '%s', 'WRITE', '/gift', false, false, '%s');
                UPDATE object_properties SET prop_text='{store:gift,gift,me}{add:1}'
                    WHERE object_id='%s' AND lower(prop_path)='/_/de'
                """.formatted(explorer, room, wizard, room));
        assertThrows(IllegalArgumentException.class, () -> world.look(explorer));
        assertEquals(Optional.of("gift"), storedPropertyText(explorer, "/gift"));
    }

    @Test
    public void descriptionRechecksPriorReadsBeforePropertySideEffects() throws Exception {
        loadFixture();
        UUID room = objectId("Start/Limbo");
        execute(admin, """
                INSERT INTO object_properties (object_id, prop_path, prop_type, prop_text)
                    VALUES ('%s', '/source', 'STRING', 'visible');
                UPDATE object_properties SET prop_text='{prop!:source}{store:changed,destination}'
                    WHERE object_id='%s' AND lower(prop_path)='/_/de'
                """.formatted(room, room));
        DatabaseAuthorization delegate = new DatabaseAuthorization();
        AtomicInteger checks = new AtomicInteger();
        WorldAuthorization policy = new WorldAuthorization() {
            public boolean allows(UUID actor, UUID target, String action) {
                return delegate.allows(actor, target, action);
            }

            public boolean allows(Connection connection, UUID actor, UUID target, String action) throws SQLException {
                return delegate.allows(connection, actor, target, action);
            }

            public WorldAuthorization forScript(boolean wizardAuthority) {
                assertFalse(wizardAuthority);
                return new WorldAuthorization() {
                    public boolean allows(UUID actor, UUID target, String action) { return false; }

                    public boolean allowsMethodProperty(Connection connection, UUID principal, UUID receiver,
                            UUID target, String path, String action) throws SQLException {
                        if (path.equals("/source") && checks.incrementAndGet() > 1) return false;
                        return delegate.forScript(false).allowsMethodProperty(
                                connection, principal, receiver, target, path, action);
                    }
                };
            }
        };
        assertTrue(assertThrows(IllegalArgumentException.class,
                () -> new ObjectMethods(admin, policy).describe(actor(), room)).getMessage().contains("revoked"));
        assertEquals(2, checks.get());
        assertEquals(Optional.empty(), storedPropertyText(room, "/destination"));
    }

    @Test
    public void descriptionDeletionRespectsProbeLimitWithoutPartialEffects() throws Exception {
        loadFixture();
        UUID room = objectId("Start/Limbo");
        execute(admin, """
                INSERT INTO object_properties(object_id, prop_path, prop_type, prop_text)
                SELECT '%s', '/within/' || lpad(n::text, 4, '0'), 'STRING', 'x'
                FROM generate_series(1, 2047) n;
                INSERT INTO object_properties(object_id, prop_path, prop_type, prop_text)
                SELECT '%s', '/over/' || lpad(n::text, 4, '0'), 'STRING', 'x'
                FROM generate_series(1, 2048) n;
                UPDATE object_properties SET prop_text='{delprop:within}'
                    WHERE object_id='%s' AND lower(prop_path)='/_/de'
                """.formatted(room, room, room));
        DatabaseAuthorization delegate = new DatabaseAuthorization();
        WorldAuthorization policy = new WorldAuthorization() {
            public boolean allows(UUID actor, UUID target, String action) {
                return delegate.allows(actor, target, action);
            }
            public boolean allows(Connection connection, UUID actor, UUID target, String action) throws SQLException {
                return delegate.allows(connection, actor, target, action);
            }
            public WorldAuthorization forScript(boolean wizardAuthority) {
                assertFalse(wizardAuthority);
                return new WorldAuthorization() {
                    public boolean allows(UUID actor, UUID target, String action) { return true; }
                };
            }
        };
        assertEquals(Optional.of(""), new ObjectMethods(admin, policy).describe(actor(), room));
        assertEquals(Optional.empty(), storedPropertyText(room, "/within/0001"));
        assertEquals(Optional.empty(), storedPropertyText(room, "/within/2047"));
        execute(admin, """
                UPDATE object_properties SET prop_text='{delprop:over}'
                    WHERE object_id='%s' AND lower(prop_path)='/_/de'
                """.formatted(room));
        assertTrue(assertThrows(IllegalArgumentException.class,
                () -> new ObjectMethods(admin, policy).describe(actor(), room)).getMessage().contains("probe limit"));
        assertEquals(Optional.of("x"), storedPropertyText(room, "/over/0001"));
        assertEquals(Optional.of("x"), storedPropertyText(room, "/over/2048"));
    }

    @Test
    public void descriptionPropertyDiscoveryFiltersAndHonorsReceiverGrants() throws Exception {
        loadFixture();
        UUID room = objectId("Start/Limbo");
        UUID explorer = actor();
        UUID wizard = objectId("Wizard");
        execute(admin, """
                INSERT INTO object_properties (object_id, prop_path, prop_type, prop_text) VALUES
                    ('%s', '/Public/Alpha', 'STRING', 'a'),
                    ('%s', '/Public/folder/leaf', 'STRING', 'b'),
                    ('%s', '/Public/_secret', 'STRING', 'hidden'),
                    ('%s', '/hiddenOnly/_secret', 'STRING', 'hidden'),
                    ('%s', '/inherited/child', 'STRING', 'not inherited');
                UPDATE object_properties SET prop_text=
                    '{propdir:PUBLIC,me}|{propdir:public/alpha,me}|{propdir:hiddenOnly,me}|'
                    || '{listprops:PUBLIC,me}|{listprops:/public/,me,[af]*}|{propdir:inherited,me}|'
                    || '{listprops:,me,Public}'
                    WHERE object_id='%s' AND lower(prop_path)='/_/de'
                """.formatted(explorer, explorer, explorer, explorer, room, room));
        assertEquals("1|0|0|PUBLIC/Alpha\rPUBLIC/folder|/public/Alpha\r/public/folder|0|/Public",
                world.look(explorer).description());
        execute(admin, """
                UPDATE object_properties SET prop_text='{listprops:public/_secret,me}'
                    WHERE object_id='%s' AND lower(prop_path)='/_/de'
                """.formatted(room));
        assertTrue(assertThrows(IllegalArgumentException.class, () -> world.look(explorer))
                .getMessage().contains("denied"));
        execute(admin, """
                INSERT INTO property_access_grants (target_id, recipient_id, operation, prop_path, subtree,
                    restricted, granted_by) VALUES ('%s', '%s', 'READ', '/Public/_secret', false, false, '%s');
                UPDATE object_properties SET prop_text='{listprops:Public,me}'
                    WHERE object_id='%s' AND lower(prop_path)='/_/de'
                """.formatted(explorer, room, wizard, room));
        assertEquals("Public/_secret\rPublic/Alpha\rPublic/folder", world.look(explorer).description());
    }

    @Test
    public void descriptionDiscoveryRechecksDisclosedPropertyPermissions() throws Exception {
        loadFixture();
        UUID room = objectId("Start/Limbo");
        execute(admin, """
                INSERT INTO object_properties (object_id, prop_path, prop_type, prop_text)
                    VALUES ('%s', '/listed/one', 'STRING', 'visible');
                UPDATE object_properties SET prop_text='{listprops:listed}'
                    WHERE object_id='%s' AND lower(prop_path)='/_/de'
                """.formatted(room, room));
        DatabaseAuthorization delegate = new DatabaseAuthorization();
        AtomicInteger checks = new AtomicInteger();
        WorldAuthorization policy = new WorldAuthorization() {
            public boolean allows(UUID actor, UUID target, String action) {
                return delegate.allows(actor, target, action);
            }

            public boolean allows(Connection connection, UUID actor, UUID target, String action) throws SQLException {
                return delegate.allows(connection, actor, target, action);
            }

            public WorldAuthorization forScript(boolean wizardAuthority) {
                assertFalse(wizardAuthority);
                return new WorldAuthorization() {
                    public boolean allows(UUID actor, UUID target, String action) { return false; }

                    public boolean allowsMethodProperty(Connection connection, UUID principal, UUID receiver,
                            UUID target, String path, String action) throws SQLException {
                        if (path.equals("/listed/one") && checks.incrementAndGet() > 1) return false;
                        return delegate.forScript(false).allowsMethodProperty(
                                connection, principal, receiver, target, path, action);
                    }
                };
            }
        };
        assertTrue(assertThrows(IllegalArgumentException.class,
                () -> new ObjectMethods(admin, policy).describe(actor(), room)).getMessage().contains("revoked"));
        assertEquals(2, checks.get());
        checks.set(0);
        execute(admin, """
                UPDATE object_properties SET prop_text='{propdir:listed}'
                    WHERE object_id='%s' AND lower(prop_path)='/_/de'
                """.formatted(room));
        assertTrue(assertThrows(IllegalArgumentException.class,
                () -> new ObjectMethods(admin, policy).describe(actor(), room)).getMessage().contains("revoked"));
        assertEquals(2, checks.get());
    }

    @Test
    public void descriptionDiscoveryFiltersAndRechecksImplicitDirectoryPaths() throws Exception {
        loadFixture();
        UUID room = objectId("Start/Limbo");
        execute(admin, """
                INSERT INTO object_properties (object_id, prop_path, prop_type, prop_text) VALUES
                    ('%s', '/listed/blocked/leaf', 'STRING', 'x'),
                    ('%s', '/listed/allowed/leaf', 'STRING', 'y')
                """.formatted(room, room));
        AtomicInteger checks = new AtomicInteger();
        WorldAuthorization policy = new WorldAuthorization() {
            public boolean allows(UUID actor, UUID target, String action) { return true; }
            public WorldAuthorization forScript(boolean wizardAuthority) { return this; }
            public boolean allowsMethodProperty(Connection connection, UUID principal, UUID receiver,
                    UUID target, String path, String action) {
                if (path.equals("/listed/blocked")) return false;
                return !path.equals("/listed/allowed") || checks.incrementAndGet() == 1;
            }
        };
        DescriptionProperties properties = new DescriptionProperties(admin, policy, room, actor(), room);
        assertEquals(List.of("/listed/allowed"), properties.listDirectory("listed", "this"));
        assertTrue(assertThrows(IllegalArgumentException.class, properties::recheck).getMessage().contains("revoked"));
        assertEquals(2, checks.get());
    }

    @Test
    public void descriptionDiscoveryCountsOnlyReadablePathsAgainstProbeLimit() throws Exception {
        loadFixture();
        UUID room = objectId("Start/Limbo");
        execute(admin, """
                INSERT INTO object_properties(object_id, prop_path, prop_type, prop_text)
                SELECT '%s', '/bulk/' || lpad(n::text, 4, '0'), 'STRING', ''
                FROM generate_series(1, 2047) n;
                INSERT INTO object_properties(object_id, prop_path, prop_type, prop_text)
                SELECT '%s', '/bulk/_hidden' || n, 'STRING', ''
                FROM generate_series(1, 10) n
                """.formatted(room, room));
        WorldAuthorization policy = new WorldAuthorization() {
            public boolean allows(UUID actor, UUID target, String action) { return true; }
            public WorldAuthorization forScript(boolean wizardAuthority) { return this; }
            public boolean allowsMethodProperty(Connection connection, UUID principal, UUID receiver,
                    UUID target, String path, String action) {
                return path.equals("/bulk") || path.startsWith("/bulk/") && !path.contains("/_");
            }
        };
        assertEquals(2047, new DescriptionProperties(admin, policy, room, actor(), room)
                .listDirectory("bulk", "this").size());
        execute(admin, """
                INSERT INTO object_properties(object_id, prop_path, prop_type, prop_text)
                VALUES ('%s', '/bulk/2048', 'STRING', '')
                """.formatted(room));
        assertTrue(assertThrows(IllegalArgumentException.class,
                () -> new DescriptionProperties(admin, policy, room, actor(), room)
                        .listDirectory("bulk", "this")).getMessage().contains("probe limit"));
    }

    @Test
    public void descriptionRechecksPropertyAccessBeforeReturning() throws Exception {
        loadFixture();
        UUID room = objectId("Start/Limbo");
        execute(admin, """
                INSERT INTO object_properties (object_id, prop_path, prop_type, prop_text)
                    VALUES ('%s', '/public', 'STRING', 'visible');
                UPDATE object_properties SET prop_text='{prop!:public}' WHERE object_id='%s'
                    AND lower(prop_path)='/_/de'
                """.formatted(room, room));
        DatabaseAuthorization delegate = new DatabaseAuthorization();
        AtomicInteger checks = new AtomicInteger();
        WorldAuthorization policy = new WorldAuthorization() {
            @Override
            public boolean allows(UUID actor, UUID target, String action) {
                return delegate.allows(actor, target, action);
            }

            @Override
            public boolean allows(Connection connection, UUID actor, UUID target, String action) throws SQLException {
                return delegate.allows(connection, actor, target, action);
            }

            @Override
            public WorldAuthorization forScript(boolean wizardAuthority) {
                assertFalse(wizardAuthority);
                return new WorldAuthorization() {
                    @Override
                    public boolean allows(UUID actor, UUID target, String action) {
                        return false;
                    }

                    @Override
                    public boolean allowsProperty(Connection connection, UUID actor, UUID target, String path,
                            String action) throws SQLException {
                        return checks.incrementAndGet() == 1
                                && delegate.forScript(false).allowsProperty(connection, actor, target, path, action);
                    }
                };
            }
        };
        assertTrue(assertThrows(IllegalArgumentException.class,
                () -> new ObjectMethods(admin, policy).describe(actor(), room)).getMessage().contains("revoked"));
        assertEquals(2, checks.get());
    }

    @Test
    public void descriptionListSkipsUnauthorizedAncestorProperties() throws Exception {
        loadFixture();
        UUID room = objectId("Start/Limbo");
        UUID explorer = actor();
        execute(admin, """
                UPDATE objects SET owner_id='%s' WHERE id='%s';
                INSERT INTO object_properties (object_id, prop_path, prop_type, prop_text) VALUES
                    ('%s', '/_ownedlist/1', 'STRING', 'own'),
                    ((SELECT id FROM objects WHERE dbref=0), '/_other', 'STRING', 'private'),
                    ((SELECT id FROM objects WHERE dbref=0), '/_otherlist#/1', 'STRING', 'private');
                UPDATE object_properties SET prop_text='{list:_ownedlist}|{prop:_other}|{prop:_missing}|{select:1,_otherlist}'
                    WHERE object_id='%s' AND lower(prop_path)='/_/de'
                """.formatted(explorer, room, room, room));
        assertEquals("own|||", world.look(explorer).description());
    }

    @Test
    public void descriptionPropertyValuesConvertSafelyAndEnforceListLimits() throws Exception {
        loadFixture();
        UUID room = objectId("Start/Limbo");
        UUID explorer = actor();
        execute(admin, """
                INSERT INTO object_properties (object_id, prop_path, prop_type, prop_integer)
                    VALUES ('%s', '/number', 'INTEGER', 0);
                INSERT INTO object_properties (object_id, prop_path, prop_type, prop_boolean)
                    VALUES ('%s', '/bool', 'BOOLEAN', false);
                INSERT INTO object_properties (object_id, prop_path, prop_type, prop_reference_id)
                    VALUES ('%s', '/reference', 'REFERENCE', '%s');
                INSERT INTO object_properties (object_id, prop_path, prop_type, prop_json)
                    VALUES ('%s', '/native', 'ARRAY', jsonb_build_array('hello', 0, true, false, '#%s'));
                UPDATE object_properties SET prop_text='{prop!:number}|{prop!:bool}|{prop!:reference}|{list:native}'
                    WHERE object_id='%s' AND lower(prop_path)='/_/de'
                """.formatted(room, room, room, explorer, room, explorer, room));
        String ref = "#" + dbref(explorer);
        assertEquals("0|0|" + ref + "|hello\r0\r1\r0\r" + ref, world.look(explorer).description());

        execute(admin, """
                UPDATE object_properties SET prop_json='["okay", null]'::jsonb
                WHERE object_id='%s' AND prop_path='/native'
                """.formatted(room));
        assertTrue(assertThrows(IllegalArgumentException.class, () -> world.look(explorer))
                .getMessage().contains("nested or null"));
        execute(admin, """
                UPDATE object_properties SET prop_json=(SELECT jsonb_agg('x'::text) FROM generate_series(1, 512))
                WHERE object_id='%s' AND prop_path='/native';
                UPDATE object_properties SET prop_text='{list:native}'
                WHERE object_id='%s' AND lower(prop_path)='/_/de'
                """.formatted(room, room));
        assertEquals("x\r".repeat(511) + "x", world.look(explorer).description());
        execute(admin, "UPDATE object_properties SET prop_text='{select:512,native}|{rand:native}|"
                + "{timesub:1,0,native}' WHERE object_id='" + room + "' AND lower(prop_path)='/_/de'");
        assertEquals("x|x|x", world.look(explorer).description());
        execute(admin, """
                UPDATE object_properties SET prop_json=(SELECT jsonb_agg('x'::text) FROM generate_series(1, 513))
                WHERE object_id='%s' AND prop_path='/native'
                """.formatted(room));
        assertTrue(assertThrows(IllegalArgumentException.class, () -> world.look(explorer))
                .getMessage().contains("list limit"));
        execute(admin, """
                UPDATE object_properties SET prop_json='[]'::jsonb WHERE object_id='%s' AND prop_path='/native';
                UPDATE object_properties SET prop_text='{list:native}' WHERE object_id='%s' AND lower(prop_path)='/_/de'
                """.formatted(room, room));
        assertEquals("", world.look(explorer).description());
    }

    @Test
    public void descriptionIdentityNeverRequestsWizardAuthority() throws Exception {
        loadFixture();
        UUID explorer = actor();
        UUID room = objectId("Start/Limbo");
        execute(admin, "UPDATE object_properties SET prop_text='{name:this}' WHERE object_id='" + room
                + "' AND lower(prop_path)='/_/de'");
        DatabaseAuthorization delegate = new DatabaseAuthorization();
        AtomicInteger scoped = new AtomicInteger();
        WorldAuthorization policy = new WorldAuthorization() {
            @Override
            public boolean allows(UUID actor, UUID target, String action) {
                return delegate.allows(actor, target, action);
            }

            @Override
            public boolean allows(Connection connection, UUID actor, UUID target, String action) throws SQLException {
                return delegate.allows(connection, actor, target, action);
            }

            @Override
            public WorldAuthorization forScript(boolean wizardAuthority) {
                assertFalse(wizardAuthority);
                scoped.incrementAndGet();
                return delegate.forScript(false);
            }
        };
        assertEquals(Optional.of("Start/Limbo"), new ObjectMethods(admin, policy).describe(explorer, room));
        assertEquals(1, scoped.get());
    }

    @Test
    public void requesterNamePolicyIsLiveAndIndependentlyAuthorizedReadsRemainAvailable() throws Exception {
        loadFixture();
        UUID explorer = actor();
        UUID wizard = objectId("Wizard");
        assertTrue(RequesterNamePolicy.allows(admin, explorer));
        assertThrows(IllegalArgumentException.class,
                () -> world.capabilityCommand(explorer, "requestdefault", "name", "deny"));
        world.capabilityCommand(wizard, "requestdefault", "name", "deny");
        assertFalse(RequesterNamePolicy.allows(admin, explorer));
        world.capabilityCommand(explorer, "requestname", "me", "allow");
        assertTrue(RequesterNamePolicy.allows(admin, explorer));
        world.capabilityCommand(explorer, "requestname", "me", "deny");
        assertFalse(RequesterNamePolicy.allows(admin, explorer));
        assertThrows(IllegalArgumentException.class,
                () -> world.capabilityCommand(explorer, "requestname", "Wizard", "allow"));
        UUID room = objectId("Start/Limbo");
        execute(admin, "UPDATE object_properties SET prop_text='{name:me}' WHERE object_id='" + room
                + "' AND lower(prop_path)='/_/de'");
        assertEquals("Explorer", world.look(explorer).description());
        world.capabilityCommand(explorer, "requestname", "me", "inherit");
        assertFalse(RequesterNamePolicy.allows(admin, explorer));
        world.capabilityCommand(wizard, "requestdefault", "name", "allow");
        assertTrue(RequesterNamePolicy.allows(admin, explorer));
    }

    @Test
    public void descriptionRechecksCallPermissionBeforeReturning() throws Exception {
        loadFixture();
        UUID explorer = actor();
        UUID room = objectId("Start/Limbo");
        AtomicInteger checks = new AtomicInteger();
        WorldAuthorization changing = new WorldAuthorization() {
            @Override
            public boolean allows(UUID requester, UUID receiver, String action) {
                throw new AssertionError("Expected connection-aware authorization");
            }

            @Override
            public boolean allows(Connection connection, UUID requester, UUID receiver, String action) {
                return checks.incrementAndGet() == 1;
            }
        };
        assertEquals("Policy denied looking at the object",
                assertThrows(SQLException.class, () -> new ObjectMethods(admin, changing).describe(explorer, room))
                        .getMessage());
        assertEquals(2, checks.get());
    }

    @Test(timeout = 15000)
    public void descriptionInvalidatesWhenOwnershipChangesAndChangesBack() throws Exception {
        loadFixture();
        UUID explorer = actor();
        UUID wizard = objectId("Wizard");
        UUID room = objectId("Start/Limbo");
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger checks = new AtomicInteger();
        WorldAuthorization blocking = new WorldAuthorization() {
            @Override
            public boolean allows(UUID requester, UUID receiver, String action) {
                throw new AssertionError("Expected connection-aware authorization");
            }

            @Override
            public boolean allows(Connection connection, UUID requester, UUID receiver, String action)
                    throws SQLException {
                if (checks.incrementAndGet() == 1) {
                    entered.countDown();
                    try {
                        if (!release.await(5, TimeUnit.SECONDS)) throw new SQLException("Test timed out");
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new SQLException("Test interrupted", e);
                    }
                }
                return true;
            }
        };
        var executor = Executors.newFixedThreadPool(2);
        try {
            Future<?> looking = executor.submit(() -> {
                try (Connection connection = database.connect()) {
                    return new ObjectMethods(connection, blocking).describe(explorer, room);
                }
            });
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            CountDownLatch transferStarted = new CountDownLatch(1);
            Future<?> transfer = executor.submit(() -> {
                try (Connection connection = database.connect()) {
                    connection.setAutoCommit(false);
                    transferStarted.countDown();
                    Building.lockStructure(connection);
                    try (PreparedStatement update = connection.prepareStatement("UPDATE objects SET owner_id=? WHERE id=?")) {
                        update.setObject(1, explorer);
                        update.setObject(2, room);
                        update.executeUpdate();
                        update.setObject(1, wizard);
                        update.executeUpdate();
                    }
                    connection.commit();
                }
                return null;
            });
            assertTrue(transferStarted.await(5, TimeUnit.SECONDS));
            assertThrows(TimeoutException.class, () -> transfer.get(200, TimeUnit.MILLISECONDS));
            release.countDown();
            transfer.get(5, TimeUnit.SECONDS);
            ExecutionException failure = assertThrows(ExecutionException.class, () -> looking.get(5, TimeUnit.SECONDS));
            assertTrue(failure.getCause().getMessage().contains("ownership changed"));
        } finally {
            release.countDown();
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS));
        }
    }

    @Test
    public void describeChecksCallPolicyBeforeReadingAndDoesNotFallBack() throws Exception {
        loadFixture();
        UUID explorer = actor();
        UUID room = objectId("Start/Limbo");
        AtomicInteger checks = new AtomicInteger();
        WorldAuthorization denied = new WorldAuthorization() {
            @Override
            public boolean allows(UUID requester, UUID receiver, String action) {
                throw new AssertionError("Describe must supply its database connection to authorization");
            }

            @Override
            public boolean allows(Connection connection, UUID requester, UUID receiver, String action)
                    throws SQLException {
                assertFalse(connection.isClosed());
                assertEquals(explorer, requester);
                assertEquals(room, receiver);
                assertEquals("look", action);
                checks.incrementAndGet();
                return false;
            }
        };
        execute(admin, """
                UPDATE object_properties SET prop_type='INTEGER', prop_text=NULL, prop_integer=1
                WHERE object_id='%s' AND lower(prop_path)='/_/de'
                """.formatted(room));
        assertEquals("Policy denied looking at the object",
                assertThrows(SQLException.class, () -> new ObjectMethods(admin, denied).describe(explorer, room))
                        .getMessage());
        assertEquals("Policy denied looking at the object",
                assertThrows(SQLException.class, () -> new DatabaseWorld(database, denied).look(explorer))
                        .getMessage());
        assertEquals(2, checks.get());
        assertEquals("Description must be a STRING property",
                assertThrows(SQLException.class,
                        () -> new ObjectMethods(admin, new DatabaseAuthorization()).describe(explorer, room))
                        .getMessage());
    }

    @Test
    public void describeRejectsRemoteReceiversAndInactiveRequesters() throws Exception {
        loadFixture();
        UUID explorer = actor();
        UUID room = objectId("Start/Limbo");
        UUID garden = objectId("Garden");
        ObjectMethods methods = new ObjectMethods(admin, (requester, receiver, action) -> true);
        for (UUID receiver : List.of(garden, objectId("root"), UUID.randomUUID())) {
            assertEquals("Describe requires a local receiver",
                    assertThrows(SQLException.class, () -> methods.describe(explorer, receiver)).getMessage());
        }
        assertEquals(Optional.empty(), methods.describe(explorer, explorer));
        assertThrows(SQLException.class, () -> methods.describe(room, room));
        assertThrows(SQLException.class, () -> methods.describe(UUID.randomUUID(), room));

        assertEquals(World.MoveResult.MOVED, world.move(explorer, "north").result());
        assertThrows(SQLException.class, () -> methods.describe(explorer, room));
        assertEquals(Optional.of("A small garden. The path leads south."), methods.describe(explorer, garden));

        execute(admin, "UPDATE personas SET is_active=false WHERE object_id='" + explorer + "'");
        assertThrows(SQLException.class, () -> methods.describe(explorer, garden));
        execute(admin, "UPDATE personas SET is_active=true WHERE object_id='" + explorer + "'");
        execute(admin, "UPDATE users SET is_active=false WHERE object_id=(SELECT owner_id FROM objects WHERE id='"
                + explorer + "')");
        assertThrows(SQLException.class, () -> methods.describe(explorer, garden));
    }

    @Test
    public void startupRejectsMissingAndUnsupportedSchemaVersions() throws Exception {
        execute(admin, "UPDATE tinymire_schema_version SET version=9");
        assertTrue(assertThrows(SQLException.class, () -> world.verify()).getMessage()
                .contains("Unsupported schema version 9"));
        execute(admin, "DELETE FROM tinymire_schema_version");
        assertTrue(assertThrows(SQLException.class, () -> world.verify()).getMessage()
                .contains("Missing schema version row"));
        execute(admin, "DROP TABLE tinymire_schema_version");
        assertTrue(assertThrows(SQLException.class, () -> world.verify()).getMessage()
                .contains("Missing schema version; expected version 8"));
    }

    @Test
    public void remoteLookPolicyUsesExplicitContainerDenialAndLocalOptIns() throws Exception {
        loadFixture();
        UUID wizard = objectId("Wizard");
        UUID explorer = actor();
        UUID room = objectId("Start/Limbo");
        world.build(wizard, "@create", "Remote box");
        world.build(wizard, "@create", "Remote item");
        UUID box = objectId("Remote box");
        UUID item = objectId("Remote item");
        execute(admin, "UPDATE objects SET location_id='" + room + "' WHERE id='" + box + "'");
        execute(admin, "UPDATE objects SET location_id='" + box + "' WHERE id='" + item + "'");
        WorldAuthorization auth = new DatabaseAuthorization();
        for (String containerPolicy : List.of("inherit", "allow", "deny")) {
            for (String targetPolicy : List.of("inherit", "allow", "deny")) {
                world.capabilityCommand(wizard, "remotelook", "#" + box, containerPolicy);
                world.capabilityCommand(wizard, "remotelook", "#" + item, targetPolicy);
                assertEquals(!containerPolicy.equals("deny"),
                        auth.allowsRemoteLook(admin, explorer, box, null));
                assertEquals(!containerPolicy.equals("deny")
                                && (containerPolicy.equals("allow") || targetPolicy.equals("allow")),
                        auth.allowsRemoteLook(admin, explorer, box, item));
            }
        }
        world.capabilityCommand(wizard, "remotelook", "#" + box, "inherit");
        world.capabilityCommand(wizard, "remotelook", "#" + item, "inherit");

        assertEquals(List.of("Remote look policy: inherit.", "Type default: inherit; effective: inherit."),
                world.capabilityCommand(wizard, "remotelook", "#" + box, ""));
        assertThrows(IllegalArgumentException.class,
                () -> world.capabilityCommand(wizard, "remotelook", "#" + box, "invalid"));
        assertTrue(auth.allowsRemoteLook(admin, explorer, box, null));
        assertFalse(auth.allowsRemoteLook(admin, explorer, box, item));
        world.capabilityCommand(wizard, "remotelook", "#" + item, "allow");
        assertTrue(auth.allowsRemoteLook(admin, explorer, box, item));
        world.capabilityCommand(wizard, "remotelook", "#" + box, "deny");
        assertFalse(auth.allowsRemoteLook(admin, explorer, box, null));
        assertFalse(auth.allowsRemoteLook(admin, explorer, box, item));
        world.capabilityCommand(wizard, "objectgrant", "#" + box, "object.read_relationships #" + explorer);
        assertFalse(auth.allowsRemoteLook(admin, explorer, box, item));
        assertTrue(auth.allowsRemoteLook(admin, wizard, box, item));
        assertThrows(IllegalArgumentException.class,
                () -> world.capabilityCommand(explorer, "remotelook", "#" + box, "allow"));
        world.capabilityCommand(wizard, "remotelook", "#" + box, "allow");
        world.capabilityCommand(wizard, "remotelook", "#" + item, "inherit");
        assertTrue(auth.allowsRemoteLook(admin, explorer, box, item));
        world.capabilityCommand(wizard, "remotelook", "#" + item, "deny");
        assertTrue(auth.allowsRemoteLook(admin, explorer, box, item));
        assertFalse(auth.allowsRemoteLook(admin, explorer, box, UUID.randomUUID()));
        execute(admin, "UPDATE objects SET owner_id='" + explorer + "' WHERE id='" + box + "'");
        world.capabilityCommand(explorer, "remotelook", "#" + box, "deny");
        assertTrue(auth.allowsRemoteLook(admin, wizard, box, item));
        assertFalse(auth.forScript(false).allowsRemoteLook(admin, wizard, box, item));
        world.changeFlag(wizard, FlagCommand.parse("me=QUELL"));
        assertFalse(auth.allowsRemoteLook(admin, wizard, box, item));
        world.changeFlag(wizard, FlagCommand.parse("me=!QUELL"));
        execute(admin, "UPDATE personas SET is_active=false WHERE object_id='" + explorer + "'");
        assertFalse(auth.allowsRemoteLook(admin, explorer, box, null));
        execute(admin, "UPDATE personas SET is_active=true WHERE object_id='" + explorer + "'");
        execute(admin, "UPDATE objects SET location_id=(SELECT id FROM objects WHERE name='Garden') WHERE id='"
                + box + "'");
        assertFalse(auth.allowsRemoteLook(admin, explorer, box, null));
    }

    @Test
    public void policyTypeDefaultsAreLiveAndObjectRulesOverrideThem() throws Exception {
        loadFixture();
        UUID wizard = objectId("Wizard");
        UUID explorer = actor();
        UUID room = objectId("Start/Limbo");
        world.build(wizard, "@create", "Default box");
        world.build(wizard, "@create", "Default item");
        UUID box = objectId("Default box");
        UUID item = objectId("Default item");
        execute(admin, "UPDATE objects SET location_id='" + room + "' WHERE id='" + box + "'");
        execute(admin, "UPDATE objects SET location_id='" + box + "' WHERE id='" + item + "'");
        WorldAuthorization auth = new DatabaseAuthorization();
        assertTrue(auth.allowsRemoteLook(admin, explorer, box, null));
        assertFalse(auth.allowsRemoteLook(admin, explorer, box, item));

        assertThrows(IllegalArgumentException.class,
                () -> world.capabilityCommand(explorer, "policydefault", "THING", "look.remote deny"));
        world.capabilityCommand(wizard, "policydefault", "THING", "look.remote deny");
        assertFalse(auth.allowsRemoteLook(admin, explorer, box, null));
        assertFalse(auth.allowsRemoteLook(admin, explorer, box, item));
        world.capabilityCommand(wizard, "policy", "#" + box, "look.remote allow");
        assertTrue(auth.allowsRemoteLook(admin, explorer, box, item));
        world.capabilityCommand(wizard, "policy", "#" + box, "look.remote inherit");
        assertFalse(auth.allowsRemoteLook(admin, explorer, box, item));
        world.capabilityCommand(wizard, "policydefault", "THING", "look.remote allow");
        assertTrue(auth.allowsRemoteLook(admin, explorer, box, item));
        world.capabilityCommand(wizard, "policy", "#" + box, "look.remote deny");
        assertFalse(auth.allowsRemoteLook(admin, explorer, box, item));
        world.capabilityCommand(wizard, "policydefault", "THING", "look.remote inherit");
        world.capabilityCommand(wizard, "policy", "#" + box, "look.remote inherit");
        assertTrue(auth.allowsRemoteLook(admin, explorer, box, null));
        assertFalse(auth.allowsRemoteLook(admin, explorer, box, item));
        assertThrows(IllegalArgumentException.class,
                () -> world.capabilityCommand(wizard, "policydefault", "USER", "look.remote allow"));
        assertThrows(IllegalArgumentException.class,
                () -> world.capabilityCommand(wizard, "policydefault", "THING", "unknown allow"));
    }

    @Test
    public void policyManagementIsScopedAndAuditedSeparatelyFromRemoteLook() throws Exception {
        loadFixture();
        UUID wizard = objectId("Wizard");
        UUID explorer = actor();
        UUID room = objectId("Start/Limbo");
        world.build(wizard, "@create", "Managed box");
        world.build(wizard, "@create", "Unmanaged box");
        UUID box = objectId("Managed box");
        UUID other = objectId("Unmanaged box");
        execute(admin, "UPDATE objects SET location_id='" + room + "' WHERE id='" + box + "'");
        execute(admin, "UPDATE objects SET location_id='" + room + "' WHERE id='" + other + "'");
        world.capabilityCommand(wizard, "grant", "#" + explorer, "policy.manage object:#" + box);
        world.capabilityCommand(explorer, "policy", "#" + box, "look.remote deny");
        assertFalse(new DatabaseAuthorization().allowsRemoteLook(admin, explorer, box, null));
        assertThrows(IllegalArgumentException.class,
                () -> world.capabilityCommand(explorer, "policy", "#" + other, "look.remote allow"));
        assertThrows(IllegalArgumentException.class,
                () -> world.capabilityCommand(explorer, "policydefault", "THING", "look.remote allow"));
        assertThrows(IllegalArgumentException.class,
                () -> world.capabilityCommand(wizard, "objectgrant", "#" + box, "policy.manage *"));
        assertTrue(world.capabilityCommand(wizard, "auditobject", "#" + box, "").stream()
                .anyMatch(line -> line.contains("POLICY_OBJECT GRANT") && line.contains(explorer.toString())));
        world.capabilityCommand(explorer, "policy", "#" + box, "look.remote deny");
        try (PreparedStatement query = admin.prepareStatement("""
                SELECT count(*) FROM capability_grant_history WHERE source_kind='POLICY_OBJECT'
                    AND event='GRANT' AND details->>'object_id'=?
                """)) {
            query.setString(1, box.toString());
            try (ResultSet rows = query.executeQuery()) {
                assertTrue(rows.next());
                assertEquals(1, rows.getInt(1));
            }
        }
        world.capabilityCommand(wizard, "revoke", "#" + explorer, "policy.manage object:#" + box);
        assertThrows(IllegalArgumentException.class,
                () -> world.capabilityCommand(explorer, "policy", "#" + box, "look.remote inherit"));
    }

    @Test
    public void startupRejectsMissingInvokerAuthorityEnforcement() throws Exception {
        execute(admin, "DROP TRIGGER after_change_script_trust_owner ON objects");
        assertTrue(assertThrows(SQLException.class, () -> world.verify()).getMessage()
                .contains("Missing invoker authority policies"));
    }

    @Test
    public void startupRejectsMissingDescriptionOwnershipTracking() throws Exception {
        execute(admin, "DROP TRIGGER before_change_object_owner_generation ON objects");
        assertTrue(assertThrows(SQLException.class, () -> world.verify()).getMessage()
                .contains("Missing description ownership tracking"));
    }

    @Test
    public void startupRejectsMissingObjectPolicyTransferEnforcement() throws Exception {
        execute(admin, "DROP TRIGGER after_change_object_policy_owner ON objects");
        assertTrue(assertThrows(SQLException.class, () -> world.verify()).getMessage()
                .contains("Missing object policy definitions or transfer enforcement"));
    }

    @Test
    public void objectInformationSeparatesIdentityRelationshipsAndHiding() throws Exception {
        loadFixture();
        UUID wizard = objectId("Wizard");
        UUID explorer = actor();
        UUID room = objectId("Start/Limbo");
        UUID garden = objectId("Garden");
        UUID north = objectId("north", "Start/Limbo");
        UUID south = objectId("south", "Garden");
        ObjectInformation info = new ObjectInformation(admin, new DatabaseAuthorization(), explorer, explorer);

        assertEquals("north", info.read(north, ObjectInformation.Operation.NAME).orElseThrow().value());
        assertEquals(wizard.toString(), info.read(south, ObjectInformation.Operation.OWNER).orElseThrow().value());
        assertTrue(info.read(wizard, ObjectInformation.Operation.OWNER).isEmpty());
        assertThrows(ScriptPermissionException.class,
                () -> info.read(objectId("root"), ObjectInformation.Operation.DBREF));
        assertThrows(ScriptPermissionException.class, () -> info.read(south, ObjectInformation.Operation.NAME));
        assertThrows(ScriptPermissionException.class, () -> info.read(south, ObjectInformation.Operation.FLAGS));
        String remoteDbref = info.read(south, ObjectInformation.Operation.DBREF).orElseThrow().value();
        assertEquals("#" + remoteDbref, info.read(south, ObjectInformation.Operation.UNPARSE).orElseThrow().value());
        assertEquals(List.of("Owner: Wizard"), world.examine(explorer, "#" + south, ""));
        assertEquals(List.of("Owner: Wizard"), world.examine(explorer, "#" + south, "/**"));

        execute(admin, "UPDATE objects SET owner_id='" + explorer + "' WHERE id='" + north + "'");
        assertEquals("Garden", info.read(garden, ObjectInformation.Operation.NAME).orElseThrow().value());
        assertEquals("[\"#" + garden + "\"]",
                info.read(north, ObjectInformation.Operation.DESTINATIONS).orElseThrow().value());
        assertEquals(room.toString(), info.read(explorer, ObjectInformation.Operation.HOME).orElseThrow().value());
        assertTrue(info.read(explorer, ObjectInformation.Operation.DROP_TO).isEmpty());
        execute(admin, "INSERT INTO exit_links (exit_id, destination_kind, link_order) VALUES ('"
                + north + "', 'HOME', 1)");
        assertEquals("[\"#" + garden + "\", \"HOME\"]",
                info.read(north, ObjectInformation.Operation.DESTINATIONS).orElseThrow().value());
        world.changeFlag(wizard, FlagCommand.parse("#" + garden + "=LINK_OK"));
        assertTrue(info.read(garden, ObjectInformation.Operation.UNPARSE).orElseThrow().value().startsWith("Garden(#"));
        assertThrows(ScriptPermissionException.class, () -> info.read(garden, ObjectInformation.Operation.FLAGS));
        world.capabilityCommand(wizard, "objectgrant", "#" + south, "object.read_identity #" + explorer);
        assertEquals("south", info.read(south, ObjectInformation.Operation.NAME).orElseThrow().value());
        assertEquals("south", info.read(south, ObjectInformation.Operation.UNPARSE).orElseThrow().value());
        world.capabilityCommand(wizard, "objectgrant", "#" + south, "object.read_flags #" + explorer);
        assertTrue(info.read(south, ObjectInformation.Operation.UNPARSE).orElseThrow().value().startsWith("south(#"));

        world.changeFlag(wizard, FlagCommand.parse("#" + room + "=DARK"));
        assertThrows(ScriptPermissionException.class, () -> info.read(room, ObjectInformation.Operation.CONTENTS));
        assertThrows(ScriptPermissionException.class, () -> info.read(wizard, ObjectInformation.Operation.LOCATION));
        assertEquals(room.toString(), info.read(explorer, ObjectInformation.Operation.LOCATION).orElseThrow().value());
        assertEquals("Wizard", info.read(wizard, ObjectInformation.Operation.NAME).orElseThrow().value());
        assertTrue(info.read(room, ObjectInformation.Operation.EXITS).orElseThrow().value().contains(north.toString()));
        assertEquals("Start/Limbo", world.look(explorer).name());
        world.capabilityCommand(wizard, "objectgrant", "#" + room, "object.read_relationships #" + explorer);
        assertTrue(info.read(room, ObjectInformation.Operation.CONTENTS).orElseThrow().value().contains(wizard.toString()));
        assertEquals(room.toString(), info.read(wizard, ObjectInformation.Operation.LOCATION).orElseThrow().value());
        world.capabilityCommand(wizard, "objectrevoke", "#" + room, "object.read_relationships #" + explorer);

        world.build(wizard, "@create", "Hidden test box");
        UUID box = objectId("Hidden test box");
        execute(admin, "UPDATE objects SET owner_id='" + explorer + "' WHERE id='" + box + "'");
        world.build(wizard, "@create", "Hidden test item");
        UUID item = objectId("Hidden test item");
        execute(admin, "UPDATE objects SET location_id='" + box + "', owner_id='" + explorer + "' WHERE id='" + item + "'");
        world.capabilityCommand(explorer, "objectgrant", "#" + box, "object.hide_contents *");
        assertEquals(box.toString(), info.read(item, ObjectInformation.Operation.LOCATION).orElseThrow().value());
        assertTrue(info.read(box, ObjectInformation.Operation.CONTENTS).orElseThrow().value().contains(item.toString()));
        world.capabilityCommand(explorer, "objectgrant", "#" + item, "object.read_relationships #" + wizard);
        world.changeFlag(wizard, FlagCommand.parse("me=QUELL"));
        ObjectInformation other = new ObjectInformation(admin, new DatabaseAuthorization(), wizard, wizard);
        assertThrows(ScriptPermissionException.class, () -> other.read(item, ObjectInformation.Operation.LOCATION));
        world.capabilityCommand(explorer, "objectgrant", "#" + box, "object.read_relationships #" + wizard);
        assertEquals(box.toString(), other.read(item, ObjectInformation.Operation.LOCATION).orElseThrow().value());
        world.changeFlag(wizard, FlagCommand.parse("me=!QUELL"));
        assertThrows(IllegalArgumentException.class,
                () -> world.capabilityCommand(wizard, "objectgrant", "#" + north, "object.hide_contents *"));
    }

    @Test(timeout = 60000)
    public void objectInformationCollectionsEnforceTheExactLimit() throws Exception {
        loadFixture();
        UUID wizard = objectId("Wizard");
        world.build(wizard, "@dig", "Limit Room");
        UUID room = objectId("Limit Room");
        execute(admin, """
                WITH new_objects AS (
                  INSERT INTO objects (object_type, name, owner_id, location_id)
                  SELECT 'THING', 'Limit item ' || i, '%s', '%s' FROM generate_series(1, 4096) i
                  RETURNING id
                )
                INSERT INTO things (object_id, home_id) SELECT id, '%s' FROM new_objects
                """.formatted(wizard, room, room));
        ObjectInformation info = new ObjectInformation(admin, new DatabaseAuthorization(), wizard, wizard);
        assertEquals(4096, info.read(room, ObjectInformation.Operation.CONTENTS).orElseThrow().value()
                .chars().filter(character -> character == '#').count());
        execute(admin, """
                WITH new_object AS (
                  INSERT INTO objects (object_type, name, owner_id, location_id)
                  VALUES ('THING', 'One too many', '%s', '%s') RETURNING id
                )
                INSERT INTO things (object_id, home_id) SELECT id, '%s' FROM new_object
                """.formatted(wizard, room, room));
        assertThrows(ObjectInformation.Limit.class, () -> info.read(room, ObjectInformation.Operation.CONTENTS));
    }

    @Test
    public void objectInformationUsesExitLocationForDelegatedAuthority() throws Exception {
        loadFixture();
        UUID wizard = objectId("Wizard");
        UUID explorer = actor();
        UUID garden = objectId("Garden");
        UUID north = objectId("north", "Start/Limbo");
        UUID south = objectId("south", "Garden");
        UUID script = publishJavaScript("Delegated locality", wizard, wizard, "").frame().revision().script();
        execute(admin, "UPDATE objects SET location_id='" + garden + "' WHERE id='" + script + "'");
        world.build(wizard, "@open", "delegated-locality=#" + script);
        UUID exit = objectId("delegated-locality");
        execute(admin, "UPDATE objects SET owner_id='" + explorer + "' WHERE id='" + exit + "'");
        world.scriptCommand(explorer, "authority", "#" + exit, "exit-owner");
        world.capabilityCommand(wizard, "grant", "Wizard", "script.publish_delegated object:#" + script);
        world.scriptCommand(wizard, "publish-delegated", "#" + script, "");
        ExecutionContext context = ExecutionContext.start(admin, explorer, script, exit, null, true);

        assertEquals("north", world.readScriptObjectInformation(context, north, ObjectInformation.Operation.NAME)
                .orElseThrow().value());
        assertThrows(ScriptPermissionException.class,
                () -> world.readScriptObjectInformation(context, south, ObjectInformation.Operation.NAME));
    }

    @Test(timeout = 30000)
    public void luaObjectInformationAndContextUseThePrincipalAndScriptLocation() throws Exception {
        String library = System.getProperty("tinymire.lua.testLibrary");
        assumeTrue("Set tinymire.lua.testLibrary for Lua integration tests", library != null && !library.isBlank());
        loadFixture();
        UUID wizard = objectId("Wizard");
        UUID explorer = actor();
        UUID room = objectId("Start/Limbo");
        UUID remote = objectId("south", "Garden");
        UUID north = objectId("north", "Start/Limbo");
        ExecutionContext initial = publishJavaScript("Object API", explorer, wizard, "");
        UUID script = initial.frame().revision().script();
        execute(admin, "UPDATE objects SET location_id='" + room + "' WHERE id='" + script + "'");
        world.scriptCommand(explorer, "language", "#" + script, "LUA");
        String source = """
                local local_exit = world:object('%s')
                local remote = world:object('%s')
                local room = world:object('%s')
                assert(local_exit:name() == 'north' and local_exit:type() == 'EXIT')
                assert(remote:dbref() >= 0 and remote:unparse() == '#' .. remote:dbref())
                assert(remote:owner().id == '%s')
                assert(not pcall(remote.name, remote))
                assert(not pcall(remote.flags, remote))
                assert(not pcall(remote.pronoun_sub, remote, '%%n'))
                assert(remote:pronoun_sub('%%%%n') == '%%n')
                assert(not pcall(room.contents, room))
                assert(#room:exits() > 0)
                assert(context.location == nil and context:status('location') == 'withheld')
                assert(world:object('%s'):owner() == nil)
                assert(not pcall(world:object('%s').dbref, world:object('%s')))
                print('ok')
                """.formatted(north, remote, room, wizard, wizard, objectId("root"), objectId("root"));
        world.saveScript(explorer, script, World.ScriptLanguage.LUA, source);
        world.scriptCommand(explorer, "publish", "#" + script, "");
        world.changeFlag(wizard, FlagCommand.parse("#" + room + "=DARK"));
        ServerConfig.ScriptConfig config = new ServerConfig.ScriptConfig(2, 20, Path.of(library));
        LuaRuntime runtime = new LuaRuntime(world, new ScriptExecutionCoordinator(config), Path.of(library));
        assertEquals("ok\n", runtime.execute(world.startScript(wizard, script, null)).standard());
    }

    @Test
    public void wizardAlertEligibilityIncludesQuelledWizards() throws Exception {
        loadFixture();
        UUID wizard = objectId("Wizard");
        assertTrue(world.isWizard(wizard));
        assertFalse(world.isWizard(actor()));
        execute(admin, "UPDATE objects SET flags=array_append(flags, 'QUELL'::object_flag_enum) WHERE id='" + wizard + "'");
        assertTrue(world.isWizard(wizard));
        execute(admin, "UPDATE objects SET flags=array_remove(flags, 'WIZARD'::object_flag_enum) WHERE id='" + wizard + "'");
        assertFalse(world.isWizard(wizard));
    }

    @Test(timeout = 30000)
    public void javascriptReportsSqlFailuresEvenWhenGuestCatchesThem() throws Exception {
        loadFixture();
        UUID wizard = objectId("Wizard");
        ExecutionContext context = publishJavaScript("AlertScript", wizard, wizard,
                "try { world.readProperty('" + wizard + "', '/missing'); } catch (e) { print('caught'); }");
        execute(admin, "ALTER TABLE object_properties RENAME TO unavailable_object_properties");
        AtomicInteger failures = new AtomicInteger();
        World.ScriptInteraction interaction = new World.ScriptInteraction() {
            public void output(String text) { }
            public World.ScriptInput readLine() { return null; }
            public void cancel() { }
            public void databaseFailure() { failures.incrementAndGet(); }
        };
        assertEquals("caught\n", new JavaScriptRuntime(world).execute(context, interaction).standard());
        assertEquals(1, failures.get());
    }

    @Test
    public void registrationsUseTrustedSourcesAndRevokeEnvironmentApprovalOnTransfer() throws Exception {
        loadFixture();
        UUID wizard = objectId("Wizard");
        UUID explorer = actor();
        UUID room = objectId("Start/Limbo");
        UUID north = objectId("north", "Start/Limbo");
        UUID south = objectId("south", "Garden");
        assertEquals(List.of("Property set."), world.registrationCommand(wizard, "#prop @ #" + south + "=alias"));
        assertEquals(south, ObjectExamination.resolve(admin, explorer, "$alias").id());
        assertEquals(List.of("Property set."),
                world.registrationCommand(wizard, "#prop :/scratch #" + south + "=entry"));
        assertTrue(world.examine(wizard, "me", "/scratch/entry").getFirst().contains("#"));
        assertEquals(List.of("Property set."), world.registrationCommand(wizard, "#" + south + "=choice"));
        assertEquals(south, ObjectExamination.resolve(admin, explorer, "$choice").id());
        assertEquals("Permission denied.",
                world.changeProperty(explorer, PropertyCommand.parse("$choice=example:value", false)));
        assertEquals(List.of("Property set."),
                world.registrationCommand(wizard, "#prop here #" + north + "=choice"));
        assertEquals(south, ObjectExamination.resolve(admin, explorer, "$choice").id());
        world.capabilityCommand(wizard, "objectgrant", "#" + room, "registration.environment *");
        assertEquals(north, ObjectExamination.resolve(admin, explorer, "$choice").id());
        assertEquals(List.of("Property set."), world.registrationCommand(explorer, "#me #" + south + "=choice"));
        assertEquals(south, ObjectExamination.resolve(admin, explorer, "$choice").id());
        execute(admin, "UPDATE object_properties SET prop_type='STRING', prop_reference_id=NULL, prop_text='bad' "
                + "WHERE object_id='" + explorer + "' AND prop_path='/_reg/choice'");
        assertTrue(ObjectExamination.resolve(admin, explorer, "$choice").error().contains("invalid"));
        world.build(wizard, "@create", "Disposable Registration Target");
        UUID disposable = objectId("Disposable Registration Target");
        world.registrationCommand(wizard, "#" + south + "=deleted");
        world.registrationCommand(explorer, "#me #" + disposable + "=deleted");
        execute(admin, "DELETE FROM objects WHERE id='" + disposable + "'");
        assertTrue(ObjectExamination.resolve(admin, explorer, "$deleted").error().contains("missing"));
        execute(admin, "UPDATE objects SET owner_id='" + explorer + "' WHERE id='" + room + "'");
        try (PreparedStatement query = admin.prepareStatement(
                "SELECT count(*) FROM object_capability_policies WHERE object_id=? AND capability='registration.environment'")) {
            query.setObject(1, room);
            try (ResultSet rows = query.executeQuery()) {
                rows.next();
                assertEquals(0, rows.getInt(1));
            }
        }
    }

    @Test
    public void matchingFindsInheritedExitsAndExplicitGroupRegistrations() throws Exception {
        loadFixture();
        UUID wizard = objectId("Wizard");
        UUID explorer = actor();
        assertEquals(explorer, ObjectExamination.resolve(admin, wizard, "*Explorer").id());
        assertEquals("I don't see that here.", ObjectExamination.resolve(admin, explorer, "*Wizard").error());
        world.build(wizard, "@action", "inherited-test=#0");
        UUID exit = objectId("inherited-test");
        assertEquals(exit, ObjectExamination.resolve(admin, explorer, "inherited-test").id());
        execute(admin, """
                INSERT INTO objects (dbref, object_type, name, owner_id)
                  SELECT 50, 'GROUP', 'Matching Group', id FROM objects WHERE id='%s';
                INSERT INTO groups (object_id) SELECT id FROM objects WHERE dbref=50;
                INSERT INTO group_members (group_id, persona_id, role)
                  SELECT (SELECT id FROM objects WHERE dbref=50), '%s', 'member';
                """.formatted(wizard, explorer));
        assertEquals(List.of("Property set."), world.registrationCommand(wizard, "#prop #50 #" + exit + "=item"));
        assertEquals(exit, ObjectExamination.resolve(admin, explorer, "$#50:item").id());
        assertEquals("I don't see that here.", ObjectExamination.resolve(admin, explorer, "$item").error());
        execute(admin, "DELETE FROM group_members WHERE group_id=(SELECT id FROM objects WHERE dbref=50)");
        assertEquals("Group registration unavailable.", ObjectExamination.resolve(admin, explorer, "$#50:item").error());
    }

    @Test
    public void objectMatchingHonorsExitPriorityAndWordPrefixes() throws Exception {
        loadFixture();
        UUID wizard = objectId("Wizard");
        UUID explorer = actor();
        world.build(wizard, "@action", "matching-exit=#0");
        world.build(wizard, "@action", "matching-exit=here");
        UUID local = objectId("matching-exit", "Start/Limbo");
        UUID global = objectId("matching-exit", "Global Environment");
        assertEquals(local, ObjectExamination.resolve(admin, explorer, "matching-exit").id());
        world.capabilityCommand(wizard, "grant", "#" + global, "exit.dispatch_priority global");
        assertEquals(global, ObjectExamination.resolve(admin, explorer, "matching-exit").id());
        world.build(wizard, "@create", "Test Orange");
        assertEquals(objectId("Test Orange"), ObjectExamination.resolve(admin, wizard, "oran").id());
    }

    @Test
    public void objectWordPrefixesPreservePunctuationAndRemainingText() throws Exception {
        loadFixture();
        UUID wizard = objectId("Wizard");
        world.scriptCommand(wizard, "create", "cmd-lineedit-test.lua", "LUA");
        world.scriptCommand(wizard, "create", "lib-lineedit.lua", "LUA");
        world.scriptCommand(wizard, "create", "muf-test-2020.muf", "LUA");
        world.build(wizard, "@create", "Test Orange");
        world.build(wizard, "@action", "lineedit-test;le=here");
        world.build(wizard, "@action", "run-test=here");
        UUID command = objectId("cmd-lineedit-test.lua");
        UUID library = objectId("lib-lineedit.lua");
        UUID dated = objectId("muf-test-2020.muf");
        for (String selector : List.of("cmd-lineedit-", "lineedit-", "LINEEDIT-T", "test.lua", "cmd-lineedit-test.l")) {
            assertEquals(selector, command, ObjectExamination.resolve(admin, wizard, selector).id());
        }
        assertEquals(library, ObjectExamination.resolve(admin, wizard, "lineedit.lua").id());
        for (String selector : List.of("linee", "lineedit")) {
            assertEquals(selector, "I don't know which one you mean.",
                    ObjectExamination.resolve(admin, wizard, selector).error());
        }
        for (String selector : List.of("2020", "2020.m", "test-2020.")) {
            assertEquals(selector, dated, ObjectExamination.resolve(admin, wizard, selector).id());
        }
        assertEquals(objectId("Test Orange"), ObjectExamination.resolve(admin, wizard, "test oran").id());
        for (String selector : List.of("run", "ineedit", "edit-test", "test_2020", "ex 2020", ".lua")) {
            assertEquals(selector, "I don't see that here.",
                    ObjectExamination.resolve(admin, wizard, selector).error());
        }
        UUID exit = objectId("lineedit-test;le");
        assertEquals(exit, ObjectExamination.resolve(admin, wizard, "lineedit-test").id());
        assertEquals(exit, ObjectExamination.resolve(admin, wizard, "le").id());
        world.build(wizard, "@create", "lineedit-");
        assertEquals(objectId("lineedit-"), ObjectExamination.resolve(admin, wizard, "lineedit-").id());
    }

    @Test
    public void objectTypeFiltersApplyBeforePrecedenceAndAmbiguity() throws Exception {
        loadFixture();
        UUID wizard = objectId("Wizard");
        Set<World.ObjectType> scripts = Set.of(World.ObjectType.SCRIPT);
        world.scriptCommand(wizard, "create", "Filter Script", "LUA");
        UUID script = objectId("Filter Script");
        world.build(wizard, "@create", "Filter Script");
        assertEquals("I don't know which one you mean.",
                ObjectExamination.resolve(admin, wizard, "Filter Script").error());
        assertEquals(script, ObjectExamination.resolve(admin, wizard, "Filter Script", scripts).id());
        world.build(wizard, "@create", "Filter");
        UUID thing = objectId("Filter");
        assertEquals(thing, ObjectExamination.resolve(admin, wizard, "Filter").id());
        assertEquals(script, ObjectExamination.resolve(admin, wizard, "Filter", scripts).id());
        world.build(wizard, "@action", "Filter;flt=here");
        UUID exit = objectId("Filter;flt");
        assertEquals(exit, ObjectExamination.resolve(admin, wizard, "flt", Set.of(World.ObjectType.EXIT)).id());
        assertEquals(script, ObjectExamination.resolve(admin, wizard, "Filter", scripts).id());
        assertEquals("I don't see that here.",
                ObjectExamination.resolve(admin, wizard, "flt", scripts).error());
        assertEquals(List.of("Property set."),
                world.registrationCommand(wizard, "#me #" + thing + "=filtered"));
        assertEquals(List.of("Property set."),
                world.registrationCommand(wizard, "#prop here #" + script + "=filtered"));
        for (String selector : List.of("#" + thing, "#2PW", "$filtered", "me", "here", "*Wizard")) {
            assertEquals(selector, "I don't see that here.",
                    ObjectExamination.resolve(admin, wizard, selector, scripts).error());
        }
        assertEquals(script, ObjectExamination.resolve(admin, wizard, "#" + script, scripts).id());
        assertEquals(wizard, ObjectExamination.resolve(admin, wizard, "*Wizard",
                Set.of(World.ObjectType.PERSONA)).id());
        assertEquals(wizard, ObjectExamination.resolve(admin, wizard, "#2PW",
                Set.of(World.ObjectType.PERSONA)).id());
        assertEquals(objectId("Start/Limbo"), ObjectExamination.resolve(admin, wizard, "here",
                Set.of(World.ObjectType.ROOM)).id());
        assertEquals("I don't know which one you mean.", ObjectExamination.resolve(admin, wizard, "Filter Script",
                Set.of(World.ObjectType.SCRIPT, World.ObjectType.THING)).error());
        assertThrows(IllegalArgumentException.class,
                () -> ObjectExamination.resolve(admin, wizard, "Filter", Set.of()));
        world.scriptCommand(wizard, "create", "Filter Second", "LUA");
        assertEquals("I don't know which one you mean.",
                ObjectExamination.resolve(admin, wizard, "Filter", scripts).error());
    }

    @Test
    public void typeSpecificBuiltinsIgnoreUnrelatedNameMatches() throws Exception {
        loadFixture();
        UUID wizard = objectId("Wizard");
        world.scriptCommand(wizard, "create", "Typed Program", "LUA");
        UUID script = objectId("Typed Program");
        world.build(wizard, "@create", "Typed");
        assertEquals(script, world.openScript(wizard, "Typed").id());
        assertEquals(List.of("Draft language set to LUA."),
                world.scriptCommand(wizard, "language", "Typed", "LUA"));
        world.build(wizard, "@action", "Typed;typed-exit=here");
        UUID exit = objectId("Typed;typed-exit");
        assertEquals(List.of("Exit authority: script-owner."),
                world.scriptCommand(wizard, "authority", "Typed", ""));
        assertEquals("Action attached.", world.build(wizard, "@attach", "Typed=here"));
        assertTrue(world.capabilityCommand(wizard, "propgrant", "invoker", "read Typed exact /_reg")
                .getFirst().startsWith("Property grant created:"));
        world.scriptCommand(wizard, "create", "Typed Container", "LUA");
        UUID unrelatedScript = objectId("Typed Container");
        world.build(wizard, "@create", "Typed Container");
        world.build(wizard, "@action", "filtered-action=Typed Container");
        try (PreparedStatement query = admin.prepareStatement("""
                SELECT source.object_type FROM objects action JOIN objects source ON source.id=action.location_id
                WHERE action.name='filtered-action'
                """); ResultSet rows = query.executeQuery()) {
            assertTrue(rows.next());
            assertEquals("THING", rows.getString(1));
        }
        assertEquals("Home reset to the owning persona.", world.build(wizard, "@unlink", "Typed"));
        assertTrue(assertThrows(IllegalArgumentException.class,
                () -> world.openScript(wizard, "#" + exit)).getMessage().contains("I don't see that here."));
        assertTrue(assertThrows(IllegalArgumentException.class,
                () -> world.build(wizard, "@attach", "#" + unrelatedScript + "=here"))
                .getMessage().contains("I don't see that here."));
    }

    @Test
    public void startupRequiresRegistrationMigration() throws Exception {
        execute(admin, """
                DROP TRIGGER after_change_registration_environment_owner ON objects;
                DROP FUNCTION trg_revoke_registration_environment();
                DELETE FROM object_capability_policies WHERE capability='registration.environment';
                DELETE FROM capability_allowed_scopes WHERE capability='registration.environment';
                DELETE FROM capability_definitions WHERE name='registration.environment';
                """);
        assertTrue(assertThrows(SQLException.class, () -> world.verify()).getMessage()
                .contains("Missing registration environment policy"));
        execute(admin, resource("/db/legacy/registration-environment-migration.sql"));
        world.verify();
    }

    @Test(timeout = 30000)
    public void luaNamedRequireUsesTopLevelRegistrationsAndUuidCache() throws Exception {
        String nativeLibrary = System.getProperty("tinymire.lua.testLibrary");
        assumeTrue("Set tinymire.lua.testLibrary for Lua integration tests",
                nativeLibrary != null && !nativeLibrary.isBlank());
        loadFixture();
        UUID wizard = objectId("Wizard");
        UUID explorer = actor();
        UUID library = publishJavaScript("NamedLibrary", explorer, wizard, "").frame().revision().script();
        UUID script = publishJavaScript("NamedCaller", explorer, wizard, "").frame().revision().script();
        UUID nested = publishJavaScript("NamedNested", explorer, wizard, "").frame().revision().script();
        UUID unapproved = publishJavaScript("NamedUnapproved", wizard, wizard, "").frame().revision().script();
        world.saveScript(explorer, library, World.ScriptLanguage.LUA, "return {}");
        world.scriptCommand(explorer, "publish", "#" + library, "");
        world.saveScript(explorer, nested, World.ScriptLanguage.LUA, "return require('$parser')");
        world.scriptCommand(explorer, "publish", "#" + nested, "");
        world.saveScript(wizard, unapproved, World.ScriptLanguage.LUA, "return {}");
        world.scriptCommand(wizard, "publish", "#" + unapproved, "");
        assertEquals(List.of("Property set."),
                world.registrationCommand(explorer, "#prop #" + script + " #" + library + "=lib/parser"));
        world.registrationCommand(explorer, "#prop #" + nested + " #" + unapproved + "=lib/parser");
        world.registrationCommand(explorer, "#prop #" + script + " #" + unapproved + "=lib/unapproved");
        world.saveScript(explorer, script, World.ScriptLanguage.LUA, """
                local a=require('$parser')
                assert(a==require('%s'))
                assert(a==require('%s'))
                local ok,err=pcall(require,'$unapproved')
                assert(not ok and err:find('unavailable'))
                local me=world:match('me')
                assert(me.id=='%s' and me:dbref()==2)
                assert(world:match_filtered('me',{'PERSONA'}).id==me.id)
                local excluded,why=world:match_filtered('me',{'SCRIPT'})
                assert(excluded==nil and why=='notFound')
                assert(world:match('$lib/parser','%s').id=='%s')
                local matched=world:match_filtered('$lib/parser',{'SCRIPT'},'%s')
                assert(matched.id=='%s' and matched:type()=='SCRIPT')
                excluded,why=world:match_filtered('$lib/parser',{'THING'},'%s')
                assert(excluded==nil and why=='notFound')
                assert(world:match('*Wizard')==nil)
                assert(not pcall(world.match,world,'$private'))
                assert(not pcall(world.match_filtered,world,'$private',{'SCRIPT'}))
                local missing,reason=world:match('not a real object')
                assert(missing==nil and reason=='notFound')
                print('matched')
                """.formatted(library, nested, wizard, script, library, script, library, script));
        world.scriptCommand(explorer, "publish", "#" + script, "");
        ExecutionContext context = world.startScript(wizard, script, null);
        ServerConfig.ScriptConfig config = new ServerConfig.ScriptConfig(2, 10, Path.of(nativeLibrary));
        DatabaseWorld enabled = new DatabaseWorld(database, new DatabaseAuthorization(),
                ServerConfig.AuthenticationConfig.defaults(), config);
        LuaRuntime runtime = new LuaRuntime(enabled, new ScriptExecutionCoordinator(config), Path.of(nativeLibrary));
        assertEquals("matched\n", runtime.execute(context).standard());
        world.registrationCommand(wizard, "#" + library + "=lib/global-library");
        assertEquals(library, enabled.matchScriptObject(context, true, "global-library", null).id());
        execute(admin, "UPDATE objects SET owner_id='" + explorer + "' WHERE dbref=0");
        assertEquals("I don't see that here.",
                enabled.matchScriptObject(context, true, "global-library", null).error());
    }

    @Test
    public void startupRequiresObjectNameMigration() throws Exception {
        execute(admin, "DROP INDEX idx_objects_persona_name");
        try {
            world.verify();
            fail("Missing persona name uniqueness must prevent startup");
        } catch (SQLException expected) {
            assertTrue(expected.getMessage().contains("Missing object name constraints"));
        }
    }

    @Test
    public void startupRequiresExitArgumentMigration() throws Exception {
        execute(admin, "DELETE FROM capability_flag_effects WHERE capability='exit.accept_arguments'");
        try {
            world.verify();
            fail("Missing exit argument flag mapping must prevent startup");
        } catch (SQLException expected) {
            assertTrue(expected.getMessage().contains("Missing exit argument capability"));
        }
        execute(admin, resource("/db/legacy/exit-arguments-migration.sql"));
        world.verify();
    }

    @Test
    public void buildingAndScriptCreationRejectLegacyNameSyntax() throws Exception {
        UUID wizard = world.findPersona("Wizard").orElseThrow();
        assertBuildRejected(wizard, "@dig", "Room !trap", "Invalid object name");
        assertBuildRejected(wizard, "@open", "north;room !trap", "Invalid object name");
        assertThrowsScriptError(() -> world.scriptCommand(wizard, "create", "Script !trap", "JS"), "Invalid object name");
        assertTrue(world.build(wizard, "@create", "Box!").contains("Thing created"));
    }

    @Test
    public void buildingRequiresFlagOrCapabilityAndControlOfSources() throws Exception {
        loadFixture();
        UUID explorer = actor();
        UUID wizard = world.findPersona("Wizard").orElseThrow();
        assertBuildRejected(explorer, "@create", "Box", "Permission denied");
        assertEquals("Permission denied.", world.changeFlag(explorer, FlagCommand.parse("me=WIZARD")));
        assertEquals("Permission denied.", world.changeFlag(explorer, FlagCommand.parse("me=BUILDER")));
        assertEquals("Flag set.", world.changeFlag(explorer, FlagCommand.parse("me=STICKY")));
        assertEquals("Flag reset.", world.changeFlag(explorer, FlagCommand.parse("me=!STICKY")));
        assertEquals(List.of("Capability granted."),
                world.capabilityCommand(wizard, "grant", "Explorer", "build.create global"));
        assertTrue(world.build(explorer, "@create", "Box").contains("Thing created"));
        assertBuildRejected(explorer, "@open", "door", "Permission denied");
        world.capabilityCommand(wizard, "revoke", "Explorer", "build.create global");
        assertBuildRejected(explorer, "@create", "Another", "Permission denied");
        assertEquals("Flag set.", world.changeFlag(wizard, FlagCommand.parse("Explorer=BUILDER")));
        assertTrue(world.build(explorer, "@dig", "Room").contains("Room created"));
        assertEquals("Flag reset.", world.changeFlag(wizard, FlagCommand.parse("Explorer=!BUILDER")));
        assertBuildRejected(explorer, "@create", "Another", "Permission denied");
        assertEquals("Flag set.", world.changeFlag(wizard, FlagCommand.parse("me=QUELL")));
        assertThrowsScriptError(() -> world.capabilityCommand(wizard, "grant", "Explorer", "build.create global"),
                "Permission denied");
        assertEquals("Flag reset.", world.changeFlag(wizard, FlagCommand.parse("me=!QUELL")));
        assertEquals(List.of("Capability granted."),
                world.capabilityCommand(wizard, "grant", "Explorer", "build.create global"));
    }

    @Test
    public void propertyPermissionsFilterListingsAndProtectSubtreeDeletes() throws Exception {
        loadFixture();
        UUID explorer = actor();
        UUID wizard = world.findPersona("Wizard").orElseThrow();
        execute(admin, """
            INSERT INTO object_properties (object_id, prop_path, prop_type, prop_text)
              SELECT id, path, 'STRING', path FROM objects
              CROSS JOIN unnest(ARRAY['/public', '/.private', '/_private', '/%private',
                                      '/~visible', '/@hidden', '/public/@hidden']) path
              WHERE name='Explorer';
            """);
        List<String> own = world.examine(explorer, "me", "/**");
        assertTrue(own.stream().anyMatch(line -> line.contains("/.private")));
        assertTrue(own.stream().anyMatch(line -> line.contains("/_private")));
        assertTrue(own.stream().anyMatch(line -> line.contains("/%private")));
        assertTrue(own.stream().anyMatch(line -> line.contains("/~visible")));
        assertFalse(own.stream().anyMatch(line -> line.contains("@hidden")));
        assertEquals("Permission denied.", world.changeProperty(explorer, PropertyCommand.parse("me=/~visible:no", false)));
        assertEquals("Permission denied.", world.changeProperty(explorer, PropertyCommand.parse("me=/@hidden:no", false)));
        assertEquals("Permission denied.", world.changeProperty(explorer, PropertyCommand.parse("me=/public:", false)));
        assertEquals("Permission denied.", world.changeProperty(explorer, PropertyCommand.parse("me=:clear", false)));
        assertTrue(world.examine(wizard, "Explorer", "/**").stream().anyMatch(line -> line.contains("@hidden")));
        assertEquals("Property tree removed.", world.changeProperty(wizard, PropertyCommand.parse("Explorer=/public:", false)));

        execute(admin, """
            INSERT INTO object_properties (object_id, prop_path, prop_type, prop_text)
              SELECT id, path, 'STRING', path FROM objects
              CROSS JOIN unnest(ARRAY['/public', '/.private', '/_private', '/%private', '/~visible', '/@hidden']) path
              WHERE dbref=1;
            """);
        assertEquals(List.of("Owner: Wizard"), world.examine(explorer, "here", "/**"));
        assertFalse(world.examine(explorer, "here", "").contains("A quiet starting room with a path north."));
        assertEquals("A quiet starting room with a path north.", world.look(explorer).description());
        assertEquals("Permission denied.", world.changeProperty(explorer, PropertyCommand.parse("here=/public:no", false)));
    }

    @Test
    public void publicFlagsPermitOnlyTheirIntendedBuildingOperations() throws Exception {
        loadFixture();
        UUID explorer = actor();
        UUID wizard = world.findPersona("Wizard").orElseThrow();
        world.capabilityCommand(wizard, "grant", "Explorer", "build.create global");
        world.build(explorer, "@action", "button=me");
        String button = reference("button");
        assertBuildRejected(explorer, "@link", button + "=#5", "Permission denied");
        world.changeFlag(wizard, FlagCommand.parse("#5=ABODE"));
        assertBuildRejected(explorer, "@link", button + "=#5", "Permission denied");
        assertEquals("Home set.", world.build(explorer, "@link", "me=#5"));
        world.changeFlag(wizard, FlagCommand.parse("#5=LINK_OK"));
        assertEquals("Exit linked.", world.build(explorer, "@link", button + "=#5"));
        assertBuildRejected(explorer, "@teleport", "#5", "Permission denied");
        world.changeFlag(wizard, FlagCommand.parse("#1=JUMP_OK"));
        assertBuildRejected(explorer, "@teleport", "#5", "Permission denied");
        world.changeFlag(wizard, FlagCommand.parse("#5=JUMP_OK"));
        assertEquals("Teleported.", world.build(explorer, "@teleport", "#5"));
    }

    @Test
    public void objectPoliciesAndMappedFlagsUseIndependentGrantSources() throws Exception {
        loadFixture();
        UUID explorer = actor();
        UUID wizard = world.findPersona("Wizard").orElseThrow();
        execute(admin, """
            INSERT INTO objects (dbref, object_type, name, owner_id, location_id)
              SELECT 80, 'PERSONA', 'Visitor', owner_id, location_id FROM objects WHERE name='Explorer';
            INSERT INTO personas (object_id, home_id) SELECT id, location_id FROM objects WHERE dbref=80;
            """);
        UUID visitor = world.findPersona("Visitor").orElseThrow();
        world.capabilityCommand(wizard, "grant", "Explorer", "build.create global");
        world.build(explorer, "@dig", "Policy room");
        String room = reference("Policy room");
        execute(admin, "UPDATE capability_definitions SET owner_manageable=false WHERE name='exit.destination'");
        assertEquals("Permission denied.", world.changeFlag(explorer, FlagCommand.parse(room + "=LINK_OK")));
        assertEquals("Flag set.", world.changeFlag(explorer, FlagCommand.parse(room + "=ABODE")));
        assertEquals("Flag reset.", world.changeFlag(explorer, FlagCommand.parse(room + "=!ABODE")));
        execute(admin, "UPDATE capability_definitions SET owner_manageable=true WHERE name='exit.destination'");
        assertBuildRejected(visitor, "@link", "me=" + room, "Permission denied");
        assertThrowsScriptError(() -> world.capabilityCommand(visitor, "objectgrant", room,
                "link.destination *"), "Permission denied");
        assertThrowsScriptError(() -> world.capabilityCommand(explorer, "objectgrant", room,
                "script.publish_delegated Visitor"), "wrong type");
        assertEquals(List.of("Object policy granted."), world.capabilityCommand(explorer,
                "objectgrant", room, "link.destination Visitor"));
        assertTrue(world.capabilityCommand(explorer, "objectlist", room, "").contains("link.destination #80"));
        assertEquals("Home set.", world.build(visitor, "@link", "me=" + room));
        assertEquals(List.of("Capability applies to target."),
                world.capabilityCommand(visitor, "check", "me", "link.destination " + room));
        assertEquals(List.of("Capability does not apply to target."),
                world.capabilityCommand(visitor, "check", "me", "exit.destination " + room));
        assertThrowsScriptError(() -> world.capabilityCommand(visitor, "objectrevoke", room,
                "link.destination Visitor"), "Permission denied");
        assertEquals("Flag set.", world.changeFlag(explorer, FlagCommand.parse(room + "=ABODE")));
        assertEquals(List.of("Object policy revoked."), world.capabilityCommand(explorer,
                "objectrevoke", room, "link.destination Visitor"));
        assertEquals("Home set.", world.build(visitor, "@link", "me=" + room));
        assertEquals("Flag reset.", world.changeFlag(explorer, FlagCommand.parse(room + "=!ABODE")));
        assertBuildRejected(visitor, "@link", "me=" + room, "Permission denied");
        world.capabilityCommand(explorer, "objectgrant", room, "link.destination *");
        assertTrue(world.capabilityCommand(explorer, "objectlist", room, "").contains("link.destination *"));
        assertEquals("Home set.", world.build(visitor, "@link", "me=" + room));
        world.capabilityCommand(explorer, "objectrevoke", room, "link.destination *");
        assertBuildRejected(visitor, "@link", "me=" + room, "Permission denied");
        assertEquals("Permission denied.", world.changeFlag(visitor, FlagCommand.parse(room + "=LINK_OK")));
        world.scriptCommand(explorer, "create", "OwnerScript", "JS");
        String script = reference("OwnerScript");
        assertThrowsScriptError(() -> world.capabilityCommand(explorer, "objectgrant", script,
                "script.publish_delegated Visitor"), "Permission denied");
        assertEquals("Permission denied.", world.changeFlag(explorer, FlagCommand.parse("me=BUILDER")));
        world.capabilityCommand(wizard, "grant", "Explorer", "grant.manage global");
        assertEquals("Flag set.", world.changeFlag(explorer, FlagCommand.parse("me=BUILDER")));
    }

    @Test
    public void capabilityAuditTracksSourcesActorsFlagsAndDeletedIssuers() throws Exception {
        loadFixture();
        UUID wizard = objectId("Wizard");
        UUID explorer = actor();
        execute(admin, """
            INSERT INTO objects (dbref, object_type, name, owner_id, location_id)
              SELECT 80, 'PERSONA', 'Visitor', owner_id, location_id FROM objects WHERE name='Explorer';
            INSERT INTO personas (object_id, home_id) SELECT id, location_id FROM objects WHERE dbref=80;
            """);
        UUID visitor = objectId("Visitor");
        UUID room = objectId("Garden");
        assertThrowsScriptError(() -> world.capabilityCommand(explorer, "audit", wizard.toString(), ""),
                "Permission denied");
        world.capabilityCommand(wizard, "grant", "Explorer", "grant.manage global");
        world.capabilityCommand(explorer, "grant", "Visitor", "build.create global");
        world.capabilityCommand(explorer, "objectgrant", "#" + room, "link.destination *");
        world.capabilityCommand(explorer, "typegrant", "PERSONA", "build.create global");
        world.capabilityCommand(explorer, "typeobjectgrant", "ROOM", "room.parent *");
        assertEquals("Flag set.", world.changeFlag(explorer, FlagCommand.parse("Visitor=BUILDER")));
        assertEquals("Flag set.", world.changeFlag(explorer, FlagCommand.parse("Visitor=BUILDER")));
        assertEquals("Flag set.", world.changeFlag(explorer, FlagCommand.parse("me=DARK")));
        List<String> issued = world.capabilityCommand(wizard, "audit", explorer.toString(), "");
        assertTrue(issued.stream().anyMatch(line -> line.startsWith("PRINCIPAL GRANT ") && line.contains("build.create")));
        assertTrue(issued.stream().anyMatch(line -> line.startsWith("OBJECT GRANT ") && line.contains("link.destination")));
        assertTrue(issued.stream().anyMatch(line -> line.startsWith("PRINCIPAL_DEFAULT GRANT ")));
        assertTrue(issued.stream().anyMatch(line -> line.startsWith("OBJECT_DEFAULT GRANT ")));
        assertEquals(1, issued.stream().filter(line -> line.startsWith("FLAG FLAG_SET ")
                && line.contains("\"flag\": \"BUILDER\"")).count());
        assertFalse(issued.stream().anyMatch(line -> line.contains("\"flag\": \"DARK\"")));
        assertTrue(world.capabilityCommand(wizard, "auditobject", visitor.toString(), "").stream()
                .anyMatch(line -> line.startsWith("PRINCIPAL GRANT ") && line.contains("build.create")));
        assertTrue(world.capabilityCommand(wizard, "auditcap", "build.create", "").stream()
                .anyMatch(line -> line.startsWith("FLAG FLAG_SET ")));
        execute(admin, "UPDATE personas SET is_active=false WHERE object_id='" + explorer + "'");
        execute(admin, "SELECT remove_persona('" + explorer + "', 'RECYCLE')");
        world.capabilityCommand(wizard, "revoke", "Visitor", "build.create global");
        assertEquals("Flag reset.", world.changeFlag(wizard, FlagCommand.parse("Visitor=!BUILDER")));
        List<String> afterDeletion = world.capabilityCommand(wizard, "audit", explorer.toString(), "");
        assertTrue(afterDeletion.stream().anyMatch(line -> line.startsWith("PRINCIPAL REVOKE ")
                && line.contains("build.create") && line.contains("actor=" + wizard)));
        assertTrue(afterDeletion.stream().anyMatch(line -> line.startsWith("FLAG FLAG_CLEAR ")
                && line.contains("\"flag\": \"BUILDER\"") && line.contains("actor=" + wizard)));
        assertTrue(world.capabilityCommand(wizard, "auditactor", wizard.toString(), "").stream()
                .anyMatch(line -> line.startsWith("PRINCIPAL REVOKE ") && line.contains(visitor.toString())));
        assertEquals("Flag set.", world.changeFlag(wizard, FlagCommand.parse("Visitor=WIZARD")));
        assertEquals("Flag reset.", world.changeFlag(wizard, FlagCommand.parse("Visitor=!WIZARD")));
        assertTrue(world.capabilityCommand(wizard, "auditobject", visitor.toString(), "").stream()
                .anyMatch(line -> line.startsWith("FLAG FLAG_SET ") && line.contains("\"flag\": \"WIZARD\"")));
        assertEquals("Flag set.", world.changeFlag(wizard, FlagCommand.parse("me=QUELL")));
        assertEquals("Flag reset.", world.changeFlag(wizard, FlagCommand.parse("me=!QUELL")));
        List<String> wizardFlags = world.capabilityCommand(wizard, "auditobject", wizard.toString(), "");
        assertTrue(wizardFlags.stream().anyMatch(line -> line.startsWith("FLAG FLAG_SET ")
                && line.contains("\"flag\": \"QUELL\"")));
        assertTrue(wizardFlags.stream().anyMatch(line -> line.startsWith("FLAG FLAG_CLEAR ")
                && line.contains("\"flag\": \"QUELL\"")));
    }

    @Test
    public void capabilityAuditRecordsAutomaticRevocationAndRollsBackWithChanges() throws Exception {
        loadFixture();
        UUID wizard = objectId("Wizard");
        UUID explorer = actor();
        UUID room = objectId("Garden");
        execute(admin, """
            INSERT INTO objects (dbref, object_type, name, owner_id, location_id)
              SELECT 80, 'PERSONA', 'Visitor', owner_id, location_id FROM objects WHERE name='Explorer';
            INSERT INTO personas (object_id, home_id) SELECT id, location_id FROM objects WHERE dbref=80;
            """);
        UUID visitor = objectId("Visitor");
        world.capabilityCommand(wizard, "grant", "Visitor", "build.create global");
        world.capabilityCommand(wizard, "objectgrant", "#" + room, "registration.environment *");
        execute(admin, "UPDATE objects SET owner_id='" + explorer + "' WHERE id='" + room + "'");
        assertTrue(world.capabilityCommand(wizard, "auditcap", "registration.environment", "").stream()
                .anyMatch(line -> line.startsWith("OBJECT REVOKE ") && line.contains("actor=null")));
        execute(admin, "UPDATE personas SET is_active=false WHERE object_id='" + visitor + "'");
        execute(admin, "SELECT remove_persona('" + visitor + "', 'RECYCLE')");
        assertTrue(world.capabilityCommand(wizard, "auditobject", visitor.toString(), "").stream()
                .anyMatch(line -> line.startsWith("PRINCIPAL REVOKE ") && line.contains("actor=null")));
        execute(admin, """
                BEGIN;
                INSERT INTO capability_grants (principal_id, capability, scope_kind, granted_by)
                SELECT id, 'build.create', 'GLOBAL', id FROM objects WHERE name='Explorer';
                ROLLBACK;
                """);
        assertFalse(world.capabilityCommand(wizard, "auditobject", explorer.toString(), "").stream()
                .anyMatch(line -> line.startsWith("PRINCIPAL GRANT ") && line.contains("build.create")));
    }

    @Test
    public void capabilityAuditPaginatesAndRecordsEveryMappedFlagEffect() throws Exception {
        loadFixture();
        UUID wizard = objectId("Wizard");
        UUID explorer = actor();
        UUID room = objectId("Garden");
        execute(admin, """
                DO $$
                BEGIN
                    FOR i IN 1..26 LOOP
                        UPDATE objects SET flags=array_append(array_remove(flags, 'BUILDER'), 'BUILDER')
                        WHERE id='%s';
                        UPDATE objects SET flags=array_remove(flags, 'BUILDER') WHERE id='%s';
                    END LOOP;
                END $$;
                """.formatted(explorer, explorer));
        List<String> first = world.capabilityCommand(wizard, "auditcap", "build.create", "");
        List<String> second = world.capabilityCommand(wizard, "auditcap", "build.create", "50");
        assertEquals(51, first.size());
        assertEquals("More audit entries: use offset 50.", first.getLast());
        assertEquals(3, second.size());
        assertEquals("End of capability history.", second.getLast());
        assertFalse(first.subList(0, 50).contains(second.getFirst()));

        assertEquals("Flag reset.", world.changeFlag(wizard, FlagCommand.parse("#" + room + "=!ABODE")));
        assertEquals("Flag set.", world.changeFlag(wizard, FlagCommand.parse("#" + room + "=ABODE")));
        for (String capability : List.of("link.destination", "room.parent")) {
            assertTrue(world.capabilityCommand(wizard, "auditcap", capability, "").stream()
                    .anyMatch(line -> line.startsWith("FLAG FLAG_SET ") && line.contains(room.toString())));
        }
    }

    @Test
    public void capabilityAuditRecordsBothSidesOfGrantUpdates() throws Exception {
        loadFixture();
        UUID wizard = objectId("Wizard");
        UUID explorer = actor();
        world.capabilityCommand(wizard, "grant", "Explorer", "build.create global");
        execute(admin, "UPDATE capability_grants SET principal_id='" + wizard
                + "' WHERE principal_id='" + explorer + "' AND capability='build.create'");
        List<String> oldPrincipal = world.capabilityCommand(wizard, "auditobject", explorer.toString(), "");
        List<String> newPrincipal = world.capabilityCommand(wizard, "auditobject", wizard.toString(), "");
        assertTrue(oldPrincipal.stream().anyMatch(line -> line.startsWith("PRINCIPAL REVOKE ")
                && line.contains("build.create")));
        assertTrue(newPrincipal.stream().anyMatch(line -> line.startsWith("PRINCIPAL GRANT ")
                && line.contains("build.create") && line.contains("actor=null")));
    }

    @Test
    public void capabilityAuditMigrationCapturesExistingStateWithoutInventingHistory() throws Exception {
        loadFixture();
        UUID wizard = objectId("Wizard");
        UUID explorer = actor();
        UUID room = objectId("Garden");
        removeCapabilityAudit();
        world.capabilityCommand(wizard, "grant", "Explorer", "build.create global");
        world.capabilityCommand(wizard, "objectgrant", "#" + room, "link.destination *");
        world.capabilityCommand(wizard, "typegrant", "PERSONA", "build.create global");
        world.capabilityCommand(wizard, "typeobjectgrant", "ROOM", "room.parent *");
        world.changeFlag(wizard, FlagCommand.parse("Explorer=BUILDER"));
        assertTrue(assertThrows(SQLException.class, () -> world.verify()).getMessage()
                .contains("Missing capability audit"));
        execute(admin, resource("/db/legacy/capability-audit-migration.sql"));
        world.verify();
        List<String> history = world.capabilityCommand(wizard, "audit", wizard.toString(), "");
        assertTrue(history.stream().anyMatch(line -> line.startsWith("PRINCIPAL BASELINE ")));
        assertTrue(history.stream().anyMatch(line -> line.startsWith("OBJECT BASELINE ")));
        assertTrue(history.stream().anyMatch(line -> line.startsWith("PRINCIPAL_DEFAULT BASELINE ")));
        assertTrue(history.stream().anyMatch(line -> line.startsWith("OBJECT_DEFAULT BASELINE ")));
        assertFalse(history.stream().anyMatch(line -> line.contains(" GRANT ")));
        assertTrue(world.capabilityCommand(wizard, "auditobject", explorer.toString(), "").stream()
                .anyMatch(line -> line.startsWith("FLAG BASELINE ") && line.contains("\"flag\": \"BUILDER\"")));
        world.capabilityCommand(wizard, "revoke", "Explorer", "build.create global");
        assertTrue(world.capabilityCommand(wizard, "audit", wizard.toString(), "").stream()
                .anyMatch(line -> line.startsWith("PRINCIPAL REVOKE ") && line.contains("build.create")));
    }

    @Test
    public void principalAndObjectTypeDefaultsAreLiveAndAdditive() throws Exception {
        loadFixture();
        UUID wizard = objectId("Wizard");
        UUID explorer = actor();
        UUID room = objectId("Garden");
        DatabaseAuthorization auth = new DatabaseAuthorization();
        assertFalse(auth.hasCapability(admin, explorer, "build.create", null));
        assertFalse(auth.hasCapability(admin, explorer, "room.parent", room));
        assertThrowsScriptError(() -> world.capabilityCommand(explorer, "typegrant", "PERSONA",
                "build.create global"), "Permission denied");
        world.capabilityCommand(wizard, "typegrant", "PERSONA", "build.create global");
        assertTrue(auth.hasCapability(admin, explorer, "build.create", null));
        execute(admin, """
            INSERT INTO objects (dbref, object_type, name, owner_id, location_id)
              SELECT 80, 'PERSONA', 'Visitor', owner_id, location_id FROM objects WHERE name='Explorer';
            INSERT INTO personas (object_id, home_id) SELECT id, location_id FROM objects WHERE dbref=80;
            """);
        UUID visitor = objectId("Visitor");
        assertTrue(auth.hasCapability(admin, visitor, "build.create", null));
        world.capabilityCommand(wizard, "grant", "Explorer", "build.create global");
        world.capabilityCommand(wizard, "typerevoke", "PERSONA", "build.create global");
        assertTrue(auth.hasCapability(admin, explorer, "build.create", null));
        assertFalse(auth.hasCapability(admin, visitor, "build.create", null));
        world.capabilityCommand(wizard, "typegrant", "PERSONA", "grant.manage global");
        assertTrue(auth.hasCapability(admin, explorer, "grant.manage", null));
        world.capabilityCommand(explorer, "grant", "Visitor", "build.create global");
        world.capabilityCommand(explorer, "revoke", "Visitor", "build.create global");
        world.capabilityCommand(explorer, "typeobjectgrant", "ROOM", "room.parent *");
        assertTrue(auth.hasCapability(admin, visitor, "room.parent", room));
        assertTrue(world.capabilityCommand(wizard, "typeobjectlist", "ROOM", "").stream()
                .anyMatch(line -> line.contains("room.parent *")));
        world.capabilityCommand(wizard, "typeobjectrevoke", "ROOM", "room.parent *");
        assertFalse(auth.hasCapability(admin, visitor, "room.parent", room));
        UUID script = publishJavaScript("DefaultScopeScript", explorer, wizard, "").frame().revision().script();
        UUID other = publishJavaScript("DefaultScopeOther", explorer, wizard, "").frame().revision().script();
        world.capabilityCommand(wizard, "typegrant", "PERSONA", "script.approve_library object:#" + script);
        assertTrue(auth.hasCapability(admin, visitor, "script.approve_library", script));
        assertFalse(auth.hasCapability(admin, visitor, "script.approve_library", other));
        world.capabilityCommand(wizard, "typerevoke", "PERSONA", "script.approve_library object:#" + script);
        assertFalse(auth.hasCapability(admin, visitor, "script.approve_library", script));
        world.capabilityCommand(wizard, "typerevoke", "PERSONA", "grant.manage global");
        assertFalse(auth.hasCapability(admin, explorer, "grant.manage", null));
        assertThrowsScriptError(() -> world.capabilityCommand(wizard, "typeobjectgrant", "SCRIPT",
                "script.approved_library *"), "individual object trust");
        assertThrowsScriptError(() -> world.capabilityCommand(wizard, "typeobjectgrant", "ROOM",
                "registration.environment *"), "individual object trust");
        assertThrowsScriptError(() -> world.capabilityCommand(wizard, "typeobjectgrant", "THING",
                "room.parent *"), "wrong type");
        assertThrowsScriptError(() -> world.capabilityCommand(wizard, "typeobjectgrant", "EXIT",
                "exit.accept_arguments Explorer"), "public principal");
        assertThrowsScriptError(() -> world.capabilityCommand(wizard, "typegrant", "PERSONA",
                "exit.override_builtin global"), "wrong type");
    }

    @Test(timeout = 30000)
    public void propertyTypeDefaultsApplyToNamedAndTypedRecipientsAndRemainAuditable() throws Exception {
        loadFixture();
        UUID wizard = objectId("Wizard");
        UUID explorer = actor();
        execute(admin, """
            INSERT INTO objects (dbref, object_type, name, owner_id, location_id)
              SELECT 80, 'PERSONA', 'Visitor', owner_id, location_id FROM objects WHERE name='Explorer';
            INSERT INTO personas (object_id, home_id) SELECT id, location_id FROM objects WHERE dbref=80;
            """);
        UUID visitor = objectId("Visitor");
        UUID script = publishJavaScript("DefaultScript", explorer, wizard, "").frame().revision().script();
        UUID other = publishJavaScript("OtherDefaultScript", explorer, wizard, "").frame().revision().script();
        world.changeProperty(wizard, PropertyCommand.parse("me=/@record:original", false));
        ExecutionContext context = world.startScript(wizard, script, null);
        assertThrows(ScriptPermissionException.class, () -> world.readScriptProperty(context, wizard, "/@record"));
        String grant = world.capabilityCommand(wizard, "typepropgrant", "PERSONA",
                "read type:SCRIPT exact restricted /@record").getFirst().split(": ")[1];
        assertEquals("original", world.readScriptProperty(context, wizard, "/@record").orElseThrow().value());
        world.changeProperty(wizard, PropertyCommand.parse("#" + visitor + "=/@record:visitor", false));
        assertEquals("visitor", world.readScriptProperty(context, visitor, "/@record").orElseThrow().value());
        assertEquals("original", world.readScriptProperty(world.startScript(wizard, other, null),
                wizard, "/@record").orElseThrow().value());
        assertFalse(new DatabaseAuthorization().allowsProperty(admin, explorer, wizard, "/@record", "read_property"));
        assertThrows(ScriptPermissionException.class,
                () -> world.readScriptProperty(context, objectId("Garden"), "/@record"));
        assertThrows(ScriptPermissionException.class, () -> world.readScriptProperty(context, wizard, "/@record/child"));
        assertThrows(ScriptPermissionException.class, () -> world.mutateScriptProperty(context, wizard, "/@record",
                PropertyCommand.Operation.SET, PropertyCommand.Type.STRING, "changed"));
        assertTrue(world.capabilityCommand(wizard, "typeproplist", "PERSONA", "").stream()
                .anyMatch(line -> line.contains(grant) && line.contains("type:script")));
        String individual = world.capabilityCommand(wizard, "propgrant", "#" + wizard,
                "read #" + script + " exact /@record").getFirst().split(": ")[1];
        world.capabilityCommand(wizard, "typeproprevoke", grant, "");
        assertEquals("original", world.readScriptProperty(context, wizard, "/@record").orElseThrow().value());
        world.capabilityCommand(wizard, "proprevoke", individual, "");
        assertThrows(ScriptPermissionException.class, () -> world.readScriptProperty(context, wizard, "/@record"));
        assertTrue(world.capabilityCommand(wizard, "propaudit", wizard.toString(), "").stream()
                .anyMatch(line -> line.contains("TYPE_DEFAULT REVOKE " + grant)));
        String named = world.capabilityCommand(wizard, "typepropgrant", "PERSONA",
                "write object:#" + script + " tree normal /_data").getFirst().split(": ")[1];
        world.mutateScriptProperty(context, wizard, "/_data/value",
                PropertyCommand.Operation.SET, PropertyCommand.Type.STRING, "allowed");
        assertThrows(ScriptPermissionException.class, () -> world.mutateScriptProperty(context, wizard,
                "/_data/@private", PropertyCommand.Operation.SET, PropertyCommand.Type.STRING, "denied"));
        assertThrows(ScriptPermissionException.class, () -> world.mutateScriptProperty(world.startScript(wizard, other, null),
                wizard, "/_data/value", PropertyCommand.Operation.SET, PropertyCommand.Type.STRING, "denied"));
        execute(admin, "UPDATE objects SET owner_id='" + wizard + "' WHERE id='" + script + "'");
        assertThrows(ScriptPermissionException.class, () -> world.mutateScriptProperty(context, wizard, "/_data/value",
                PropertyCommand.Operation.SET, PropertyCommand.Type.STRING, "denied"));
        assertTrue(world.capabilityCommand(wizard, "propaudit", wizard.toString(), "").stream()
                .anyMatch(line -> line.contains("TYPE_DEFAULT REVOKE " + named)));
    }

    @Test
    public void principalTypeDefaultsRespectCurrentGroupOwnership() throws Exception {
        loadFixture();
        UUID wizard = objectId("Wizard");
        UUID explorer = actor();
        execute(admin, """
            INSERT INTO objects (dbref, object_type, name, owner_id)
              SELECT 50, 'GROUP', 'Team', id FROM objects WHERE name='Explorer';
            INSERT INTO groups (object_id) SELECT id FROM objects WHERE dbref=50;
            INSERT INTO objects (dbref, object_type, name, owner_id)
              SELECT 51, 'SCRIPT', 'TeamScript', id FROM objects WHERE dbref=50;
            INSERT INTO scripts (object_id) SELECT id FROM objects WHERE dbref=51;
            """);
        UUID script = objectId("TeamScript");
        DatabaseAuthorization auth = new DatabaseAuthorization();
        world.capabilityCommand(wizard, "typegrant", "PERSONA", "script.publish_delegated group:#50");
        assertTrue(auth.hasCapability(admin, explorer, "script.publish_delegated", script));
        execute(admin, "UPDATE objects SET owner_id='" + wizard + "' WHERE id='" + script + "'");
        assertFalse(auth.hasCapability(admin, explorer, "script.publish_delegated", script));
        world.capabilityCommand(wizard, "typerevoke", "PERSONA", "script.publish_delegated group:#50");
    }

    @Test
    public void propertyDelegationsAreNarrowAndRevocationPreservesIssuedGrants() throws Exception {
        loadFixture();
        UUID wizard = objectId("Wizard");
        UUID explorer = actor();
        execute(admin, """
            INSERT INTO objects (dbref, object_type, name, owner_id, location_id)
              SELECT 80, 'PERSONA', 'Visitor', owner_id, location_id FROM objects WHERE name='Explorer';
            INSERT INTO personas (object_id, home_id) SELECT id, location_id FROM objects WHERE dbref=80;
            """);
        UUID visitor = objectId("Visitor");
        String wizardRef = "#" + wizard;
        world.changeProperty(wizard, PropertyCommand.parse("me=/_script_data/value:yes", false));
        world.changeProperty(wizard, PropertyCommand.parse("me=/_script_data/@hidden:secret", false));
        String delegation = world.capabilityCommand(wizard, "propdelegate", "Explorer",
                "read global any tree normal /_script_data").getFirst().split(": ")[1];
        String grant = world.capabilityCommand(explorer, "propgrant", wizardRef,
                "read Visitor tree /_script_data").getFirst().split(": ")[1];
        assertThrows(SQLException.class, () -> execute(admin,
                "UPDATE property_access_grants SET restricted=true WHERE id='" + grant + "'"));
        DatabaseAuthorization auth = new DatabaseAuthorization();
        assertTrue(auth.allowsProperty(admin, visitor, wizard, "/_SCRIPT_DATA/value", "read_property"));
        assertFalse(auth.allowsProperty(admin, visitor, wizard, "/_script_data/@hidden", "read_property"));
        assertFalse(auth.allowsProperty(admin, visitor, wizard, "/_script_database/value", "read_property"));
        assertThrowsScriptError(() -> world.capabilityCommand(explorer, "propgrant", wizardRef,
                "read Visitor exact /_script_data/@hidden"), "Permission denied");
        assertThrowsScriptError(() -> world.capabilityCommand(explorer, "propgrant", wizardRef,
                "write Visitor exact /_script_data/value"), "Permission denied");
        assertThrowsScriptError(() -> world.capabilityCommand(explorer, "propgrant", wizardRef,
                "read Visitor exact /_other"), "Permission denied");
        assertTrue(world.capabilityCommand(explorer, "proplist", wizardRef, "").getFirst().contains(grant));
        world.capabilityCommand(wizard, "propundelegate", delegation, "");
        assertTrue(auth.allowsProperty(admin, visitor, wizard, "/_script_data/value", "read_property"));
        assertThrowsScriptError(() -> world.capabilityCommand(explorer, "proprevoke", grant, ""),
                "Permission denied");
        assertTrue(world.capabilityCommand(wizard, "propaudit", explorer.toString(), "").stream()
                .anyMatch(line -> line.contains(grant) && line.contains("GRANT")));
        world.capabilityCommand(wizard, "proprevoke", grant, "");
        assertFalse(auth.allowsProperty(admin, visitor, wizard, "/_script_data/value", "read_property"));
        assertTrue(world.capabilityCommand(wizard, "propaudit", explorer.toString(), "").stream()
                .anyMatch(line -> line.contains(grant) && line.contains("REVOKE")));
    }

    @Test(timeout = 30000)
    public void scriptPropertyGrantsAreIndependentOfOwnerAndRevokedOnTransfer() throws Exception {
        loadFixture();
        UUID wizard = objectId("Wizard");
        UUID explorer = actor();
        ExecutionContext context = publishJavaScript("GrantedScript", explorer, wizard,
                "print(world.readProperty('" + wizard + "', '/@record').value)");
        UUID script = context.frame().revision().script();
        String wizardRef = "#" + wizard;
        world.changeProperty(wizard, PropertyCommand.parse("me=/@record:original", false));
        assertThrows(ScriptPermissionException.class, () -> world.readScriptProperty(context, wizard, "/@record"));
        String read = world.capabilityCommand(wizard, "propgrant", wizardRef,
                "read #" + script + " exact /@record").getFirst().split(": ")[1];
        assertEquals("original", world.readScriptProperty(context, wizard, "/@record").orElseThrow().value());
        assertEquals("original\n", new JavaScriptRuntime(world).execute(context).standard());
        assertFalse(new DatabaseAuthorization().allowsProperty(admin, explorer, wizard, "/@record", "read_property"));
        assertThrows(ScriptPermissionException.class, () -> world.mutateScriptProperty(context, wizard, "/@record",
                PropertyCommand.Operation.SET, PropertyCommand.Type.STRING, "changed"));
        world.capabilityCommand(wizard, "propgrant", wizardRef,
                "write #" + script + " exact /@record");
        world.mutateScriptProperty(context, wizard, "/@record",
                PropertyCommand.Operation.SET, PropertyCommand.Type.STRING, "changed");
        assertEquals("changed", world.readScriptProperty(context, wizard, "/@record").orElseThrow().value());
        world.capabilityCommand(wizard, "propgrant", wizardRef, "read #" + script + " tree /@workspace");
        world.capabilityCommand(wizard, "propgrant", wizardRef, "write #" + script + " tree /@workspace");
        assertEquals("1", world.updateScriptProperty(context, wizard, "/@workspace/count",
                DatabaseWorld.AtomicPropertyOperation.INCREMENT, PropertyCommand.Type.INTEGER, "1").value());
        assertEquals(1, world.transferScriptProperties(context, wizard, wizard, "/@workspace/count",
                "/@workspace/copy", false, false));
        assertTrue(world.queryScriptPropertyDirectory(context, wizard, PropertyDirectories.Operation.FIND,
                "/@workspace/**", "").paths().contains("/@workspace/copy"));
        world.capabilityCommand(wizard, "proprevoke", read, "");
        assertThrows(ScriptPermissionException.class, () -> world.readScriptProperty(context, wizard, "/@record"));
        execute(admin, "UPDATE objects SET owner_id='" + wizard + "' WHERE id='" + script + "'");
        assertThrows(ScriptPermissionException.class, () -> world.mutateScriptProperty(context, wizard, "/@record",
                PropertyCommand.Operation.SET, PropertyCommand.Type.STRING, "after transfer"));
        assertTrue(world.capabilityCommand(wizard, "propaudit", wizard.toString(), "").stream()
                .anyMatch(line -> line.contains("\"recipient_id\": \"" + script + "\"") && line.contains("REVOKE")));
    }

    @Test(timeout = 30000)
    public void invokerPropertyGrantsApplyOnlyToTheCurrentInvokerAndScript() throws Exception {
        loadFixture();
        UUID wizard = objectId("Wizard");
        UUID explorer = actor();
        execute(admin, """
            INSERT INTO objects (dbref, object_type, name, owner_id, location_id)
              SELECT 80, 'PERSONA', 'Visitor', owner_id, location_id FROM objects WHERE name='Explorer';
            INSERT INTO personas (object_id, home_id) SELECT id, location_id FROM objects WHERE dbref=80;
            """);
        UUID visitor = objectId("Visitor");
        world.changeProperty(wizard, PropertyCommand.parse("me=/@record:original", false));
        world.changeProperty(wizard, PropertyCommand.parse("#" + visitor + "=/@record:visitor", false));
        ExecutionContext context = publishJavaScript("InvokerScript", explorer, wizard,
                "print(world.readProperty('" + wizard + "', '/@record').value)");
        UUID script = context.frame().revision().script();
        ExecutionContext otherScript = publishJavaScript("OtherInvokerScript", explorer, wizard, "");
        ExecutionContext otherInvoker = world.startScript(visitor, script, null);
        assertThrows(ScriptPermissionException.class, () -> world.readScriptProperty(context, wizard, "/@record"));
        String read = world.capabilityCommand(wizard, "propgrant", "invoker",
                "read #" + script + " exact /@record").getFirst().split(": ")[1];
        assertEquals("original\n", new JavaScriptRuntime(world).execute(context).standard());
        assertEquals("visitor", world.readScriptProperty(otherInvoker, visitor, "/@record").orElseThrow().value());
        assertThrows(ScriptPermissionException.class, () -> world.readScriptProperty(context, visitor, "/@record"));
        assertThrows(ScriptPermissionException.class, () -> world.readScriptProperty(otherInvoker, wizard, "/@record"));
        assertThrows(ScriptPermissionException.class, () -> world.readScriptProperty(otherScript, wizard, "/@record"));
        assertThrows(ScriptPermissionException.class, () -> world.readScriptProperty(context, wizard, "/@record/child"));
        assertFalse(new DatabaseAuthorization().allowsProperty(admin, explorer, wizard, "/@record", "read_property"));
        UUID room = objectId("Start/Limbo");
        assertFalse(new DatabaseAuthorization().allowsScriptProperty(admin, explorer, script, room, room,
                "/@record", "read_property"));
        assertThrows(ScriptPermissionException.class, () -> world.mutateScriptProperty(context, wizard, "/@record",
                PropertyCommand.Operation.SET, PropertyCommand.Type.STRING, "changed"));
        world.capabilityCommand(wizard, "propgrant", "invoker", "write #" + script + " tree /@workspace");
        world.capabilityCommand(wizard, "propgrant", "invoker", "read #" + script + " tree /@workspace");
        assertEquals("1", world.updateScriptProperty(context, wizard, "/@workspace/count",
                DatabaseWorld.AtomicPropertyOperation.INCREMENT, PropertyCommand.Type.INTEGER, "1").value());
        assertThrows(ScriptPermissionException.class, () -> world.updateScriptProperty(context, visitor,
                "/@workspace/count", DatabaseWorld.AtomicPropertyOperation.INCREMENT,
                PropertyCommand.Type.INTEGER, "1"));
        assertTrue(world.capabilityCommand(wizard, "proplist", "invoker", "").stream()
                .anyMatch(line -> line.contains(read) && line.contains("target=invoker")));
        world.capabilityCommand(wizard, "proprevoke", read, "");
        assertThrows(ScriptPermissionException.class, () -> world.readScriptProperty(context, wizard, "/@record"));
        execute(admin, "UPDATE objects SET owner_id='" + wizard + "' WHERE id='" + script + "'");
        assertThrows(ScriptPermissionException.class, () -> world.readScriptProperty(context, wizard, "/@workspace/count"));
        assertTrue(world.capabilityCommand(wizard, "propaudit", wizard.toString(), "").stream()
                .anyMatch(line -> line.contains("\"invoker_script_id\": \"" + script + "\"")
                        && line.contains("REVOKE")));
    }

    @Test
    public void invokerGrantDelegationIsExplicitAndNarrow() throws Exception {
        loadFixture();
        UUID wizard = objectId("Wizard");
        UUID explorer = actor();
        UUID script = publishJavaScript("InvokerDelegation", explorer, wizard, "").frame().revision().script();
        UUID other = publishJavaScript("InvokerOther", explorer, wizard, "").frame().revision().script();
        world.capabilityCommand(wizard, "propdelegate", "Explorer",
                "write type:PERSONA type:SCRIPT tree restricted /_data");
        world.capabilityCommand(wizard, "propdelegate", "Explorer",
                "write global any tree restricted /_data");
        assertThrowsScriptError(() -> world.capabilityCommand(explorer, "propgrant", "invoker",
                "write #" + script + " exact /_data/@state"), "Permission denied");
        String delegation = world.capabilityCommand(wizard, "propdelegate", "Explorer",
                "write invoker object:#" + script + " tree normal /_data").getFirst().split(": ")[1];
        assertThrowsScriptError(() -> world.capabilityCommand(explorer, "propgrant", "invoker",
                "write #" + other + " exact /_data/state"), "Permission denied");
        assertThrowsScriptError(() -> world.capabilityCommand(explorer, "propgrant", "invoker",
                "write #" + script + " exact /_data/@state"), "Permission denied");
        assertThrowsScriptError(() -> world.capabilityCommand(explorer, "propgrant", "invoker",
                "read #" + script + " exact /_data/state"), "Permission denied");
        assertThrowsScriptError(() -> world.capabilityCommand(explorer, "propgrant", "invoker",
                "write #" + script + " exact /_database/state"), "Permission denied");
        assertThrowsScriptError(() -> world.capabilityCommand(wizard, "propgrant", "invoker",
                "read * exact /_data/state"), "Invoker grants require a named script");
        assertThrowsScriptError(() -> world.capabilityCommand(wizard, "propgrant", "invoker",
                "read Explorer exact /_data/state"), "I don't see that here.");
        assertThrows(SQLException.class, () -> execute(admin, """
                INSERT INTO property_access_grants (invoker_script_id, operation, prop_path, subtree, restricted, granted_by)
                VALUES ('%s', 'READ', '/_data/state', false, false, '%s')
                """.formatted(explorer, wizard)));
        String grant = world.capabilityCommand(explorer, "propgrant", "invoker",
                "write #" + script + " tree /_data").getFirst().split(": ")[1];
        String managerGrant = world.capabilityCommand(wizard, "propgrant", "invoker",
                "write #" + script + " exact /_data/other").getFirst().split(": ")[1];
        world.capabilityCommand(explorer, "proprevoke", managerGrant, "");
        ExecutionContext context = world.startScript(wizard, script, null);
        world.mutateScriptProperty(context, wizard, "/_data/state",
                PropertyCommand.Operation.SET, PropertyCommand.Type.STRING, "allowed");
        assertThrows(ScriptPermissionException.class, () -> world.mutateScriptProperty(context, wizard,
                "/_data/@state", PropertyCommand.Operation.SET, PropertyCommand.Type.STRING, "denied"));
        assertTrue(world.capabilityCommand(explorer, "proplist", "invoker", "").stream()
                .anyMatch(line -> line.contains(grant)));
        world.capabilityCommand(wizard, "propundelegate", delegation, "");
        assertThrowsScriptError(() -> world.capabilityCommand(explorer, "proprevoke", grant, ""),
                "Permission denied");
        world.mutateScriptProperty(context, wizard, "/_data/state",
                PropertyCommand.Operation.SET, PropertyCommand.Type.STRING, "still allowed");
        world.capabilityCommand(wizard, "proprevoke", grant, "");
        assertThrows(ScriptPermissionException.class, () -> world.mutateScriptProperty(context, wizard,
                "/_data/state", PropertyCommand.Operation.SET, PropertyCommand.Type.STRING, "denied"));
    }

    @Test
    public void restrictedDelegationLimitsTargetAndRecipientAndCanRevokeOthersGrants() throws Exception {
        loadFixture();
        UUID wizard = objectId("Wizard");
        UUID explorer = actor();
        UUID script = publishJavaScript("DelegateTarget", explorer, wizard, "").frame().revision().script();
        String scope = "write type:PERSONA type:SCRIPT tree restricted /_script_data";
        String delegation = world.capabilityCommand(wizard, "propdelegate", "Explorer", scope)
                .getFirst().split(": ")[1];
        assertThrowsScriptError(() -> world.capabilityCommand(explorer, "propdelegate", "me", scope),
                "Permission denied");
        assertThrowsScriptError(() -> world.capabilityCommand(explorer, "propgrant", "#0",
                "write #" + script + " exact /_script_data/@state"), "Permission denied");
        assertThrowsScriptError(() -> world.capabilityCommand(explorer, "propgrant", "#" + wizard,
                "write Explorer exact /_script_data/@state"), "Permission denied");
        String grant = world.capabilityCommand(wizard, "propgrant", "#" + wizard,
                "write #" + script + " exact /_script_data/@state").getFirst().split(": ")[1];
        world.capabilityCommand(explorer, "proprevoke", grant, "");
        String issued = world.capabilityCommand(explorer, "propgrant", "#" + wizard,
                "write #" + script + " exact /_script_data/@state").getFirst().split(": ")[1];
        world.capabilityCommand(wizard, "propundelegate", delegation, "");
        ExecutionContext context = world.startScript(wizard, script, null);
        world.mutateScriptProperty(context, wizard, "/_script_data/@state",
                PropertyCommand.Operation.SET, PropertyCommand.Type.STRING, "allowed");
        assertThrowsScriptError(() -> world.capabilityCommand(explorer, "proprevoke", issued, ""),
                "Permission denied");
        assertThrowsScriptError(() -> world.capabilityCommand(explorer, "propaudit", explorer.toString(), ""),
                "Permission denied");
    }

    @Test
    public void propertyGrantAuditSurvivesRemovalOfGrantingPersona() throws Exception {
        loadFixture();
        UUID wizard = objectId("Wizard");
        UUID explorer = actor();
        execute(admin, """
            INSERT INTO objects (dbref, object_type, name, owner_id, location_id)
              SELECT 80, 'PERSONA', 'Visitor', owner_id, location_id FROM objects WHERE name='Explorer';
            INSERT INTO personas (object_id, home_id) SELECT id, location_id FROM objects WHERE dbref=80;
            """);
        UUID visitor = objectId("Visitor");
        world.capabilityCommand(wizard, "propdelegate", "Explorer", "read global any tree restricted /_audit");
        String grant = world.capabilityCommand(explorer, "propgrant", "#" + wizard,
                "read * exact /_audit/state").getFirst().split(": ")[1];
        execute(admin, "UPDATE personas SET is_active=false WHERE object_id='" + explorer + "'");
        execute(admin, "SELECT remove_persona('" + explorer + "', 'RECYCLE')");
        assertTrue(world.capabilityCommand(wizard, "propaudit", explorer.toString(), "").stream()
                .anyMatch(line -> line.contains(grant) && line.contains("GRANT")));
        assertTrue(new DatabaseAuthorization().allowsProperty(admin, visitor, wizard, "/_audit/state", "read_property"));
        assertTrue(world.capabilityCommand(wizard, "proplist", "#" + wizard, "").stream()
                .anyMatch(line -> line.contains(grant) && line.contains(explorer.toString())));
    }

    @Test
    public void transferringDelegateRevokesDelegationButNotIssuedGrants() throws Exception {
        loadFixture();
        UUID wizard = objectId("Wizard");
        UUID explorer = actor();
        world.capabilityCommand(wizard, "propdelegate", "Explorer", "read global any tree restricted /_audit");
        String grant = world.capabilityCommand(explorer, "propgrant", "#" + wizard,
                "read * exact /_audit/state").getFirst().split(": ")[1];
        execute(admin, "UPDATE objects SET owner_id=(SELECT owner_id FROM objects WHERE id='" + wizard
                + "') WHERE id='" + explorer + "'");
        assertEquals(List.of("No property delegations."),
                world.capabilityCommand(wizard, "propdelegations", "Explorer", ""));
        assertTrue(world.capabilityCommand(wizard, "proplist", "#" + wizard, "").stream()
                .anyMatch(line -> line.contains(grant)));
        assertThrowsScriptError(() -> world.capabilityCommand(explorer, "propgrant", "#" + wizard,
                "read * exact /_audit/other"), "Permission denied");
    }

    @Test(timeout = 15000)
    public void propertyGrantRevocationCoordinatesWithAnInFlightRead() throws Exception {
        loadFixture();
        UUID wizard = objectId("Wizard");
        UUID explorer = actor();
        world.changeProperty(wizard, PropertyCommand.parse("me=/@coordination:value", false));
        ExecutionContext context = publishJavaScript("GrantCoordination", explorer, wizard, "");
        String grant = world.capabilityCommand(wizard, "propgrant", "#" + wizard,
                "read * exact /@coordination").getFirst().split(": ")[1];
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        DatabaseWorld blocked = new DatabaseWorld(database, blockingPropertyAuthorization(entered, release));
        try (var workers = Executors.newFixedThreadPool(2)) {
            try {
                Future<Optional<DatabaseWorld.ScriptProperty>> read = workers.submit(
                        () -> blocked.readScriptProperty(context, wizard, "/@coordination"));
                assertTrue(entered.await(5, TimeUnit.SECONDS));
                Future<List<String>> revoke = workers.submit(
                        () -> world.capabilityCommand(wizard, "proprevoke", grant, ""));
                assertThrows(TimeoutException.class, () -> revoke.get(200, TimeUnit.MILLISECONDS));
                release.countDown();
                assertEquals("value", read.get(5, TimeUnit.SECONDS).orElseThrow().value());
                assertEquals(List.of("Property grant revoked."), revoke.get(5, TimeUnit.SECONDS));
                assertThrows(ScriptPermissionException.class,
                        () -> world.readScriptProperty(context, wizard, "/@coordination"));
            } finally {
                release.countDown();
            }
        }
    }

    @Test
    public void objectControllersCanGrantOnlyTheirOwnNonrestrictedSubtree() throws Exception {
        loadFixture();
        UUID wizard = objectId("Wizard");
        UUID explorer = actor();
        execute(admin, """
            INSERT INTO objects (dbref, object_type, name, owner_id, location_id)
              SELECT 80, 'PERSONA', 'Visitor', owner_id, location_id FROM objects WHERE name='Explorer';
            INSERT INTO personas (object_id, home_id) SELECT id, location_id FROM objects WHERE dbref=80;
            """);
        UUID visitor = objectId("Visitor");
        String grant = world.capabilityCommand(explorer, "propgrant", "me",
                "write * tree /_data").getFirst().split(": ")[1];
        DatabaseAuthorization auth = new DatabaseAuthorization();
        assertTrue(auth.allowsProperty(admin, visitor, explorer, "/_data/item", "set_property"));
        assertFalse(auth.allowsProperty(admin, visitor, explorer, "/_data/@private", "set_property"));
        assertFalse(auth.allowsProperty(admin, visitor, explorer, "/_data/~protected", "set_property"));
        assertEquals("Property set.", world.changeProperty(visitor,
                PropertyCommand.parse("#" + explorer + "=/_data/item:value", false)));
        assertEquals("Property set.", world.changeProperty(wizard,
                PropertyCommand.parse("#" + explorer + "=/_data/@private:secret", false)));
        assertEquals("Permission denied.", world.changeProperty(visitor,
                PropertyCommand.parse("#" + explorer + "=/_data:", false)));
        assertTrue(auth.allowsProperty(admin, visitor, explorer, "/_data/item", "set_property"));
        assertThrowsScriptError(() -> world.capabilityCommand(explorer, "propgrant", "me",
                "write Visitor exact /_data/~protected"), "Permission denied");
        assertThrowsScriptError(() -> world.capabilityCommand(visitor, "propgrant", "#" + explorer,
                "write Visitor exact /_data/item"), "Permission denied");
        world.capabilityCommand(explorer, "proprevoke", grant, "");
        assertFalse(auth.allowsProperty(admin, visitor, explorer, "/_data/item", "set_property"));
        world.capabilityCommand(wizard, "propgrant", "#" + explorer, "read * exact /@public-by-policy");
        assertTrue(auth.allowsProperty(admin, visitor, explorer, "/@public-by-policy", "read_property"));
        execute(admin, "UPDATE objects SET owner_id=(SELECT owner_id FROM objects WHERE name='Wizard') "
                + "WHERE id='" + explorer + "'");
        assertFalse(auth.allowsProperty(admin, visitor, explorer, "/@public-by-policy", "read_property"));
    }

    @Test
    public void propertyGrantMigrationRestoresRequiredTablesWithoutChangingWorld() throws Exception {
        loadFixture();
        removeCapabilityAudit();
        execute(admin, """
                DROP TRIGGER after_change_property_grant_owner ON objects;
                DROP TABLE property_access_grants, property_grant_delegations, property_grant_history,
                    property_type_defaults, principal_capability_type_defaults, object_capability_type_defaults CASCADE;
                DROP FUNCTION audit_property_grant();
                DROP FUNCTION prevent_property_grant_update();
                DROP FUNCTION revoke_property_grants_on_owner_change();
                DROP FUNCTION check_capability_type_default();
                """);
        SQLException missing = assertThrows(SQLException.class, () -> world.verify());
        assertTrue(missing.getMessage().contains("Missing property grants"));
        execute(admin, resource("/db/legacy/property-grants-migration.sql"));
        execute(admin, """
                INSERT INTO property_access_grants (target_id, recipient_id, operation, prop_path, subtree,
                    restricted, granted_by)
                SELECT id, NULL, 'READ', '/@old', false, true, id FROM objects WHERE name='Wizard';
                INSERT INTO property_grant_delegations (delegate_id, target_kind, recipient_kind, operation,
                    prop_path, subtree, restricted, granted_by)
                SELECT id, 'GLOBAL', 'ANY', 'READ', '/_old', true, false, id FROM objects WHERE name='Wizard';
                """);
        SQLException old = assertThrows(SQLException.class, () -> world.verify());
        assertTrue(old.getMessage().contains("Missing invoker property grants"));
        execute(admin, resource("/db/legacy/invoker-property-grants-migration.sql"));
        SQLException missingDefaults = assertThrows(SQLException.class, () -> world.verify());
        assertTrue(missingDefaults.getMessage().contains("Missing object type defaults"));
        execute(admin, resource("/db/legacy/object-type-defaults-migration.sql"));
        SQLException missingAudit = assertThrows(SQLException.class, () -> world.verify());
        assertTrue(missingAudit.getMessage().contains("Missing capability audit"));
        execute(admin, resource("/db/legacy/capability-audit-migration.sql"));
        SQLException missingInvoker = assertThrows(SQLException.class, () -> world.verify());
        assertTrue(missingInvoker.getMessage().contains("Missing invoker authority policies"));
        execute(admin, """
                CREATE TRIGGER before_change_script_approval_principal_default
                    BEFORE INSERT OR UPDATE ON principal_capability_type_defaults
                    FOR EACH ROW EXECUTE FUNCTION check_script_approval_capability();
                CREATE TRIGGER before_change_script_approval_object_default
                    BEFORE INSERT OR UPDATE ON object_capability_type_defaults
                    FOR EACH ROW EXECUTE FUNCTION check_script_approval_capability();
                """);
        SQLException missingObjectPolicies = assertThrows(SQLException.class, () -> world.verify());
        assertTrue(missingObjectPolicies.getMessage().contains("Missing object information policies"));
        execute(admin, """
                CREATE TRIGGER before_change_hide_principal_default
                    BEFORE INSERT OR UPDATE ON principal_capability_type_defaults
                    FOR EACH ROW EXECUTE FUNCTION check_hide_contents_policy();
                CREATE TRIGGER before_change_hide_object_default
                    BEFORE INSERT OR UPDATE ON object_capability_type_defaults
                    FOR EACH ROW EXECUTE FUNCTION check_hide_contents_policy();
                CREATE TRIGGER before_policy_manage_default
                    BEFORE INSERT OR UPDATE ON object_capability_type_defaults
                    FOR EACH ROW EXECUTE FUNCTION check_policy_manage_capability();
                """);
        world.verify();
        assertTrue(new DatabaseAuthorization().allowsProperty(admin, actor(), objectId("Wizard"),
                "/@old", "read_property"));
        assertTrue(world.capabilityCommand(objectId("Wizard"), "propdelegations", "Wizard", "").stream()
                .anyMatch(line -> line.contains("/_old")));
        assertTrue(world.capabilityCommand(objectId("Wizard"), "propaudit", "Wizard", "").stream()
                .anyMatch(line -> line.contains("/@old")));
        assertTrue(world.findPersona("Explorer").isPresent());
        world.capabilityCommand(objectId("Wizard"), "propgrant", "#0", "read * exact /@migrated");
    }

    private void removeCapabilityAudit() throws SQLException {
        execute(admin, """
                DROP TRIGGER audit_capability_flags ON objects;
                DROP TRIGGER audit_principal_capability_grant ON capability_grants;
                DROP TRIGGER audit_object_capability_policy ON object_capability_policies;
                DROP TRIGGER audit_principal_capability_type_default ON principal_capability_type_defaults;
                DROP TRIGGER audit_object_capability_type_default ON object_capability_type_defaults;
                DROP TABLE capability_grant_history;
                DROP FUNCTION audit_capability_flags();
                DROP FUNCTION audit_capability_grant();
                ALTER TABLE object_capability_policies DROP COLUMN id;
                ALTER TABLE principal_capability_type_defaults DROP COLUMN id;
                ALTER TABLE object_capability_type_defaults DROP COLUMN id;
                """);
    }

    @Test(timeout = 30000)
    public void luaEnvironmentAndApprovedLibraryUseEffectivePrincipalGates() throws Exception {
        String nativeLibrary = System.getProperty("tinymire.lua.testLibrary");
        assumeTrue("Set tinymire.lua.testLibrary for Lua integration tests",
                nativeLibrary != null && !nativeLibrary.isBlank());
        loadFixture();
        UUID wizard = objectId("Wizard");
        UUID explorer = actor();
        UUID room = objectId("Start/Limbo");
        UUID script = publishJavaScript("GrantedLua", explorer, wizard, "").frame().revision().script();
        UUID library = publishJavaScript("GrantedLibrary", explorer, wizard, "").frame().revision().script();
        world.changeProperty(wizard, PropertyCommand.parse("#" + room + "=/@shared:weather", false));
        world.saveScript(explorer, library, World.ScriptLanguage.LUA, """
                local value, source=world:object('%s'):prop_env('/@shared')
                assert(source.id=='%s')
                return value
                """.formatted(explorer, room));
        world.scriptCommand(explorer, "publish", "#" + library, "");
        world.saveScript(explorer, script, World.ScriptLanguage.LUA,
                "assert(require('" + library + "')=='weather')");
        world.scriptCommand(explorer, "publish", "#" + script, "");
        ExecutionContext context = world.startScript(wizard, script, null);
        ServerConfig.ScriptConfig config = new ServerConfig.ScriptConfig(2, 10, Path.of(nativeLibrary));
        DatabaseWorld enabled = new DatabaseWorld(database, new DatabaseAuthorization(),
                ServerConfig.AuthenticationConfig.defaults(), config);
        LuaRuntime runtime = new LuaRuntime(enabled, new ScriptExecutionCoordinator(config), Path.of(nativeLibrary));
        assertThrows(LuaRuntime.Failure.class, () -> runtime.execute(context));
        String grant = world.capabilityCommand(wizard, "propgrant", "#" + room,
                "read #" + script + " exact /@shared").getFirst().split(": ")[1];
        assertThrows(LuaRuntime.Failure.class, () -> runtime.execute(context));
        String roomGate = world.capabilityCommand(wizard, "gatecreate", "envprop",
                "source site * object:#" + dbref(room) + " exact /@shared allow").getFirst().split(" ")[3];
        runtime.execute(context);
        world.saveScript(explorer, script, World.ScriptLanguage.LUA,
                "assert(require('" + library + "')=='weather') -- new revision");
        world.scriptCommand(explorer, "publish", "#" + script, "");
        runtime.execute(world.startScript(wizard, script, null));
        world.capabilityCommand(wizard, "proprevoke", grant, "");
        runtime.execute(context);
        world.capabilityCommand(wizard, "gaterevoke", roomGate, "");
        assertThrows(LuaRuntime.Failure.class, () -> runtime.execute(context));
        world.changeProperty(wizard, PropertyCommand.parse("me=/@shared:personal", false));
        world.saveScript(explorer, library, World.ScriptLanguage.LUA, """
                local value, source=context.initiator.object:prop_env('/@shared')
                assert(source.id==context.initiator.id)
                return value
                """);
        world.scriptCommand(explorer, "publish", "#" + library, "");
        world.saveScript(explorer, script, World.ScriptLanguage.LUA,
                "assert(require('" + library + "')=='personal')");
        world.scriptCommand(explorer, "publish", "#" + script, "");
        ExecutionContext invokerContext = world.startScript(wizard, script, null);
        assertThrows(LuaRuntime.Failure.class, () -> runtime.execute(invokerContext));
        String invokerGrant = world.capabilityCommand(wizard, "propgrant", "invoker",
                "read #" + script + " exact /@shared").getFirst().split(": ")[1];
        assertThrows(LuaRuntime.Failure.class, () -> runtime.execute(invokerContext));
        String invokerGate = world.capabilityCommand(wizard, "gatecreate", "envprop",
                "source site * object:#" + dbref(wizard) + " exact /@shared allow").getFirst().split(" ")[3];
        runtime.execute(invokerContext);
        world.capabilityCommand(wizard, "proprevoke", invokerGrant, "");
        runtime.execute(invokerContext);
        world.capabilityCommand(wizard, "gaterevoke", invokerGate, "");
        assertThrows(LuaRuntime.Failure.class, () -> runtime.execute(invokerContext));
        String typeGrant = world.capabilityCommand(wizard, "typepropgrant", "PERSONA",
                "read type:SCRIPT exact restricted /@shared").getFirst().split(": ")[1];
        assertThrows(LuaRuntime.Failure.class, () -> runtime.execute(invokerContext));
        world.capabilityCommand(wizard, "typeproprevoke", typeGrant, "");
        assertThrows(LuaRuntime.Failure.class, () -> runtime.execute(invokerContext));
    }

    @Test
    public void groupMembersDoNotAutomaticallyControlGroupOwnedObjects() throws Exception {
        loadFixture();
        execute(admin, """
            BEGIN;
            INSERT INTO objects (dbref, object_type, name, owner_id, location_id)
              SELECT 50, 'GROUP', 'Team', id, NULL FROM objects WHERE name='Explorer';
            INSERT INTO groups (object_id) SELECT id FROM objects WHERE dbref=50;
            INSERT INTO objects (dbref, object_type, name, owner_id, location_id)
              SELECT 51, 'THING', 'Group thing', id, (SELECT id FROM objects WHERE dbref=1)
              FROM objects WHERE dbref=50;
            INSERT INTO things (object_id, home_id) SELECT id, location_id FROM objects WHERE dbref=51;
            INSERT INTO objects (dbref, object_type, name, owner_id, location_id)
              SELECT 52, 'PERSONA', 'Member', owner_id, location_id FROM objects WHERE name='Explorer';
            INSERT INTO personas (object_id, home_id) SELECT id, location_id FROM objects WHERE dbref=52;
            INSERT INTO group_members (group_id, persona_id)
              SELECT (SELECT id FROM objects WHERE dbref=50), id FROM objects WHERE dbref=52;
            COMMIT
            """);
        UUID explorer = actor();
        UUID member = world.findPersona("Member").orElseThrow();
        assertEquals("Permission denied.", world.changeProperty(member, PropertyCommand.parse("#51=/.private:no", false)));
        assertEquals("Property set.", world.changeProperty(explorer, PropertyCommand.parse("#51=/.private:yes", false)));
        assertEquals(List.of("Owner: Team"), world.examine(member, "#51", "/**"));
        UUID group;
        UUID thing;
        try (Statement query = admin.createStatement();
                ResultSet rows = query.executeQuery("SELECT (SELECT id FROM objects WHERE dbref=50),"
                        + " (SELECT id FROM objects WHERE dbref=51)")) {
            assertTrue(rows.next());
            group = rows.getObject(1, UUID.class);
            thing = rows.getObject(2, UUID.class);
        }
        DatabaseAuthorization authorization = new DatabaseAuthorization();
        assertTrue(authorization.allowsProperty(admin, group, thing, "/.private", "read_property"));
        assertTrue(authorization.allowsProperty(admin, group, thing, "/.private", "set_property"));
        assertFalse(authorization.allowsProperty(admin, member, thing, "/.private", "read_property"));
    }

    @Test
    public void buildCapabilityMigrationIsRequiredAndAppliesOnce() throws Exception {
        execute(admin, """
            DELETE FROM capability_flag_effects WHERE capability='build.create';
            DELETE FROM capability_allowed_scopes WHERE capability='build.create';
            DELETE FROM capability_definitions WHERE name='build.create';
            """);
        try {
            world.verify();
            fail("Startup must report the missing builder capability");
        } catch (SQLException expected) {
            assertTrue(expected.getMessage().contains("Missing build.create capability"));
        }
        execute(admin, resource("/db/legacy/build-capability-migration.sql"));
        execute(admin, """
            INSERT INTO capability_flag_effects VALUES ('BUILDER', 'PERSONA', 'build.create', 'PRINCIPAL')
            """);
        world.verify();
    }

    @Test
    public void startupRequiresObjectCapabilityPolicyMigration() throws Exception {
        execute(admin, "DROP TABLE object_capability_policies");
        try {
            world.verify();
            fail("Startup must report the missing object policy migration");
        } catch (SQLException expected) {
            assertTrue(expected.getMessage().contains("Missing object capability policies"));
        }
    }

    @Test
    public void scriptsRequireControlForReadingAndEditing() throws Exception {
        loadFixture();
        UUID wizard = world.findPersona("Wizard").orElseThrow();
        UUID explorer = actor();
        world.scriptCommand(wizard, "create", "WizardOwned", "JS");
        assertThrows(IllegalArgumentException.class,
                () -> world.scriptCommand(explorer, "language", reference("WizardOwned"), "LUA"));
        world.scriptCommand(wizard, "create", "SecretScript", "JS");
        String script = reference("SecretScript");
        assertThrowsScriptError(() -> world.openScript(explorer, script), "Permission denied");
        assertThrowsScriptError(() -> world.scriptCommand(explorer, "list", script, ""), "Permission denied");
        assertThrowsScriptError(() -> world.scriptCommand(explorer, "publish", script, ""), "Permission denied");
        assertTrue(world.openScript(wizard, script).name().equals("SecretScript"));
    }

    @Test
    public void executionContextPinsScriptOwnerAndPublishedSource() throws Exception {
        loadFixture();
        UUID wizard = world.findPersona("Wizard").orElseThrow();
        UUID explorer = actor();
        world.scriptCommand(wizard, "create", "ContextScript", "JS");
        UUID script = objectId("ContextScript");
        execute(admin, "UPDATE scripts SET source_code='first' WHERE object_id='" + script + "'");
        world.scriptCommand(wizard, "publish", "#" + script, "first");
        ExecutionContext first = world.startScript(explorer, script, null);
        assertEquals(explorer, first.process().invoker());
        assertEquals(wizard, first.frame().principal());
        assertEquals(script, first.frame().revision().script());
        assertEquals("first", first.frame().revision().source());
        assertEquals(World.ScriptLanguage.JS, first.frame().revision().language());
        world.changeProperty(explorer, PropertyCommand.parse("me=/_secret:private", false));
        assertThrows(ScriptPermissionException.class, () -> world.readScriptProperty(first, explorer, "/_secret"));
        execute(admin, "UPDATE objects SET flags=array_remove(flags, 'WIZARD'::object_flag_enum) WHERE id='" + wizard + "'");
        assertThrows(ScriptPermissionException.class, () -> world.readScriptProperty(first, explorer, "/_secret"));

        execute(admin, "UPDATE objects SET owner_id='" + explorer + "' WHERE id='" + script + "'");
        execute(admin, "UPDATE scripts SET source_code='second', language='MPI' WHERE object_id='" + script + "'");
        world.scriptCommand(explorer, "publish", "#" + script, "second");
        ExecutionContext second = world.startScript(explorer, script, null);
        assertEquals(explorer, second.frame().principal());
        assertEquals("second", second.frame().revision().source());
        assertEquals(World.ScriptLanguage.MPI, second.frame().revision().language());
        assertFalse(first.process().id().equals(second.process().id()));
        assertFalse(first.frame().revision().id().equals(second.frame().revision().id()));
        execute(admin, "DELETE FROM script_revisions WHERE revision_id='" + first.frame().revision().id() + "'");
        assertEquals(wizard, first.frame().principal());
        assertEquals("first", first.frame().revision().source());
        assertEquals(World.ScriptLanguage.JS, first.frame().revision().language());
    }

    @Test
    public void groupExecutionReadsWithGroupAuthorityAndCurrentOwnership() throws Exception {
        loadFixture();
        UUID wizard = world.findPersona("Wizard").orElseThrow();
        execute(admin, """
            BEGIN;
            INSERT INTO objects (dbref, object_type, name, owner_id)
              SELECT 50, 'GROUP', 'team A', id FROM objects WHERE dbref=2;
            INSERT INTO objects (dbref, object_type, name, owner_id)
              SELECT 51, 'GROUP', 'team B', id FROM objects WHERE dbref=2;
            INSERT INTO groups (object_id) SELECT id FROM objects WHERE dbref IN (50, 51);
            INSERT INTO objects (dbref, object_type, name, owner_id, location_id)
              SELECT 52, 'SCRIPT', 'GroupScript', id, (SELECT id FROM objects WHERE dbref=2)
              FROM objects WHERE dbref=50;
            INSERT INTO scripts (object_id, source_code)
              SELECT id, 'group source' FROM objects WHERE dbref=52;
            INSERT INTO objects (dbref, object_type, name, owner_id, location_id)
              SELECT 53, 'THING', 'GroupThing', id, (SELECT id FROM objects WHERE dbref=2)
              FROM objects WHERE dbref=50;
            INSERT INTO things (object_id, home_id)
              SELECT id, (SELECT id FROM objects WHERE dbref=1) FROM objects WHERE dbref=53;
            INSERT INTO object_properties (object_id, prop_path, prop_type, prop_text)
              SELECT id, '/_secret', 'STRING', 'group secret' FROM objects WHERE dbref=53;
            INSERT INTO object_properties (object_id, prop_path, prop_type, prop_text)
              SELECT id, '/_secret', 'STRING', 'wizard secret' FROM objects WHERE dbref=2;
            INSERT INTO object_properties (object_id, prop_path, prop_type, prop_integer)
              SELECT id, '/integer', 'INTEGER', 9223372036854775807 FROM objects WHERE dbref=53;
            INSERT INTO object_properties (object_id, prop_path, prop_type, prop_float)
              SELECT id, '/float', 'FLOAT', 1.5 FROM objects WHERE dbref=53;
            INSERT INTO object_properties (object_id, prop_path, prop_type, prop_boolean)
              SELECT id, '/bool', 'BOOLEAN', false FROM objects WHERE dbref=53;
            INSERT INTO object_properties (object_id, prop_path, prop_type, prop_reference_id)
              SELECT id, '/ref', 'REFERENCE', (SELECT id FROM objects WHERE dbref=2) FROM objects WHERE dbref=53;
            INSERT INTO object_properties (object_id, prop_path, prop_type, prop_json)
              SELECT id, '/array', 'ARRAY', '[1, 2]'::jsonb FROM objects WHERE dbref=53;
            INSERT INTO object_properties (object_id, prop_path, prop_type, prop_json)
              SELECT id, '/dict', 'DICTIONARY', '{"a": 1}'::jsonb FROM objects WHERE dbref=53;
            SELECT publish_script((SELECT id FROM objects WHERE dbref=52));
            COMMIT
            """);
        UUID groupA = objectId("team A");
        UUID groupB = objectId("team B");
        UUID script = objectId("GroupScript");
        UUID target = objectId("GroupThing");
        ExecutionContext context = world.startScript(wizard, script, target);
        assertEquals(target, context.process().trigger());
        assertEquals(groupA, context.frame().principal());
        assertEquals(new DatabaseWorld.ScriptProperty(PropertyCommand.Type.STRING, "group secret"),
                world.readScriptProperty(context, target, "//_secret/").orElseThrow());
        assertEquals(new DatabaseWorld.ScriptProperty(PropertyCommand.Type.INTEGER, "9223372036854775807"),
                world.readScriptProperty(context, target, "/integer").orElseThrow());
        assertEquals(new DatabaseWorld.ScriptProperty(PropertyCommand.Type.FLOAT, "1.5"),
                world.readScriptProperty(context, target, "/float").orElseThrow());
        assertEquals(new DatabaseWorld.ScriptProperty(PropertyCommand.Type.BOOLEAN, "false"),
                world.readScriptProperty(context, target, "/bool").orElseThrow());
        assertEquals(new DatabaseWorld.ScriptProperty(PropertyCommand.Type.REFERENCE, wizard.toString()),
                world.readScriptProperty(context, target, "/ref").orElseThrow());
        assertEquals(new DatabaseWorld.ScriptProperty(PropertyCommand.Type.ARRAY, "[1, 2]"),
                world.readScriptProperty(context, target, "/array").orElseThrow());
        assertEquals(new DatabaseWorld.ScriptProperty(PropertyCommand.Type.DICTIONARY, "{\"a\": 1}"),
                world.readScriptProperty(context, target, "/dict").orElseThrow());
        assertTrue(world.readScriptProperty(context, target, "/missing").isEmpty());
        assertThrows(ScriptPermissionException.class, () -> world.readScriptProperty(context, wizard, "/_secret"));
        assertThrows(ScriptPermissionException.class, () -> world.readScriptProperty(context, objectId("root"), "/anything"));
        assertThrows(IllegalArgumentException.class, () -> world.readScriptProperty(context, target, "/bad:name"));

        world.saveScript(wizard, script, World.ScriptLanguage.JS,
                "print(world.readProperty('" + target + "', '/_secret').value);");
        world.scriptCommand(wizard, "publish", "#" + script, "");
        ExecutionContext javascript = world.startScript(wizard, script, target);
        JavaScriptRuntime runtime = new JavaScriptRuntime(world);
        assertEquals("group secret\n", runtime.execute(javascript).standard());

        execute(admin, "UPDATE objects SET owner_id='" + groupB + "' WHERE id IN ('" + script + "', '" + target + "')");
        assertEquals(groupA, context.frame().principal());
        assertThrows(ScriptPermissionException.class, () -> world.readScriptProperty(context, target, "/_secret"));
        PolyglotException denied = assertThrows(PolyglotException.class, () -> runtime.execute(javascript));
        assertTrue(denied.isHostException());
        assertTrue(denied.asHostException() instanceof ScriptPermissionException);
        assertEquals(groupB, world.startScript(wizard, script, null).frame().principal());
        assertEquals("group secret\n", runtime.execute(world.startScript(wizard, script, null)).standard());
        execute(admin, "DELETE FROM objects WHERE id='" + groupA + "'");
        assertThrows(ScriptPermissionException.class, () -> world.readScriptProperty(context, target, "/integer"));
    }

    @Test
    public void executionContextRejectsUnavailableScriptsAndPrincipals() throws Exception {
        loadFixture();
        UUID wizard = world.findPersona("Wizard").orElseThrow();
        UUID explorer = actor();
        world.scriptCommand(wizard, "create", "ContextScript", "JS");
        UUID script = objectId("ContextScript");
        assertThrows(IllegalArgumentException.class, () -> world.startScript(explorer, UUID.randomUUID(), null));
        assertThrows(IllegalStateException.class, () -> world.startScript(explorer, script, null));
        world.scriptCommand(wizard, "publish", "#" + script, "");
        execute(admin, "UPDATE scripts SET is_enabled=false WHERE object_id='" + script + "'");
        assertThrows(IllegalStateException.class, () -> world.startScript(explorer, script, null));
        execute(admin, "UPDATE scripts SET is_enabled=true WHERE object_id='" + script + "'");
        assertThrows(IllegalArgumentException.class, () -> world.startScript(explorer, script, UUID.randomUUID()));
        ExecutionContext context = world.startScript(explorer, script, null);
        execute(admin, "UPDATE personas SET is_active=false WHERE object_id='" + wizard + "'");
        assertThrows(ScriptPermissionException.class, () -> world.readScriptProperty(context, explorer, "/public"));
        assertThrows(ScriptPermissionException.class, () -> world.startScript(explorer, script, null));
    }

    @Test(timeout = 30000)
    public void javaScriptUsesPinnedSourceAndScriptOwnerPropertyPermissions() throws Exception {
        loadFixture();
        UUID wizard = world.findPersona("Wizard").orElseThrow();
        UUID explorer = actor();
        world.changeProperty(explorer, PropertyCommand.parse("me=/_secret:private", false));
        world.changeProperty(explorer,
                PropertyCommand.parse("me=int:/number:9223372036854775807", true));
        world.changeProperty(wizard, PropertyCommand.parse("me=/_secret:wizard secret", false));
        String source = """
            const own = world.readProperty('%s', '/_secret');
            if (own.type !== 'STRING' || own.value !== 'private') throw Error('wrong property');
            const number = world.readProperty('%s', '/number');
            if (number.type !== 'INTEGER' || number.value !== '9223372036854775807') throw Error('wrong integer');
            if (world.readProperty('%s', '/missing') !== null) throw Error('missing property');
            try {
                world.readProperty('%s', '/_secret');
                throw Error('permission was not checked');
            } catch (e) {
                if (e.message !== 'Property access denied.') throw e;
            }
            print('authorized');
            console.error('sandbox');
            """.formatted(explorer, explorer, explorer, wizard);
        ExecutionContext pinned = publishJavaScript("RuntimeScript", explorer, wizard, source);
        JavaScriptRuntime runtime = new JavaScriptRuntime(world);
        assertEquals(new JavaScriptRuntime.Output("authorized\n", "sandbox\n"), runtime.execute(pinned));

        UUID script = pinned.frame().revision().script();
        world.saveScript(explorer, script, World.ScriptLanguage.JS, "throw Error('new revision');");
        world.scriptCommand(explorer, "publish", "#" + script, "");
        assertEquals(new JavaScriptRuntime.Output("authorized\n", "sandbox\n"), runtime.execute(pinned));
        PolyglotException newer = assertThrows(PolyglotException.class,
                () -> runtime.execute(world.startScript(wizard, script, null)));
        assertTrue(newer.getMessage().contains("new revision"));

        world.saveScript(explorer, script, World.ScriptLanguage.MPI, "not JavaScript");
        world.scriptCommand(explorer, "publish", "#" + script, "");
        assertThrows(IllegalArgumentException.class,
                () -> runtime.execute(world.startScript(wizard, script, null)));

        execute(admin, "UPDATE personas SET is_active=false WHERE object_id='" + explorer + "'");
        PolyglotException revoked = assertThrows(PolyglotException.class, () -> runtime.execute(pinned));
        assertTrue(revoked.isHostException());
        assertTrue(revoked.asHostException() instanceof ScriptPermissionException);
    }

    @Test(timeout = 30000)
    public void luaExitUsesPinnedRevisionAndScriptOwnerPermissions() throws Exception {
        String library = System.getProperty("tinymire.lua.testLibrary");
        assumeTrue("Set tinymire.lua.testLibrary for Lua integration tests", library != null && !library.isBlank());
        loadFixture();
        UUID wizard = world.findPersona("Wizard").orElseThrow();
        UUID explorer = actor();
        world.changeProperty(explorer, PropertyCommand.parse("me=/_secret:owner value", false));
        world.changeProperty(explorer, PropertyCommand.parse("me=/branch/leaf:value", false));
        world.changeProperty(explorer, PropertyCommand.parse("me=boolean:/disabled:false", true));
        world.changeProperty(wizard, PropertyCommand.parse("me=/_secret:wizard value", false));
        execute(admin, """
            INSERT INTO object_properties (object_id, prop_path, prop_type, prop_text)
            VALUES ('%s', '/large', 'STRING', repeat('x', 8388609))
            """.formatted(explorer));
        ExecutionContext initial = publishJavaScript("LuaExit", explorer, wizard, "print('old JS');");
        UUID script = initial.frame().revision().script();
        assertThrows(IllegalArgumentException.class,
                () -> world.scriptCommand(explorer, "language", "#" + script, "MPI"));
        assertThrows(IllegalArgumentException.class,
                () -> world.scriptCommand(explorer, "language", "#" + script, ""));
        assertEquals(List.of("Draft language set to LUA."),
                world.scriptCommand(explorer, "language", "#" + script, "lua"));
        assertEquals(World.ScriptLanguage.LUA, world.openScript(explorer, "#" + script).language());
        String source = """
                assert(context.origin == nil)
                assert(context:status('origin.kind') == 'unavailable')
                assert(context:status('command.line') == 'unavailable')
                local own=world:object('%s'):prop_read('/_secret')
                assert(own=='owner value')
                assert(world:object('%s'):prop_read('/missing')==nil)
                local ok,e=pcall(function() return world:object('%s'):prop_read('/_secret') end)
                assert(not ok and e:find('Property access denied.',1,true))
                local h=world:object('%s')
                assert(h:prop_can_read('/large') and h:prop_exists('/large') and h:prop_type('/large')=='STRING')
                assert(not pcall(h.prop_read, h, '/large'))
                assert(h:prop_can_read('/missing') and not h:prop_exists('/missing') and h:prop_type('/missing')==nil)
                assert(not h:prop_exists('/branch') and h:prop_exists('/branch/leaf'))
                assert(h:prop_exists('/disabled') and h:prop_type('/disabled')=='BOOLEAN')
                local other=world:object('%s')
                assert(not other:prop_can_read('/_secret'))
                assert(not pcall(other.prop_exists,other,'/_secret'))
                assert(not pcall(other.prop_type,other,'/_secret'))
                assert(not pcall(function() world:object('not-a-uuid') end))
                print(own)
                """.formatted(explorer, explorer, wizard, explorer, wizard);
        world.saveScript(explorer, script, World.ScriptLanguage.LUA, source);
        world.scriptCommand(explorer, "publish", "#" + script, "");
        ExecutionContext pinned = world.startScript(wizard, script, null);
        world.build(wizard, "@open", "lua-run=" + reference("LuaExit"));
        ServerConfig.ScriptConfig config = new ServerConfig.ScriptConfig(2, 10, Path.of(library));
        DatabaseWorld enabled = new DatabaseWorld(database, new DatabaseAuthorization(),
                ServerConfig.AuthenticationConfig.defaults(), config);
        enabled.verify();
        DatabaseWorld disabled = new DatabaseWorld(database, new DatabaseAuthorization());
        assertEquals(World.MoveResult.UNAVAILABLE, disabled.move(wizard, "lua-run").result());
        assertEquals(new World.MoveOutcome(World.MoveResult.SCRIPT, "owner value\n", ""),
                enabled.move(explorer, "lua-run"));
        assertEquals(new World.MoveOutcome(World.MoveResult.SCRIPT, "owner value\n", ""),
                enabled.move(wizard, "lua-run"));
        world.changeFlag(wizard, FlagCommand.parse("me=QUELL"));
        assertEquals(new World.MoveOutcome(World.MoveResult.SCRIPT, "owner value\n", ""),
                enabled.move(wizard, "lua-run"));
        world.changeFlag(wizard, FlagCommand.parse("me=!QUELL"));

        LuaRuntime runtime = new LuaRuntime(enabled, new ScriptExecutionCoordinator(config), Path.of(library));
        world.saveScript(explorer, script, World.ScriptLanguage.JS, "print('new JS');");
        world.scriptCommand(explorer, "publish", "#" + script, "");
        assertEquals("owner value\n", runtime.execute(pinned).standard());
        assertEquals(new World.MoveOutcome(World.MoveResult.SCRIPT, "new JS\n", ""),
                enabled.move(wizard, "lua-run"));
        execute(admin, "UPDATE personas SET is_active=false WHERE object_id='" + explorer + "'");
        LuaRuntime.Failure denied = assertThrows(LuaRuntime.Failure.class, () -> runtime.execute(pinned));
        assertTrue(denied.getMessage(), denied.getMessage().contains("Execution principal is unavailable."));
    }

    @Test(timeout = 30000)
    public void luaEnvironmentLookupSkipsDeniedAndIntermediateContainers() throws Exception {
        String library = System.getProperty("tinymire.lua.testLibrary");
        assumeTrue("Set tinymire.lua.testLibrary for Lua integration tests", library != null && !library.isBlank());
        loadFixture();
        UUID wizard = objectId("Wizard");
        UUID explorer = actor();
        UUID garden = objectId("Garden");
        UUID room = objectId("Start/Limbo");
        UUID global = objectId("Global Environment");
        world.build(wizard, "@create", "Environment Container");
        world.build(wizard, "@create", "Environment Start");
        UUID container = objectId("Environment Container");
        UUID start = objectId("Environment Start");
        execute(admin, """
                UPDATE objects SET owner_id='%s' WHERE id='%s';
                UPDATE objects SET location_id='%s', owner_id='%s' WHERE id='%s';
                UPDATE objects SET location_id='%s', owner_id='%s' WHERE id='%s';
                INSERT INTO object_properties (object_id, prop_path, prop_type, prop_text) VALUES
                  ('%s', '/_weather', 'STRING', 'container'),
                  ('%s', '/_weather', 'STRING', 'garden'),
                  ('%s', '/_weather', 'STRING', 'room'),
                  ('%s', '/_weather', 'STRING', 'global');
                INSERT INTO object_properties (object_id, prop_path, prop_type, prop_boolean)
                  VALUES ('%s', '/false', 'BOOLEAN', false);
                """.formatted(explorer, global, garden, explorer, container, container, explorer, start,
                        container, garden, room, global, garden));
        ExecutionContext initial = publishJavaScript("LuaEnvironment", explorer, wizard, "");
        world.capabilityCommand(wizard, "gatecreate", "envprop",
                "source site * object:#" + dbref(garden) + " exact /false allow");
        UUID script = initial.frame().revision().script();
        String source = """
                local h=world:object('%s')
                local value, source=h:prop_env('/_weather')
                assert(value=='global' and source.id=='%s')
                value, source=h:prop_env('/false')
                assert(value==false and source.id=='%s')
                value, source=h:prop_env('/missing')
                assert(value==nil and source==nil)
                assert(not pcall(h.prop_env,h,':bad'))
                local own=world:object('%s')
                value, source=own:prop_env('/_weather')
                assert(value=='container' and source.id==own.id)
                """.formatted(start, global, garden, container);
        world.saveScript(explorer, script, World.ScriptLanguage.LUA, source);
        world.scriptCommand(explorer, "publish", "#" + script, "");
        ServerConfig.ScriptConfig config = new ServerConfig.ScriptConfig(2, 10, Path.of(library));
        DatabaseWorld enabled = new DatabaseWorld(database, new DatabaseAuthorization(),
                ServerConfig.AuthenticationConfig.defaults(), config);
        LuaRuntime runtime = new LuaRuntime(enabled, new ScriptExecutionCoordinator(config), Path.of(library));
        ExecutionContext context = world.startScript(wizard, script, null);
        runtime.execute(context);

        execute(admin, "UPDATE objects SET owner_id='" + wizard + "' WHERE id='" + global + "'");
        assertTrue(enabled.readScriptEnvironmentProperty(context, start, "/_weather").isEmpty());
        execute(admin, """
                INSERT INTO object_properties (object_id, prop_path, prop_type, prop_text)
                  VALUES ('%s', '/_weather', 'STRING', '');
                """.formatted(start));
        DatabaseWorld.EnvironmentProperty nearest = enabled.readScriptEnvironmentProperty(context,
                start, "/_weather").orElseThrow();
        assertEquals(start, nearest.source());
        assertEquals("", nearest.property().value());
        execute(admin, "UPDATE objects SET location_id='" + garden + "' WHERE id='" + global + "'");
        assertThrows(IllegalStateException.class,
                () -> enabled.readScriptEnvironmentProperty(context, start, "/missing"));
    }

    @Test(timeout = 60000)
    public void luaPropertyWritesRoundTripAndRespectAtomicAuthorization() throws Exception {
        String library = System.getProperty("tinymire.lua.testLibrary");
        assumeTrue("Set tinymire.lua.testLibrary for Lua integration tests", library != null && !library.isBlank());
        loadFixture();
        UUID wizard = world.findPersona("Wizard").orElseThrow();
        UUID explorer = actor();
        world.changeProperty(explorer, PropertyCommand.parse("me=/tree:parent", false));
        world.changeProperty(explorer, PropertyCommand.parse("me=/tree/child:child", false));
        world.changeProperty(wizard, PropertyCommand.parse("#" + explorer + "=/tree/~protected:secret", false));
        ExecutionContext initial = publishJavaScript("LuaPropertyWrites", explorer, wizard, "");
        UUID script = initial.frame().revision().script();
        String source = """
                local h=world:object('%s')
                local other=world:object('%s')
                assert(h.property == nil and h.id == '%s')
                assert(h:prop_can_write('/missing') and not other:prop_can_write('/public'))
                assert(not h:prop_can_write('/~protected'))
                assert(not pcall(other.prop_write, other, '/public', 'bad'))
                h:prop_write('/empty', '')
                h:prop_write('/zero', 0)
                h:prop_write('/false', false)
                h:prop_write('/float', 1.5)
                h:prop_write('/precise', 1.0000000000000002)
                h:prop_write('/big', 9223372036854775807)
                h:prop_write('/zero', 'retyped')
                assert(h:prop_type('/zero') == 'STRING' and h:prop_read('/zero') == 'retyped')
                h:prop_write('/zero', 0)
                h:prop_write('/reference', other)
                assert(h:prop_read('/empty', 'fallback') == '')
                assert(h:prop_read('/zero', 7) == 0 and h:prop_read('/false', true) == false)
                assert(h:prop_read('/float') == 1.5 and h:prop_read('/big') == 9223372036854775807)
                assert(h:prop_read('/precise') == 1.0000000000000002)
                assert(h:prop_type('/reference') == 'REFERENCE' and h:prop_read('/reference').id == other.id)
                local original = world:dictionary({
                  empty_array=world:array(), empty_object=world:dictionary(),
                  nested={42, false, world.null, other}, text='a"\\n\\\\b'
                })
                h:prop_write('/json', original)
                local data = h:prop_read('/json')
                assert(data.text == 'a"\\n\\\\b' and data.nested[1] == 42 and data.nested[2] == false)
                assert(data.nested[3] == world.null and data.nested[4].id == other.id)
                h:prop_write('/json_copy', data)
                assert(h:prop_type('/json_copy') == 'DICTIONARY')
                h:prop_write('/empty_array', data.empty_array)
                h:prop_write('/empty_object', data.empty_object)
                assert(h:prop_type('/empty_array') == 'ARRAY' and h:prop_type('/empty_object') == 'DICTIONARY')
                assert(not pcall(h.prop_write, h, '/invalid', {}))
                assert(not pcall(h.prop_write, h, '/invalid', {[1]=1, [3]=3}))
                assert(not pcall(h.prop_write, h, '/invalid', {x=1, [1]=1}))
                assert(not pcall(h.prop_write, h, '/invalid', 1/0))
                local nonexistent=world:object('ffffffff-ffff-ffff-ffff-ffffffffffff')
                assert(not pcall(h.prop_write, h, '/invalid', nonexistent))
                local cycle = {}; cycle[1] = cycle
                assert(not pcall(h.prop_write, h, '/invalid', cycle))
                assert(not h:prop_exists('/invalid'))
                h:prop_delete('/tree')
                assert(not h:prop_exists('/tree') and h:prop_exists('/tree/child'))
                assert(not pcall(h.prop_delete_tree, h, '/tree'))
                assert(h:prop_exists('/tree/child') and h:prop_read('/tree/~protected') == 'secret')
                h:prop_delete('/missing')
                h:prop_write('/remove', 'parent')
                h:prop_write('/remove/child', 'child')
                h:prop_delete_tree('/remove')
                assert(not h:prop_exists('/remove') and not h:prop_exists('/remove/child'))
                assert(not pcall(function() h:prop_write('/committed', 'yes'); error('later failure') end))
                assert(h:prop_read('/committed') == 'yes')
                print('ok')
                """.formatted(explorer, wizard, explorer);
        world.saveScript(explorer, script, World.ScriptLanguage.LUA, source);
        world.scriptCommand(explorer, "publish", "#" + script, "");
        ServerConfig.ScriptConfig config = new ServerConfig.ScriptConfig(2, 30, Path.of(library));
        DatabaseWorld enabled = new DatabaseWorld(database, new DatabaseAuthorization(),
                ServerConfig.AuthenticationConfig.defaults(), config);
        ExecutionContext context = enabled.startScript(wizard, script, null);
        LuaRuntime runtime = new LuaRuntime(enabled, new ScriptExecutionCoordinator(config), Path.of(library));
        assertEquals("ok\n", runtime.execute(context).standard());
        assertEquals(new DatabaseWorld.ScriptProperty(PropertyCommand.Type.STRING, "child"),
                world.readScriptProperty(context, explorer, "/tree/child").orElseThrow());
    }

    @Test(timeout = 60000)
    public void luaAtomicPropertyUpdatesValidateAndCommit() throws Exception {
        String library = System.getProperty("tinymire.lua.testLibrary");
        assumeTrue("Set tinymire.lua.testLibrary for Lua integration tests", library != null && !library.isBlank());
        loadFixture();
        UUID wizard = world.findPersona("Wizard").orElseThrow();
        UUID explorer = actor();
        ExecutionContext initial = publishJavaScript("LuaAtomicProperties", explorer, wizard, "");
        UUID script = initial.frame().revision().script();
        String source = """
                local h=world:object('%s')
                local other=world:object('%s')
                assert(h:prop_increment('/counter') == 1)
                assert(h:prop_increment('/COUNTER', -3) == -2)
                assert(h:prop_type('/counter') == 'INTEGER')
                assert(not pcall(h.prop_increment, h, '/counter', 1.0))
                assert(h:prop_read('/counter') == -2)
                assert(h:prop_increment('/fraction', 1.25) == 1.25)
                assert(h:prop_type('/fraction') == 'FLOAT')
                assert(h:prop_increment('/fraction', 2) == 3.25)
                assert(h:prop_increment('/precise', 1.0000000000000002) == 1.0000000000000002)
                assert(1 / h:prop_increment('/negative-zero', -0.0) == -math.huge)
                h:prop_write('/max', 9223372036854775807)
                h:prop_write('/min', -9223372036854775807 - 1)
                assert(not pcall(h.prop_increment, h, '/max'))
                assert(not pcall(h.prop_increment, h, '/min', -1))
                assert(h:prop_read('/max') == 9223372036854775807)
                assert(h:prop_read('/min') == -9223372036854775807 - 1)
                h:prop_write('/floatmax', 1.7e308)
                assert(not pcall(h.prop_increment, h, '/floatmax', 1.7e308))
                assert(h:prop_read('/floatmax') == 1.7e308)
                assert(not pcall(h.prop_increment, h, '/counter', 1/0))
                assert(not pcall(h.prop_increment, h, '/counter', '1'))
                h:prop_write('/text', 'value')
                assert(not pcall(h.prop_increment, h, '/text'))
                assert(not pcall(h.prop_array_append, h, '/text', {1}))
                assert(h:prop_read('/text') == 'value')
                assert(h:prop_array_append('/array', world:array()) == 0)
                assert(h:prop_type('/array') == 'ARRAY')
                assert(h:prop_array_append('/fresh', {false, 'first'}) == 2)
                assert(h:prop_array_append('/fresh', world:array()) == 2)
                assert(h:prop_read('/fresh')[1] == false)
                assert(h:prop_array_append('/array', {42, world.null, {1, 2}, other}) == 4)
                assert(h:prop_array_append('/ARRAY', {'last'}) == 5)
                local a=h:prop_read('/array')
                assert(a[1] == 42 and a[2] == world.null and a[3][2] == 2)
                assert(a[4].id == other.id and a[5] == 'last')
                assert(not pcall(h.prop_array_append, h, '/array', {}))
                assert(not pcall(h.prop_array_append, h, '/array', {key=1}))
                assert(not pcall(h.prop_array_append, h, '/array', {[2]=1}))
                assert(#h:prop_read('/array') == 5)
                assert(not pcall(h.prop_increment, h, '/~protected'))
                assert(not pcall(h.prop_array_append, h, '/~protected', {1}))
                assert(not pcall(other.prop_increment, other, '/.private'))
                assert(not pcall(other.prop_array_append, other, '/.private', {1}))
                assert(not pcall(function() h:prop_increment('/committed'); error('later') end))
                assert(h:prop_read('/committed') == 1)
                assert(not pcall(function() h:prop_array_append('/committed-array', {1}); error('later') end))
                assert(h:prop_read('/committed-array')[1] == 1)
                print('ok')
                """.formatted(explorer, wizard);
        world.saveScript(explorer, script, World.ScriptLanguage.LUA, source);
        world.scriptCommand(explorer, "publish", "#" + script, "");
        ServerConfig.ScriptConfig config = new ServerConfig.ScriptConfig(2, 30, Path.of(library));
        DatabaseWorld enabled = new DatabaseWorld(database, new DatabaseAuthorization(),
                ServerConfig.AuthenticationConfig.defaults(), config);
        ExecutionContext context = enabled.startScript(wizard, script, null);
        LuaRuntime runtime = new LuaRuntime(enabled, new ScriptExecutionCoordinator(config), Path.of(library));
        assertEquals("ok\n", runtime.execute(context).standard());

        WorldAuthorization writeOnly = new WorldAuthorization() {
            public boolean allows(UUID actor, UUID target, String action) { return true; }
            public WorldAuthorization forScript(boolean wizardAuthority) { return this; }
            public boolean allowsProperty(UUID actor, UUID target, String path, String action) {
                return !action.equals("read_property");
            }
        };
        DatabaseWorld denied = new DatabaseWorld(database, writeOnly);
        assertThrows(ScriptPermissionException.class, () -> denied.updateScriptProperty(context, explorer, "/counter",
                DatabaseWorld.AtomicPropertyOperation.INCREMENT, PropertyCommand.Type.INTEGER, "1"));
        assertThrows(ScriptPermissionException.class, () -> denied.updateScriptProperty(context, explorer, "/array",
                DatabaseWorld.AtomicPropertyOperation.ARRAY_APPEND, PropertyCommand.Type.ARRAY, "[1]"));
        assertEquals("-2", world.readScriptProperty(context, explorer, "/counter").orElseThrow().value());
        WorldAuthorization readOnly = new WorldAuthorization() {
            public boolean allows(UUID actor, UUID target, String action) { return true; }
            public WorldAuthorization forScript(boolean wizardAuthority) { return this; }
            public boolean allowsProperty(UUID actor, UUID target, String path, String action) {
                return action.equals("read_property");
            }
        };
        DatabaseWorld noWrite = new DatabaseWorld(database, readOnly);
        assertThrows(ScriptPermissionException.class, () -> noWrite.updateScriptProperty(context, explorer, "/absent",
                DatabaseWorld.AtomicPropertyOperation.INCREMENT, PropertyCommand.Type.INTEGER, "1"));
        assertThrows(ScriptPermissionException.class, () -> noWrite.updateScriptProperty(context, explorer, "/absent",
                DatabaseWorld.AtomicPropertyOperation.ARRAY_APPEND, PropertyCommand.Type.ARRAY, "[1]"));
        assertTrue(world.readScriptProperty(context, explorer, "/absent").isEmpty());
    }

    @Test(timeout = 60000)
    public void atomicArrayAppendEnforcesExactResultByteLimitWithoutPartialWrite() throws Exception {
        loadFixture();
        UUID wizard = world.findPersona("Wizard").orElseThrow();
        UUID explorer = actor();
        ExecutionContext context = publishJavaScript("AtomicArrayLimit", explorer, wizard, "");
        try (PreparedStatement insert = admin.prepareStatement("""
                INSERT INTO object_properties (object_id, prop_path, prop_type, prop_json)
                VALUES (?, '/large-array', 'ARRAY', jsonb_build_array(repeat('x', 8388601)))
                """)) {
            insert.setObject(1, explorer);
            insert.executeUpdate();
        }
        assertEquals("2", world.updateScriptProperty(context, explorer, "/large-array",
                DatabaseWorld.AtomicPropertyOperation.ARRAY_APPEND, PropertyCommand.Type.ARRAY, "[1]").value());
        assertThrows(DatabaseWorld.PropertySizeException.class,
                () -> world.updateScriptProperty(context, explorer, "/large-array",
                        DatabaseWorld.AtomicPropertyOperation.ARRAY_APPEND, PropertyCommand.Type.ARRAY, "[2]"));
        try (PreparedStatement query = admin.prepareStatement("""
                SELECT octet_length(prop_json::text), jsonb_array_length(prop_json)
                FROM object_properties WHERE object_id=? AND prop_path='/large-array'
                """)) {
            query.setObject(1, explorer);
            try (ResultSet rows = query.executeQuery()) {
                assertTrue(rows.next());
                assertEquals(8 * 1024 * 1024, rows.getLong(1));
                assertEquals(2, rows.getInt(2));
            }
        }
    }

    @Test(timeout = 60000)
    public void atomicPropertyUpdatesSerializeConcurrentCreatesAndWrites() throws Exception {
        loadFixture();
        UUID wizard = world.findPersona("Wizard").orElseThrow();
        UUID explorer = actor();
        ExecutionContext context = publishJavaScript("AtomicConcurrent", explorer, wizard, "");
        CountDownLatch start = new CountDownLatch(1);
        try (var workers = Executors.newFixedThreadPool(2)) {
            List<Future<?>> futures = new java.util.ArrayList<>();
            for (int i = 0; i < 2; i++) {
                futures.add(workers.submit(() -> {
                    start.await();
                    for (int n = 0; n < 10; n++) {
                        world.updateScriptProperty(context, explorer, "/counter-concurrent",
                                DatabaseWorld.AtomicPropertyOperation.INCREMENT, PropertyCommand.Type.INTEGER, "1");
                        world.updateScriptProperty(context, explorer, "/array-concurrent",
                                DatabaseWorld.AtomicPropertyOperation.ARRAY_APPEND, PropertyCommand.Type.ARRAY, "[1]");
                    }
                    return null;
                }));
            }
            start.countDown();
            for (Future<?> future : futures) future.get(50, TimeUnit.SECONDS);
        }
        assertEquals("20", world.readScriptProperty(context, explorer, "/counter-concurrent").orElseThrow().value());
        try (PreparedStatement query = admin.prepareStatement("""
                SELECT jsonb_array_length(prop_json) FROM object_properties
                WHERE object_id=? AND prop_path='/array-concurrent'
                """)) {
            query.setObject(1, explorer);
            try (ResultSet rows = query.executeQuery()) {
                assertTrue(rows.next());
                assertEquals(20, rows.getInt(1));
            }
        }
    }

    @Test(timeout = 60000)
    public void luaPronounsResolveDefaultsOverridesAndActualNames() throws Exception {
        String library = System.getProperty("tinymire.lua.testLibrary");
        assumeTrue("Set tinymire.lua.testLibrary for Lua integration tests", library != null && !library.isBlank());
        loadFixture();
        UUID wizard = world.findPersona("Wizard").orElseThrow();
        UUID explorer = actor();
        world.changeProperty(wizard, PropertyCommand.parse("me=gender:male", false));
        world.changeProperty(wizard, PropertyCommand.parse("me=%s:xe", false));
        world.changeProperty(wizard, PropertyCommand.parse("me=%n:Impostor", false));
        ExecutionContext initial = publishJavaScript("LuaPronouns", explorer, wizard, "");
        UUID script = initial.frame().revision().script();
        String source = """
                local h=world:object('%s')
                local other=world:object('%s')
                assert(not other:prop_can_read('/%%s') and not other:prop_can_read('/%%n'))
                assert(other:pronoun('s') == 'xe' and other:pronoun('Subjective') == 'Xe')
                assert(other:pronoun('o') == 'him' and other:pronoun('a') == 'his')
                assert(other:pronoun_sub('%%n %%N %%s %%S %%o %%p %%a %%r %%%% %%x end%%')
                       == 'Wizard Wizard xe Xe him his his himself %% %%x end%%')
                assert(not pcall(other.pronoun, other, 'name'))
                h:prop_write('/sex', 'female')
                assert(h:pronoun('s') == 'she' and h:pronoun('Absolute possessive') == 'Hers')
                h:prop_write('/gender', '  MALE  ')
                assert(h:pronoun('subjective') == 'he')
                h:prop_write('/gender', 'herm')
                assert(h:pronoun('s') == 'shi' and h:pronoun('a') == 'hirs')
                h:prop_write('/gender', '')
                assert(h:pronoun('s') == 'she')
                h:prop_write('/%%a', '')
                assert(h:pronoun('a') == '' and h:pronoun_sub('x%%Ay') == 'xy')
                h:prop_write('/%%a', 1)
                assert(not pcall(h.pronoun, h, 'a'))
                assert(h:pronoun('s') == 'she')
                assert(not pcall(function() world:object('ffffffff-ffff-ffff-ffff-ffffffffffff'):pronoun('s') end))
                print('ok')
                """.formatted(explorer, wizard);
        world.saveScript(explorer, script, World.ScriptLanguage.LUA, source);
        world.scriptCommand(explorer, "publish", "#" + script, "");
        ServerConfig.ScriptConfig config = new ServerConfig.ScriptConfig(2, 30, Path.of(library));
        DatabaseWorld enabled = new DatabaseWorld(database, new DatabaseAuthorization(),
                ServerConfig.AuthenticationConfig.defaults(), config);
        ExecutionContext context = enabled.startScript(wizard, script, null);
        LuaRuntime runtime = new LuaRuntime(enabled, new ScriptExecutionCoordinator(config), Path.of(library));
        assertEquals("ok\n", runtime.execute(context).standard());
        UUID global = objectId("Global Environment");
        assertFalse(enabled.canWriteScriptProperty(context, global, "/_pronoun_defaults"));
        assertThrows(ScriptPermissionException.class,
                () -> enabled.readScriptProperty(context, global, "/_pronoun_defaults"));
    }

    @Test(timeout = 60000)
    public void seededAndBuiltinPronounDefaultsResolveEveryAliasAndForm() throws Exception {
        UUID wizard = objectId("Wizard");
        List<String> entries = new java.util.ArrayList<>();
        try (Statement query = admin.createStatement();
                ResultSet rows = query.executeQuery("""
                    SELECT entry FROM object_properties p
                    CROSS JOIN LATERAL jsonb_array_elements_text(p.prop_json) AS e(entry)
                    WHERE p.object_id=(SELECT global_room_id FROM world_settings)
                      AND p.prop_path='/_pronoun_defaults'
                    """)) {
            while (rows.next()) entries.add(rows.getString(1));
        }
        assertEquals(12, entries.size());
        try (PreparedStatement gender = admin.prepareStatement("""
                INSERT INTO object_properties (object_id, prop_path, prop_type, prop_text)
                VALUES (?, '/gender', 'STRING', ?)
                ON CONFLICT (object_id, prop_path) DO UPDATE SET prop_text=EXCLUDED.prop_text
                """)) {
            gender.setObject(1, wizard);
            for (int pass = 0; pass < 2; pass++) {
                if (pass == 1) {
                    execute(admin, "DELETE FROM object_properties WHERE object_id="
                            + "(SELECT global_room_id FROM world_settings) AND prop_path='/_pronoun_defaults'");
                }
                for (String entry : entries) {
                    String[] parts = entry.split("::");
                    String[] forms = parts[1].split(",");
                    String[] aliases = parts[0].equals("*") ? new String[] {"unrecognized"} : parts[0].split(",");
                    for (String alias : aliases) {
                        gender.setString(2, "  " + alias.toUpperCase(Locale.ROOT) + "  ");
                        gender.executeUpdate();
                        for (int i = 0; i < forms.length; i++) {
                            assertEquals(alias + " " + "sopar".charAt(i), forms[i],
                                    PronounService.resolve(admin, wizard, false, "sopar".substring(i, i + 1)));
                        }
                    }
                }
            }
        }
    }

    @Test(timeout = 60000)
    public void pronounDefaultsAreLiveValidatedAndBounded() throws Exception {
        loadFixture();
        UUID wizard = world.findPersona("Wizard").orElseThrow();
        UUID explorer = actor();
        ExecutionContext context = publishJavaScript("PronounConfiguration", explorer, wizard, "");
        UUID global = objectId("Global Environment");
        world.changeProperty(explorer, PropertyCommand.parse("me=gender:male", false));
        assertEquals("he", world.scriptPronoun(context, explorer, false, "s"));
        List<String> seeded = new java.util.ArrayList<>();
        for (String gender : List.of("male", "female", "neuter", "unrecognized")) {
            world.changeProperty(explorer, PropertyCommand.parse("me=gender:" + gender, false));
            seeded.add(world.scriptPronoun(context, explorer, false, "s"));
        }
        world.changeProperty(explorer, PropertyCommand.parse("me=gender:male", false));
        try (PreparedStatement update = admin.prepareStatement("""
                UPDATE object_properties SET prop_json=CAST(? AS jsonb)
                WHERE object_id=? AND prop_path='/_pronoun_defaults'
                """)) {
            update.setObject(2, global);
            update.setString(1, "[\"male,m::ze,zir,zir,zirs,zirself\", \"*::they,them,their,theirs,themself\"]");
            update.executeUpdate();
            assertEquals("ze", world.scriptPronoun(context, explorer, false, "s"));
            assertEquals("Zirs", world.scriptPronoun(context, explorer, false, "A"));
            for (String invalid : List.of(
                    "[\"male::he,him,his,his,himself\"]",
                    "[\"male::he,him,his,his,himself\", \"MALE::x,x,x,x,x\", \"*::a,b,c,d,e\"]",
                    "[\"male::he,him,his,his\", \"*::a,b,c,d,e\"]",
                    "[\"*::a,b,c,d,e\", 1]",
                    "[\"male,*::a,b,c,d,e\"]")) {
                update.setString(1, invalid);
                update.executeUpdate();
                assertThrows(IllegalArgumentException.class,
                        () -> world.scriptPronoun(context, explorer, false, "s"));
            }
        }
        execute(admin, """
                UPDATE object_properties SET prop_json=jsonb_build_array(
                  '*::a,b,c,d,' || repeat('x',
                    65536 - octet_length(jsonb_build_array('*::a,b,c,d,')::text)))
                WHERE prop_path='/_pronoun_defaults'
                """);
        assertEquals("a", world.scriptPronoun(context, explorer, false, "s"));
        execute(admin, """
                UPDATE object_properties SET prop_json=jsonb_build_array(
                  '*::a,b,c,d,' || repeat('x',
                    65537 - octet_length(jsonb_build_array('*::a,b,c,d,')::text)))
                WHERE prop_path='/_pronoun_defaults'
                """);
        assertThrows(PronounService.Limit.class, () -> world.scriptPronoun(context, explorer, false, "s"));
        execute(admin, """
                UPDATE object_properties SET prop_json=(
                  SELECT jsonb_agg('alias' || n || '::a,b,c,d,e')
                    FROM generate_series(1, 511) AS n) || '["*::a,b,c,d,e"]'::jsonb
                WHERE prop_path='/_pronoun_defaults'
                """);
        assertEquals("a", world.scriptPronoun(context, explorer, false, "s"));
        execute(admin, """
                UPDATE object_properties SET prop_json=prop_json || '["extra::a,b,c,d,e"]'::jsonb
                WHERE prop_path='/_pronoun_defaults'
                """);
        assertThrows(PronounService.Limit.class, () -> world.scriptPronoun(context, explorer, false, "s"));
        execute(admin, """
                UPDATE object_properties SET prop_type='STRING', prop_json=NULL, prop_text='invalid'
                WHERE prop_path='/_pronoun_defaults'
                """);
        assertThrows(IllegalArgumentException.class, () -> world.scriptPronoun(context, explorer, false, "s"));
        execute(admin, "DELETE FROM object_properties WHERE prop_path='/_pronoun_defaults'");
        int index = 0;
        for (String gender : List.of("male", "female", "neuter", "unrecognized")) {
            world.changeProperty(explorer, PropertyCommand.parse("me=gender:" + gender, false));
            assertEquals(seeded.get(index++), world.scriptPronoun(context, explorer, false, "s"));
        }
        world.changeProperty(explorer, PropertyCommand.parse("me=%s:" + "é".repeat(32768), false));
        assertEquals(65536, world.scriptPronoun(context, explorer, false, "s").getBytes(StandardCharsets.UTF_8).length);
        assertThrows(PronounService.Limit.class,
                () -> world.scriptPronoun(context, explorer, true, "%sx"));
        world.changeProperty(explorer, PropertyCommand.parse("me=%s:" + "x".repeat(40000), false));
        assertEquals(40000, world.scriptPronoun(context, explorer, false, "s").length());
        assertThrows(PronounService.Limit.class,
                () -> world.scriptPronoun(context, explorer, true, "%s%s"));
        assertEquals(65536, world.scriptPronoun(context, explorer, true, "x".repeat(65536)).length());
        assertThrows(PronounService.Limit.class,
                () -> world.scriptPronoun(context, explorer, true, "x".repeat(65537)));
    }

    @Test(timeout = 60000)
    public void luaPropertyTransfersPreserveValuesAndEnforceAtomicRules() throws Exception {
        String library = System.getProperty("tinymire.lua.testLibrary");
        assumeTrue("Set tinymire.lua.testLibrary for Lua integration tests", library != null && !library.isBlank());
        loadFixture();
        UUID wizard = world.findPersona("Wizard").orElseThrow();
        UUID explorer = actor();
        ExecutionContext initial = publishJavaScript("LuaTransfers", explorer, wizard, "");
        UUID script = initial.frame().revision().script();
        world.changeProperty(wizard, PropertyCommand.parse("#" + explorer + "=/from/@hidden:secret", false));
        world.changeProperty(wizard, PropertyCommand.parse("#" + explorer + "=/protected/~locked:secret", false));
        world.changeProperty(wizard, PropertyCommand.parse("me=/public-source:public", false));
        try (PreparedStatement insert = admin.prepareStatement("""
                INSERT INTO object_properties (object_id, prop_path, prop_type, prop_json)
                VALUES (?, '/precise-json', 'DICTIONARY', '{"n":0.123456789012345678901234567890}'::jsonb)
                """)) {
            insert.setObject(1, explorer);
            insert.executeUpdate();
        }
        String source = """
                local h=world:object('%s')
                local dest=world:object('%s')
                local other=world:object('%s')
                h:prop_write('/literal*', 12)
                h:prop_write('/literal*/child', 'child')
                h:prop_write('/single/child', 'keep')
                assert(h:prop_copy('/literal*', '/single') == 1)
                assert(h:prop_read('/single') == 12 and h:prop_read('/single/child') == 'keep')
                assert(not pcall(h.prop_copy, h, '/literal*', '/SINGLE'))
                assert(not pcall(h.prop_move, h, '/literal*', '/LITERAL*'))
                assert(not pcall(h.prop_copy, h, '/missing', '/missing-copy'))
                assert(not pcall(h.prop_copy, h, '/literal*', '/invalid', nil, {pattern='true'}))
                assert(not pcall(h.prop_copy, h, '/literal*', '/invalid', nil, {unknown=true}))
                assert(h:prop_move('/literal*', '/moved', dest) == 1)
                assert(not h:prop_exists('/literal*') and h:prop_read('/literal*/child') == 'child')
                assert(dest:prop_read('/moved') == 12)
                h:prop_write('/from/ONE', 123)
                h:prop_write('/FROM/two/leaf', {false, world.null, dest})
                h:prop_write('/from', 'parent')
                assert(h:prop_copy('/from/**', '/copied', dest, {pattern=true}) == 2)
                assert(dest:prop_read('/copied/ONE') == 123)
                local a=dest:prop_read('/copied/two/leaf')
                assert(a[1] == false and a[2] == world.null and a[3].id == dest.id)
                assert(not pcall(dest.prop_exists, dest, '/copied/@hidden'))
                assert(h:prop_read('/from') == 'parent')
                assert(h:prop_copy('/from/*', '/immediate', dest, {pattern=true}) == 1)
                assert(not dest:prop_exists('/immediate/two'))
                assert(h:prop_copy('/from/ONE', '/exact-pattern', dest, {pattern=true}) == 1)
                assert(dest:prop_read('/exact-pattern/ONE') == 123)
                h:prop_write('/wild/group1/value', 'first')
                h:prop_write('/wild/group2/value', 'second')
                assert(h:prop_copy('/wild/group*/value', '/mapped', dest, {pattern=true}) == 2)
                assert(dest:prop_read('/mapped/group1/value') == 'first')
                h:prop_write('/escaped/*/leaf', 'escaped')
                assert(h:prop_copy([[/escaped/\\*/**]], '/escaped-copy', dest, {pattern=true}) == 1)
                assert(dest:prop_read('/escaped-copy/leaf') == 'escaped')
                assert(h:prop_copy('/no-match/**', '/empty', dest, {pattern=true}) == 0)
                assert(h:prop_copy('/from/', '/trailing', dest, {pattern=true}) == 1)
                h:prop_write('/rooted/child', 'root value')
                assert(h:prop_copy('/rooted/*', '/', dest, {pattern=true}) == 1)
                assert(dest:prop_read('/child') == 'root value')
                h:prop_write('/local/a', 'local')
                assert(h:prop_move('/local/**', '/local-new', nil, {pattern=true}) == 1)
                assert(not h:prop_exists('/local/a') and h:prop_read('/local-new/a') == 'local')
                h:prop_write('/protected/open', 'visible')
                assert(not pcall(h.prop_move, h, '/protected/**', '/denied', dest, {pattern=true}))
                assert(h:prop_read('/protected/open') == 'visible' and not dest:prop_exists('/denied/open'))
                h:prop_write('/conflict/a', 'a')
                h:prop_write('/conflict/b', 'b')
                dest:prop_write('/occupied/b', 'existing')
                assert(not pcall(h.prop_move, h, '/conflict/**', '/occupied', dest, {pattern=true}))
                assert(h:prop_read('/conflict/a') == 'a' and not dest:prop_exists('/occupied/a'))
                assert(not pcall(h.prop_move, h, '/conflict/**', '/conflict', nil, {pattern=true}))
                assert(not pcall(h.prop_copy, h, '/conflict/a', '/target', other))
                assert(other:prop_copy('/public-source', '/foreign-copy', dest) == 1)
                assert(not pcall(other.prop_move, other, '/public-source', '/foreign-move', dest))
                assert(not pcall(other.prop_copy, other, '/.private', '/foreign-private', dest))
                assert(dest:prop_read('/foreign-copy') == 'public')
                assert(h:prop_move('/conflict/**', '/relocated', dest, {pattern=true}) == 2)
                assert(not h:prop_exists('/conflict/a') and dest:prop_read('/relocated/b') == 'b')
                assert(h:prop_copy('/precise-json', '/precise-copy', dest) == 1)
                h:prop_write('/reference', other)
                assert(h:prop_copy('/reference', '/reference-copy', dest) == 1)
                assert(dest:prop_read('/reference-copy').id == other.id)
                assert(not pcall(function() h:prop_copy('/from/ONE', '/committed', dest); error('later') end))
                assert(dest:prop_read('/committed') == 123)
                print('ok')
                """.formatted(explorer, script, wizard);
        world.saveScript(explorer, script, World.ScriptLanguage.LUA, source);
        world.scriptCommand(explorer, "publish", "#" + script, "");
        ServerConfig.ScriptConfig config = new ServerConfig.ScriptConfig(2, 30, Path.of(library));
        DatabaseWorld enabled = new DatabaseWorld(database, new DatabaseAuthorization(),
                ServerConfig.AuthenticationConfig.defaults(), config);
        ExecutionContext context = enabled.startScript(wizard, script, null);
        LuaRuntime runtime = new LuaRuntime(enabled, new ScriptExecutionCoordinator(config), Path.of(library));
        assertEquals("ok\n", runtime.execute(context).standard());
        try (PreparedStatement query = admin.prepareStatement("""
                SELECT prop_json = '{"n":0.123456789012345678901234567890}'::jsonb
                FROM object_properties WHERE object_id=? AND prop_path='/precise-copy'
                """)) {
            query.setObject(1, script);
            try (ResultSet rows = query.executeQuery()) {
                assertTrue(rows.next());
                assertTrue(rows.getBoolean(1));
            }
        }
    }

    @Test(timeout = 60000)
    public void propertyTransferLimitsAndDanglingReferencesRollBack() throws Exception {
        loadFixture();
        UUID wizard = world.findPersona("Wizard").orElseThrow();
        UUID explorer = actor();
        ExecutionContext context = publishJavaScript("TransferLimits", explorer, wizard, "");
        world.build(wizard, "@create", "Temporary Reference");
        UUID temporary = objectId("Temporary Reference");
        world.changeProperty(wizard, PropertyCommand.parse("#" + temporary + "=/item:root", false));
        assertEquals(1, world.transferScriptProperties(context, temporary, explorer, "/", "/from-root", true, false));
        assertEquals("root", world.readScriptProperty(context, explorer, "/from-root/item").orElseThrow().value());
        try (PreparedStatement insert = admin.prepareStatement("""
                INSERT INTO object_properties (object_id, prop_path, prop_type, prop_reference_id)
                VALUES (?, '/dangling/ref', 'REFERENCE', ?)
                """)) {
            insert.setObject(1, explorer);
            insert.setObject(2, temporary);
            insert.executeUpdate();
        }
        execute(admin, "DELETE FROM objects WHERE id='" + temporary + "'");
        world.changeProperty(explorer, PropertyCommand.parse("me=/dangling/good:value", false));
        assertThrows(SQLException.class, () -> world.transferScriptProperties(context, explorer, explorer,
                "/dangling/**", "/failed", true, true));
        assertTrue(world.readScriptProperty(context, explorer, "/failed/good").isEmpty());
        assertTrue(world.readScriptProperty(context, explorer, "/dangling/good").isPresent());
        assertTrue(world.readScriptProperty(context, explorer, "/dangling/ref").isPresent());
        try (PreparedStatement insert = admin.prepareStatement("""
                INSERT INTO object_properties (object_id, prop_path, prop_type, prop_text)
                VALUES (?, '/sized', 'STRING', repeat('x', 8388608)),
                       (?, '/oversized', 'STRING', repeat('x', 8388609))
                """)) {
            insert.setObject(1, explorer);
            insert.setObject(2, explorer);
            insert.executeUpdate();
        }
        assertEquals(1, world.transferScriptProperties(context, explorer, explorer,
                "/sized", "/sized-copy", false, false));
        assertThrows(PropertyTree.LimitException.class, () -> world.transferScriptProperties(context,
                explorer, explorer, "/oversized", "/oversized-copy", false, true));
        assertTrue(world.inspectScriptProperty(context, explorer, "/oversized").isPresent());
        assertTrue(world.inspectScriptProperty(context, explorer, "/oversized-copy").isEmpty());
        try (PreparedStatement insert = admin.prepareStatement("""
                INSERT INTO object_properties (object_id, prop_path, prop_type, prop_text)
                SELECT object_id, '/batch/large', prop_type, prop_text FROM object_properties
                WHERE object_id=? AND prop_path='/sized'
                """)) {
            insert.setObject(1, explorer);
            insert.executeUpdate();
        }
        world.changeProperty(explorer, PropertyCommand.parse("me=/batch/small:a", false));
        assertThrows(PropertyTree.LimitException.class, () -> world.transferScriptProperties(context,
                explorer, explorer, "/batch/**", "/batch-copy", true, true));
        assertTrue(world.inspectScriptProperty(context, explorer, "/batch/large").isPresent());
        assertTrue(world.inspectScriptProperty(context, explorer, "/batch/small").isPresent());
        assertTrue(world.inspectScriptProperty(context, explorer, "/batch-copy/small").isEmpty());
    }

    @Test(timeout = 60000)
    public void propertyTransfersSerializeConcurrentConflicts() throws Exception {
        loadFixture();
        UUID wizard = world.findPersona("Wizard").orElseThrow();
        UUID explorer = actor();
        ExecutionContext context = publishJavaScript("TransferConcurrent", explorer, wizard, "");
        world.changeProperty(explorer, PropertyCommand.parse("me=/race:value", false));
        CountDownLatch start = new CountDownLatch(1);
        try (var workers = Executors.newFixedThreadPool(2)) {
            List<Future<Boolean>> futures = new java.util.ArrayList<>();
            for (int i = 0; i < 2; i++) {
                futures.add(workers.submit(() -> {
                    start.await();
                    try {
                        world.transferScriptProperties(context, explorer, explorer, "/race", "/race-copy", false, false);
                        return true;
                    } catch (PropertyTransfers.Conflict expected) {
                        return false;
                    }
                }));
            }
            start.countDown();
            int successes = 0;
            for (Future<Boolean> future : futures) if (future.get(30, TimeUnit.SECONDS)) successes++;
            assertEquals(1, successes);
        }
    }

    @Test(timeout = 60000)
    public void luaPropertyDirectoriesFilterAndMatchVisiblePaths() throws Exception {
        String library = System.getProperty("tinymire.lua.testLibrary");
        assumeTrue("Set tinymire.lua.testLibrary for Lua integration tests", library != null && !library.isBlank());
        loadFixture();
        UUID wizard = world.findPersona("Wizard").orElseThrow();
        UUID explorer = actor();
        for (String path : List.of("/Public", "/Public/Alpha", "/Public/folder/leaf",
                "/Public/folder/_private", "/Public/_hidden/leaf", "/hiddenOnly/_secret",
                "/literal[?]/Name", "/Public/star*", "/Case", "/case/kid", "/weird/line\nname")) {
            world.changeProperty(wizard, PropertyCommand.parse("me=" + path + ":value", false));
        }
        ExecutionContext initial = publishJavaScript("LuaDirectories", explorer, wizard, "");
        UUID script = initial.frame().revision().script();
        String source = """
                local h=world:object('%s')
                local function same(t, expected)
                  assert(#t == #expected, table.concat(t, ','))
                  for i=1,#t do assert(t[i] == expected[i], t[i]) end
                end
                assert(h:prop_is_dir('/') and h:prop_is_dir('/PUBLIC'))
                assert(h:prop_is_dir('/public/folder') and not h:prop_is_dir('/public/alpha'))
                assert(not h:prop_is_dir('/missing') and not h:prop_is_dir('/hiddenOnly'))
                assert(not pcall(h.prop_is_dir,h,'/hiddenOnly/_secret'))
                assert(not pcall(h.prop_is_dir,h,'/bad:name'))
                same(h:prop_list_dir('/PUBLIC/'), {'/Public/Alpha','/Public/folder','/Public/star*'})
                same(h:prop_list_dir('/public','a*'), {'/Public/Alpha'})
                same(h:prop_list_dir('/public','{alpha|folder}'), {'/Public/Alpha','/Public/folder'})
                same(h:prop_list_dir('/public','star\\\\*'), {'/Public/star*'})
                same(h:prop_list_dir('/literal[?]'), {'/literal[?]/Name'})
                same(h:prop_list_dir('/weird'), {'/weird/line\\nname'})
                assert(h:prop_list_dir('/case')[1] == h:prop_find('/case/*')[1])
                same(h:prop_list_dir('/missing'), {})
                same(h:prop_find('/public/**'), {'/Public/Alpha','/Public/folder','/Public/folder/leaf','/Public/star*'})
                same(h:prop_find('/public/*'), {'/Public/Alpha','/Public/folder','/Public/star*'})
                same(h:prop_find('/public/'), {'/Public/Alpha','/Public/folder','/Public/star*'})
                same(h:prop_find('/public/folder'), {'/Public/folder'})
                same(h:prop_find('/hiddenOnly/**'), {})
                assert(not pcall(h.prop_list_dir,h,'/public/_hidden'))
                assert(not pcall(h.prop_list_dir,h,'/missing','['))
                assert(not pcall(h.prop_list_dir,h,'/public','a/b'))
                assert(not pcall(h.prop_find,h,'/public/[abc'))
                assert(#h:prop_find(string.rep('a',128)) == 0)
                assert(not pcall(h.prop_find,h,string.rep('a',129)))
                local max_pattern=string.rep('aaaa/',102)..'aa'
                assert(#max_pattern == 512 and #h:prop_find(max_pattern) == 0)
                assert(not pcall(h.prop_find,h,max_pattern..'a'))
                local max_depth=string.rep('x/',127)..'x'
                assert(#h:prop_find(max_depth) == 0)
                assert(not pcall(h.prop_find,h,max_depth..'/x'))
                local own=world:object('%s')
                own:prop_write('/empty-list', h:prop_list_dir('/missing'))
                assert(own:prop_type('/empty-list') == 'ARRAY')
                assert(not pcall(world:object('%s').prop_list_dir, world:object('%s'), '/'))
                print('ok')
                """.formatted(wizard, explorer, objectId("root"), objectId("root"));
        world.saveScript(explorer, script, World.ScriptLanguage.LUA, source);
        world.scriptCommand(explorer, "publish", "#" + script, "");
        ServerConfig.ScriptConfig config = new ServerConfig.ScriptConfig(2, 30, Path.of(library));
        DatabaseWorld enabled = new DatabaseWorld(database, new DatabaseAuthorization(),
                ServerConfig.AuthenticationConfig.defaults(), config);
        LuaRuntime runtime = new LuaRuntime(enabled, new ScriptExecutionCoordinator(config), Path.of(library));
        ExecutionContext context = enabled.startScript(wizard, script, null);
        assertEquals("ok\n", runtime.execute(context).standard());
        execute(admin, "UPDATE personas SET is_active=false WHERE object_id='" + explorer + "'");
        LuaRuntime.Failure denied = assertThrows(LuaRuntime.Failure.class, () -> runtime.execute(context));
        assertTrue(denied.getMessage().contains("Execution principal is unavailable."));
    }

    @Test
    public void scriptDirectoryResultLimitsCountOnlyReadableValues() throws Exception {
        loadFixture();
        UUID wizard = world.findPersona("Wizard").orElseThrow();
        UUID explorer = actor();
        ExecutionContext context = publishJavaScript("DirectoryLimit", explorer, wizard, "");
        execute(admin, """
                INSERT INTO object_properties(object_id, prop_path, prop_type, prop_text)
                SELECT '%s', '/bulk/' || lpad(n::text, 4, '0'), 'STRING', ''
                FROM generate_series(1, 4096) n
                """.formatted(explorer));
        WorldAuthorization filtering = new WorldAuthorization() {
            @Override
            public boolean allows(UUID actor, UUID target, String action) { return true; }
            @Override
            public WorldAuthorization forScript(boolean wizardAuthority) { return this; }
            @Override
            public boolean allowsProperty(UUID actor, UUID target, String path, String action) {
                return (path.equals("/bulk") || path.startsWith("/bulk/")) && !path.contains("/_");
            }
        };
        DatabaseWorld limited = new DatabaseWorld(database, filtering);
        var operation = PropertyDirectories.Operation.LIST_DIR;
        assertEquals(4096, limited.queryScriptPropertyDirectory(context, explorer, operation, "/bulk", "*").paths().size());
        execute(admin, """
                INSERT INTO object_properties(object_id, prop_path, prop_type, prop_text)
                VALUES ('%s', '/bulk/_hidden', 'STRING', '')
                """.formatted(explorer));
        assertEquals(4096, limited.queryScriptPropertyDirectory(context, explorer, operation, "/bulk", "*").paths().size());
        execute(admin, """
                INSERT INTO object_properties(object_id, prop_path, prop_type, prop_text)
                VALUES ('%s', '/bulk/4097', 'STRING', '')
                """.formatted(explorer));
        assertThrows(PropertyTree.LimitException.class,
                () -> limited.queryScriptPropertyDirectory(context, explorer, operation, "/bulk", "*"));

        execute(admin, """
                INSERT INTO object_properties(object_id, prop_path, prop_type, prop_text)
                SELECT '%s', '/long/' || lpad(n::text, 4, '0') || repeat('x', 2038), 'STRING', ''
                FROM generate_series(1, 128) n
                """.formatted(explorer));
        WorldAuthorization longOnly = new WorldAuthorization() {
            @Override
            public boolean allows(UUID actor, UUID target, String action) { return true; }
            @Override
            public WorldAuthorization forScript(boolean wizardAuthority) { return this; }
            @Override
            public boolean allowsProperty(UUID actor, UUID target, String path, String action) {
                return path.startsWith("/long/");
            }
        };
        DatabaseWorld longLimited = new DatabaseWorld(database, longOnly);
        DatabaseWorld unscoped = new DatabaseWorld(database, (subject, target, action) -> true);
        assertThrows(IllegalStateException.class,
                () -> unscoped.queryScriptPropertyDirectory(context, explorer, PropertyDirectories.Operation.FIND,
                        "/absent", ""));
        var find = PropertyDirectories.Operation.FIND;
        assertTrue(longLimited.queryScriptPropertyDirectory(context, explorer, find, "/absent", "").paths().isEmpty());
        execute(admin, """
                INSERT INTO object_properties(object_id, prop_path, prop_type, prop_text)
                VALUES ('%s', '/long/0129' || repeat('x', 2038), 'STRING', '')
                """.formatted(explorer));
        assertThrows(PropertyTree.LimitException.class,
                () -> longLimited.queryScriptPropertyDirectory(context, explorer, find, "/absent", ""));
    }

    @Test(timeout = 30000)
    public void luaProplistMigratesSparsePropertiesOnRealObjects() throws Exception {
        String nativeLibrary = System.getProperty("tinymire.lua.testLibrary");
        assumeTrue("Set tinymire.lua.testLibrary for Lua integration tests",
                nativeLibrary != null && !nativeLibrary.isBlank());
        loadFixture();
        UUID wizard = world.findPersona("Wizard").orElseThrow();
        UUID explorer = actor();
        UUID library = publishJavaScript("ProplistLibrary", explorer, wizard, "").frame().revision().script();
        world.saveScript(explorer, library, World.ScriptLanguage.LUA, Files.readString(Path.of("lua/lib-proplist.lua")));
        world.scriptCommand(explorer, "publish", "#" + library, "");
        UUID script = publishJavaScript("UseProplist", explorer, wizard, "").frame().revision().script();
        world.saveScript(explorer, script, World.ScriptLanguage.LUA, """
                local proplist = require('%s')
                local obj = world:object('%s')
                obj:prop_write('/example/#', 3)
                obj:prop_write('/example/3', 'third')
                local lines, info = proplist.read(obj, '/example')
                assert(lines and info.elem_prefix == 'example/')
                assert(#lines == 3 and lines[1] == '' and lines[2] == '' and lines[3] == 'third')
                local ok, err = proplist.write(obj, '/example', lines)
                assert(ok, err)
                assert(obj:prop_type('/example') == 'ARRAY')
                assert(not obj:prop_exists('/example/#') and not obj:prop_exists('/example/3'))
                lines = obj:prop_read('/example')
                assert(#lines == 3 and lines[1] == '' and lines[3] == 'third')
                obj:prop_write('/references/1', obj)
                lines = proplist.read(obj, '/references')
                assert(lines[1] == '#' .. obj.id)
                print('migrated')
                """.formatted(library, explorer));
        world.scriptCommand(explorer, "publish", "#" + script, "");
        ExecutionContext context = world.startScript(wizard, script, null);
        ServerConfig.ScriptConfig config = new ServerConfig.ScriptConfig(2, 30, Path.of(nativeLibrary));
        DatabaseWorld enabled = new DatabaseWorld(database, new DatabaseAuthorization(),
                ServerConfig.AuthenticationConfig.defaults(), config);
        LuaRuntime runtime = new LuaRuntime(enabled, new ScriptExecutionCoordinator(config), Path.of(nativeLibrary));
        assertEquals("migrated\n", runtime.execute(context).standard());
    }

    @Test(timeout = 30000)
    public void luaRequireLoadsPublishedSameOwnerLibraryAndCmdparse() throws Exception {
        String nativeLibrary = System.getProperty("tinymire.lua.testLibrary");
        assumeTrue("Set tinymire.lua.testLibrary for Lua integration tests",
                nativeLibrary != null && !nativeLibrary.isBlank());
        loadFixture();
        UUID wizard = world.findPersona("Wizard").orElseThrow();
        UUID explorer = actor();
        UUID library = publishJavaScript("ParserLibrary", explorer, wizard, "").frame().revision().script();
        world.saveScript(explorer, library, World.ScriptLanguage.LUA, Files.readString(Path.of("lua/lib-cmdparse.lua")));
        world.scriptCommand(explorer, "publish", "#" + library, "");
        UUID script = publishJavaScript("UseParser", explorer, wizard, "").frame().revision().script();
        world.saveScript(explorer, script, World.ScriptLanguage.LUA, """
                local parser=require('%s')
                local result,err=parser.parse('#verbose hello', {options={verbose={type='flag'}}})
                assert(result,err)
                assert(result.options.verbose and result.args[1]=='hello')
                print('parsed')
                """.formatted(library));
        world.scriptCommand(explorer, "publish", "#" + script, "");
        ExecutionContext context = world.startScript(wizard, script, null);
        ServerConfig.ScriptConfig config = new ServerConfig.ScriptConfig(2, 10, Path.of(nativeLibrary));
        DatabaseWorld enabled = new DatabaseWorld(database, new DatabaseAuthorization(),
                ServerConfig.AuthenticationConfig.defaults(), config);
        LuaRuntime runtime = new LuaRuntime(enabled, new ScriptExecutionCoordinator(config), Path.of(nativeLibrary));
        assertEquals("parsed\n", runtime.execute(context).standard());
        world.build(wizard, "@open", "use-parser=#" + script);
        assertEquals(new World.MoveOutcome(World.MoveResult.SCRIPT, "parsed\n", ""),
                enabled.move(wizard, "use-parser"));
        world.scriptCommand(wizard, "create", "UnpublishedLibrary", "LUA");
        UUID unpublished = objectId("UnpublishedLibrary");
        execute(admin, "UPDATE objects SET owner_id='" + explorer + "' WHERE id='" + unpublished + "'");
        world.saveScript(explorer, unpublished, World.ScriptLanguage.LUA, "return 1");
        assertTrue(enabled.readLuaLibrary(context, unpublished).isEmpty());

        execute(admin, "UPDATE scripts SET is_enabled=false WHERE object_id='" + library + "'");
        LuaRuntime.Failure disabled = assertThrows(LuaRuntime.Failure.class, () -> runtime.execute(context));
        assertTrue(disabled.getMessage().contains("Lua library unavailable."));
        execute(admin, "UPDATE scripts SET is_enabled=true WHERE object_id='" + library + "'");
        world.saveScript(explorer, library, World.ScriptLanguage.JS, "not Lua");
        world.scriptCommand(explorer, "publish", "#" + library, "");
        assertTrue(assertThrows(LuaRuntime.Failure.class, () -> runtime.execute(context))
                .getMessage().contains("Lua library unavailable."));
    }

    @Test(timeout = 30000)
    public void luaRequireEnforcesApprovalAndTopLevelOwnerForNestedLibraries() throws Exception {
        String nativeLibrary = System.getProperty("tinymire.lua.testLibrary");
        assumeTrue("Set tinymire.lua.testLibrary for Lua integration tests",
                nativeLibrary != null && !nativeLibrary.isBlank());
        loadFixture();
        UUID wizard = world.findPersona("Wizard").orElseThrow();
        UUID explorer = actor();
        UUID inner = publishJavaScript("InnerLibrary", wizard, wizard, "").frame().revision().script();
        UUID outer = publishJavaScript("OuterLibrary", wizard, wizard, "").frame().revision().script();
        UUID script = publishJavaScript("LibraryCaller", explorer, wizard, "").frame().revision().script();
        world.changeProperty(explorer, PropertyCommand.parse("me=/_library_secret:first", false));
        world.changeProperty(wizard, PropertyCommand.parse("me=/_library_secret:wizard", false));
        world.saveScript(wizard, inner, World.ScriptLanguage.LUA, """
                local ok=pcall(function() return world:object('%s'):prop_read('/_library_secret') end)
                assert(not ok)
                return world:object('%s'):prop_read('/_library_secret')
                """.formatted(wizard, explorer));
        world.scriptCommand(wizard, "publish", "#" + inner, "");
        world.saveScript(wizard, outer, World.ScriptLanguage.LUA, "return require('" + inner + "')");
        world.scriptCommand(wizard, "publish", "#" + outer, "");
        world.saveScript(explorer, script, World.ScriptLanguage.LUA, "print(require('" + outer + "'))");
        world.scriptCommand(explorer, "publish", "#" + script, "");
        ExecutionContext context = world.startScript(wizard, script, null);
        ServerConfig.ScriptConfig config = new ServerConfig.ScriptConfig(2, 10, Path.of(nativeLibrary));
        DatabaseWorld enabled = new DatabaseWorld(database, new DatabaseAuthorization(),
                ServerConfig.AuthenticationConfig.defaults(), config);
        LuaRuntime runtime = new LuaRuntime(enabled, new ScriptExecutionCoordinator(config), Path.of(nativeLibrary));
        assertTrue(assertThrows(LuaRuntime.Failure.class, () -> runtime.execute(context))
                .getMessage().contains("Lua library unavailable."));

        String outerRef = "#" + outer;
        assertThrowsScriptError(() -> world.capabilityCommand(explorer, "objectgrant", outerRef,
                "script.approved_library *"), "Permission denied");
        world.capabilityCommand(wizard, "grant", "Explorer", "script.approve_library object:" + outerRef);
        assertThrowsScriptError(() -> world.capabilityCommand(wizard, "grant", "Explorer",
                "script.approved_library object:" + outerRef), "Use an object policy");
        assertThrowsScriptError(() -> world.capabilityCommand(wizard, "objectgrant", outerRef,
                "script.approve_library *"), "Use a principal grant");
        assertThrowsScriptError(() -> world.capabilityCommand(explorer, "objectgrant", outerRef,
                "script.approved_library Explorer"), "public principal");
        world.capabilityCommand(explorer, "objectgrant", outerRef, "script.approved_library *");
        assertTrue(assertThrows(LuaRuntime.Failure.class, () -> runtime.execute(context))
                .getMessage().contains("Lua library unavailable."));
        assertThrowsScriptError(() -> world.capabilityCommand(explorer, "objectgrant", "#" + inner,
                "script.approved_library *"), "Permission denied");
        world.capabilityCommand(wizard, "revoke", "Explorer", "script.approve_library object:" + outerRef);
        world.capabilityCommand(wizard, "grant", "Explorer", "script.approve_library global");
        world.capabilityCommand(explorer, "objectgrant", "#" + inner, "script.approved_library *");
        assertEquals("first\n", runtime.execute(context).standard());
        DatabaseWorld deniedApproval = new DatabaseWorld(database, (subject, target, action) -> true);
        assertTrue(deniedApproval.readLuaLibrary(context, inner).isEmpty());
        assertTrue(deniedApproval.readLuaLibrary(context, script).isPresent());
        world.saveScript(wizard, inner, World.ScriptLanguage.LUA, "return 'second'");
        world.scriptCommand(wizard, "publish", "#" + inner, "");
        assertEquals("second\n", runtime.execute(context).standard());
        world.capabilityCommand(wizard, "revoke", "Explorer", "script.approve_library global");
        execute(admin, """
                INSERT INTO objects (dbref, object_type, name, owner_id, location_id)
                  SELECT 80, 'PERSONA', 'Visitor', owner_id, location_id FROM objects WHERE name='Explorer';
                INSERT INTO personas (object_id, home_id) SELECT id, location_id FROM objects WHERE dbref=80;
                UPDATE objects SET owner_id=(SELECT id FROM objects WHERE dbref=80) WHERE id='%s';
                """.formatted(inner));
        assertTrue(assertThrows(LuaRuntime.Failure.class, () -> runtime.execute(context))
                .getMessage().contains("Lua library unavailable."));
        world.capabilityCommand(wizard, "objectgrant", "#" + inner, "script.approved_library *");
        assertEquals("second\n", runtime.execute(context).standard());
        world.capabilityCommand(wizard, "objectrevoke", "#" + inner, "script.approved_library *");
        assertTrue(assertThrows(LuaRuntime.Failure.class, () -> runtime.execute(context))
                .getMessage().contains("Lua library unavailable."));
    }

    @Test
    public void luaLibrarySameOwnerIncludesGroupsAndRequiresPublication() throws Exception {
        String libraryPath = System.getProperty("tinymire.lua.testLibrary");
        assumeTrue("Set tinymire.lua.testLibrary for Lua publication", libraryPath != null && !libraryPath.isBlank());
        loadFixture();
        UUID wizard = world.findPersona("Wizard").orElseThrow();
        UUID explorer = actor();
        UUID script = publishJavaScript("GroupCaller", explorer, wizard, "").frame().revision().script();
        UUID library = publishJavaScript("GroupLibrary", explorer, wizard, "").frame().revision().script();
        execute(admin, """
                INSERT INTO objects (dbref, object_type, name, owner_id)
                  VALUES (80, 'GROUP', 'Library team', '%s');
                INSERT INTO groups (object_id) SELECT id FROM objects WHERE dbref=80;
                UPDATE objects SET owner_id=(SELECT id FROM objects WHERE dbref=80)
                  WHERE id IN ('%s', '%s');
                """.formatted(explorer, script, library));
        world.saveScript(explorer, library, World.ScriptLanguage.LUA, "return 'group'");
        ExecutionContext context = world.startScript(wizard, script, null);
        assertTrue(world.readLuaLibrary(context, library).isEmpty());
        world.scriptCommand(explorer, "publish", "#" + library, "");
        assertEquals(Optional.of("return 'group'"), world.readLuaLibrary(context, library));
        execute(admin, "UPDATE objects SET owner_id='" + explorer + "' WHERE id='" + library + "'");
        assertThrows(ScriptPermissionException.class, () -> world.readLuaLibrary(context, library));
        assertTrue(world.readLuaLibrary(world.startScript(wizard, script, null), library).isEmpty());
    }

    @Test
    public void luaLibraryCapabilitiesMigrationIsRequiredAndRepeatable() throws Exception {
        String nativeLibrary = System.getProperty("tinymire.lua.testLibrary");
        assumeTrue("Set tinymire.lua.testLibrary for Lua integration tests",
                nativeLibrary != null && !nativeLibrary.isBlank());
        execute(admin, """
                DELETE FROM capability_allowed_scopes
                  WHERE capability IN ('script.approve_library', 'script.approved_library');
                DELETE FROM capability_definitions
                  WHERE name IN ('script.approve_library', 'script.approved_library');
                """);
        DatabaseWorld enabled = new DatabaseWorld(database, new DatabaseAuthorization(),
                ServerConfig.AuthenticationConfig.defaults(),
                new ServerConfig.ScriptConfig(1, 10, Path.of(nativeLibrary)));
        assertTrue(assertThrows(SQLException.class, enabled::verify).getMessage()
                .contains("Missing Lua library capabilities"));
        execute(admin, resource("/db/legacy/lua-library-capabilities-migration.sql"));
        execute(admin, resource("/db/legacy/lua-library-capabilities-migration.sql"));
        enabled.verify();
    }

    @Test
    public void luaExitContextCapturesInvocationWithoutChangingAuthority() throws Exception {
        String library = System.getProperty("tinymire.lua.testLibrary");
        assumeTrue("Set tinymire.lua.testLibrary for Lua integration tests", library != null && !library.isBlank());
        loadFixture();
        UUID wizard = world.findPersona("Wizard").orElseThrow();
        UUID explorer = actor();
        UUID script = publishJavaScript("ContextScript", explorer, wizard, "").frame().revision().script();
        world.scriptCommand(explorer, "language", "#" + script, "lua");
        world.saveScript(explorer, script, World.ScriptLanguage.LUA, """
                assert(context.origin.kind == 'command')
                assert(context.invocation.kind == 'exit')
                assert(context.initiator.id == '%s')
                assert(context.location.id == '%s')
                assert(context.script.id == '%s')
                assert(context.script.owner.id == '%s')
                assert(context.authority.principal.id == '%s')
                assert(context.invocation.trigger.id == '%s')
                assert(context.invocation.trigger.object:prop_read('/missing') == nil)
                assert(context:status('invocation.caller.id') == 'notApplicable')
                if context.command.truncated or context.command.rejected then
                    assert(context.command.arguments == nil)
                    assert(context:status('command.arguments') == 'unavailable')
                else
                    assert(context:status('command.arguments') == 'available')
                end
                print(context.command.line, context.command.name, context.command.arguments,
                      context.command.truncated, context.command.rejected)
                """.formatted(wizard, objectId("Start/Limbo"), script, explorer, explorer, "TRIGGER"));
        world.scriptCommand(explorer, "publish", "#" + script, "");
        world.build(wizard, "@open", "ctx;context=" + reference("ContextScript"));
        UUID trigger = objectId("ctx;context");
        String source = world.openScript(explorer, "#" + script).source().replace("TRIGGER", trigger.toString());
        world.saveScript(explorer, script, World.ScriptLanguage.LUA, source);
        world.scriptCommand(explorer, "publish", "#" + script, "");
        DatabaseWorld enabled = new DatabaseWorld(database, new DatabaseAuthorization(),
                ServerConfig.AuthenticationConfig.defaults(), new ServerConfig.ScriptConfig(2, 10, Path.of(library)));
        assertEquals(new World.MoveOutcome(World.MoveResult.SCRIPT, "  CoNtExT extra\tCoNtExT\textra\tfalse\tfalse\n", ""),
                enabled.move(wizard, "CoNtExT extra", false, new World.CommandInput("  CoNtExT extra", false, false)));
        assertEquals(new World.MoveOutcome(World.MoveResult.SCRIPT, "nil\tctx\tnil\ttrue\tfalse\n", ""),
                enabled.move(wizard, "ctx", false, new World.CommandInput("ctx", true, false)));
        assertEquals(new World.MoveOutcome(World.MoveResult.SCRIPT, "nil\tctx\tnil\tfalse\ttrue\n", ""),
                enabled.move(wizard, "ctx", false, new World.CommandInput("ctx", false, true)));
    }

    @Test(timeout = 20000)
    public void luaAndJavaScriptShareCapacityUntilBlockedLuaCallbackFinishes() throws Exception {
        String library = System.getProperty("tinymire.lua.testLibrary");
        assumeTrue("Set tinymire.lua.testLibrary for Lua integration tests", library != null && !library.isBlank());
        loadFixture();
        UUID wizard = world.findPersona("Wizard").orElseThrow();
        ExecutionContext context = publishJavaScript("BlockedLua", wizard, wizard, "");
        UUID script = context.frame().revision().script();
        world.saveScript(wizard, script, World.ScriptLanguage.LUA,
                "world:object('" + wizard + "'):prop_read('/missing')");
        world.scriptCommand(wizard, "publish", "#" + script, "");
        ExecutionContext luaContext = world.startScript(wizard, script, null);
        ExecutionContext jsContext = publishJavaScript("OtherJS", wizard, wizard, "print('ready');");
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ServerConfig.ScriptConfig config = new ServerConfig.ScriptConfig(1, 2, Path.of(library));
        DatabaseWorld enabled = new DatabaseWorld(database, blockingPropertyAuthorization(entered, release),
                ServerConfig.AuthenticationConfig.defaults(), config);
        ScriptExecutionCoordinator coordinator = new ScriptExecutionCoordinator(config);
        LuaRuntime luaRuntime = new LuaRuntime(enabled, coordinator, Path.of(library));
        JavaScriptRuntime jsRuntime = new JavaScriptRuntime(enabled, coordinator);
        try (var workers = Executors.newSingleThreadExecutor()) {
            try {
                Future<?> first = workers.submit(() -> assertThrows(ScriptExecutionCoordinator.DeadlineException.class,
                        () -> luaRuntime.execute(luaContext)));
                assertTrue("Lua callback did not start", entered.await(5, TimeUnit.SECONDS));
                assertThrows(ScriptExecutionCoordinator.BusyException.class, () -> jsRuntime.execute(jsContext));
                assertTrue(assertThrows(IllegalArgumentException.class,
                        () -> luaRuntime.validatePublication("return 1")).getMessage().contains("capacity is busy"));
                first.get(5, TimeUnit.SECONDS);
                assertThrows(ScriptExecutionCoordinator.BusyException.class, () -> jsRuntime.execute(jsContext));
                release.countDown();
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                while (true) {
                    try {
                        assertEquals("ready\n", jsRuntime.execute(jsContext).standard());
                        break;
                    } catch (ScriptExecutionCoordinator.BusyException e) {
                        if (System.nanoTime() >= deadline) fail("Lua did not release shared capacity");
                        Thread.sleep(20);
                    }
                }
            } finally {
                release.countDown();
            }
        }
    }

    @Test(timeout = 15000)
    public void luaExitReportsLimitsAndDiscardsFailedOutput() throws Exception {
        String library = System.getProperty("tinymire.lua.testLibrary");
        assumeTrue("Set tinymire.lua.testLibrary for Lua integration tests", library != null && !library.isBlank());
        loadFixture();
        UUID wizard = world.findPersona("Wizard").orElseThrow();
        UUID script = publishJavaScript("LuaLimits", wizard, wizard, "").frame().revision().script();
        world.build(wizard, "@open", "lua-limits=" + reference("LuaLimits"));
        DatabaseWorld enabled = new DatabaseWorld(database, new DatabaseAuthorization(),
                ServerConfig.AuthenticationConfig.defaults(), new ServerConfig.ScriptConfig(2, 10, Path.of(library)));
        for (String source : List.of("while true do end", "print(string.rep('x', 16384))",
                "string.find(string.rep('a', 20000), '(.-)%$')")) {
            world.saveScript(wizard, script, World.ScriptLanguage.LUA, source);
            world.scriptCommand(wizard, "publish", "#" + script, "");
            assertEquals(World.MoveResult.SCRIPT_LIMIT, enabled.move(wizard, "lua-limits").result());
        }
        world.saveScript(wizard, script, World.ScriptLanguage.LUA, "print('partial'); error('failure')");
        world.scriptCommand(wizard, "publish", "#" + script, "");
        World.MoveOutcome failure = enabled.move(wizard, "lua-limits");
        assertEquals(World.MoveResult.SCRIPT_FAILED, failure.result());
        assertEquals("", failure.standard());
        assertTrue(failure.error(), failure.error().contains("failure"));
        assertTrue(failure.error(), failure.error().contains("stack traceback:"));
    }

    @Test
    public void luaConfigurationRequiresEnumMigration() throws Exception {
        String library = System.getProperty("tinymire.lua.testLibrary");
        assumeTrue("Set tinymire.lua.testLibrary for Lua integration tests", library != null && !library.isBlank());
        execute(admin, "ALTER TYPE script_language_enum RENAME TO original_script_language_enum");
        execute(admin, "CREATE TYPE script_language_enum AS ENUM ('JS', 'MUF', 'MPI')");
        DatabaseWorld enabled = new DatabaseWorld(database, new DatabaseAuthorization(),
                ServerConfig.AuthenticationConfig.defaults(), new ServerConfig.ScriptConfig(1, 10, Path.of(library)));
        SQLException failure = assertThrows(SQLException.class, enabled::verify);
        assertTrue(failure.getMessage().contains("Missing Lua language"));
        execute(admin, resource("/db/legacy/lua-language-migration.sql"));
        execute(admin, resource("/db/legacy/lua-language-migration.sql"));
        enabled.verify();
        try (Statement statement = admin.createStatement();
                ResultSet rows = statement.executeQuery("SELECT 'LUA'::script_language_enum::text")) {
            assertTrue(rows.next());
            assertEquals("LUA", rows.getString(1));
        }
    }

    @Test(timeout = 30000)
    public void luaCanBeEditedPublishedAndInvokedThroughTelnet() throws Exception {
        String library = System.getProperty("tinymire.lua.testLibrary");
        assumeTrue("Set tinymire.lua.testLibrary for Lua integration tests", library != null && !library.isBlank());
        loadFixture();
        DatabaseWorld enabled = new DatabaseWorld(database, new DatabaseAuthorization(),
                ServerConfig.AuthenticationConfig.defaults(), new ServerConfig.ScriptConfig(2, 10, Path.of(library)));
        MudServer server = new MudServer(new ServerConfig("127.0.0.1", 0, 1), enabled);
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
            command(client, "connect Wizard ignored");
            assertTrue(command(client, "@program #create demo").contains("Use @program #create <name>=<JS|LUA>"));
            assertTrue(command(client, "@program #create demo=lua").contains("Draft language: LUA."));
            send(client, "@program #edit demo\n");
            readUntil(client, "Editing demo. Use .h for help.\r\n");
            send(client, "print('hello\\27[31m')\n"
                    + "if context.command.name==nil then assert(context:status('command.name')=='unavailable') end\n"
                    + "print(context.command.line..'|'..tostring(context.command.name)..'|'..context.command.arguments)\n.end\n");
            readUntil(client, "Draft saved; editor closed.\r\n");
            String publication = command(client, "@program #publish demo");
            assertTrue(publication.contains("Published revision"));
            assertTrue(publication.contains("Language: LUA\r\n"));
            assertTrue(command(client, "@program #versions demo").contains("language=LUA"));
            UUID script = objectId("demo");
            enabled.saveScript(objectId("Wizard"), script, World.ScriptLanguage.LUA, "local x =\nif then\n");
            String syntaxError = command(client, "@program #publish demo");
            assertTrue(syntaxError, syntaxError.contains("Lua syntax error: script:2:"));
            assertFalse(syntaxError, syntaxError.contains("Published revision"));
            assertTrue(command(client, "@open run=demo").contains("Exit created"));
            assertTrue(command(client, "@open run fast=demo").contains("Exit created"));
            String viaGo = command(client, "go run");
            assertTrue(viaGo.contains("hello[31m\r\n"));
            assertTrue(viaGo.contains("go run|run|\r\n"));
            assertTrue(command(client, "run ").contains("run |run|\r\n"));
            assertTrue(command(client, "run  extra  ").contains("run  extra  |run| extra  \r\n"));
            assertTrue(command(client, "go run fast   words").contains("go run fast   words|run fast|  words\r\n"));
            assertTrue(command(client, "run fast words").contains("run fast words|run fast|words\r\n"));
            assertTrue(command(client, "@open say hello=demo").contains("Exit created"));
            assertFalse(command(client, "say hello there").contains("|say hello|"));
            grantCapability(objectId("say hello"), "exit.override_builtin");
            assertTrue(command(client, "say hello there").contains("say hello there|say hello|there\r\n"));
            assertTrue(command(client, "\"hello there").contains("\"hello there|nil|there\r\n"));
        } finally {
            server.close();
            serverThread.join(3000);
        }
        assertFalse(serverThread.isAlive());
        assertEquals(null, failure.get());
    }

    @Test(timeout = 20000)
    public void luaReadUsesInvokingConnectionAndAtQTerminatesTheScript() throws Exception {
        String library = System.getProperty("tinymire.lua.testLibrary");
        assumeTrue("Set tinymire.lua.testLibrary for Lua integration tests", library != null && !library.isBlank());
        loadFixture();
        UUID wizard = world.findPersona("Wizard").orElseThrow();
        UUID script = publishJavaScript("InteractiveLua", wizard, wizard, "").frame().revision().script();
        world.saveScript(wizard, script, World.ScriptLanguage.LUA, """
                print("prompt")
                local value = read()
                if value == "fail" then print("undelivered"); error("failure") end
                print("value:" .. value)
                if value == "finish" then return end
                print("again")
                pcall(read)
                print("must not run")
                """);
        world.scriptCommand(wizard, "publish", "#" + script, "");
        world.build(wizard, "@open", "interactive=" + reference("InteractiveLua"));
        DatabaseWorld enabled = new DatabaseWorld(database, new DatabaseAuthorization(),
                ServerConfig.AuthenticationConfig.defaults(), new ServerConfig.ScriptConfig(1, 1, Path.of(library)));
        MudServer server = new MudServer(new ServerConfig("127.0.0.1", 0, 2), enabled);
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
            command(first, "connect Wizard ignored");
            command(second, "connect Wizard ignored");
            send(first, "interactive\n");
            readUntil(first, "prompt\r\n");
            Thread.sleep(1300);
            assertTrue(command(second, "look").contains("Start/Limbo"));
            send(second, "interactive\n");
            readUntil(second, "The script execution limit is reached; try again later.\r\n");
            send(first, "x".repeat(4097) + "\n");
            readUntil(first, "Input rejected: line was truncated or contained unsupported characters.\r\n");
            send(first, "@q\u0001\n");
            readUntil(first, "Input rejected: line was truncated or contained unsupported characters.\r\n");
            send(first, " @q \n");
            assertTrue(readUntil(first, "again\r\n").contains("value: @q \r\n"));
            send(first, "@q\n");
            assertTrue(readUntil(first, "Script aborted.\r\n").contains("Script aborted."));
            assertTrue(command(first, "look").contains("Start/Limbo"));
            send(first, "interactive\n");
            readUntil(first, "prompt\r\n");
            send(first, "finish\n");
            readUntil(first, "value:finish\r\n");
            assertTrue(command(first, "look").contains("Start/Limbo"));
            send(first, "interactive\n");
            readUntil(first, "prompt\r\n");
            String error = command(first, "fail");
            assertFalse(error.contains("undelivered"));
            assertTrue(error, error.contains("Script failed; see server log."));
            assertTrue(error, error.contains("script:3: failure"));
            assertTrue(error, error.contains("stack traceback:"));
            assertFalse(command(second, "look").contains("stack traceback:"));

            send(second, "interactive\n");
            readUntil(second, "prompt\r\n");
            second.close();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            while (true) {
                send(first, "interactive\n");
                String response = readUntil(first, "\r\n");
                if (response.equals("prompt\r\n")) break;
                assertTrue(response.contains("script execution limit is reached"));
                assertTrue("Disconnected input retained its execution slot", System.nanoTime() < deadline);
                Thread.sleep(20);
            }
            send(first, "@q\n");
            readUntil(first, "Script aborted.\r\n");
        } finally {
            server.close();
            serverThread.join(3000);
        }
        assertFalse(serverThread.isAlive());
        assertEquals(null, failure.get());
    }

    @Test(timeout = 30000)
    public void javaScriptSandboxRestrictsHostAccessAndBoundsResources() throws Exception {
        loadFixture();
        UUID wizard = world.findPersona("Wizard").orElseThrow();
        JavaScriptRuntime runtime = new JavaScriptRuntime(world);
        ExecutionContext restricted = publishJavaScript("RestrictedScript", wizard, wizard, """
            if (typeof Java !== 'undefined' || typeof process !== 'undefined'
                || typeof require !== 'undefined' || typeof fetch !== 'undefined'
                || typeof world.getClass !== 'undefined') throw Error('host access');
            try {
                world.readProperty('not-a-uuid', '/public');
                throw Error('invalid UUID accepted');
            } catch (e) {
                if (e.message === 'invalid UUID accepted') throw e;
            }
            print('restricted');
            """);
        assertEquals("restricted\n", runtime.execute(restricted).standard());

        ExecutionContext loop = publishJavaScript("LoopScript", wizard, wizard, "while (true) {}");
        PolyglotException loopError = assertThrows(PolyglotException.class, () -> runtime.execute(loop));
        assertTrue(loopError.isResourceExhausted());
        assertTrue(loopError.isCancelled());

        ExecutionContext output = publishJavaScript("OutputScript", wizard, wizard,
                "print('x'.repeat(20000));");
        PolyglotException outputError = assertThrows(PolyglotException.class, () -> runtime.execute(output));
        assertTrue(outputError.isResourceExhausted());

        ExecutionContext memory = publishJavaScript("MemoryScript", wizard, wizard,
                "const a=[]; for (let i=0;;i++) a.push('x'.repeat(4096)+i);");
        PolyglotException memoryError = assertThrows(PolyglotException.class, () -> runtime.execute(memory));
        assertTrue(memoryError.isResourceExhausted());
        assertTrue(memoryError.getMessage().contains("heap memory limit"));

        Path module = Files.createTempFile("tinymire-test-module-", ".mjs");
        try {
            Files.writeString(module, "export const value = 'synthetic';");
            ExecutionContext imports = publishJavaScript("ImportScript", wizard, wizard, """
                import('%s').then(() => print('unexpected access'), () => print('blocked'));
                """.formatted(module.toUri()));
            assertEquals("blocked\n", runtime.execute(imports).standard());
        } finally {
            Files.deleteIfExists(module);
        }
    }

    @Test(timeout = 30000)
    public void javaScriptSurfacesDatabaseErrorsWithoutExposingDetails() throws Exception {
        loadFixture();
        UUID wizard = world.findPersona("Wizard").orElseThrow();
        ExecutionContext context = publishJavaScript("FailureScript", wizard, wizard, """
            try {
                world.readProperty('%s', '/public');
                throw Error('database error was hidden');
            } catch (e) {
                if (e.message !== 'Unable to read property.') throw e;
                print(e.message);
            }
            """.formatted(wizard));
        execute(admin, "ALTER TABLE object_properties RENAME TO unavailable_properties");
        assertEquals("Unable to read property.\n", new JavaScriptRuntime(world).execute(context).standard());
    }

    @Test(timeout = 15000)
    public void scriptDeadlinesKeepCapacityUntilBlockedHostCallsActuallyStop() throws Exception {
        loadFixture();
        UUID wizard = world.findPersona("Wizard").orElseThrow();
        ExecutionContext context = publishJavaScript("BlockedScript", wizard, wizard,
                "print(world.readProperty('" + wizard + "', '/missing'));");
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ServerConfig.ScriptConfig config = new ServerConfig.ScriptConfig(1, 2);
        DatabaseWorld isolated = new DatabaseWorld(database, blockingPropertyAuthorization(entered, release),
                ServerConfig.AuthenticationConfig.defaults(), config);
        JavaScriptRuntime runtime = new JavaScriptRuntime(isolated, config);
        try (var workers = Executors.newSingleThreadExecutor()) {
            try {
                long started = System.nanoTime();
                Future<?> first = workers.submit(() ->
                        assertThrows(ScriptExecutionCoordinator.DeadlineException.class, () -> runtime.execute(context)));
                assertTrue("Host call did not start", entered.await(5, TimeUnit.SECONDS));
                assertThrows(ScriptExecutionCoordinator.BusyException.class, () -> runtime.execute(context));
                first.get(5, TimeUnit.SECONDS);
                long elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
                assertTrue("Deadline elapsed too early: " + elapsed, elapsed >= 1800);
                assertTrue("Deadline elapsed too late: " + elapsed, elapsed < 4000);
                assertThrows(ScriptExecutionCoordinator.BusyException.class, () -> runtime.execute(context));
                release.countDown();
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                while (true) {
                    try {
                        assertEquals("null\n", runtime.execute(context).standard());
                        break;
                    } catch (ScriptExecutionCoordinator.BusyException e) {
                        if (System.nanoTime() >= deadline) {
                            fail("Script capacity was not released after the host call stopped");
                        }
                        Thread.sleep(20);
                    }
                }
            } finally {
                release.countDown();
            }
        }
    }

    @Test(timeout = 10000)
    public void scriptExitReturnsTimeoutWhileHostCallIsStillBlocked() throws Exception {
        loadFixture();
        UUID wizard = world.findPersona("Wizard").orElseThrow();
        publishJavaScript("TimeoutExit", wizard, wizard,
                "print(world.readProperty('" + wizard + "', '/missing'));");
        world.build(wizard, "@open", "timeout=" + reference("TimeoutExit"));
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        DatabaseWorld isolated = new DatabaseWorld(database, blockingPropertyAuthorization(entered, release),
                ServerConfig.AuthenticationConfig.defaults(), new ServerConfig.ScriptConfig(1, 2));
        try (var workers = Executors.newSingleThreadExecutor()) {
            try {
                Future<World.MoveOutcome> result = workers.submit(() -> isolated.move(wizard, "timeout"));
                assertTrue("Host call did not start", entered.await(5, TimeUnit.SECONDS));
                assertEquals(World.MoveResult.SCRIPT_TIMEOUT, result.get(5, TimeUnit.SECONDS).result());
                assertEquals(1, release.getCount());
                release.countDown();
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                while (true) {
                    World.MoveOutcome next = isolated.move(wizard, "timeout");
                    if (next.result() != World.MoveResult.SCRIPT_BUSY) {
                        assertEquals(World.MoveResult.SCRIPT, next.result());
                        break;
                    }
                    if (System.nanoTime() >= deadline) {
                        fail("Script exit did not recover after cancellation");
                    }
                    Thread.sleep(20);
                }
            } finally {
                release.countDown();
            }
        }
    }

    @Test(timeout = 10000)
    public void interruptedScriptCallerCancelsWithoutReleasingAStillRunningSlot() throws Exception {
        loadFixture();
        UUID wizard = world.findPersona("Wizard").orElseThrow();
        ExecutionContext context = publishJavaScript("InterruptedScript", wizard, wizard,
                "print(world.readProperty('" + wizard + "', '/missing'));");
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ServerConfig.ScriptConfig config = new ServerConfig.ScriptConfig(1, 10);
        DatabaseWorld isolated = new DatabaseWorld(database, blockingPropertyAuthorization(entered, release),
                ServerConfig.AuthenticationConfig.defaults(), config);
        JavaScriptRuntime runtime = new JavaScriptRuntime(isolated, config);
        AtomicReference<Throwable> failure = new AtomicReference<>();
        AtomicReference<Boolean> interruptRestored = new AtomicReference<>(false);
        Thread caller = Thread.ofPlatform().daemon().start(() -> {
            try {
                runtime.execute(context);
            } catch (IllegalStateException e) {
                failure.set(e);
                interruptRestored.set(Thread.currentThread().isInterrupted());
            }
        });
        try {
            assertTrue("Host call did not start", entered.await(5, TimeUnit.SECONDS));
            caller.interrupt();
            caller.join(2000);
            assertFalse("Interrupted caller did not return", caller.isAlive());
            assertTrue(failure.get() instanceof IllegalStateException);
            assertTrue(interruptRestored.get());
            assertThrows(ScriptExecutionCoordinator.BusyException.class, () -> runtime.execute(context));
            release.countDown();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (true) {
                try {
                    assertEquals("null\n", runtime.execute(context).standard());
                    break;
                } catch (ScriptExecutionCoordinator.BusyException e) {
                    if (System.nanoTime() >= deadline) {
                        fail("Interrupted execution did not release its slot");
                    }
                    Thread.sleep(20);
                }
            }
        } finally {
            release.countDown();
            caller.interrupt();
            caller.join(2000);
        }
    }

    @Test(timeout = 10000)
    public void scriptPropertyReadsTimeoutOnDatabaseLocksAndRecover() throws Exception {
        loadFixture();
        UUID wizard = world.findPersona("Wizard").orElseThrow();
        ExecutionContext context = publishJavaScript("LockScript", wizard, wizard, "");
        DatabaseWorld limited = new DatabaseWorld(database, new DatabaseAuthorization(),
                ServerConfig.AuthenticationConfig.defaults(), new ServerConfig.ScriptConfig(1, 2));
        admin.setAutoCommit(false);
        try (var workers = Executors.newSingleThreadExecutor()) {
            try {
                execute(admin, "SELECT pg_advisory_xact_lock(1414348114, 2)");
                long started = System.nanoTime();
                Future<SQLException> read = workers.submit(() ->
                        assertThrows(SQLException.class,
                                () -> limited.readScriptProperty(context, wizard, "/missing")));
                SQLException failure = read.get(5, TimeUnit.SECONDS);
                long elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
                assertEquals("55P03", failure.getSQLState());
                assertTrue("Lock timed out too early: " + elapsed, elapsed >= 1300);
                assertTrue("Lock timed out too late: " + elapsed, elapsed < 5000);
                admin.rollback();
                assertTrue(limited.readScriptProperty(context, wizard, "/missing").isEmpty());
            } finally {
                admin.rollback();
                admin.setAutoCommit(true);
            }
        }
    }

    @Test(timeout = 15000)
    public void scriptPropertyQueriesHaveAStatementTimeout() throws Exception {
        loadFixture();
        UUID wizard = world.findPersona("Wizard").orElseThrow();
        world.changeProperty(wizard, PropertyCommand.parse("me=/public:value", false));
        ExecutionContext context = publishJavaScript("StatementTimeoutScript", wizard, wizard, "");
        DatabaseWorld limited = new DatabaseWorld(database, new DatabaseAuthorization(),
                ServerConfig.AuthenticationConfig.defaults(), new ServerConfig.ScriptConfig(1, 6));
        execute(admin, """
            ALTER TABLE object_properties RENAME TO timeout_test_properties;
            CREATE VIEW object_properties AS
            SELECT p.* FROM timeout_test_properties p CROSS JOIN (SELECT pg_sleep(10)) delay;
            """);
        long started = System.nanoTime();
        SQLException failure = assertThrows(SQLException.class,
                () -> limited.readScriptProperty(context, wizard, "/public"));
        long elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
        assertEquals("57014", failure.getSQLState());
        assertTrue("Statement timed out too early: " + elapsed, elapsed >= 4500);
        assertTrue("Statement timed out too late: " + elapsed, elapsed < 8000);
    }

    @Test
    public void invokerAuthorityRequiresApprovalAndNeverBorrowsOwnerWizardAuthority() throws Exception {
        loadFixture();
        UUID wizard = objectId("Wizard");
        UUID explorer = actor();
        world.changeProperty(wizard, PropertyCommand.parse("#" + explorer + "=/@secret:restricted", false));
        UUID script = publishJavaScript("InvokerAuthority", wizard, wizard, """
                try { print(world.readProperty('%s', '/@secret').value); }
                catch (e) { print(e.message); }
                """.formatted(explorer)).frame().revision().script();
        world.build(wizard, "@open", "invoker-test=#" + script);
        UUID exit = objectId("invoker-test");
        world.changeFlag(wizard, FlagCommand.parse("#" + script + "=WIZARD"));
        assertEquals("Property access denied.\n", world.move(wizard, "invoker-test").standard());
        ExecutionContext ownerContext = ExecutionContext.start(admin, wizard, script, exit, null, true);
        assertTrue(world.matchScriptObject(ownerContext, false, "*Explorer", null).error() != null);
        world.capabilityCommand(wizard, "grant", "Wizard", "script.publish_delegated object:#" + script);
        world.scriptCommand(wizard, "publish-delegated", "#" + script, "");
        world.scriptCommand(wizard, "authority", "#" + exit, "exit-owner");
        assertEquals("Property access denied.\n", world.move(wizard, "invoker-test").standard());
        assertThrowsScriptError(() -> world.scriptCommand(explorer, "authority", "#" + exit, "invoker"),
                "Permission denied");
        world.scriptCommand(wizard, "authority", "#" + exit, "invoker");
        World.MoveOutcome missing = world.move(wizard, "invoker-test");
        assertEquals(World.MoveResult.AUTHORITY_UNAVAILABLE, missing.result());
        assertTrue(missing.error().contains("Invoker execution approval"));
        world.capabilityCommand(wizard, "objectgrant", "#" + script, "script.invoker_allowed *");
        assertEquals("restricted\n", world.move(wizard, "invoker-test").standard());
        assertEquals("Property access denied.\n", world.move(explorer, "invoker-test").standard());
        ExecutionContext wizardContext = ExecutionContext.start(admin, wizard, script, exit, null, true);
        assertEquals(explorer, world.matchScriptObject(wizardContext, false, "*Explorer", null).id());
        world.changeFlag(wizard, FlagCommand.parse("#" + script + "=!WIZARD"));
        assertEquals("Property access denied.\n", world.move(wizard, "invoker-test").standard());
        String grant = world.capabilityCommand(wizard, "propgrant", "#" + explorer,
                "read #" + script + " exact /@secret").getFirst().split(": ")[1];
        assertEquals("restricted\n", world.move(explorer, "invoker-test").standard());
        world.capabilityCommand(wizard, "proprevoke", grant, "");
        world.changeFlag(wizard, FlagCommand.parse("#" + script + "=WIZARD"));
        world.changeFlag(wizard, FlagCommand.parse("me=QUELL"));
        assertEquals("Property access denied.\n", world.move(wizard, "invoker-test").standard());
        world.changeFlag(wizard, FlagCommand.parse("me=!QUELL"));
        ExecutionContext execution = ExecutionContext.start(admin, wizard, script, exit, null, true);
        assertEquals("restricted", world.readScriptProperty(execution, explorer, "/@secret").orElseThrow().value());
        world.changeFlag(wizard, FlagCommand.parse("#" + script + "=!WIZARD"));
        assertThrows(ScriptPermissionException.class,
                () -> world.readScriptProperty(execution, explorer, "/@secret"));
        world.changeFlag(wizard, FlagCommand.parse("#" + script + "=WIZARD"));
        world.capabilityCommand(wizard, "objectrevoke", "#" + script, "script.invoker_allowed *");
        assertThrows(ScriptPermissionException.class,
                () -> world.readScriptProperty(execution, explorer, "/@secret"));
        assertEquals(World.MoveResult.AUTHORITY_UNAVAILABLE, world.move(wizard, "invoker-test").result());
        assertEquals(List.of("Exit authority: invoker."), world.scriptCommand(wizard, "authority", "#" + exit, ""));
        world.capabilityCommand(wizard, "objectgrant", "#" + script, "script.invoker_allowed *");
        execute(admin, "UPDATE objects SET owner_id='" + explorer + "' WHERE id='" + script + "'");
        assertEquals(World.MoveResult.AUTHORITY_UNAVAILABLE, world.move(wizard, "invoker-test").result());
        assertEquals(List.of("Exit authority: invoker."), world.scriptCommand(wizard, "authority", "#" + exit, ""));
    }

    @Test
    public void invokerApprovalsAndExitModeCanBeDelegatedSeparately() throws Exception {
        loadFixture();
        UUID wizard = objectId("Wizard");
        UUID explorer = actor();
        UUID script = publishJavaScript("InvokerDelegation", wizard, wizard, "").frame().revision().script();
        UUID other = publishJavaScript("OtherInvoker", wizard, wizard, "").frame().revision().script();
        world.build(wizard, "@open", "invoker-delegate=#" + script);
        UUID exit = objectId("invoker-delegate");
        world.capabilityCommand(wizard, "grant", "Explorer", "script.approve_invoker object:#" + script);
        world.capabilityCommand(explorer, "objectgrant", "#" + script, "script.invoker_allowed *");
        assertThrowsScriptError(() -> world.capabilityCommand(explorer, "objectgrant", "#" + other,
                "script.invoker_allowed *"), "Permission denied");
        assertThrowsScriptError(() -> world.scriptCommand(explorer, "authority", "#" + exit, "invoker"),
                "Permission denied");
        world.capabilityCommand(wizard, "grant", "Explorer", "exit.manage_invoker object:#" + exit);
        assertEquals(List.of("Exit authority set to invoker."),
                world.scriptCommand(explorer, "authority", "#" + exit, "invoker"));
        assertEquals(List.of("Exit authority: invoker."), world.scriptCommand(explorer, "authority", "#" + exit, ""));
    }

    @Test
    public void wizardInvokerRequiresApprovalAndWForEveryNestedLibrary() throws Exception {
        String nativeLibrary = System.getProperty("tinymire.lua.testLibrary");
        assumeTrue("Set tinymire.lua.testLibrary for Lua integration tests",
                nativeLibrary != null && !nativeLibrary.isBlank());
        loadFixture();
        UUID wizard = objectId("Wizard");
        UUID explorer = actor();
        UUID top = publishJavaScript("InvokerLua", wizard, wizard, "").frame().revision().script();
        UUID outer = publishJavaScript("InvokerOuter", wizard, wizard, "").frame().revision().script();
        UUID inner = publishJavaScript("InvokerInner", wizard, wizard, "").frame().revision().script();
        world.saveScript(wizard, inner, World.ScriptLanguage.LUA, "return 'nested'");
        world.scriptCommand(wizard, "publish", "#" + inner, "");
        world.saveScript(wizard, outer, World.ScriptLanguage.LUA, "return require('" + inner + "')");
        world.scriptCommand(wizard, "publish", "#" + outer, "");
        world.saveScript(wizard, top, World.ScriptLanguage.LUA, """
                assert(context.authority.mode == 'invoker')
                assert(context.authority.principal.id == '%s')
                local ok, value = pcall(require, '%s')
                print(ok and value or 'denied')
                """.formatted(wizard, outer));
        world.scriptCommand(wizard, "publish", "#" + top, "");
        world.build(wizard, "@open", "invoker-lua=#" + top);
        UUID exit = objectId("invoker-lua");
        world.capabilityCommand(wizard, "objectgrant", "#" + top, "script.invoker_allowed *");
        world.scriptCommand(wizard, "authority", "#" + exit, "invoker");
        world.changeFlag(wizard, FlagCommand.parse("#" + top + "=WIZARD"));
        assertEquals("denied\n", world.move(wizard, "invoker-lua").standard());
        world.capabilityCommand(wizard, "objectgrant", "#" + outer, "script.approved_library *");
        world.capabilityCommand(wizard, "objectgrant", "#" + outer, "script.invoker_allowed *");
        assertEquals("denied\n", world.move(wizard, "invoker-lua").standard());
        world.changeFlag(wizard, FlagCommand.parse("#" + outer + "=WIZARD"));
        assertEquals("denied\n", world.move(wizard, "invoker-lua").standard());
        world.capabilityCommand(wizard, "objectgrant", "#" + inner, "script.approved_library *");
        world.capabilityCommand(wizard, "objectgrant", "#" + inner, "script.invoker_allowed *");
        world.changeFlag(wizard, FlagCommand.parse("#" + inner + "=WIZARD"));
        assertEquals("nested\n", world.move(wizard, "invoker-lua").standard());
        world.changeProperty(wizard, PropertyCommand.parse("#" + explorer + "=/@secret:value", false));
        ExecutionContext execution = ExecutionContext.start(admin, wizard, top, exit, null, true);
        assertTrue(world.readLuaLibrary(execution, outer).isPresent());
        assertEquals("value", world.readScriptProperty(execution, explorer, "/@secret").orElseThrow().value());
        world.capabilityCommand(wizard, "objectrevoke", "#" + outer, "script.approved_library *");
        assertThrows(ScriptPermissionException.class,
                () -> world.readScriptProperty(execution, explorer, "/@secret"));
    }

    @Test
    public void mortalInvokerRequiresBothApprovalsForSameOwnerLibrary() throws Exception {
        String nativeLibrary = System.getProperty("tinymire.lua.testLibrary");
        assumeTrue("Set tinymire.lua.testLibrary for Lua integration tests",
                nativeLibrary != null && !nativeLibrary.isBlank());
        loadFixture();
        UUID wizard = objectId("Wizard");
        UUID explorer = actor();
        UUID script = publishJavaScript("MortalInvoker", wizard, wizard, "").frame().revision().script();
        UUID library = publishJavaScript("MortalLibrary", explorer, wizard, "").frame().revision().script();
        world.saveScript(explorer, library, World.ScriptLanguage.LUA, "return 'allowed'");
        world.scriptCommand(explorer, "publish", "#" + library, "");
        assertEquals("Permission denied.",
                world.changeFlag(explorer, FlagCommand.parse("#" + library + "=WIZARD")));
        world.build(wizard, "@open", "mortal-invoker=#" + script);
        UUID exit = objectId("mortal-invoker");
        world.capabilityCommand(wizard, "objectgrant", "#" + script, "script.invoker_allowed *");
        world.scriptCommand(wizard, "authority", "#" + exit, "invoker");
        ExecutionContext execution = ExecutionContext.start(admin, explorer, script, exit, null, true);
        assertTrue(world.readLuaLibrary(execution, library).isEmpty());
        world.capabilityCommand(wizard, "objectgrant", "#" + library, "script.approved_library *");
        assertTrue(world.readLuaLibrary(execution, library).isEmpty());
        world.capabilityCommand(wizard, "objectgrant", "#" + library, "script.invoker_allowed *");
        assertEquals(Optional.of("return 'allowed'"), world.readLuaLibrary(execution, library));
    }

    @Test(timeout = 15000)
    public void invokerApprovalRevokedDuringInputPreventsLaterOutput() throws Exception {
        String nativeLibrary = System.getProperty("tinymire.lua.testLibrary");
        assumeTrue("Set tinymire.lua.testLibrary for Lua integration tests",
                nativeLibrary != null && !nativeLibrary.isBlank());
        loadFixture();
        UUID wizard = objectId("Wizard");
        UUID script = publishJavaScript("InvokerInput", wizard, wizard, "").frame().revision().script();
        world.saveScript(wizard, script, World.ScriptLanguage.LUA, """
                print('prompt')
                pcall(read)
                print('must not be delivered')
                """);
        world.scriptCommand(wizard, "publish", "#" + script, "");
        world.build(wizard, "@open", "invoker-input=#" + script);
        UUID exit = objectId("invoker-input");
        world.capabilityCommand(wizard, "objectgrant", "#" + script, "script.invoker_allowed *");
        world.scriptCommand(wizard, "authority", "#" + exit, "invoker");
        CountDownLatch waiting = new CountDownLatch(1);
        CountDownLatch resume = new CountDownLatch(1);
        StringBuilder delivered = new StringBuilder();
        World.ScriptInteraction interaction = new World.ScriptInteraction() {
            @Override
            public void output(String text) {
                delivered.append(text);
            }

            @Override
            public World.ScriptInput readLine() throws IOException {
                waiting.countDown();
                try {
                    if (!resume.await(5, TimeUnit.SECONDS)) throw new IOException("Input wait timed out");
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IOException("Input interrupted", e);
                }
                return new World.ScriptInput("continue", false, false);
            }

            @Override
            public void cancel() {
                resume.countDown();
            }
        };
        try (var executor = Executors.newSingleThreadExecutor()) {
            Future<World.MoveOutcome> result = executor.submit(() -> world.move(wizard, "invoker-input", false,
                    new World.CommandInput("invoker-input", false, false), interaction));
            assertTrue(waiting.await(5, TimeUnit.SECONDS));
            world.capabilityCommand(wizard, "objectrevoke", "#" + script, "script.invoker_allowed *");
            resume.countDown();
            World.MoveOutcome outcome = result.get(5, TimeUnit.SECONDS);
            assertEquals(World.MoveResult.SCRIPT_FAILED, outcome.result());
            assertTrue(outcome.error().contains("authority was revoked"));
            assertEquals("prompt\n", delivered.toString());
            assertTrue(outcome.standard().isEmpty());
        } finally {
            resume.countDown();
        }
    }

    @Test(timeout = 15000)
    public void busyInvocationCannotClearLibrariesTrackedByRunningInvocation() throws Exception {
        String nativeLibrary = System.getProperty("tinymire.lua.testLibrary");
        assumeTrue("Set tinymire.lua.testLibrary for Lua integration tests",
                nativeLibrary != null && !nativeLibrary.isBlank());
        loadFixture();
        UUID wizard = objectId("Wizard");
        UUID explorer = actor();
        UUID library = publishJavaScript("BusyLibrary", explorer, wizard, "").frame().revision().script();
        world.saveScript(explorer, library, World.ScriptLanguage.LUA, "return true");
        world.scriptCommand(explorer, "publish", "#" + library, "");
        world.capabilityCommand(wizard, "objectgrant", "#" + library, "script.approved_library *");
        UUID script = publishJavaScript("BusyImport", wizard, wizard, "").frame().revision().script();
        world.saveScript(wizard, script, World.ScriptLanguage.LUA, """
                require('%s')
                pcall(read)
                print('must not be delivered')
                """.formatted(library));
        world.scriptCommand(wizard, "publish", "#" + script, "");
        ExecutionContext context = world.startScript(explorer, script, null);
        ServerConfig.ScriptConfig config = new ServerConfig.ScriptConfig(1, 10, Path.of(nativeLibrary));
        LuaRuntime runtime = new LuaRuntime(world, new ScriptExecutionCoordinator(config), Path.of(nativeLibrary));
        CountDownLatch waiting = new CountDownLatch(1);
        CountDownLatch resume = new CountDownLatch(1);
        World.ScriptInteraction interaction = new World.ScriptInteraction() {
            @Override
            public void output(String text) { }

            @Override
            public World.ScriptInput readLine() throws IOException {
                waiting.countDown();
                try {
                    if (!resume.await(5, TimeUnit.SECONDS)) throw new IOException("Input wait timed out");
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IOException("Input interrupted", e);
                }
                return new World.ScriptInput("continue", false, false);
            }

            @Override
            public void cancel() {
                resume.countDown();
            }
        };
        try (var executor = Executors.newSingleThreadExecutor()) {
            Future<LuaRuntime.Failure> result = executor.submit(() ->
                    assertThrows(LuaRuntime.Failure.class, () -> runtime.execute(context, interaction)));
            assertTrue(waiting.await(5, TimeUnit.SECONDS));
            assertThrows(ScriptExecutionCoordinator.BusyException.class, () -> runtime.execute(context));
            world.capabilityCommand(wizard, "objectrevoke", "#" + library, "script.approved_library *");
            resume.countDown();
            assertTrue(result.get(5, TimeUnit.SECONDS).getMessage().contains("authority was revoked"));
        } finally {
            resume.countDown();
        }
    }

    @Test
    public void exitOwnerAuthorityRequiresExplicitEligiblePublicationAndResetsOnTransfer() throws Exception {
        loadFixture();
        UUID wizard = objectId("Wizard");
        UUID explorer = actor();
        world.changeProperty(explorer, PropertyCommand.parse("me=/_secret:explorer", false));
        world.changeProperty(wizard, PropertyCommand.parse("me=/_secret:wizard", false));
        UUID script = publishJavaScript("Delegated", wizard, wizard, """
                try { print(world.readProperty('%s', '/_secret').value); }
                catch (e) { print(e.message); }
                """.formatted(wizard)).frame().revision().script();
        world.build(wizard, "@open", "delegated=#" + script);
        UUID exit = objectId("delegated");
        execute(admin, "UPDATE objects SET owner_id='" + explorer + "' WHERE id='" + exit + "'");
        assertThrowsScriptError(() -> world.scriptCommand(explorer, "publish-delegated", "#" + script, ""),
                "Permission denied");
        assertThrowsScriptError(() -> world.scriptCommand(explorer, "authority", "#" + script, "exit-owner"),
                "I don't see that here.");
        assertEquals(List.of("Exit authority set to exit-owner."),
                world.scriptCommand(explorer, "authority", "#" + exit, "exit-owner"));
        assertEquals(World.MoveResult.AUTHORITY_UNAVAILABLE, world.move(explorer, "delegated").result());
        assertThrowsScriptError(() -> world.scriptCommand(wizard, "publish-delegated", "#" + script, ""),
                "Permission denied");
        world.capabilityCommand(wizard, "grant", "Wizard", "script.publish_delegated object:#" + script);
        world.scriptCommand(wizard, "publish-delegated", "#" + script, "trusted");
        assertTrue(world.scriptCommand(wizard, "versions", "#" + script, "").stream()
                .anyMatch(line -> line.contains("[delegated by " + wizard + "]")));
        assertThrows(SQLException.class, () -> execute(admin,
                "UPDATE script_revisions SET delegated_publisher=NULL WHERE script_id='" + script + "'"));
        world.scriptCommand(wizard, "publish", "#" + script, "ordinary");
        assertEquals(World.MoveResult.AUTHORITY_UNAVAILABLE, world.move(explorer, "delegated").result());
        world.scriptCommand(wizard, "publish-delegated", "#" + script, "trusted-again");
        world.capabilityCommand(wizard, "revoke", "Wizard", "script.publish_delegated object:#" + script);
        assertEquals(new World.MoveOutcome(World.MoveResult.SCRIPT, "Property access denied.\n", ""),
                world.move(explorer, "delegated"));
        ExecutionContext pinned = ExecutionContext.start(admin, wizard, script, exit, null, true);
        assertEquals(explorer, pinned.frame().principal());
        assertEquals(wizard, pinned.frame().revision().owner());
        assertEquals(ExecutionContext.AuthorityMode.EXIT_OWNER, pinned.frame().authorityMode());
        assertThrows(ScriptPermissionException.class, () -> world.readScriptProperty(pinned, wizard, "/_secret"));
        world.changeProperty(wizard, PropertyCommand.parse("me=/@record:invoker data", false));
        String grant = world.capabilityCommand(wizard, "propgrant", "invoker",
                "read #" + script + " exact /@record").getFirst().split(": ")[1];
        assertEquals("invoker data", world.readScriptProperty(pinned, wizard, "/@record").orElseThrow().value());
        world.capabilityCommand(wizard, "proprevoke", grant, "");
        assertThrows(ScriptPermissionException.class, () -> world.readScriptProperty(pinned, wizard, "/@record"));
        execute(admin, "UPDATE objects SET owner_id='" + wizard + "' WHERE id='" + exit + "'");
        assertEquals(List.of("Exit authority: script-owner."),
                world.scriptCommand(wizard, "authority", "#" + exit, ""));
        assertEquals(new World.MoveOutcome(World.MoveResult.SCRIPT, "wizard\n", ""),
                world.move(explorer, "delegated"));
        assertEquals(explorer, pinned.frame().principal());
        assertEquals("explorer", world.readScriptProperty(pinned, explorer, "/_secret").orElseThrow().value());
        execute(admin, "UPDATE personas SET is_active=false WHERE object_id='" + explorer + "'");
        assertThrows(ScriptPermissionException.class, () -> world.readScriptProperty(pinned, explorer, "/_secret"));
    }

    @Test
    public void exitOwnerMigrationKeepsExistingExitsAndRevisionsOnScriptOwnerAuthority() throws Exception {
        loadFixture();
        UUID wizard = objectId("Wizard");
        UUID script = publishJavaScript("LegacyScript", wizard, wizard, "print('legacy');")
                .frame().revision().script();
        world.build(wizard, "@open", "legacy=#" + script);
        UUID exit = objectId("legacy");
        execute(admin, """
                DROP TRIGGER after_change_exit_authority_owner ON objects;
                DROP FUNCTION reset_exit_authority_on_owner_change();
                DROP FUNCTION publish_script(UUID, TEXT, UUID);
                ALTER TABLE exits DROP COLUMN authority_mode;
                ALTER TABLE script_revisions DROP COLUMN delegated_publisher;
                """);
        assertTrue(assertThrows(SQLException.class, () -> world.verify()).getMessage()
                .contains("Missing exit authority"));
        execute(admin, resource("/db/legacy/exit-owner-execution-migration.sql"));
        world.verify();
        assertEquals(List.of("Exit authority: script-owner."),
                world.scriptCommand(wizard, "authority", "#" + exit, ""));
        assertEquals(new World.MoveOutcome(World.MoveResult.SCRIPT, "legacy\n", ""), world.move(wizard, "legacy"));
        world.scriptCommand(wizard, "authority", "#" + exit, "exit-owner");
        assertEquals(World.MoveResult.AUTHORITY_UNAVAILABLE, world.move(wizard, "legacy").result());
    }

    @Test
    public void scopedDelegatedPublishingWorksForAnAuthorizedNonWizard() throws Exception {
        loadFixture();
        UUID wizard = objectId("Wizard");
        UUID explorer = actor();
        UUID script = publishJavaScript("WriterScript", explorer, wizard, "print('trusted');")
                .frame().revision().script();
        UUID other = publishJavaScript("OtherWriterScript", explorer, wizard, "")
                .frame().revision().script();
        assertThrowsScriptError(() -> world.scriptCommand(explorer, "publish-delegated", "#" + script, ""),
                "Permission denied");
        world.capabilityCommand(wizard, "grant", "Explorer", "script.publish_delegated object:#" + script);
        assertThrowsScriptError(() -> world.scriptCommand(explorer, "publish-delegated", "#" + other, ""),
                "Permission denied");
        world.scriptCommand(explorer, "publish-delegated", "#" + script, "trusted");
        assertTrue(world.scriptCommand(explorer, "versions", "#" + script, "").stream()
                .anyMatch(line -> line.contains("[delegated by " + explorer + "]")));
        world.capabilityCommand(wizard, "revoke", "Explorer", "script.publish_delegated object:#" + script);
        assertThrowsScriptError(() -> world.scriptCommand(explorer, "publish-delegated", "#" + script, ""),
                "Permission denied");
        world.build(wizard, "@open", "writer-exit=#" + script);
        world.scriptCommand(wizard, "authority", "writer-exit", "exit-owner");
        assertEquals(new World.MoveOutcome(World.MoveResult.SCRIPT, "trusted\n", ""), world.move(explorer, "writer-exit"));
    }

    @Test
    public void exitOwnerLuaUsesSelectedPrincipalForLibrariesAndKeepsScriptOwnerInContext() throws Exception {
        String nativeLibrary = System.getProperty("tinymire.lua.testLibrary");
        assumeTrue("Set tinymire.lua.testLibrary for Lua integration tests",
                nativeLibrary != null && !nativeLibrary.isBlank());
        loadFixture();
        UUID wizard = objectId("Wizard");
        UUID explorer = actor();
        UUID script = publishJavaScript("DelegatedLua", explorer, wizard, "").frame().revision().script();
        UUID authorLibrary = publishJavaScript("AuthorLibrary", explorer, wizard, "").frame().revision().script();
        UUID ownerLibrary = publishJavaScript("OwnerLibrary", wizard, wizard, "").frame().revision().script();
        world.saveScript(explorer, authorLibrary, World.ScriptLanguage.LUA, "return 'author'");
        world.scriptCommand(explorer, "publish", "#" + authorLibrary, "");
        world.saveScript(wizard, ownerLibrary, World.ScriptLanguage.LUA, "return 'owner'");
        world.scriptCommand(wizard, "publish", "#" + ownerLibrary, "");
        world.registrationCommand(explorer, "#prop #" + script + " #" + authorLibrary + "=lib/author");
        world.saveScript(explorer, script, World.ScriptLanguage.LUA, """
                assert(context.script.owner.id == '%s')
                assert(context.authority.principal.id == '%s')
                assert(context.authority.mode == 'exitOwner')
                assert(require('%s') == 'owner')
                local ok=pcall(require, '$author')
                print(ok and 'approved' or 'denied')
                """.formatted(explorer, wizard, ownerLibrary));
        world.capabilityCommand(wizard, "grant", "Wizard", "script.publish_delegated object:#" + script);
        world.scriptCommand(wizard, "publish-delegated", "#" + script, "");
        world.build(wizard, "@open", "lua-delegated=#" + script);
        UUID exit = objectId("lua-delegated");
        world.scriptCommand(wizard, "authority", "#" + exit, "exit-owner");
        ServerConfig.ScriptConfig config = new ServerConfig.ScriptConfig(2, 10, Path.of(nativeLibrary));
        DatabaseWorld enabled = new DatabaseWorld(database, new DatabaseAuthorization(),
                ServerConfig.AuthenticationConfig.defaults(), config);
        assertEquals(new World.MoveOutcome(World.MoveResult.SCRIPT, "denied\n", ""),
                enabled.move(explorer, "lua-delegated"));
        world.capabilityCommand(wizard, "objectgrant", "#" + authorLibrary, "script.approved_library *");
        assertEquals(new World.MoveOutcome(World.MoveResult.SCRIPT, "approved\n", ""),
                enabled.move(explorer, "lua-delegated"));
        world.capabilityCommand(wizard, "objectrevoke", "#" + authorLibrary, "script.approved_library *");
        assertEquals(new World.MoveOutcome(World.MoveResult.SCRIPT, "denied\n", ""),
                enabled.move(explorer, "lua-delegated"));
    }

    @Test
    public void groupOwnedExitUsesTheGroupRatherThanItsOwnerOrInvoker() throws Exception {
        loadFixture();
        UUID wizard = objectId("Wizard");
        UUID explorer = actor();
        UUID script = publishJavaScript("GroupExitScript", wizard, wizard, "").frame().revision().script();
        world.capabilityCommand(wizard, "grant", "Wizard", "script.publish_delegated object:#" + script);
        world.scriptCommand(wizard, "publish-delegated", "#" + script, "");
        world.build(wizard, "@open", "group-exit=#" + script);
        UUID exit = objectId("group-exit");
        execute(admin, """
                INSERT INTO objects (dbref, object_type, name, owner_id)
                  VALUES (80, 'GROUP', 'Exit team', '%s');
                INSERT INTO groups (object_id) SELECT id FROM objects WHERE dbref=80;
                UPDATE objects SET owner_id=(SELECT id FROM objects WHERE dbref=80) WHERE id='%s';
                """.formatted(explorer, exit));
        UUID group = objectId("Exit team");
        world.scriptCommand(explorer, "authority", "#" + exit, "exit-owner");
        world.changeProperty(wizard, PropertyCommand.parse("#" + group + "=/_secret:group", false));
        world.changeProperty(wizard, PropertyCommand.parse("me=/_secret:wizard", false));
        ExecutionContext context = ExecutionContext.start(admin, wizard, script, exit, null, true);
        assertEquals(group, context.frame().principal());
        assertEquals("group", world.readScriptProperty(context, group, "/_secret").orElseThrow().value());
        assertThrows(ScriptPermissionException.class, () -> world.readScriptProperty(context, wizard, "/_secret"));
    }

    @Test(timeout = 60000)
    public void scriptExitsAllowActivePersonasAndUseScriptOwnerAuthorityByDefault() throws Exception {
        loadFixture();
        UUID wizard = world.findPersona("Wizard").orElseThrow();
        UUID explorer = actor();
        world.changeProperty(explorer, PropertyCommand.parse("me=/_secret:owner value", false));
        world.changeProperty(wizard, PropertyCommand.parse("me=/_secret:wizard value", false));
        ExecutionContext context = publishJavaScript("ExitScript", explorer, wizard, """
            print(world.readProperty('%s', '/_secret').value);
            try {
                world.readProperty('%s', '/_secret');
                throw Error('invoker authority leaked');
            } catch (e) {
                if (e.message !== 'Property access denied.') throw e;
            }
            console.error('diagnostic');
            """.formatted(explorer, wizard));
        UUID script = context.frame().revision().script();
        world.build(wizard, "@open", "run=" + reference("ExitScript"));

        assertEquals(new World.MoveOutcome(World.MoveResult.SCRIPT, "owner value\n", "diagnostic\n"),
                world.move(explorer, "run"));
        assertEquals(new World.MoveOutcome(World.MoveResult.SCRIPT, "owner value\n", "diagnostic\n"),
                world.move(wizard, "run"));
        assertEquals("Start/Limbo", world.look(wizard).name());
        world.changeFlag(wizard, FlagCommand.parse("me=QUELL"));
        assertEquals(new World.MoveOutcome(World.MoveResult.SCRIPT, "owner value\n", "diagnostic\n"),
                world.move(wizard, "run"));
        world.changeFlag(wizard, FlagCommand.parse("me=!QUELL"));
        world.build(wizard, "@unlink", "run");
        world.build(wizard, "@link", "run=" + reference("ExitScript") + ";HOME");
        assertEquals(World.MoveResult.UNAVAILABLE, world.move(wizard, "run").result());
        world.build(wizard, "@unlink", "run");
        world.build(wizard, "@link", "run=" + reference("ExitScript"));

        execute(admin, "UPDATE scripts SET is_enabled=false WHERE object_id='" + script + "'");
        assertEquals(World.MoveResult.UNAVAILABLE, world.move(wizard, "run").result());
        execute(admin, "UPDATE scripts SET is_enabled=true, published_revision_id=NULL WHERE object_id='" + script + "'");
        assertEquals(World.MoveResult.UNAVAILABLE, world.move(wizard, "run").result());
        world.saveScript(explorer, script, World.ScriptLanguage.MPI, "not JavaScript");
        world.scriptCommand(explorer, "publish", "#" + script, "");
        assertEquals(World.MoveResult.UNAVAILABLE, world.move(wizard, "run").result());
        world.saveScript(explorer, script, World.ScriptLanguage.JS, "print('partial'); throw Error('test failure');");
        world.scriptCommand(explorer, "publish", "#" + script, "");
        assertEquals(new World.MoveOutcome(World.MoveResult.SCRIPT_FAILED), world.move(wizard, "run"));
        world.saveScript(explorer, script, World.ScriptLanguage.JS, "while (true) {}");
        world.scriptCommand(explorer, "publish", "#" + script, "");
        assertEquals(World.MoveResult.SCRIPT_LIMIT, world.move(wizard, "run").result());
        world.saveScript(explorer, script, World.ScriptLanguage.JS, "print('x'.repeat(20000));");
        world.scriptCommand(explorer, "publish", "#" + script, "");
        assertEquals(World.MoveResult.SCRIPT_LIMIT, world.move(wizard, "run").result());
        execute(admin, "UPDATE personas SET is_active=false WHERE object_id='" + explorer + "'");
        assertEquals(World.MoveResult.AUTHORITY_UNAVAILABLE, world.move(wizard, "run").result());
    }

    @Test(timeout = 60000)
    public void scriptExitOutputIsSentSafelyOnlyToTheInvokingConnection() throws Exception {
        loadFixture();
        UUID wizard = world.findPersona("Wizard").orElseThrow();
        publishJavaScript("OutputExit", wizard, wizard, """
            print('first\\x1b[31m\\rsecond\\x9b');
            console.log('logged');
            console.error('bad\\x07line');
            """);
        world.build(wizard, "@open", "run=" + reference("OutputExit"));
        MudServer server = new MudServer(new ServerConfig("127.0.0.1", 0, 2), world);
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
            command(first, "connect Wizard ignored");
            command(second, "connect Explorer ignored");
            send(first, "go run\n");
            assertEquals("first[31m\r\nsecond\r\nlogged\r\n[script stderr] badline\r\n",
                    readUntil(first, "[script stderr] badline\r\n"));
            String otherView = command(second, "look");
            assertFalse(otherView.contains("first"));
            assertFalse(otherView.contains("badline"));
            String invoked = command(second, "go run");
            assertTrue(invoked.contains("first[31m"));
            assertTrue(invoked.contains("[script stderr] badline"));
            assertFalse(command(first, "look").contains("badline"));
            UUID script = objectId("OutputExit");
            world.capabilityCommand(wizard, "grant", "Wizard", "script.publish_delegated object:#" + script);
            assertTrue(command(first, "@program #publish-delegated #" + script + "=trusted")
                    .contains("Published revision"));
            assertTrue(command(first, "@program #authority run=exit-owner")
                    .contains("Exit authority set to exit-owner."));
            assertTrue(command(second, "go run").contains("[script stderr] badline"));
            world.saveScript(wizard, script, World.ScriptLanguage.JS, "");
            world.scriptCommand(wizard, "publish", "#" + script, "");
            assertTrue(command(first, "@program #authority run=script-owner")
                    .contains("Exit authority set to script-owner."));
            assertTrue(command(first, "go run").contains("Script completed."));
            assertTrue(command(first, "look").contains("Start/Limbo"));
        } finally {
            server.close();
            serverThread.join(3000);
        }
        assertFalse(serverThread.isAlive());
        assertEquals(null, failure.get());
    }

    @Test(timeout = 30000)
    public void wizardCanCreatePublishAndRunScriptThroughTelnet() throws Exception {
        loadFixture();
        MudServer server = new MudServer(new ServerConfig("127.0.0.1", 0, 1), world);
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
            command(client, "connect Wizard ignored");
            assertTrue(command(client, "@program #create demo=JS").contains("Script created"));
            send(client, "@program #edit demo\n");
            readUntil(client, "Editing demo. Use .h for help.\r\n");
            send(client, "print('Hello from JavaScript!');\n.end\n");
            readUntil(client, "Draft saved; editor closed.\r\n");
            assertTrue(command(client, "@program #publish demo").contains("Published revision"));
            assertTrue(command(client, "@open run=demo").contains("Exit created"));
            assertTrue(command(client, "go run").contains("Hello from JavaScript!\r\n"));
        } finally {
            server.close();
            serverThread.join(3000);
        }
        assertFalse(serverThread.isAlive());
        assertEquals(null, failure.get());
    }

    @Test(timeout = 10000)
    public void buildingWaitsForGrantRevocation() throws Exception {
        loadFixture();
        UUID wizard = world.findPersona("Wizard").orElseThrow();
        UUID explorer = actor();
        world.capabilityCommand(wizard, "grant", "Explorer", "build.create global");
        try (var workers = Executors.newSingleThreadExecutor()) {
            admin.setAutoCommit(false);
            try {
                execute(admin, "SELECT pg_advisory_xact_lock(1414348114, 3)");
                execute(admin, "DELETE FROM capability_grants WHERE capability='build.create'");
                CountDownLatch started = new CountDownLatch(1);
                Future<String> attempt = workers.submit(() -> {
                    started.countDown();
                    try {
                        world.build(explorer, "@create", "Denied");
                        return "allowed";
                    } catch (IllegalArgumentException expected) {
                        return expected.getMessage();
                    }
                });
                assertTrue(started.await(2, TimeUnit.SECONDS));
                try {
                    attempt.get(200, TimeUnit.MILLISECONDS);
                    fail("Build must wait for the grant transaction");
                } catch (TimeoutException expected) {
                    // The authorization lock is held by the revocation.
                }
                admin.commit();
                assertEquals("Permission denied.", attempt.get(3, TimeUnit.SECONDS));
            } finally {
                admin.rollback();
                admin.setAutoCommit(true);
            }
        }
    }

    @Test
    public void loginChecksUserThenLegacyAndMigratesOnlyTheMatchingHash() throws Exception {
        loadFixture();
        String userHash = testHash("userpass");
        String personaHash = testHash("legacypass");
        setHash("UPDATE users SET password_hash=? WHERE login_name='test'", userHash);
        setHash("UPDATE personas SET legacy_password_hash=? WHERE object_id=(SELECT id FROM objects WHERE name='Explorer')",
                personaHash);
        InetAddress ip = InetAddress.getByName("192.0.2.10");
        LoginService login = new LoginService(database, new ServerConfig.AuthenticationConfig(100, 600, 900, 2, false));
        assertTrue(login.authenticate("explorer", "userpass", ip).isPresent());
        assertTrue(login.authenticate("Explorer", "legacypass", ip).isPresent());
        assertTrue(login.authenticate("Explorer", "wrong", ip).isEmpty());
        assertTrue(login.authenticate("missing", "userpass", ip).isEmpty());
        assertEquals(userHash, storedHash("SELECT password_hash FROM users WHERE login_name='test'"));
        assertEquals(personaHash, storedHash("SELECT legacy_password_hash FROM personas WHERE object_id="
                + "(SELECT id FROM objects WHERE name='Explorer')"));

        execute(admin, "UPDATE personas SET is_active=false WHERE object_id=(SELECT id FROM objects WHERE name='Explorer')");
        assertTrue(login.authenticate("Explorer", "userpass", ip).isEmpty());
        execute(admin, "UPDATE personas SET is_active=true WHERE object_id=(SELECT id FROM objects WHERE name='Explorer')");
        execute(admin, "UPDATE users SET is_active=false WHERE login_name='test'");
        assertTrue(login.authenticate("Explorer", "legacypass", ip).isEmpty());
        execute(admin, "UPDATE users SET is_active=true WHERE login_name='test'");
        // Simulate an older or corrupted schema to retain the ambiguous-login defense test.
        execute(admin, "DROP INDEX idx_objects_persona_name");
        execute(admin, """
            BEGIN;
            INSERT INTO objects (object_type, name, owner_id, location_id)
              SELECT 'PERSONA', 'explorer', owner_id, location_id FROM objects WHERE name='Explorer';
            INSERT INTO personas (object_id, home_id)
              SELECT id, location_id FROM objects WHERE name='explorer';
            COMMIT
            """);
        assertTrue(login.authenticate("Explorer", "userpass", ip).isEmpty());
        execute(admin, """
            UPDATE personas SET is_active=false WHERE object_id=(SELECT id FROM objects WHERE name='explorer');
            SELECT recycle_world_object((SELECT id FROM objects WHERE name='explorer'));
            """);
        execute(admin, "CREATE UNIQUE INDEX idx_objects_persona_name ON objects (lower(name)) WHERE object_type='PERSONA'");

        LoginService migrating = new LoginService(database,
                new ServerConfig.AuthenticationConfig(100, 600, 900, 2, true));
        setHash("UPDATE personas SET legacy_password_hash=? WHERE object_id=(SELECT id FROM objects WHERE name='Explorer')",
                testHash("userpass"));
        String matchingPersonaHash = storedHash("SELECT legacy_password_hash FROM personas WHERE object_id="
                + "(SELECT id FROM objects WHERE name='Explorer')");
        assertTrue(migrating.authenticate("Explorer", "userpass", ip).isPresent());
        assertTrue(storedHash("SELECT password_hash FROM users WHERE login_name='test'").startsWith("$argon2id$"));
        assertEquals(matchingPersonaHash, storedHash("SELECT legacy_password_hash FROM personas WHERE object_id="
                + "(SELECT id FROM objects WHERE name='Explorer')"));
        setHash("UPDATE users SET password_hash=? WHERE login_name='test'", userHash);
        setHash("UPDATE personas SET legacy_password_hash=? WHERE object_id=(SELECT id FROM objects WHERE name='Explorer')",
                personaHash);
        assertTrue(migrating.authenticate("Explorer", "legacypass", ip).isPresent());
        assertEquals(userHash, storedHash("SELECT password_hash FROM users WHERE login_name='test'"));
        assertTrue(storedHash("SELECT legacy_password_hash FROM personas WHERE object_id="
                + "(SELECT id FROM objects WHERE name='Explorer')").startsWith("$argon2id$"));
        assertTrue(migrating.authenticate("Explorer", "legacypass", ip).isPresent());

        String longHash = "$2a$04$abcdefghijklmnopqrstuusBdtCq5VHp1ZWh/QwIMafig7GoIpK9C";
        setHash("UPDATE users SET password_hash=? WHERE login_name='test'", longHash);
        assertTrue(migrating.authenticate("Explorer", "A".repeat(72) + "B", ip).isPresent());
        assertEquals(longHash, storedHash("SELECT password_hash FROM users WHERE login_name='test'"));
        setHash("UPDATE users SET password_hash=? WHERE login_name='test'", "malformed");
        try {
            login.authenticate("Explorer", "userpass", ip);
            fail("Invalid stored hashes must be reported");
        } catch (SQLException expected) {
            assertTrue(expected.getMessage().contains("password hash"));
        }
    }

    @Test
    public void loginLimitsPersistPerIpAndLockOnlyAttemptedPersonas() throws Exception {
        loadFixture();
        execute(admin, """
            BEGIN;
            INSERT INTO objects (object_type, name, owner_id, location_id)
              SELECT 'PERSONA', 'Sibling', owner_id, location_id FROM objects WHERE name='Explorer';
            INSERT INTO personas (object_id, home_id)
              SELECT id, location_id FROM objects WHERE name='Sibling';
            COMMIT
            """);
        InetAddress ip = InetAddress.getByName("192.0.2.20");
        InetAddress otherIp = InetAddress.getByName("192.0.2.21");
        ServerConfig.AuthenticationConfig config = new ServerConfig.AuthenticationConfig(3, 600, 900, 4, false);
        LoginService login = new LoginService(database, config);
        assertTrue(login.authenticate("Explorer", "wrong", ip).isEmpty());
        assertTrue(login.authenticate("Wizard", "wrong", ip).isEmpty());
        assertFalse(login.blocked(ip));
        assertTrue(login.authenticate("nobody", "wrong", ip).isEmpty());
        LoginService restarted = new LoginService(database, config);
        assertTrue(restarted.blocked(ip));
        assertTrue(restarted.authenticate("Sibling", "ignored", ip).isEmpty());
        assertTrue(restarted.authenticate("Explorer", "ignored", otherIp).isEmpty());
        assertTrue(restarted.authenticate("Wizard", "ignored", otherIp).isEmpty());
        assertTrue(restarted.authenticate("Sibling", "ignored", otherIp).isPresent());
        assertEquals("2", storedHash("SELECT count(*)::text FROM login_persona_locks"));
        String expiry = storedHash("SELECT expires_at::text FROM login_persona_locks"
                + " WHERE persona_id=(SELECT id FROM objects WHERE name='Explorer')");
        assertTrue(restarted.authenticate("Explorer", "wrong", otherIp).isEmpty());
        assertEquals(expiry, storedHash("SELECT expires_at::text FROM login_persona_locks"
                + " WHERE persona_id=(SELECT id FROM objects WHERE name='Explorer')"));
        execute(admin, """
            UPDATE login_ip_blocks SET expires_at=clock_timestamp()-interval '1 second';
            UPDATE login_persona_locks SET expires_at=clock_timestamp()-interval '1 second';
            UPDATE login_failures SET failed_at=clock_timestamp()-interval '601 seconds';
            """);
        assertFalse(restarted.blocked(ip));
        assertTrue(restarted.authenticate("Explorer", "ignored", ip).isPresent());
    }

    @Test
    public void concurrentFailuresCannotExceedThresholdWithoutBlocking() throws Exception {
        loadFixture();
        InetAddress ip = InetAddress.getByName("192.0.2.30");
        LoginService login = new LoginService(database, new ServerConfig.AuthenticationConfig(3, 600, 900, 4, false));
        CountDownLatch start = new CountDownLatch(1);
        try (var workers = Executors.newFixedThreadPool(5)) {
            List<Future<?>> futures = new java.util.ArrayList<>();
            for (int i = 0; i < 5; i++) {
                futures.add(workers.submit(() -> {
                    start.await();
                    assertTrue(login.authenticate("Explorer", "wrong", ip).isEmpty());
                    return null;
                }));
            }
            start.countDown();
            for (Future<?> future : futures) {
                future.get();
            }
        }
        assertTrue(login.blocked(ip));
        assertEquals("3", storedHash("SELECT count(*)::text FROM login_failures"));
    }

    @Test
    public void startupRequiresLockoutTablesAndMigrationRestoresThem() throws Exception {
        execute(admin, "DROP TABLE login_failures, login_ip_blocks, login_persona_locks");
        try {
            world.verify();
            fail("Missing login tables must prevent startup");
        } catch (SQLException expected) {
            assertTrue(expected.getMessage().contains("login_"));
        }
        execute(admin, resource("/db/legacy/login-lockouts-migration.sql"));
        world.verify();
    }

    @Test(timeout = 15000)
    public void ipBlockRejectsNewAndExistingLoginAttemptsButKeepsAuthenticatedSessions() throws Exception {
        loadFixture();
        ServerConfig.AuthenticationConfig auth = new ServerConfig.AuthenticationConfig(2, 600, 900, 2, false);
        DatabaseWorld authenticatedWorld = new DatabaseWorld(database, new DatabaseAuthorization(), auth);
        MudServer server = new MudServer(new ServerConfig(List.of(
                new ServerConfig.ListenerConfig("local", "127.0.0.1", 0, null)), 4, auth), authenticatedWorld);
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread serverThread = new Thread(() -> {
            try {
                server.serve();
            } catch (IOException e) {
                failure.set(e);
            }
        });
        serverThread.start();
        try (Socket loggedIn = connect(server); Socket attempts = connect(server); Socket waiting = connect(server)) {
            for (Socket socket : List.of(loggedIn, attempts, waiting)) {
                readUntil(socket, "Connect with: connect <persona> <password>\r\n");
            }
            assertTrue(command(loggedIn, "connect Explorer ignored").contains("Start/Limbo"));
            assertTrue(command(attempts, "connect Explorer wrong").contains("Invalid persona or password"));
            assertTrue(command(attempts, "connect Wizard wrong").contains("Invalid persona or password"));
            assertTrue(command(waiting, "connect Explorer ignored").contains("Invalid persona or password"));
            assertTrue(command(loggedIn, "look").contains("Start/Limbo"));
            try (Socket blocked = connect(server)) {
                assertEquals(-1, blocked.getInputStream().read());
            }
        } finally {
            server.close();
            serverThread.join(3000);
        }
        assertFalse(serverThread.isAlive());
        assertEquals(null, failure.get());
    }

    @Test
    public void capabilityScopesManagementAndGroupVisibilityFollowCurrentState() throws Exception {
        loadFixture();
        UUID wizard = world.findPersona("Wizard").orElseThrow();
        UUID explorer = actor();
        execute(admin, """
            BEGIN;
            INSERT INTO objects (dbref, object_type, name, owner_id, location_id)
              SELECT 50, 'GROUP', 'Team', id, NULL FROM objects WHERE name='Explorer';
            INSERT INTO groups (object_id) SELECT id FROM objects WHERE dbref=50;
            INSERT INTO objects (dbref, object_type, name, owner_id, location_id)
              SELECT 51, 'SCRIPT', 'team script', id, NULL FROM objects WHERE dbref=50;
            INSERT INTO objects (dbref, object_type, name, owner_id, location_id)
              SELECT 52, 'SCRIPT', 'other script', id, NULL FROM objects WHERE dbref=50;
            INSERT INTO scripts (object_id) SELECT id FROM objects WHERE dbref IN (51, 52);
            INSERT INTO objects (dbref, object_type, name, owner_id, location_id)
              SELECT 53, 'PERSONA', 'Member', id, (SELECT id FROM objects WHERE dbref=1)
              FROM objects WHERE dbref=3;
            INSERT INTO personas (object_id, home_id)
              SELECT id, (SELECT id FROM objects WHERE dbref=1) FROM objects WHERE dbref=53;
            INSERT INTO group_members (group_id, persona_id)
              SELECT (SELECT id FROM objects WHERE dbref=50), id FROM objects WHERE dbref=53;
            COMMIT
            """);
        UUID member = world.findPersona("Member").orElseThrow();
        assertTrue(world.capabilityCommand(explorer, "catalog", "", "").stream()
                .anyMatch(line -> line.startsWith("script.publish_delegated:")));
        assertThrowsScriptError(() -> world.capabilityCommand(explorer, "grant", "me",
                "script.publish_delegated global"), "Permission denied");
        world.capabilityCommand(wizard, "grant", "Explorer", "script.publish_delegated group:#50");
        assertThrowsScriptError(() -> world.capabilityCommand(wizard, "grant", "Explorer",
                "script.publish_delegated group:#50"), "already exists");
        world.capabilityCommand(wizard, "grant", "Explorer", "script.publish_delegated object:#51");
        assertEquals(List.of("No global capability; scoped grants may still apply."),
                world.capabilityCommand(explorer, "check", "me", "script.publish_delegated"));
        assertEquals(List.of("Capability applies to target."),
                world.capabilityCommand(explorer, "check", "me", "script.publish_delegated #51"));
        assertEquals(List.of("Capability applies to target."),
                world.capabilityCommand(explorer, "check", "me", "script.publish_delegated #52"));
        world.capabilityCommand(wizard, "revoke", "Explorer", "script.publish_delegated group:#50");
        assertThrowsScriptError(() -> world.capabilityCommand(wizard, "revoke", "Explorer",
                "script.publish_delegated group:#50"), "does not exist");
        assertEquals(List.of("Capability does not apply to target."),
                world.capabilityCommand(explorer, "check", "me", "script.publish_delegated #52"));
        assertEquals(List.of("Capability applies to target."),
                world.capabilityCommand(explorer, "check", "me", "script.publish_delegated #51"));
        world.capabilityCommand(wizard, "grant", "Explorer", "script.publish_delegated group:#50");
        world.capabilityCommand(wizard, "revoke", "Explorer", "script.publish_delegated object:#51");
        execute(admin, "UPDATE objects SET owner_id=(SELECT id FROM objects WHERE dbref=2) WHERE dbref=51");
        assertEquals(List.of("Capability does not apply to target."),
                world.capabilityCommand(explorer, "check", "me", "script.publish_delegated #51"));
        execute(admin, "UPDATE objects SET owner_id=(SELECT id FROM objects WHERE dbref=50) WHERE dbref=51");
        world.capabilityCommand(wizard, "grant", "#51", "script.publish_delegated object:#51");
        assertTrue(world.capabilityCommand(explorer, "list", "#51", "").getFirst().contains("object:#51"));
        assertThrowsScriptError(() -> world.capabilityCommand(member, "list", "#51", ""), "Permission denied");
        world.capabilityCommand(wizard, "grant", "#53", "grant.view group:#50");
        assertTrue(world.capabilityCommand(member, "list", "#51", "").getFirst().contains("object:#51"));
        assertEquals(List.of("Capability applies to target."),
                world.capabilityCommand(wizard, "check", "#53", "grant.view #51"));
        execute(admin, "DELETE FROM group_members WHERE persona_id=(SELECT id FROM objects WHERE dbref=53)");
        assertThrowsScriptError(() -> world.capabilityCommand(member, "list", "#51", ""), "Permission denied");
        assertEquals(List.of("Capability does not apply to target."),
                world.capabilityCommand(wizard, "check", "#53", "grant.view #51"));
        world.capabilityCommand(wizard, "grant", "Explorer", "grant.manage global");
        world.capabilityCommand(explorer, "grant", "#53", "script.publish_delegated global");
        assertEquals(List.of("Global capability applies."),
                world.capabilityCommand(explorer, "check", "#53", "script.publish_delegated"));
        execute(admin, "UPDATE personas SET is_active=false WHERE object_id=(SELECT id FROM objects WHERE dbref=53)");
        assertEquals(List.of("No global capability; scoped grants may still apply."),
                world.capabilityCommand(explorer, "check", "#53", "script.publish_delegated"));
        execute(admin, "UPDATE personas SET is_active=true WHERE object_id=(SELECT id FROM objects WHERE dbref=53)");
        world.capabilityCommand(wizard, "revoke", "Explorer", "grant.manage global");
        assertThrowsScriptError(() -> world.capabilityCommand(explorer, "grant", "#53",
                "script.publish_delegated object:#51"), "Permission denied");
        assertThrowsScriptError(() -> world.capabilityCommand(wizard, "grant", "#53",
                "grant.manage object:#51"), "not allowed");
        assertThrowsScriptError(() -> world.capabilityCommand(wizard, "grant", "#53",
                "script.publish_delegated zone:#1"), "zones are not supported");
        assertThrowsScriptError(() -> world.capabilityCommand(wizard, "grant", "#53",
                "script.publish_delegated object:#1"), "wrong type");
        assertThrowsScriptError(() -> world.capabilityCommand(wizard, "grant", "#51",
                "grant.view group:#50"), "wrong type");
        assertThrowsScriptError(() -> world.capabilityCommand(wizard, "grant", "#53",
                "script.publish_delegated group:#1"), "must reference a group");
        assertThrowsScriptError(() -> world.capabilityCommand(wizard, "grant", "#53",
                "not.registered global"), "Unknown capability");
        assertThrowsScriptError(() -> world.capabilityCommand(explorer, "list", "me", "-1"), "offset");
    }

    @Test(timeout = 10000)
    public void capabilityCommandsWorkOverTelnet() throws Exception {
        loadFixture();
        MudServer server = new MudServer(new ServerConfig("127.0.0.1", 0, 2), world);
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
            command(client, "connect Wizard ignored");
            assertTrue(command(client, "@capability #catalog").contains("grant.manage:"));
            assertTrue(command(client, "@capability #requestname me=deny")
                    .contains("Requester name policy: deny"));
            assertTrue(command(client, "@capability #requestdefault name=deny")
                    .contains("Requester name default: deny"));
            assertTrue(command(client, "@capability #requestname me=inherit")
                    .contains("Requester name policy: inherit (site default: deny)"));
            assertTrue(command(client, "@capability #grant Explorer=script.publish_delegated global")
                    .contains("Capability granted."));
            assertTrue(command(client, "@capability #list Explorer").contains("script.publish_delegated global"));
            assertTrue(command(client, "@capability #inspect Explorer=capability")
                    .contains("direct capability grant"));
            assertTrue(command(client, "@capability #check Explorer=script.publish_delegated")
                    .contains("Global capability applies."));
            assertTrue(command(client, "@capability #revoke Explorer=script.publish_delegated global")
                    .contains("Capability grant revoked."));
            assertTrue(command(client, "@capability #check Explorer=script.publish_delegated")
                    .contains("No global capability"));
            assertTrue(command(client, "@capability #grant Explorer=script.publish_delegated zone:#1")
                    .contains("zones are not supported"));
            assertTrue(command(client, "@capability #objectgrant #5=link.destination Explorer")
                    .contains("Object policy granted."));
            assertTrue(command(client, "@capability #objectlist #5").contains("link.destination"));
            assertTrue(command(client, "@capability #objectrevoke #5=link.destination Explorer")
                    .contains("Object policy revoked."));
            assertTrue(command(client, "@set here=/desc/1:First").contains("Property set."));
            assertTrue(command(client, "@set here=/desc/2:Second").contains("Property set."));
            assertTrue(command(client, "@set here=/_/de:{eval:{list:desc/}}").contains("Property set."));
            assertTrue(command(client, "look").contains("First\r\nSecond\r\n"));
        } finally {
            server.close();
            serverThread.join(3000);
        }
        assertFalse(serverThread.isAlive());
        assertEquals(null, failure.get());
    }

    @Test
    public void capabilityDecisionsFollowCasbinPolicyRatherThanDirectGrantChecks() throws Exception {
        loadFixture();
        UUID explorer = actor();
        UUID wizard = world.findPersona("Wizard").orElseThrow();
        Enforcer enforcer = new Enforcer(Model.newModelFromString("""
            [request_definition]
            r = sub, obj, act, cap, active, targetValid, wizard, manager, owner, member, granted, ownerManageable, selfWizard
            [policy_definition]
            p = act
            [policy_effect]
            e = some(where (p.eft == allow))
            [matchers]
            m = r.act == p.act
            """));
        DatabaseAuthorization authorization = new DatabaseAuthorization(enforcer);
        DatabaseWorld policyWorld = new DatabaseWorld(database, authorization);
        for (String action : List.of("catalog", "grant", "revoke", "list", "check")) {
            String subject = action.equals("catalog") ? "" : "me";
            assertThrowsScriptError(() -> policyWorld.capabilityCommand(wizard, action, subject,
                    action.equals("grant") || action.equals("revoke") ? "script.publish_delegated global" : ""),
                    "Permission denied");
        }
        enforcer.addPolicy("capability.grant");
        assertEquals(List.of("Capability granted."),
                policyWorld.capabilityCommand(explorer, "grant", "me", "script.publish_delegated global"));
        enforcer.removePolicy("capability.grant");
        assertThrowsScriptError(() -> policyWorld.capabilityCommand(explorer, "revoke", "me",
                "script.publish_delegated global"), "Permission denied");
        assertFalse(authorization.hasCapability(admin, explorer, "script.publish_delegated", null));
        enforcer.addPolicy("capability.has");
        assertTrue(authorization.hasCapability(admin, explorer, "script.publish_delegated", null));
    }

    @Test(timeout = 10000)
    public void grantManagementIsSerializedWithRevocation() throws Exception {
        loadFixture();
        UUID wizard = world.findPersona("Wizard").orElseThrow();
        UUID explorer = actor();
        world.capabilityCommand(wizard, "grant", "Explorer", "grant.manage global");
        var executor = Executors.newSingleThreadExecutor();
        try {
            admin.setAutoCommit(false);
            execute(admin, "SELECT pg_advisory_xact_lock(1414348114, 3)");
            execute(admin, "DELETE FROM capability_grants WHERE capability='grant.manage'");
            CountDownLatch started = new CountDownLatch(1);
            Future<?> attempt = executor.submit(() -> {
                started.countDown();
                return world.capabilityCommand(explorer, "grant", "me", "script.publish_delegated global");
            });
            assertTrue(started.await(3, TimeUnit.SECONDS));
            try {
                attempt.get(250, TimeUnit.MILLISECONDS);
                fail("A grant operation must wait for the pending revocation");
            } catch (TimeoutException expected) {
                // The manager check must happen after the transaction holding the lock commits.
            }
            admin.commit();
            try {
                attempt.get(3, TimeUnit.SECONDS);
                fail("The revoked manager must not be able to grant capabilities");
            } catch (ExecutionException expected) {
                assertTrue(expected.getCause() instanceof IllegalArgumentException);
                assertTrue(expected.getCause().getMessage().contains("Permission denied"));
            }
        } finally {
            admin.rollback();
            admin.setAutoCommit(true);
            executor.shutdownNow();
        }
    }

    @Test
    public void scriptCreationRequiresAnExplicitSupportedLanguage() throws Exception {
        loadFixture();
        grantFixtureWizard();
        UUID actor = actor();
        for (String invalid : List.of("", "MUF", "MPI", "JavaScript", "LUA=JS")) {
            assertThrowsScriptError(() -> world.scriptCommand(actor, "create", "demo", invalid),
                    "Use @program #create <name>=<JS|LUA>");
        }
        try (PreparedStatement query = admin.prepareStatement("SELECT 1 FROM objects WHERE name=?")) {
            query.setString(1, "demo");
            try (ResultSet rows = query.executeQuery()) {
                assertFalse(rows.next());
            }
        }
        assertTrue(world.scriptCommand(actor, "create", "lua demo", "lua").getFirst()
                .contains("Draft language: LUA."));
        assertEquals(World.ScriptLanguage.LUA, world.openScript(actor, "lua demo").language());
        assertTrue(world.scriptCommand(actor, "create", "js demo", "Js").getFirst()
                .contains("Draft language: JS."));
        assertEquals(World.ScriptLanguage.JS, world.openScript(actor, "js demo").language());
    }

    @Test
    public void scriptDraftsAndVersionsCanBePublishedRestoredAndDropped() throws Exception {
        loadFixture();
        grantFixtureWizard();
        UUID actor = actor();
        assertTrue(world.scriptCommand(actor, "create", "demo", "JS").getFirst().contains("Script created"));
        World.ScriptDraft first = world.openScript(actor, "demo");
        World.ScriptDraft second = world.openScript(actor, "demo");
        world.saveScript(actor, first.id(), first.language(), "one\n");
        world.saveScript(actor, second.id(), World.ScriptLanguage.MPI, "two\n");
        assertEquals("two\n", world.openScript(actor, "demo").source());
        assertEquals("Language: MPI", world.scriptCommand(actor, "publish", "demo", "v1").get(2));
        world.saveScript(actor, first.id(), first.language(), "three\n");
        assertEquals("Language: JS", world.scriptCommand(actor, "publish", "demo", "v2").get(2));
        assertEquals(List.of("1: two", "Listed lines 1-1 of 1."),
                world.scriptCommand(actor, "show", "demo", "v1"));
        assertTrue(world.scriptCommand(actor, "versions", "demo", "").getFirst().contains("[published] label=v2"));
        assertTrue(world.scriptCommand(actor, "versions", "demo", "").stream()
                .anyMatch(line -> line.contains("label=v1 language=MPI")));
        assertTrue(world.scriptCommand(actor, "versions", "demo", "").stream()
                .anyMatch(line -> line.contains("label=v2 language=JS")));
        world.scriptCommand(actor, "restore", "demo", "v1");
        assertEquals("two\n", world.openScript(actor, "demo").source());
        assertEquals(World.ScriptLanguage.MPI, world.openScript(actor, "demo").language());
        assertTrue(world.scriptCommand(actor, "versions", "demo", "").getFirst().contains("[published] label=v2"));
        world.saveScript(actor, first.id(), first.language(), "stale editor\n");
        assertEquals(World.ScriptLanguage.JS, world.openScript(actor, "demo").language());
        assertThrowsScriptError(() -> world.scriptCommand(actor, "drop", "demo", "v2"), "currently published");
        world.scriptCommand(actor, "drop", "demo", "v1");
        assertThrowsScriptError(() -> world.scriptCommand(actor, "show", "demo", "v1"), "Version not found");
        assertThrowsScriptError(() -> world.scriptCommand(actor, "publish", "demo", "v2"), "already in use");
        List<String> publication = world.scriptCommand(actor, "publish", "demo", "");
        assertEquals(3, publication.size());
        assertEquals("No version label set.", publication.get(1));
        assertEquals("Language: JS", publication.get(2));
        String published = publication.getFirst();
        String reference = published.substring("Published revision ".length(), published.length() - 1);
        UUID.fromString(reference.substring(1));
        assertEquals(List.of("1: stale editor", "Listed lines 1-1 of 1."),
                world.scriptCommand(actor, "show", "demo", reference));
        assertThrowsScriptError(() -> world.scriptCommand(actor, "drop", "demo", reference), "currently published");
        world.scriptCommand(actor, "drop", "demo", "v2");
        DatabaseWorld denied = new DatabaseWorld(database, (a, t, action) -> false);
        assertThrowsScriptError(() -> denied.openScript(actor, "demo"), "Permission denied");
    }

    @Test
    public void luaPublicationUsesSavedVersionDeclarations() throws Exception {
        String library = System.getProperty("tinymire.lua.testLibrary");
        assumeTrue("Set tinymire.lua.testLibrary for Lua publication", library != null && !library.isBlank());
        loadFixture();
        grantFixtureWizard();
        UUID actor = actor();
        world.scriptCommand(actor, "create", "demo", "LUA");
        World.ScriptDraft draft = world.openScript(actor, "demo");
        world.saveScript(actor, draft.id(), World.ScriptLanguage.LUA,
                "---@version 1.0.0\nlocal library = {\n_VERSION = \"1.0.0\",\n}\n");
        List<String> publication = world.scriptCommand(actor, "publish", "demo", "");
        assertEquals(3, publication.size());
        assertEquals("Version label: 1.0.0", publication.get(1));
        assertEquals("Language: LUA", publication.get(2));
        String reference = publication.getFirst().substring("Published revision ".length(),
                publication.getFirst().length() - 1);
        UUID.fromString(reference.substring(1));
        assertTrue(world.scriptCommand(actor, "versions", "demo", "").getFirst()
                .contains(reference + " [published] label=1.0.0 language=LUA"));
        assertThrowsScriptError(() -> world.scriptCommand(actor, "publish", "demo", ""), "already in use");

        world.saveScript(actor, draft.id(), World.ScriptLanguage.LUA,
                "--@version 2.0.0\n_VERSION = '3.0.0'\n");
        List<String> beforeFailure = world.scriptCommand(actor, "versions", "demo", "");
        assertThrowsScriptError(() -> world.scriptCommand(actor, "publish", "demo", ""), "do not match");
        assertEquals(beforeFailure, world.scriptCommand(actor, "versions", "demo", ""));
        assertEquals("Version label: override",
                world.scriptCommand(actor, "publish", "demo", "override").get(1));
        assertTrue(world.scriptCommand(actor, "versions", "demo", "").getFirst()
                .contains("[published] label=override"));

        world.capabilityCommand(world.findPersona("Wizard").orElseThrow(), "grant", "Explorer",
                "script.publish_delegated object:#" + draft.id());
        world.saveScript(actor, draft.id(), World.ScriptLanguage.LUA, "--@version 4.0.0\n");
        List<String> delegated = world.scriptCommand(actor, "publish-delegated", "demo", "");
        assertEquals("Version label: 4.0.0", delegated.get(1));
        assertEquals("Language: LUA", delegated.get(2));
        assertTrue(world.scriptCommand(actor, "versions", "demo", "").getFirst().contains("label=4.0.0"));
        assertThrowsScriptError(() -> world.scriptCommand(actor, "publish-delegated", "demo", ""), "already in use");
        world.saveScript(actor, draft.id(), World.ScriptLanguage.LUA,
                "--@version 5.0.0\n_VERSION = '6.0.0'\n");
        assertThrowsScriptError(() -> world.scriptCommand(actor, "publish-delegated", "demo", ""), "do not match");

        world.saveScript(actor, draft.id(), World.ScriptLanguage.LUA, "_VERSION = '#invalid'\n");
        assertThrowsScriptError(() -> world.scriptCommand(actor, "publish", "demo", ""), "cannot contain");
        world.saveScript(actor, draft.id(), World.ScriptLanguage.LUA, "print('no version')\n");
        assertEquals("No version label set.", world.scriptCommand(actor, "publish", "demo", "").get(1));
        assertFalse(world.scriptCommand(actor, "versions", "demo", "").getFirst().contains("label="));

        world.saveScript(actor, draft.id(), World.ScriptLanguage.JS, "--@version ignored\n");
        world.scriptCommand(actor, "publish", "demo", "");
        assertFalse(world.scriptCommand(actor, "versions", "demo", "").getFirst().contains("label="));
    }

    @Test
    public void luaPublicationRequiresEnabledCompiler() throws Exception {
        loadFixture();
        grantFixtureWizard();
        DatabaseWorld disabled = new DatabaseWorld(database, new DatabaseAuthorization());
        UUID actor = actor();
        disabled.scriptCommand(actor, "create", "demo", "JS");
        World.ScriptDraft draft = disabled.openScript(actor, "demo");
        disabled.saveScript(actor, draft.id(), World.ScriptLanguage.JS, "print('old')");
        disabled.scriptCommand(actor, "publish", "demo", "old");
        List<String> before = disabled.scriptCommand(actor, "versions", "demo", "");
        disabled.saveScript(actor, draft.id(), World.ScriptLanguage.LUA, "return 1");
        assertThrowsScriptError(() -> disabled.scriptCommand(actor, "publish", "demo", "new"),
                "requires the Lua runtime");
        disabled.capabilityCommand(disabled.findPersona("Wizard").orElseThrow(), "grant", "Explorer",
                "script.publish_delegated object:#" + draft.id());
        assertThrowsScriptError(() -> disabled.scriptCommand(actor, "publish-delegated", "demo", "new"),
                "requires the Lua runtime");
        assertEquals(before, disabled.scriptCommand(actor, "versions", "demo", ""));
    }

    @Test
    public void luaPublicationRejectsSyntaxErrorsWithoutReplacingRevision() throws Exception {
        String library = System.getProperty("tinymire.lua.testLibrary");
        assumeTrue("Set tinymire.lua.testLibrary for Lua publication", library != null && !library.isBlank());
        loadFixture();
        grantFixtureWizard();
        UUID actor = actor();
        world.scriptCommand(actor, "create", "demo", "LUA");
        World.ScriptDraft draft = world.openScript(actor, "demo");
        world.saveScript(actor, draft.id(), World.ScriptLanguage.LUA, "error('not executed')\n");
        world.scriptCommand(actor, "publish", "demo", "valid");
        List<String> before = world.scriptCommand(actor, "versions", "demo", "");

        String invalid = "local value = 1\nif then\n";
        world.saveScript(actor, draft.id(), World.ScriptLanguage.LUA, invalid);
        assertThrowsScriptError(() -> world.scriptCommand(actor, "publish", "demo", "invalid"),
                "Lua syntax error: script:2:");
        assertEquals(before, world.scriptCommand(actor, "versions", "demo", ""));
        assertEquals(invalid, world.openScript(actor, "demo").source());

        world.capabilityCommand(world.findPersona("Wizard").orElseThrow(), "grant", "Explorer",
                "script.publish_delegated object:#" + draft.id());
        assertThrowsScriptError(() -> world.scriptCommand(actor, "publish-delegated", "demo", "invalid"),
                "Lua syntax error: script:2:");
        assertEquals(before, world.scriptCommand(actor, "versions", "demo", ""));
        world.saveScript(actor, draft.id(), World.ScriptLanguage.LUA, "return 42\n");
        world.scriptCommand(actor, "publish-delegated", "demo", "invalid");
        assertTrue(world.scriptCommand(actor, "versions", "demo", "").getFirst().contains("label=invalid"));
    }

    @Test(timeout = 15000)
    public void editorRetainsPersonaSessionUntilLastConnectionDisconnects() throws Exception {
        loadFixture();
        grantFixtureWizard();
        world.scriptCommand(actor(), "create", "demo", "JS");
        MudServer server = new MudServer(new ServerConfig("127.0.0.1", 0, 3), world);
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
            command(first, "connect Explorer ignored");
            command(second, "connect Explorer ignored");
            send(first, "@program #edit demo\n");
            readUntil(first, "Editing demo. Use .h for help.\r\n");
            send(first, "\t  text  \n..dot\n\"quote\n:colon\n.save\n");
            readUntil(first, "Draft saved.\r\n");
            assertEquals("      text  \n.dot\n\"quote\n:colon\n", world.openScript(actor(), "demo").source());
            send(first, "not saved\n");
            first.shutdownOutput();
            while (first.getInputStream().read() != -1) { }
            send(second, "@program #resume\n");
            readUntil(second, "Resumed editing demo. Use .h for help.\r\n");
            send(second, ".p 1 5\n");
            assertTrue(readUntil(second, "Listed lines 1-5 of 5.\r\n").contains("5: not saved\r\n"));
            second.getOutputStream().write(new byte[] {'b', 'a', 'd', 27, 'x', '\n'});
            second.getOutputStream().flush();
            readUntil(second, "Editor input rejected: line was truncated or contained unsupported characters.\r\n");
            send(second, "x".repeat(4097) + "\n");
            readUntil(second, "Editor input rejected: line was truncated or contained unsupported characters.\r\n");
            send(second, ".abort\n");
            readUntil(second, "Editor aborted; changes since the last save were discarded.\r\n");
            assertEquals("      text  \n.dot\n\"quote\n:colon\n", world.openScript(actor(), "demo").source());
            send(second, "@program #edit demo\n");
            readUntil(second, "Editing demo. Use .h for help.\r\n");
            send(second, "discard on disconnect\n");
            second.shutdownOutput();
            while (second.getInputStream().read() != -1) { }
            try (Socket third = connect(server)) {
                readUntil(third, "Connect with: connect <persona> <password>\r\n");
                command(third, "connect Explorer ignored");
                assertTrue(command(third, "@program #resume").contains("no editor to resume"));
                String published = command(third, "@program #publish demo=v1");
                assertTrue(published.contains("Published revision #"));
                assertTrue(published.contains("Version label: v1\r\n"));
                assertTrue(command(third, "@program #show demo=v1=2 3").contains("2: .dot\r\n3: \"quote"));
                assertTrue(command(third, "@program #drop demo=v1").contains("currently published"));
            }
            assertEquals("      text  \n.dot\n\"quote\n:colon\n", world.openScript(actor(), "demo").source());
        } finally {
            server.close();
            serverThread.join(3000);
        }
        assertFalse(serverThread.isAlive());
        assertEquals(null, failure.get());
    }

    private interface ScriptOperation {
        void run() throws SQLException;
    }

    private static void assertThrowsScriptError(ScriptOperation operation, String message) throws SQLException {
        try {
            operation.run();
            fail("Expected script operation to fail");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage(), expected.getMessage().contains(message));
        }
    }

    private static void send(Socket socket, String text) throws IOException {
        socket.getOutputStream().write(text.getBytes(StandardCharsets.US_ASCII));
        socket.getOutputStream().flush();
    }

    @Test
    public void refusesInvalidAmbiguousAndDeniedMovesWithoutChangingLocation() throws Exception {
        loadFixture();
        assertEquals(DatabaseWorld.MoveResult.NOT_FOUND, world.move(actor(), "unknown").result());
        DatabaseWorld denied = new DatabaseWorld(database, (actor, target, action) -> false);
        assertEquals(DatabaseWorld.MoveResult.DENIED, denied.move(actor(), "north").result());
        assertEquals("Start/Limbo", world.look(actor()).name());
        execute(admin, "DELETE FROM exit_links WHERE exit_id=(SELECT id FROM objects WHERE name='north')");
        assertEquals(DatabaseWorld.MoveResult.UNAVAILABLE, world.move(actor(), "north").result());
        execute(admin, """
            INSERT INTO exit_links (exit_id, destination_kind, link_order)
            SELECT id, 'HOME', 0 FROM objects WHERE name='north';
            INSERT INTO exit_links (exit_id, destination_kind, link_order)
            SELECT id, 'HOME', 1 FROM objects WHERE name='north';
            """);
        assertEquals(DatabaseWorld.MoveResult.UNAVAILABLE, world.move(actor(), "north").result());
        execute(admin, "DELETE FROM exit_links WHERE link_order=1");
        assertEquals(DatabaseWorld.MoveResult.MOVED, world.move(actor(), "north").result());
        assertEquals("Start/Limbo", world.look(actor()).name());
        execute(admin, """
            UPDATE exit_links SET destination_kind='OBJECT',
                destination_id=(SELECT id FROM objects WHERE name='Wizard')
            WHERE exit_id=(SELECT id FROM objects WHERE name='north');
            """);
        assertEquals(DatabaseWorld.MoveResult.UNAVAILABLE, world.move(actor(), "north").result());
        assertEquals("Start/Limbo", world.look(actor()).name());
        execute(admin, """
            BEGIN;
            INSERT INTO objects (object_type, name, owner_id, location_id)
            SELECT 'EXIT', 'north', owner_id, location_id FROM objects WHERE name='north';
            INSERT INTO exits (object_id)
            SELECT id FROM objects WHERE name='north' AND id NOT IN (SELECT object_id FROM exits);
            COMMIT;
            """);
        assertEquals(DatabaseWorld.MoveResult.AMBIGUOUS, world.move(actor(), "north").result());
        assertEquals(List.of("I don't know which one you mean."), world.examine(actor(), "north", ""));
        assertEquals("Start/Limbo", world.look(actor()).name());
    }

    @Test
    public void exitArgumentsRequireScriptLinkOrOwnerManagedBehavior() throws Exception {
        loadFixture();
        UUID explorer = actor();
        UUID wizard = objectId("Wizard");
        UUID north = objectId("north", "Start/Limbo");
        String northRef = "#" + north;
        assertEquals(World.MoveResult.NOT_FOUND, world.move(wizard, "north extra").result());
        assertEquals(World.MoveResult.NOT_FOUND, world.move(wizard, "north ").result());
        assertThrowsScriptError(() -> world.capabilityCommand(explorer, "objectgrant", northRef,
                "exit.accept_arguments *"), "Permission denied");
        execute(admin, "UPDATE objects SET owner_id='" + explorer + "' WHERE id='" + north + "'");
        assertEquals("Flag set.", world.changeFlag(explorer, FlagCommand.parse(northRef + "=HAVEN")));
        assertEquals(World.MoveResult.MOVED, world.move(wizard, "north extra").result());
        execute(admin, "UPDATE objects SET location_id=(SELECT id FROM objects WHERE name='Start/Limbo') WHERE id='" + wizard + "'");
        assertEquals(List.of("Object policy granted."),
                world.capabilityCommand(explorer, "objectgrant", northRef, "exit.accept_arguments *"));
        assertEquals("Flag reset.", world.changeFlag(explorer, FlagCommand.parse(northRef + "=!HAVEN")));
        assertEquals(World.MoveResult.MOVED, world.move(wizard, "north extra").result());
        execute(admin, "UPDATE objects SET location_id=(SELECT id FROM objects WHERE name='Start/Limbo') WHERE id='" + wizard + "'");
        assertEquals(List.of("Object policy revoked."),
                world.capabilityCommand(explorer, "objectrevoke", northRef, "exit.accept_arguments *"));
        assertEquals(World.MoveResult.NOT_FOUND, world.move(wizard, "north extra").result());
        world.changeFlag(explorer, FlagCommand.parse(northRef + "=HAVEN"));
        world.capabilityCommand(explorer, "objectgrant", northRef, "exit.accept_arguments *");
        world.capabilityCommand(explorer, "objectrevoke", northRef, "exit.accept_arguments *");
        assertEquals(World.MoveResult.MOVED, world.move(wizard, "north extra").result());
        execute(admin, "UPDATE objects SET location_id=(SELECT id FROM objects WHERE name='Start/Limbo') WHERE id='" + wizard + "'");
        assertThrowsScriptError(() -> world.capabilityCommand(explorer, "objectgrant", northRef,
                "exit.accept_arguments Explorer"), "public principal");
        assertThrowsScriptError(() -> world.capabilityCommand(wizard, "grant", "Explorer",
                "exit.accept_arguments object:" + northRef), "object policy");
        assertEquals(World.MoveResult.NOT_FOUND, world.move(wizard, "northern").result());
    }

    @Test
    public void exitMatchingOrdersPriorityThenLengthThenLocation() throws Exception {
        loadFixture();
        UUID explorer = actor();
        UUID wizard = objectId("Wizard");
        UUID start = objectId("Start/Limbo");
        UUID global = objectId("Global Environment");
        UUID garden = objectId("Garden");
        UUID lost = objectId("Lost and Found");
        execute(admin, """
            INSERT INTO objects (object_type, name, owner_id, location_id, flags) VALUES
                ('EXIT', 'x;x short', '%s', '%s', ARRAY['HAVEN']::object_flag_enum[]),
                ('EXIT', 'x y', '%s', '%s', ARRAY['HAVEN']::object_flag_enum[]);
            INSERT INTO exits (object_id) SELECT id FROM objects WHERE name IN ('x;x short', 'x y');
            INSERT INTO exit_links (exit_id, destination_kind, destination_id, link_order)
              SELECT id, 'OBJECT', CASE WHEN name='x y' THEN '%s'::uuid ELSE '%s'::uuid END, 0
              FROM objects WHERE name IN ('x;x short', 'x y');
            """.formatted(wizard, global, wizard, start, lost, garden));
        UUID shortExit = objectId("x;x short");
        UUID longExit = objectId("x y");
        assertEquals(World.MoveResult.MOVED, world.move(explorer, "x y z").result());
        assertEquals("Lost and Found", world.look(explorer).name());
        execute(admin, "UPDATE objects SET location_id='" + start + "' WHERE id='" + explorer + "'");
        grantCapability(shortExit, "exit.dispatch_priority");
        assertEquals(World.MoveResult.MOVED, world.move(explorer, "x y z").result());
        assertEquals("Garden", world.look(explorer).name());
        execute(admin, "UPDATE objects SET location_id='" + start + "' WHERE id='" + explorer + "'");
        grantCapability(longExit, "exit.dispatch_priority");
        assertEquals(World.MoveResult.MOVED, world.move(explorer, "x y z").result());
        assertEquals("Lost and Found", world.look(explorer).name());
        execute(admin, "UPDATE objects SET location_id='" + start + "' WHERE id='" + explorer + "'");
        assertEquals(World.MoveResult.MOVED, world.move(explorer, "x short more").result());
        assertEquals("Garden", world.look(explorer).name());
        execute(admin, """
            UPDATE objects SET location_id=CASE WHEN id='%s' THEN '%s'::uuid ELSE '%s'::uuid END
            WHERE id IN ('%s', '%s');
            UPDATE objects SET location_id='%s' WHERE id='%s';
            """.formatted(shortExit, start, global, shortExit, longExit, start, explorer));
        assertEquals(World.MoveResult.MOVED, world.move(explorer, "x y z").result());
        assertEquals("Lost and Found", world.look(explorer).name());
        execute(admin, """
            UPDATE objects SET location_id='%s' WHERE id='%s';
            INSERT INTO objects (object_type, name, owner_id, location_id, flags)
            VALUES ('EXIT', 'x y z', '%s', '%s', ARRAY['HAVEN']::object_flag_enum[]);
            INSERT INTO exits (object_id) SELECT id FROM objects WHERE name='x y z';
            """.formatted(start, explorer, wizard, start));
        grantCapability(objectId("x y z"), "exit.dispatch_priority");
        assertEquals(World.MoveResult.UNAVAILABLE, world.move(explorer, "x y z extra").result());
    }

    @Test
    public void exitSearchUsesPriorityPassParentChainAndOptInRandomAmbiguity() throws Exception {
        loadFixture();
        UUID explorer = actor();
        UUID start = objectId("Start/Limbo");
        UUID garden = objectId("Garden");
        UUID global = objectId("Global Environment");
        UUID lost = objectId("Lost and Found");
        UUID wizard = objectId("Wizard");

        execute(admin, """
            INSERT INTO objects (object_type, name, owner_id, location_id)
            VALUES ('EXIT', 'north', '%s', '%s');
            INSERT INTO exits (object_id) SELECT id FROM objects
            WHERE name='north' AND location_id='%s';
            INSERT INTO exit_links (exit_id, destination_kind, destination_id, link_order)
            SELECT id, 'OBJECT', '%s', 0 FROM objects WHERE name='north' AND location_id='%s';
            """.formatted(wizard, global, global, lost, global));
        assertEquals(DatabaseWorld.MoveResult.MOVED, world.move(explorer, "north").result());
        assertEquals("Garden", world.look(explorer).name());

        execute(admin, "UPDATE objects SET location_id='" + start + "' WHERE id='" + explorer + "'");
        grantCapability(objectId("north", "Global Environment"), "exit.dispatch_priority");
        assertEquals(DatabaseWorld.MoveResult.MOVED, world.move(explorer, "north").result());
        assertEquals("Lost and Found", world.look(explorer).name());

        execute(admin, "UPDATE objects SET location_id='" + start + "' WHERE id='" + explorer + "'");
        grantCapability(objectId("north", "Start/Limbo"), "exit.dispatch_priority");
        assertEquals(DatabaseWorld.MoveResult.MOVED, world.move(explorer, "north").result());
        assertEquals("Garden", world.look(explorer).name());

        execute(admin, """
            INSERT INTO objects (object_type, name, owner_id, location_id)
            VALUES ('EXIT', 'inherited', '%s', '%s');
            INSERT INTO exits (object_id) SELECT id FROM objects
            WHERE name='inherited' AND location_id='%s';
            INSERT INTO exit_links (exit_id, destination_kind, destination_id, link_order)
            SELECT id, 'OBJECT', '%s', 0 FROM objects WHERE name='inherited' AND location_id='%s';
            INSERT INTO objects (object_type, name, owner_id, location_id)
            VALUES ('EXIT', 'world', '%s', '%s');
            INSERT INTO exits (object_id) SELECT id FROM objects
            WHERE name='world' AND location_id='%s';
            INSERT INTO exit_links (exit_id, destination_kind, destination_id, link_order)
            SELECT id, 'OBJECT', '%s', 0 FROM objects WHERE name='world' AND location_id='%s';
            """.formatted(wizard, start, start, lost, start, wizard, global, global, lost, global));
        assertEquals(DatabaseWorld.MoveResult.MOVED, world.move(explorer, "inherited").result());
        assertEquals("Lost and Found", world.look(explorer).name());
        execute(admin, "UPDATE objects SET location_id='" + start + "' WHERE id='" + explorer + "'");
        assertEquals(DatabaseWorld.MoveResult.MOVED, world.move(explorer, "world").result());
        assertEquals("Lost and Found", world.look(explorer).name());

        execute(admin, "UPDATE objects SET location_id='" + start + "' WHERE id='" + explorer + "'");
        execute(admin, """
            INSERT INTO objects (object_type, name, owner_id, location_id)
            VALUES ('EXIT', 'twist', '%s', '%s');
            INSERT INTO exits (object_id) SELECT id FROM objects
            WHERE name='twist' AND location_id='%s' AND id NOT IN (SELECT object_id FROM exits);
            INSERT INTO exit_links (exit_id, destination_kind, destination_id, link_order)
            SELECT id, 'OBJECT', '%s', 0 FROM objects
            WHERE name='twist' AND location_id='%s' AND NOT EXISTS (
                SELECT 1 FROM exit_links link WHERE link.exit_id=objects.id);
            INSERT INTO objects (object_type, name, owner_id, location_id)
            VALUES ('EXIT', 'twist', '%s', '%s');
            INSERT INTO exits (object_id) SELECT id FROM objects
            WHERE name='twist' AND location_id='%s' AND id NOT IN (SELECT object_id FROM exits);
            INSERT INTO exit_links (exit_id, destination_kind, destination_id, link_order)
            SELECT id, 'OBJECT', '%s', 0 FROM objects
            WHERE name='twist' AND location_id='%s' AND NOT EXISTS (
                SELECT 1 FROM exit_links link WHERE link.exit_id=objects.id);
            """.formatted(wizard, start, start, garden, start,
                    wizard, start, start, lost, start));
        assertEquals(DatabaseWorld.MoveResult.AMBIGUOUS, world.move(explorer, "twist").result());
        grantCapability(start, "room.randomize_exit_ambiguity");
        assertEquals(DatabaseWorld.MoveResult.MOVED, world.move(explorer, "twist").result());
        assertTrue(List.of("Garden", "Lost and Found").contains(world.look(explorer).name()));
    }

    @Test(timeout = 15000)
    public void socketLookAndMovementPersistAcrossConnections() throws Exception {
        loadFixture();
        String roomId;
        try (Statement query = admin.createStatement();
                ResultSet rows = query.executeQuery("SELECT id FROM objects WHERE dbref=1")) {
            assertTrue(rows.next());
            roomId = rows.getString(1);
        }
        execute(admin, """
                INSERT INTO object_properties (object_id, prop_path, prop_type, prop_text)
                VALUES ('%s', '/_details/Blue Glass;Window', 'STRING', 'A {add:1,2} pane.'),
                  ('%s', '/_details/hair', 'STRING', 'Blue hair.'),
                  ('%s', '/_/de', 'STRING', '{null:test}');
                """.formatted(roomId, objectId("Wizard"), objectId("Wizard")));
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
                String initial = readUntil(client, "Connect with: connect <persona> <password>\r\n");
                assertTrue(initial.contains("authorization is permissive"));
                readUntil(other, "Connect with: connect <persona> <password>\r\n");
                readUntil(wizard, "Connect with: connect <persona> <password>\r\n");
                assertTrue(command(client, "look").contains("Connect first"));
                assertTrue(command(client, "connect").contains("Usage:"));
                assertTrue(command(client, "connect Explorer").contains("Usage:"));
                assertTrue(command(client, "connect missing ignored").contains("Invalid persona or password"));
                String connected = command(client, "connect explorer ignored");
                assertFalse(connected.contains("Persona:"));
                assertTrue(connected.contains("Start/Limbo"));
                assertTrue(connected.contains("A quiet starting room with a path north."));
                assertFalse(connected.contains("Exits:"));
                assertTrue(command(client, "look at").startsWith("Start/Limbo\r\n"));
                assertTrue(command(client, "lookat").startsWith("Start/Limbo\r\n"));
                assertTrue(command(client, "look me").startsWith("You see nothing special.\r\n"));
                assertTrue(command(client, "read north").startsWith("You see nothing special.\r\n"));
                assertTrue(command(client, "look Wizard").startsWith("You see nothing special.\r\n"));
                String detail = command(client, "look wINdow");
                assertTrue(detail.startsWith("A 3 pane.\r\n"));
                assertFalse(detail.contains("Start/Limbo"));
                assertFalse(detail.contains("Contents:"));
                String personaDetail = command(client, "look at Wizard's HAIR");
                assertTrue(personaDetail.startsWith("Blue hair.\r\n"));
                assertFalse(personaDetail.contains("Carrying:"));
                assertFalse(personaDetail.contains("Start/Limbo"));
                assertTrue(command(client, "look #0").contains("I don't see that here."));
                assertTrue(command(other, "connect Explorer ignored").contains("Start/Limbo"));
                assertTrue(command(wizard, "connect Wizard ignored").contains("Start/Limbo"));
                assertTrue(command(client, "connect Wizard ignored").contains("Already connected"));
                assertTrue(command(client, "examine here").contains("Owner: Wizard"));
                assertTrue(command(client, "ex here").contains("Owner: Wizard"));
                assertTrue(command(client, "@e here").contains("Ambiguous command"));
                assertTrue(command(client, "@ex here").contains("Owner: Wizard"));
                assertTrue(command(client, "examine #1RAL").contains("Owner: Wizard"));
                assertTrue(command(client, "examine #" + roomId).contains("Owner: Wizard"));
                assertTrue(command(client, "examine north").contains("Owner: Wizard"));
                assertTrue(command(client, "@examine #1=/_/**").contains("Owner: Wizard"));
                assertTrue(command(wizard, "examine here=/[abc").contains("Invalid property pattern"));
                String garden = command(client, "north");
                assertTrue(garden.contains("Garden"));
                assertTrue(garden.contains("A small garden."));
                assertTrue(command(other, "look").contains("Garden"));
                assertTrue(command(wizard, "look").contains("Start/Limbo"));
                assertFalse(command(client, "look").contains("Exits:"));
                assertTrue(command(client, "go south").contains("Start/Limbo"));
                assertTrue(command(client, "go north").contains("Garden"));
                assertTrue(command(client, "go nowhere").contains("No such exit"));
                assertTrue(command(client, "frobnicate hello").contains("Unknown command"));
                assertTrue(command(wizard, "@open south;s=#" + objectId("Garden")).contains("Exit created:"));
                assertTrue(command(client, "s").contains("Garden"));
                String openedLook = command(wizard, "@open look=#" + objectId("Garden"));
                assertTrue("Unexpected @open response: " + openedLook, openedLook.contains("Exit created:"));
                assertTrue(command(client, "look").contains("Garden"));
                assertTrue(command(client, "go south").contains("Start/Limbo"));
                assertTrue(command(client, "look").contains("Start/Limbo"));
                assertTrue(world.capabilityCommand(objectId("Wizard"), "grant", reference("look"),
                        "exit.override_builtin global").contains("Capability granted."));
                assertTrue(command(client, "look").contains("Garden"));
                assertTrue(command(client, "go south").contains("Start/Limbo"));
                assertTrue(command(client, "north").contains("Garden"));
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
                readUntil(client, "Connect with: connect <persona> <password>\r\n");
                assertTrue(command(client, "connect Explorer ignored").contains("Garden"));
                assertTrue(command(client, "go south").contains("Start/Limbo"));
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
        loadFixture();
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
            readUntil(client, "Connect with: connect <persona> <password>\r\n");
            assertTrue(command(client, "@set here=x:y").contains("Connect first"));
            command(client, "connect Wizard ignored");
            assertTrue(command(client, "@set me=BUILDER").contains("Flag set."));
            assertTrue(command(client, "@set me=!BUILDER").contains("Flag reset."));
            assertTrue(command(client, "@set me=NOT_A_FLAG").contains("Invalid flag: Unknown flag."));
            assertTrue(command(client, "@reg #me here=room-test").contains("Property set."));
            assertTrue(command(client, "examine $room-test").contains("Start/Limbo"));
            assertTrue(command(client, "@se here=Sample//Name/:  text:=  ").contains("Property set."));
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
                    "@propset here=dbref:reference:#999", "@propset here=lock:x:me")) {
                assertTrue(invalid, command(client, invalid).contains("Invalid property:"));
            }
            assertTrue(command(client, "@set here=WIZARD").contains("Invalid flag: That flag requires a persona or script."));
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
            command(client, "@set here=/_/de:");
            command(client, "@set here=/_/DE:Changed room");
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

    @Test(timeout = 15000)
    public void socketMessageSettersUsePropertyPermissionsAndSetSemantics() throws Exception {
        loadFixture();
        MudServer server = new MudServer(new ServerConfig("127.0.0.1", 0, 2), world);
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread serverThread = new Thread(() -> {
            try {
                server.serve();
            } catch (Throwable e) {
                failure.set(e);
            }
        });
        serverThread.start();
        try (Socket client = connect(server); Socket wizard = connect(server)) {
            readUntil(client, "Connect with: connect <persona> <password>\r\n");
            readUntil(wizard, "Connect with: connect <persona> <password>\r\n");
            assertTrue(command(client, "@describe me=text").contains("Connect first"));
            command(client, "connect Explorer ignored");
            command(wizard, "connect Wizard ignored");
            String[][] setters = {
                {"@describe", "de"}, {"@rdescribe", "rde"}, {"@success", "sc"}, {"@osuccess", "osc"},
                {"@fail", "fl"}, {"@ofail", "ofl"}, {"@drop", "dr"}, {"@odrop", "odr"}
            };
            for (String[] setter : setters) {
                String verb = setter[0];
                String path = "/_/" + setter[1];
                assertTrue(verb, command(client, verb + " here=denied").contains("Permission denied."));
                assertTrue(verb, command(client, verb + " me=  text:=  ").contains("Property set."));
                assertTrue(verb, command(client, "ex me=" + path).contains("str " + path + ":  text:=  \r\n"));
                assertTrue(verb, command(client, verb + " me").contains("Invalid property:"));
                assertTrue(verb, command(client, verb + " =text").contains("Invalid property:"));
                assertTrue(command(client, "@set me=" + path + "/child:child").contains("Property set."));
                assertTrue(verb, command(client, verb + " me=").contains("Property tree removed."));
                assertTrue(command(client, "ex me=" + path + "/**").contains("0 properties listed."));
            }
            assertTrue(command(client, "@s me=text").contains("Ambiguous command"));
            assertTrue(command(client, "@d me=text").contains("Ambiguous command"));
            assertTrue(command(client, "@o me=text").contains("Ambiguous command"));
            assertTrue(command(client, "@r me=text").contains("Ambiguous command"));
            for (String alias : List.of("@reg", "@regi", "@regis", "@regist", "@registe", "@register")) {
                assertTrue(alias, command(wizard, alias + " #me here=room-test").contains("Property set."));
            }
            assertTrue(command(client, "@rdes me=remote {add:1,2}").contains("Property set."));
            assertTrue(command(client, "ex me").contains("Remote description: remote {add:1,2}"));
            assertTrue(command(client, "@rdescribe me=^42").contains("Property set."));
            assertTrue(command(client, "ex me").contains("Remote description property is not a string."));
            assertTrue(command(client, "@SUCC me=^42").contains("Property set."));
            assertTrue(command(client, "ex me=/_/sc").contains("int /_/sc:42"));
            assertTrue(command(wizard, "@set here=/_/desc:Obsolete description").contains("Property set."));
            assertTrue(command(wizard, "@des here=Changed room").contains("Property set."));
            assertTrue(command(client, "look").contains("Changed room"));
            assertFalse(command(client, "look").contains("Obsolete description"));
            assertTrue(command(wizard, "ex here").contains("Changed room"));
            assertFalse(command(wizard, "ex here").contains("Obsolete description"));
            assertTrue(command(wizard, "@describe here=").contains("Property tree removed."));
            assertFalse(command(client, "look").contains("Changed room"));
            assertFalse(command(client, "look").contains("Obsolete description"));
        } finally {
            server.close();
            serverThread.join(3000);
        }
        assertFalse(serverThread.isAlive());
        assertEquals(null, failure.get());
    }

    @Test
    public void homeMovesOnlyThePersonaAndDoesNotRequireTeleportPermission() throws Exception {
        loadFixture();
        UUID wizard = objectId("Wizard");
        UUID explorer = actor();
        UUID start = objectId("Start/Limbo");
        UUID garden = objectId("Garden");
        world.capabilityCommand(wizard, "grant", "Explorer", "build.create global");
        world.build(explorer, "@create", "Keepsake");
        UUID keepsake = objectId("Keepsake");
        world.build(wizard, "@link", "#" + keepsake + "=#" + garden);
        world.build(explorer, "@create", "Nested keepsake");
        UUID nested = objectId("Nested keepsake");
        world.build(wizard, "@teleport", "#" + nested + "=#" + keepsake);
        world.build(explorer, "@action", "carried-action=me");
        UUID action = objectId("carried-action");
        assertEquals(World.MoveResult.MOVED, world.move(explorer, "north").result());
        DatabaseAuthorization policy = new DatabaseAuthorization();
        assertFalse(policy.hasCapability(admin, explorer, "teleport.destination", garden));
        World.HomeMove move = world.goHome(explorer);
        World.RoomAudience departure = move.departure();
        assertEquals(garden, departure.room());
        assertEquals("Explorer", departure.speaker());
        assertEquals(List.of(explorer), departure.recipients());
        assertEquals(start, move.arrival().room());
        assertTrue(move.arrival().recipients().contains(explorer));
        assertEquals("Start/Limbo", world.look(explorer).name());
        ObjectInformation info = new ObjectInformation(admin, policy, explorer, explorer);
        assertEquals(explorer.toString(), info.read(keepsake, ObjectInformation.Operation.LOCATION).orElseThrow().value());
        assertEquals(garden.toString(), info.read(keepsake, ObjectInformation.Operation.HOME).orElseThrow().value());
        assertEquals(keepsake.toString(), info.read(nested, ObjectInformation.Operation.LOCATION).orElseThrow().value());
        assertEquals(explorer.toString(), info.read(action, ObjectInformation.Operation.LOCATION).orElseThrow().value());
        assertEquals(start, world.goHome(explorer).departure().room());
        assertEquals("Start/Limbo", world.look(explorer).name());

        assertEquals(World.MoveResult.MOVED, world.move(explorer, "north").result());
        DatabaseWorld denied = new DatabaseWorld(database,
                (subject, target, operation) -> !operation.equals("move"));
        assertEquals("Permission denied.",
                assertThrows(IllegalArgumentException.class, () -> denied.goHome(explorer)).getMessage());
        assertEquals("Garden", world.look(explorer).name());
        DatabaseWorld filteredArrival = new DatabaseWorld(database,
                (subject, target, operation) -> !operation.equals("receive_room_message") || !target.equals(wizard));
        assertFalse(filteredArrival.goHome(explorer).arrival().recipients().contains(wizard));
        assertEquals(World.MoveResult.MOVED, world.move(explorer, "north").result());
        DatabaseWorld deniedArrival = new DatabaseWorld(database,
                (subject, target, operation) -> !operation.equals("send_room_message") || !target.equals(start));
        assertEquals("Permission denied.",
                assertThrows(IllegalArgumentException.class, () -> deniedArrival.goHome(explorer)).getMessage());
        assertEquals("Garden", world.look(explorer).name());
        execute(admin, "UPDATE personas SET home_id='" + keepsake + "' WHERE object_id='" + explorer + "'");
        assertEquals("Your home is not a room.",
                assertThrows(IllegalArgumentException.class, () -> world.goHome(explorer)).getMessage());
        assertEquals("Garden", world.look(explorer).name());
    }

    @Test(timeout = 15000)
    public void socketHomeSendsExactMessagesToTheDepartingRoomAndAllPersonaSessions() throws Exception {
        loadFixture();
        execute(admin, """
                WITH new_persona AS (
                    INSERT INTO objects (object_type, name, owner_id, location_id)
                    SELECT 'PERSONA', 'HomeWitness', owner_id, location_id FROM objects WHERE name='Explorer'
                    RETURNING id, location_id
                )
                INSERT INTO personas (object_id, home_id) SELECT id, location_id FROM new_persona
                """);
        MudServer server = new MudServer(new ServerConfig("127.0.0.1", 0, 5), world);
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread serverThread = new Thread(() -> {
            try {
                server.serve();
            } catch (Throwable e) {
                failure.set(e);
            }
        });
        serverThread.start();
        try (Socket sender = connect(server); Socket samePersona = connect(server);
                Socket sourceWitness = connect(server); Socket destinationWitness = connect(server);
                Socket secondDestination = connect(server)) {
            for (Socket client : List.of(sender, samePersona, sourceWitness, destinationWitness, secondDestination)) {
                readUntil(client, "Connect with: connect <persona> <password>\r\n");
            }
            command(sender, "connect Explorer ignored");
            command(samePersona, "connect Explorer ignored");
            command(sourceWitness, "connect Wizard ignored");
            command(destinationWitness, "connect HomeWitness ignored");
            command(secondDestination, "connect HomeWitness ignored");
            command(sender, "go north");
            command(sourceWitness, "go north");
            String messages = "There's no place like home...\r\n".repeat(3) + "You wake up back home.\r\n";
            String response = command(sender, "home");
            assertTrue(response.startsWith(messages));
            assertTrue(response.contains("Start/Limbo"));
            assertEquals(3, response.lines().filter(line -> line.equals("There's no place like home...")).count());
            assertFalse(response.contains("Explorer goes home."));
            assertFalse(response.contains("Explorer has come home."));
            assertEquals(messages, readUntil(samePersona, "You wake up back home.\r\n"));
            assertEquals("Explorer goes home.\r\n", readUntil(sourceWitness, "Explorer goes home.\r\n"));
            assertEquals("Explorer has come home.\r\n", readUntil(destinationWitness, "Explorer has come home.\r\n"));
            assertEquals("Explorer has come home.\r\n", readUntil(secondDestination, "Explorer has come home.\r\n"));
            assertFalse(command(sourceWitness, "help").contains("home..."));
            assertFalse(command(sourceWitness, "help").contains("Explorer has come home."));
            assertFalse(command(destinationWitness, "help").contains("Explorer goes home."));
            assertTrue(command(samePersona, "look").contains("Start/Limbo"));
            response = command(sender, "home");
            assertTrue(response.startsWith(messages));
            assertFalse(response.contains("Explorer has come home."));
            assertEquals(messages, readUntil(samePersona, "You wake up back home.\r\n"));
            String sameRoomMessages = "Explorer goes home.\r\nExplorer has come home.\r\n";
            assertEquals(sameRoomMessages, readUntil(destinationWitness, "Explorer has come home.\r\n"));
            assertEquals(sameRoomMessages, readUntil(secondDestination, "Explorer has come home.\r\n"));
            execute(admin, "UPDATE personas SET home_id=(SELECT id FROM objects WHERE name='Explorer')"
                    + " WHERE object_id=(SELECT id FROM objects WHERE name='Explorer')");
            String rejected = command(sender, "home");
            assertTrue(rejected.contains("Unable to go home: Your home is not a room."));
            assertFalse(rejected.contains("There's no place like home..."));
            String afterFailure = command(destinationWitness, "help");
            assertFalse(afterFailure.contains("Explorer goes home."));
            assertFalse(afterFailure.contains("Explorer has come home."));
            assertFalse(command(secondDestination, "help").contains("Explorer has come home."));
            assertFalse(command(samePersona, "help").contains("You wake up back home."));
        } finally {
            server.close();
            serverThread.join(3000);
        }
        assertFalse(serverThread.isAlive());
        assertEquals(null, failure.get());
    }

    @Test(timeout = 15000)
    public void socketRoomMessagesReachAllPersonaConnectionsAndStayInRoom() throws Exception {
        loadFixture();
        MudServer server = new MudServer(new ServerConfig("127.0.0.1", 0, 4), world);
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread serverThread = new Thread(() -> {
            try {
                server.serve();
            } catch (Throwable e) {
                failure.set(e);
            }
        });
        serverThread.start();
        try (Socket sender = connect(server); Socket samePersona = connect(server);
                Socket other = connect(server); Socket unconnected = connect(server)) {
            for (Socket client : List.of(sender, samePersona, other, unconnected)) {
                readUntil(client, "Connect with: connect <persona> <password>\r\n");
            }
            command(sender, "connect Explorer ignored");
            command(samePersona, "connect Explorer ignored");
            command(other, "connect Wizard ignored");
            assertTrue(command(unconnected, "say hello").contains("Connect first"));
            String text = "a".repeat(3000);
            assertTrue(command(sender, "say " + text).contains("You say, \"" + text + "\""));
            assertTrue(readUntil(samePersona, "You say, \"" + text + "\"\r\n").contains("You say, \"" + text + "\""));
            assertTrue(readUntil(other, "Explorer says, \"" + text + "\"\r\n").contains("Explorer says, \"" + text + "\""));
            assertTrue(command(other, "pose waves.").contains("You waves."));
            assertTrue(readUntil(sender, "Wizard waves.\r\n").contains("Wizard waves."));
            assertTrue(readUntil(samePersona, "Wizard waves.\r\n").contains("Wizard waves."));
            assertTrue(command(other, "go north").contains("Garden"));
            assertTrue(command(sender, "say private-to-room").contains("You say, \"private-to-room\""));
            assertTrue(readUntil(samePersona, "You say, \"private-to-room\"\r\n").contains("You say, \"private-to-room\""));
            assertFalse(command(other, "look").contains("private-to-room"));
            assertFalse(command(unconnected, "help").contains("private-to-room"));
        } finally {
            server.close();
            serverThread.join(3000);
        }
        assertFalse(serverThread.isAlive());
        assertEquals(null, failure.get());
    }

    @Test
    public void messagingValidatesFormattingAndAppliesAuthorization() throws Exception {
        loadFixture();
        UUID actor = actor();
        UUID wizard = world.findPersona("Wizard").orElseThrow();
        List<OutboundMessage> sender = new java.util.ArrayList<>();
        List<OutboundMessage> other = new java.util.ArrayList<>();
        MessagingService service = new MessagingService(world);
        MessagingService.Recipient senderSession = sender::add;
        MessagingService.Recipient otherSession = other::add;
        service.register(actor, senderSession);
        service.register(wizard, otherSession);
        service.room(actor, new MessagingService.Text("You wave.", "Explorer waves."));
        assertEquals(new OutboundMessage(OutboundMessage.Kind.ROOM, actor, "You wave."), sender.getFirst());
        assertEquals(new OutboundMessage(OutboundMessage.Kind.ROOM, actor, "Explorer waves."), other.getFirst());
        for (MessagingService.Text invalid : List.of(
                new MessagingService.Text("You wave.", "Someone waves."),
                new MessagingService.Text("You wave.", "ExplorerFake waves."),
                new MessagingService.Text("You\nwave.", "Explorer waves."),
                new MessagingService.Text("You wave.", "Explorer waves.\u2028Someone speaks."),
                new MessagingService.Text("You wave.", "Explorer waves.\u001b[0m"))) {
            try {
                service.room(actor, invalid);
                fail("Invalid message must not be delivered");
            } catch (IllegalArgumentException expected) {
                assertFalse(expected.getMessage().isEmpty());
            }
        }
        assertEquals(1, sender.size());
        assertEquals(1, other.size());
        service.notify(actor, wizard, "Direct notification");
        assertEquals(new OutboundMessage(OutboundMessage.Kind.DIRECT, null, "Direct notification"), other.getLast());
        service.unregister(wizard, otherSession);
        service.notify(actor, wizard, "Offline notification");
        assertEquals(2, other.size());

        DatabaseWorld restricted = new DatabaseWorld(database, (subject, target, action) ->
                !action.equals("notify") && (!action.equals("receive_room_message") || !target.equals(wizard)));
        MessagingService filtered = new MessagingService(restricted);
        filtered.register(actor, senderSession);
        filtered.register(wizard, otherSession);
        filtered.room(actor, new MessagingService.Text("You nod.", "Explorer nods."));
        assertEquals(2, sender.size());
        assertEquals(2, other.size());
        try {
            filtered.notify(actor, wizard, "Denied");
            fail("Denied notifications must not be delivered");
        } catch (IllegalArgumentException expected) {
            assertEquals("Permission denied.", expected.getMessage());
        }
        assertEquals(2, other.size());
        DatabaseWorld receiveDenied = new DatabaseWorld(database,
                (subject, target, action) -> !action.equals("receive_notification"));
        try {
            new MessagingService(receiveDenied).notify(actor, wizard, "Denied");
            fail("Denied receipt must not be delivered");
        } catch (IllegalArgumentException expected) {
            assertEquals("Permission denied.", expected.getMessage());
        }
        DatabaseWorld denied = new DatabaseWorld(database,
                (subject, target, action) -> !action.equals("send_room_message"));
        try {
            new MessagingService(denied).room(actor, new MessagingService.Text("You wave.", "Explorer waves."));
            fail("Denied room messages must not be delivered");
        } catch (IllegalArgumentException expected) {
            assertEquals("Permission denied.", expected.getMessage());
        }
    }

    @Test
    public void propertyAuthorizationReceivesThePathAndOperation() throws Exception {
        loadFixture();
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
        DatabaseWorld denied = new DatabaseWorld(database, policy);
        for (String input : List.of("here=foo:value", "here=foo:", "here=:clear")) {
            assertEquals("Permission denied.", denied.changeProperty(actor, PropertyCommand.parse(input, false)));
        }
        assertEquals("Permission denied.",
                denied.changeProperty(actor, PropertyCommand.parse("here=clear:foo", true)));
        assertEquals(List.of("/foo:set_property", "/foo:delete_property_tree",
                ":clear_properties", "/foo:delete_property_value"), requests);
        assertEquals(List.of("Owner: Wizard"), world.examine(actor, "here", "/foo/**"));
    }

    @Test
    public void objectSearchScopesIncludeOwnedGroupsButNotAccountsAltsOrMembership() throws Exception {
        loadFixture();
        UUID wizard = objectId("Wizard");
        UUID explorer = actor();
        world.capabilityCommand(wizard, "grant", "Explorer", "build.create global");
        world.build(explorer, "@create", "ScopeItem personal");
        world.build(wizard, "@create", "ScopeItem wizard");
        execute(admin, """
                WITH created AS (
                    INSERT INTO objects (object_type, name, owner_id)
                    VALUES ('GROUP', 'SearchGroup', '%s'), ('GROUP', 'OtherSearchGroup', '%s') RETURNING id
                ) INSERT INTO groups (object_id) SELECT id FROM created;
                WITH created AS (
                    INSERT INTO objects (object_type, name, owner_id, location_id)
                    SELECT 'PERSONA', 'SearchAlt', owner_id, location_id FROM objects WHERE id='%s'
                    RETURNING id, location_id
                ) INSERT INTO personas (object_id, home_id) SELECT id, location_id FROM created;
                WITH created AS (
                    INSERT INTO objects (object_type, name, owner_id, location_id)
                    SELECT 'THING', 'ScopeItem ' || name, id, '%s' FROM objects
                    WHERE name IN ('SearchGroup', 'OtherSearchGroup', 'SearchAlt') RETURNING id
                ) INSERT INTO things (object_id, home_id) SELECT id, '%s' FROM created;
                INSERT INTO group_members (group_id, persona_id)
                    SELECT id, '%s' FROM objects WHERE name='OtherSearchGroup';
                """.formatted(explorer, wizard, explorer, wizard, objectId("Garden"), explorer));
        assertEquals(4, world.listObjects(explorer, "@find", "ScopeItem=T").size());
        assertEquals(List.of("***End of List***", "2 objects found."),
                world.listObjects(explorer, "@owned", "=T=count"));
        assertEquals(List.of("***End of List***", "5 objects found."),
                world.listObjects(wizard, "@find", "ScopeItem=T=count"));
        assertEquals(List.of("***End of List***", "2 objects found."),
                world.listObjects(wizard, "@owned", "Explorer=T=count"));
        assertEquals(List.of("***End of List***", "1 objects found."),
                world.listObjects(explorer, "@owned", "#" + objectId("SearchGroup") + "=T=count"));
        assertSearchRejected(explorer, "@owned", "Wizard", "Permission denied");
        assertSearchRejected(explorer, "@owned", "#" + objectId("OtherSearchGroup"), "Permission denied");
        assertSearchRejected(wizard, "@owned", "#3", "I don't see that here");
        world.changeFlag(wizard, FlagCommand.parse("me=QUELL"));
        assertEquals(List.of("***End of List***", "2 objects found."),
                world.listObjects(wizard, "@find", "ScopeItem=T=count"));
        assertSearchRejected(wizard, "@owned", "Explorer", "Permission denied");
    }

    @Test
    public void objectSearchSharesWildcardsFlagLinkFiltersAndOutputModes() throws Exception {
        loadFixture();
        UUID wizard = objectId("Wizard");
        world.build(wizard, "@dig", "Search room");
        UUID room = objectId("Search room");
        for (String name : List.of("Search red apple", "Search blue apple", "Search redwood",
                "Search path/needle", "Search star*literal")) {
            world.build(wizard, "@create", name);
        }
        world.changeFlag(wizard, FlagCommand.parse("Search red apple=DARK"));
        world.scriptCommand(wizard, "create", "Search program", "JS");
        world.build(wizard, "@open", "Search gate=#" + room);
        world.build(wizard, "@open", "Search free");
        world.build(wizard, "@open", "Search multi=HOME;#" + room);
        world.build(wizard, "@action", "Search carried=me");
        world.build(wizard, "@link", "Search carried=HOME");
        assertEquals(List.of("***End of List***", "2 objects found."),
                world.listObjects(wizard, "@find", "SEARCH {red|blue} apple=T=count"));
        List<String> blue = world.listObjects(wizard, "@find", "Search [bg]*=T!D");
        assertEquals(3, blue.size());
        assertTrue(blue.getFirst().startsWith("Search blue apple("));
        assertEquals("1 objects found.", world.listObjects(wizard, "@find", "path/?eedle=T=count").getLast());
        assertEquals("1 objects found.", world.listObjects(wizard, "@find", "star\\*literal=T=count").getLast());
        List<String> linked = world.listObjects(wizard, "@find", "Search=E!U=links");
        assertEquals("3 objects found.", linked.getLast());
        assertTrue(linked.stream().anyMatch(line -> line.startsWith("Search gate(") && line.contains("Search room(")));
        assertTrue(linked.stream().anyMatch(line -> line.contains("*METALINKED*")));
        assertTrue(linked.stream().anyMatch(line -> line.contains("*HOME*")));
        List<String> unlinked = world.listObjects(wizard, "@find", "Search=EU=li");
        assertEquals("1 objects found.", unlinked.getLast());
        assertTrue(unlinked.getFirst().contains("*UNLINKED*"));
        assertTrue(world.listObjects(wizard, "@find", "Search=FU=links").getFirst().endsWith("N/A"));
        assertTrue(world.listObjects(wizard, "@find", "Search=F=owners").getFirst().contains("Wizard("));
        assertTrue(world.listObjects(wizard, "@find", "Search=T=locations").getFirst().contains("Wizard("));
        assertTrue(world.listObjects(wizard, "@find", "Wizard=P=owners").getFirst().endsWith("(account hidden)"));
        assertEquals("1 objects found.", world.listObjects(wizard, "@find", "Search=RU=count").getLast());
        world.build(wizard, "@link", "#" + room + "=#" + objectId("Garden"));
        List<String> dropto = world.listObjects(wizard, "@find", "Search=R!U=links");
        assertEquals("1 objects found.", dropto.getLast());
        assertTrue(dropto.getFirst().contains("Garden("));
        world.build(wizard, "@open", "Search account-link");
        execute(admin, "INSERT INTO exit_links (exit_id, destination_id, link_order)"
                + " SELECT '" + objectId("Search account-link") + "', id, 0 FROM objects WHERE dbref=3");
        assertTrue(world.listObjects(wizard, "@find", "Search account-link=E=links")
                .getFirst().endsWith("(account hidden)"));
        assertSearchRejected(wizard, "@find", "[unclosed", "Invalid object-name pattern");
    }

    @Test
    public void contentsIncludesRoomsAndActionsWhileEntrancesUsesExplicitLinksOnce() throws Exception {
        loadFixture();
        UUID wizard = objectId("Wizard");
        UUID explorer = actor();
        world.build(wizard, "@dig", "Search destination");
        UUID target = objectId("Search destination");
        world.build(wizard, "@dig", "Search child=#" + target);
        world.build(wizard, "@dig", "Search dropto");
        world.build(wizard, "@link", reference("Search dropto") + "=#" + target);
        world.build(wizard, "@create", "Search homed");
        world.build(wizard, "@link", "Search homed=#" + target);
        world.build(wizard, "@link", "Explorer=#" + target);
        world.build(wizard, "@open", "Search repeated=#" + target + ";#" + target);
        world.build(wizard, "@open", "Search symbolic=HOME");
        world.build(wizard, "@create", "Search contained");
        world.build(wizard, "@create", "Search nested");
        world.build(wizard, "@teleport", "Search nested=Search contained");
        world.build(wizard, "@teleport", "Search contained=#" + target);
        world.build(wizard, "@action", "Search attached=#" + target);
        List<String> contents = world.listObjects(wizard, "@contents", "#" + target);
        assertEquals("3 objects found.", contents.getLast());
        assertTrue(contents.get(0).startsWith("Search contained("));
        assertTrue(contents.get(1).startsWith("Search child("));
        assertTrue(contents.get(2).startsWith("Search attached("));
        assertEquals("1 objects found.", world.listObjects(wizard, "@contents", "#" + target + "=R=count").getLast());
        List<String> entrances = world.listObjects(wizard, "@entrances", "#" + target);
        assertEquals("4 objects found.", entrances.getLast());
        for (String name : List.of("Search homed(", "Explorer(", "Search repeated(", "Search dropto(")) {
            assertEquals(1, entrances.stream().filter(line -> line.startsWith(name)).count());
        }
        assertSearchRejected(explorer, "@contents", "#" + target, "Permission denied");
        world.capabilityCommand(wizard, "objectgrant", "#" + target, "object.read_relationships Explorer");
        assertSearchRejected(explorer, "@entrances", "#" + target, "Permission denied");
        world.build(wizard, "@teleport", "#" + target);
        assertEquals(contents, world.listObjects(wizard, "@contents", "=!P"));
    }

    @Test
    public void searchFiltersAndColumnsCannotExposeUnreadableObjectMetadata() throws Exception {
        loadFixture();
        UUID wizard = objectId("Wizard");
        UUID explorer = actor();
        world.build(wizard, "@dig", "Search private target");
        UUID target = objectId("Search private target");
        world.build(wizard, "@chown", "#" + target + "=Explorer");
        world.build(wizard, "@create", "Search private source");
        UUID source = objectId("Search private source");
        world.build(wizard, "@link", "#" + source + "=#" + target);
        world.changeFlag(wizard, FlagCommand.parse("#" + source + "=DARK"));
        String selection = "#" + target;
        List<String> results = world.listObjects(explorer, "@entrances", selection);
        assertEquals(3, results.size());
        assertTrue(results.getFirst().matches("#[0-9]+"));
        assertEquals("0 objects found.", world.listObjects(explorer, "@entrances", selection + "=T=count").getLast());
        assertEquals("0 objects found.", world.listObjects(explorer, "@entrances", selection + "=D=count").getLast());
        assertTrue(world.listObjects(explorer, "@entrances", selection + "==locations").getFirst().endsWith("(hidden)"));
        assertTrue(world.listObjects(explorer, "@entrances", selection + "==links").getFirst().endsWith("(hidden)"));
        world.capabilityCommand(wizard, "objectgrant", "#" + source, "object.read_identity Explorer");
        assertEquals("1 objects found.", world.listObjects(explorer, "@entrances", selection + "=T=count").getLast());
        assertEquals("0 objects found.", world.listObjects(explorer, "@entrances", selection + "=D=count").getLast());
        world.capabilityCommand(wizard, "objectgrant", "#" + source, "object.read_flags Explorer");
        assertEquals("1 objects found.", world.listObjects(explorer, "@entrances", selection + "=D=count").getLast());
        assertEquals("0 objects found.", world.listObjects(explorer, "@entrances", selection + "=!U=count").getLast());
        world.capabilityCommand(wizard, "objectgrant", "#" + source, "object.read_relationships Explorer");
        assertEquals("1 objects found.", world.listObjects(explorer, "@entrances", selection + "=!U=count").getLast());
    }

    @Test(timeout = 120000)
    public void objectSearchEnforcesExactDisplayLimitsWithoutTruncatingCounts() throws Exception {
        loadFixture();
        UUID wizard = objectId("Wizard");
        UUID start = objectId("Start/Limbo");
        execute(admin, """
                WITH created AS (
                    INSERT INTO objects (object_type, name, owner_id, location_id)
                    SELECT 'THING', 'Search limit ' || i, '%s', '%s' FROM generate_series(1, 4096) i RETURNING id
                ) INSERT INTO things (object_id, home_id) SELECT id, '%s' FROM created
                """.formatted(wizard, wizard, start));
        List<String> results = world.listObjects(wizard, "@owned", "=T");
        assertEquals(4098, results.size());
        assertEquals("4096 objects found.", results.getLast());
        world.build(wizard, "@create", "One extra search result");
        assertThrows(ObjectInformation.Limit.class, () -> world.listObjects(wizard, "@owned", "=T"));
        assertEquals(List.of("***End of List***", "4097 objects found."),
                world.listObjects(wizard, "@owned", "=T=count"));
    }

    @Test(timeout = 15000)
    public void socketObjectSearchCommandsShareDispatchAndExplicitErrors() throws Exception {
        loadFixture();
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
            readUntil(client, "Connect with: connect <persona> <password>\r\n");
            for (String command : List.of("@find", "@owned", "@contents", "@entrances")) {
                assertTrue(command(client, command).contains("Connect first"));
            }
            command(client, "connect Wizard ignored");
            command(client, "@c Socket needle");
            assertTrue(command(client, "@fi needle=T").contains("Socket needle("));
            assertTrue(command(client, "@ow =T=co").contains("1 objects found."));
            assertTrue(command(client, "@cont me=T=count").contains("1 objects found."));
            assertTrue(command(client, "@ent here=E=co").contains("1 objects found."));
            assertTrue(command(client, "@f").contains("Ambiguous command"));
            assertTrue(command(client, "@find =1").contains("Unsupported search filter"));
            assertTrue(command(client, "@find ==size").contains("Unsupported search output mode"));
        } finally {
            server.close();
            serverThread.join(3000);
        }
        assertFalse(serverThread.isAlive());
        assertEquals(null, failure.get());
    }

    private void assertSearchRejected(UUID actor, String command, String argument, String message) {
        assertTrue(assertThrows(IllegalArgumentException.class, () -> world.listObjects(actor, command, argument))
                .getMessage().contains(message));
    }

    @Test
    public void utilityListingsRespectContentsAndDestinationVisibility() throws Exception {
        loadFixture();
        UUID wizard = objectId("Wizard");
        UUID explorer = actor();
        UUID garden = objectId("Garden");
        UUID south = objectId("south");
        assertEquals(List.of("You aren't carrying anything."), world.listObjects(wizard, "inventory", ""));
        world.build(wizard, "@create", "Older item");
        world.build(wizard, "@create", "Newer item");
        world.build(wizard, "@create", "Nested item");
        world.build(wizard, "@teleport", "Nested item=Newer item");
        world.build(wizard, "@action", "gesture=me");
        world.build(wizard, "@link", "gesture=HOME");
        List<String> inventory = world.listObjects(wizard, "inventory", "");
        assertEquals(3, inventory.size());
        assertEquals("You are carrying:", inventory.getFirst());
        assertTrue(inventory.get(1).startsWith("Newer item("));
        assertTrue(inventory.get(2).startsWith("Older item("));
        assertEquals(List.of("Exits:", "north", "Destination: (hidden)"),
                world.listObjects(explorer, "@exits", ""));
        assertEquals(List.of("Permission denied."), world.listObjects(explorer, "@exits", "#" + garden));
        world.capabilityCommand(wizard, "objectgrant", "#" + garden, "object.read_relationships Explorer");
        assertEquals("Destination: (hidden)", world.listObjects(explorer, "@exits", "#" + garden).getLast());
        world.capabilityCommand(wizard, "objectgrant", "#" + south, "object.read_relationships Explorer");
        assertTrue(world.listObjects(explorer, "@exits", "#" + garden).getLast().startsWith("Destination: Start/Limbo"));
        assertEquals("*HOME*", world.listObjects(wizard, "@exits", "me").getLast().substring("Destination: ".length()));
        assertEquals(List.of("No exits."), world.listObjects(wizard, "@exits", "Newer item"));
        world.build(wizard, "@open", "unlinked");
        world.build(wizard, "@open", "multiple=HOME;#" + garden);
        List<String> exits = world.listObjects(wizard, "@exits", "");
        assertTrue(exits.contains("Destination: (unlinked)"));
        assertTrue(exits.contains("Destination: *HOME*"));
        assertTrue(exits.stream().anyMatch(line -> line.startsWith("Destination: Garden(")));
        assertEquals(List.of("I don't see that here."), world.listObjects(wizard, "@exits", "#999999"));
        assertThrows(IllegalArgumentException.class, () -> world.listObjects(wizard, "inventory", "here"));
    }

    @Test
    public void renamingRequiresControlAndPreservesObjectIdentityAndExitAliases() throws Exception {
        loadFixture();
        UUID wizard = objectId("Wizard");
        UUID explorer = actor();
        world.capabilityCommand(wizard, "grant", "Explorer", "build.create global");
        world.build(explorer, "@create", "Original item");
        UUID item = objectId("Original item");
        assertEquals("Name set.", world.build(explorer, "@name", "Original item=Renamed item"));
        assertEquals(item, objectId("Renamed item"));
        assertBuildRejected(explorer, "@name", "north=stolen", "Permission denied");
        assertBuildRejected(wizard, "@name", "me=RenamedWizard", "Renaming personas is not supported");
        assertBuildRejected(wizard, "@name", "#3=RenamedUser", "I don't see that here");
        for (String invalid : List.of("here", "#bad", "Bad !word", "", "a=b")) {
            assertThrows(IllegalArgumentException.class,
                    () -> world.build(explorer, "@name", "#" + item + "=" + invalid));
        }
        assertEquals(item, objectId("Renamed item"));
        UUID north = objectId("north");
        assertBuildRejected(wizard, "@name", "north=gate;;g", "Invalid object name");
        assertEquals("Name set.", world.build(wizard, "@name", "north=gate;g"));
        assertEquals(north, objectId("gate;g"));
        assertEquals(World.MoveResult.MOVED, world.move(explorer, "g").result());
        assertEquals("Garden", world.look(explorer).name());
    }

    @Test
    public void chownIsWizardOnlyAndRevokesTransferSensitiveAuthority() throws Exception {
        loadFixture();
        UUID wizard = objectId("Wizard");
        UUID explorer = actor();
        UUID script = publishJavaScript("Transfer script", wizard, wizard, "").frame().revision().script();
        world.changeFlag(wizard, FlagCommand.parse("#" + script + "=WIZARD"));
        world.capabilityCommand(wizard, "objectgrant", "#" + script, "script.approved_library *");
        world.capabilityCommand(wizard, "objectgrant", "#" + script, "script.invoker_allowed *");
        world.build(wizard, "@open", "transfer-exit=#" + script);
        UUID exit = objectId("transfer-exit");
        world.scriptCommand(wizard, "authority", "#" + exit, "invoker");
        world.capabilityCommand(wizard, "propgrant", "#" + script, "read Explorer exact /public");
        assertBuildRejected(explorer, "@chown", "#" + script, "Permission denied");
        world.capabilityCommand(wizard, "grant", "Explorer", "grant.manage global");
        assertBuildRejected(explorer, "@chown", "#" + script, "Permission denied");
        world.changeFlag(wizard, FlagCommand.parse("me=QUELL"));
        assertBuildRejected(wizard, "@chown", "#" + script, "Permission denied");
        world.changeFlag(wizard, FlagCommand.parse("me=!QUELL"));
        for (String invalid : List.of("#" + script + "=", "#" + script + "=#3", "me=Explorer",
                "#" + script + "=here")) {
            assertThrows(IllegalArgumentException.class, () -> world.build(wizard, "@chown", invalid));
        }
        execute(admin, "UPDATE personas SET is_active=false WHERE object_id='" + explorer + "'");
        assertBuildRejected(wizard, "@chown", "#" + script + "=Explorer", "active persona");
        execute(admin, "UPDATE personas SET is_active=true WHERE object_id='" + explorer + "'");
        execute(admin, "UPDATE users SET is_active=false WHERE object_id=(SELECT owner_id FROM objects WHERE id='"
                + explorer + "')");
        assertBuildRejected(wizard, "@chown", "#" + script + "=Explorer", "active account");
        execute(admin, "UPDATE users SET is_active=true WHERE object_id=(SELECT owner_id FROM objects WHERE id='"
                + explorer + "')");
        assertEquals("Owner changed.", world.build(wizard, "@chown", "#" + script + "=Explorer"));
        ObjectInformation info = new ObjectInformation(admin, new DatabaseAuthorization(), explorer, explorer);
        assertEquals(explorer.toString(), info.read(script, ObjectInformation.Operation.OWNER).orElseThrow().value());
        assertEquals("[]", info.read(script, ObjectInformation.Operation.FLAGS).orElseThrow().value());
        try (PreparedStatement query = admin.prepareStatement("""
                SELECT (SELECT count(*) FROM object_capability_policies WHERE object_id=?),
                       (SELECT count(*) FROM property_access_grants WHERE target_id=?),
                       (SELECT count(*) FROM capability_grant_history
                        WHERE details->>'object_id'=? AND event='REVOKE' AND changed_by=?),
                       (SELECT count(*) FROM property_grant_history
                        WHERE details->>'target_id'=? AND event='REVOKE' AND changed_by=?)
                """)) {
            query.setObject(1, script);
            query.setObject(2, script);
            query.setString(3, script.toString());
            query.setObject(4, wizard);
            query.setString(5, script.toString());
            query.setObject(6, wizard);
            try (ResultSet rows = query.executeQuery()) {
                assertTrue(rows.next());
                assertEquals(0, rows.getInt(1));
                assertEquals(0, rows.getInt(2));
                assertEquals(2, rows.getInt(3));
                assertEquals(1, rows.getInt(4));
            }
        }
        assertEquals("Owner changed.", world.build(wizard, "@chown", "#" + exit + "=*Explorer"));
        assertEquals(List.of("Exit authority: script-owner."),
                world.scriptCommand(wizard, "authority", "#" + exit, ""));
        assertEquals("Owner changed.", world.build(wizard, "@chown", "#" + script));
        assertEquals(wizard.toString(), info.read(script, ObjectInformation.Operation.OWNER).orElseThrow().value());
    }

    @Test(timeout = 15000)
    public void socketUtilityCommandsDispatchAndValidateArguments() throws Exception {
        loadFixture();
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
            readUntil(client, "Connect with: connect <persona> <password>\r\n");
            for (String command : List.of("inventory", "@exits here", "@name here=Room", "@chown here")) {
                assertTrue(command(client, command).contains("Connect first"));
            }
            command(client, "connect Wizard ignored");
            assertTrue(command(client, "i").contains("You aren't carrying anything."));
            assertTrue(command(client, "inventory here").contains("Use inventory without arguments."));
            assertTrue(command(client, "@create Utility item").contains("Thing created:"));
            assertTrue(command(client, "@n Utility item=Renamed utility").contains("Name set."));
            assertTrue(command(client, "inv").contains("Renamed utility("));
            assertTrue(command(client, "@exi").contains("Destination: Garden("));
            assertTrue(command(client, "@ex here").contains("Owner: Wizard"));
            assertTrue(command(client, "@ch Renamed utility=Explorer").contains("Owner changed."));
            assertTrue(command(client, "ex Renamed utility").contains("Owner: Explorer"));
            assertTrue(command(client, "@chown Renamed utility").contains("Owner changed."));
            assertTrue(command(client, "@name Renamed utility").contains("Use @name"));
            assertTrue(command(client, "@chown Renamed utility=").contains("Specify a new owner"));
            try (PreparedStatement update = admin.prepareStatement("UPDATE objects SET name=? WHERE name='Renamed utility'")) {
                update.setString(1, "x".repeat(ObjectInformation.MAX_BYTES));
                assertEquals(1, update.executeUpdate());
            }
            assertTrue(command(client, "inventory").contains("Object information limit exceeded."));
        } finally {
            server.close();
            serverThread.join(3000);
        }
        assertFalse(serverThread.isAlive());
        assertEquals(null, failure.get());
    }

    @Test
    public void buildingCreatesLinksMovesAndAttachesObjects() throws Exception {
        loadFixture();
        grantFixtureWizard();
        UUID actor = actor();
        assertTrue(world.build(actor, "@dig", "Workshop").contains("Room created: Workshop("));
        String room = reference("Workshop");
        assertTrue(world.examine(actor, room, "").get(0).contains("Parent: Global Environment(#0R)"));
        assertTrue(world.build(actor, "@create", "Box").contains("Thing created: Box("));
        String box = reference("Box");
        assertTrue(world.examine(actor, box, "").contains("Home: Start/Limbo(#1RAL)"));
        assertTrue(world.build(actor, "@action", "press;p=Box").contains("Action created:"));
        String action = reference("press;p");
        assertTrue(world.examine(actor, action, "").stream().anyMatch(line -> line.startsWith("Source: Box(")));
        assertEquals("Action attached.", world.build(actor, "@attach", action + "=here"));
        assertEquals(world.examine(actor, action, ""), world.examine(actor, "p", ""));

        assertTrue(world.build(actor, "@open", "workshop;ws=" + room).contains("Exit created:"));
        assertEquals(DatabaseWorld.MoveResult.MOVED, world.move(actor, "ws").result());
        assertEquals("Workshop", world.look(actor).name());
        assertEquals("Teleported.", world.build(actor, "@teleport", "HOME"));
        assertEquals("Start/Limbo", world.look(actor).name());
        assertEquals("Dropto set.", world.build(actor, "@link", room + "=here"));
        assertTrue(world.examine(actor, room, "").contains("Dropped objects go to: Start/Limbo(#1RAL)"));
        assertEquals("Dropto removed.", world.build(actor, "@unlink", room));
        assertEquals("Home set.", world.build(actor, "@link", "me=" + room));
        assertEquals("Teleported.", world.build(actor, "@teleport", "HOME"));
        assertEquals("Workshop", world.look(actor).name());
        assertEquals("Home reset to the player start room.", world.build(actor, "@unlink", "me"));
        assertEquals("Teleported.", world.build(actor, "@teleport", "HOME"));
        assertEquals("Home set.", world.build(actor, "@link", box + "=" + room));
        assertEquals("Teleported.", world.build(actor, "@teleport", box + "=HOME"));
        assertTrue(world.examine(actor, box, "").stream().anyMatch(line -> line.startsWith("Location: Workshop(")));
        assertEquals("Home reset to the owning persona.", world.build(actor, "@unlink", box));
        assertEquals("Teleported.", world.build(actor, "@teleport", box + "=HOME"));
        assertTrue(world.examine(actor, box, "").stream().anyMatch(line -> line.startsWith("Location: Explorer(")));
    }

    @Test
    public void buildingStoresUnsupportedLinksAndRejectsLoopsAtomically() throws Exception {
        loadFixture();
        grantFixtureWizard();
        UUID actor = actor();
        world.build(actor, "@create", "Container");
        String box = reference("Container");
        world.build(actor, "@open", "multi=here;" + box + ";HOME");
        String multi = reference("multi");
        List<String> details = world.examine(actor, multi, "");
        assertTrue(details.stream().anyMatch(line -> line.contains("Start/Limbo(#1RAL)")));
        assertTrue(details.stream().anyMatch(line -> line.contains("Container(")));
        assertTrue(details.stream().anyMatch(line -> line.contains("HOME")));
        assertEquals(DatabaseWorld.MoveResult.UNAVAILABLE, world.move(actor, "multi").result());
        assertEquals("Exit unlinked.", world.build(actor, "@unlink", multi));
        assertEquals("Exit linked.", world.build(actor, "@link", multi + "=" + box));
        assertEquals(DatabaseWorld.MoveResult.UNAVAILABLE, world.move(actor, "multi").result());
        world.build(actor, "@open", "first");
        world.build(actor, "@open", "second");
        String first = reference("first");
        String second = reference("second");
        world.build(actor, "@link", first + "=" + second);
        assertBuildRejected(actor, "@link", second + "=" + first, "exit loop");
        assertBuildRejected(actor, "@open", "broken=here;#999999", "don't see");
        assertEquals(List.of("I don't see that here."), world.examine(actor, "broken", ""));
        assertBuildRejected(actor, "@teleport", box + "=" + box, "containment loop");
        assertBuildRejected(actor, "@link", box + "=" + box, "containment loop");
        assertBuildRejected(actor, "@open", "invalid;;alias", "Invalid");
        assertBuildRejected(actor, "@create", "Costly=10", "costs");
        assertBuildRejected(actor, "@dig", "Registered=here=name", "Registration");
    }

    @Test
    public void buildingUsesAbodeAncestorAndTraversesHomeLinks() throws Exception {
        loadFixture();
        grantFixtureWizard();
        execute(admin, "UPDATE objects SET flags=ARRAY['ABODE']::object_flag_enum[] WHERE dbref=5");
        UUID actor = actor();
        world.build(actor, "@dig", "Inside=#5");
        String inside = reference("Inside");
        world.build(actor, "@teleport", inside);
        world.build(actor, "@dig", "Sibling");
        assertTrue(world.examine(actor, reference("Sibling"), "").get(0).contains("Parent: Garden(#5RA)"));
        world.build(actor, "@open", "return;r=HOME");
        assertEquals(DatabaseWorld.MoveResult.MOVED, world.move(actor, "r").result());
        assertEquals("Start/Limbo", world.look(actor).name());
        world.build(actor, "@teleport", inside + "=HOME");
        assertTrue(world.examine(actor, inside, "").get(0).contains("Parent: Global Environment(#0R)"));
    }

    @Test
    public void buildingChecksAuthorizationAndRollsBackNewExit() throws Exception {
        loadFixture();
        UUID actor = actor();
        DatabaseWorld denied = new DatabaseWorld(database,
                (subject, target, action) -> !action.equals("link"));
        try {
            denied.build(actor, "@open", "denied=here");
            fail("Link authorization must be checked");
        } catch (IllegalArgumentException expected) {
            assertEquals("Permission denied.", expected.getMessage());
        }
        assertEquals(List.of("I don't see that here."), world.examine(actor, "denied", ""));
    }

    @Test(timeout = 15000)
    public void concurrentRoomReparentingCannotCreateCycle() throws Exception {
        loadFixture();
        grantFixtureWizard();
        UUID actor = actor();
        world.build(actor, "@dig", "First");
        world.build(actor, "@dig", "Second");
        String first = reference("First");
        String second = reference("Second");
        CountDownLatch start = new CountDownLatch(1);
        try (var workers = Executors.newFixedThreadPool(2)) {
            Future<Boolean> one = workers.submit(() -> tryReparent(actor, first, second, start));
            Future<Boolean> two = workers.submit(() -> tryReparent(actor, second, first, start));
            start.countDown();
            assertTrue(one.get() ^ two.get());
        }
    }

    @Test(timeout = 15000)
    public void socketBuildingCommandsDispatchAndReportErrors() throws Exception {
        loadFixture();
        grantFixtureWizard();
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
            readUntil(client, "Connect with: connect <persona> <password>\r\n");
            assertTrue(command(client, "@dig Test").contains("Connect first"));
            command(client, "connect Explorer ignored");
            assertTrue(command(client, "help").contains("@teleport"));
            assertTrue(command(client, "@di Den").contains("Room created:"));
            String room = reference("Den");
            assertTrue(command(client, "@c Token").contains("Thing created:"));
            assertTrue(command(client, "@act tap=Token").contains("Action created:"));
            assertTrue(command(client, "@att " + reference("tap") + "=here").contains("Action attached."));
            assertTrue(command(client, "@op door;d=" + room).contains("Exit created:"));
            assertTrue(command(client, "go d").contains("Den"));
            assertTrue(command(client, "@tel HOME").contains("Teleported."));
            assertTrue(command(client, "@un door").contains("Exit unlinked."));
            assertTrue(command(client, "@l door=here").contains("Exit linked."));
            assertTrue(command(client, "@dig invalid=here=registration").contains("Unable to build:"));
            assertTrue(command(client, "@a something").contains("Ambiguous command"));
        } finally {
            server.close();
            serverThread.join(3000);
        }
        assertFalse(serverThread.isAlive());
        assertEquals(null, failure.get());
    }

    private boolean tryReparent(UUID actor, String object, String destination, CountDownLatch start)
            throws Exception {
        start.await();
        try {
            world.build(actor, "@teleport", object + "=" + destination);
            return true;
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("containment loop"));
            return false;
        }
    }

    private void assertBuildRejected(UUID actor, String command, String argument, String message)
            throws SQLException {
        try {
            world.build(actor, command, argument);
            fail("Expected building command to be rejected");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage(), expected.getMessage().contains(message));
        }
    }

    private String reference(String name) throws SQLException {
        try (PreparedStatement query = admin.prepareStatement("SELECT dbref FROM objects WHERE name=?")) {
            query.setString(1, name);
            try (ResultSet rows = query.executeQuery()) {
                assertTrue(rows.next());
                return "#" + rows.getLong(1);
            }
        }
    }

    @Test
    public void personaLookupRejectsInactiveAndAmbiguousNames() throws Exception {
        loadFixture();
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
        execute(admin, "DROP INDEX idx_objects_persona_name");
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
        loadFixture();
        execute(admin, """
            UPDATE objects
            SET location_id=(SELECT id FROM objects WHERE name='Global Environment')
            WHERE name='Garden'
            """);
        UUID actor = actor();
        CountDownLatch start = new CountDownLatch(1);
        try (var workers = Executors.newFixedThreadPool(2)) {
            Future<World.MoveResult> first = workers.submit(() -> {
                start.await();
                return world.move(actor, "north").result();
            });
            Future<World.MoveResult> second = workers.submit(() -> {
                start.await();
                return world.move(actor, "north").result();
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
        loadFixture();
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
        loadFixture();
        execute(admin, """
            UPDATE objects SET owner_id=(SELECT id FROM objects WHERE name='Explorer') WHERE dbref=1;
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
        assertTrue(details.get(0).contains("Parent: Global Environment"));
        assertTrue(details.contains("A quiet starting room with a path north."));
        assertTrue(details.contains("Exits:"));
        assertTrue(details.contains("north"));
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
        assertEquals(List.of("Owner: Wizard"), world.examine(actor(), "north", ""));

        List<String> root = world.examine(actor(), "here", "/");
        assertTrue(root.contains("dir /_/:(no value)"));
        assertTrue(root.contains("dir /_prefs/:(no value)"));
        assertTrue(root.contains("ref /target:Garden(#5RAL)"));
        assertFalse(root.stream().anyMatch(line -> line.contains("color")));
        assertTrue(root.contains("str /both/:parent value"));
        assertEquals("4 properties listed.", root.getLast());

        assertEquals(List.of("str /_/de:A quiet starting room with a path north.", "1 property listed."),
                world.examine(actor(), "#1", "/_/"));
        assertEquals(List.of("dir /_prefs/:(no value)", "1 property listed."),
                world.examine(actor(), "#1", "/_pref*"));
        assertEquals(List.of("str /_prefs/color:blue", "dir /_prefs/deep/:(no value)",
                "int /_prefs/deep/count:3", "3 properties listed."), world.examine(actor(), "#1", "/_prefs/**"));
        assertEquals(List.of("str /both/:parent value", "1 property listed."),
                world.examine(actor(), "#1", "/both"));
        assertEquals(List.of("0 properties listed."), world.examine(actor(), "#1", "/nope/**"));
        DatabaseWorld denied = new DatabaseWorld(database, (actor, target, action) -> false);
        assertEquals(List.of("Permission denied."), denied.examine(actor(), "#1", "/**"));
    }

    @Test
    public void examineDistinguishesPrefixedReferencesFromUuidShapedNames() throws Exception {
        loadFixture();
        execute(admin, "ALTER TABLE objects DROP CONSTRAINT objects_legacy_name_check");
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
        assertEquals(objectId(exitId), ObjectExamination.resolve(admin, actor(), exitId).id());
        assertEquals(objectId("numeric uuid"),
                ObjectExamination.resolve(admin, actor(), "#00000000-0000-0000-0000-000000000123").id());
        for (String invalid : List.of("#", "#not-a-reference", "#1-2-3-4-5", "#1RAL-",
                "#1_", "#9223372036854775808P")) {
            assertEquals(List.of("Invalid object reference."), world.examine(actor(), invalid, ""));
        }
        assertEquals(List.of("I don't see that here."),
                world.examine(actor(), "#00000000-0000-0000-0000-000000000000", ""));
    }

    @Test
    public void examineShowsTypedAndDanglingPropertiesWithoutExposingAccounts() throws Exception {
        loadFixture();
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
                world.examine(objectId("Wizard"), "here", "/types/**"));
    }

    private void loadFixture() throws Exception {
        execute(admin, resource("/db/experimental-world.sql"));
        String hash = testHash("ignored");
        try (PreparedStatement update = admin.prepareStatement("UPDATE users SET password_hash=?")) {
            update.setString(1, hash);
            update.executeUpdate();
        }
    }

    private ExecutionContext publishJavaScript(String name, UUID owner, UUID invoker, String source) throws Exception {
        UUID wizard = world.findPersona("Wizard").orElseThrow();
        world.scriptCommand(wizard, "create", name, "JS");
        UUID script = objectId(name);
        execute(admin, "UPDATE objects SET owner_id='" + owner + "' WHERE id='" + script + "'");
        world.saveScript(owner, script, World.ScriptLanguage.JS, source);
        world.scriptCommand(owner, "publish", "#" + script, "");
        return world.startScript(invoker, script, null);
    }

    private static WorldAuthorization blockingPropertyAuthorization(CountDownLatch entered, CountDownLatch release) {
        return blockingPropertyAuthorization(entered, release, new DatabaseAuthorization());
    }

    private static WorldAuthorization blockingPropertyAuthorization(CountDownLatch entered, CountDownLatch release,
            WorldAuthorization delegate) {
        return new WorldAuthorization() {
            @Override
            public WorldAuthorization forScript(boolean wizardAuthority) {
                return blockingPropertyAuthorization(entered, release, delegate.forScript(wizardAuthority));
            }

            @Override
            public boolean allows(UUID actor, UUID target, String action) {
                return delegate.allows(actor, target, action);
            }

            @Override
            public boolean allows(Connection connection, UUID actor, UUID target, String action) throws SQLException {
                return delegate.allows(connection, actor, target, action);
            }

            @Override
            public boolean allowsProperty(Connection connection, UUID actor, UUID target, String path, String action)
                    throws SQLException {
                entered.countDown();
                boolean interrupted = false;
                while (true) {
                    try {
                        release.await();
                        break;
                    } catch (InterruptedException e) {
                        interrupted = true;
                    }
                }
                if (interrupted) {
                    Thread.currentThread().interrupt();
                }
                return delegate.allowsProperty(connection, actor, target, path, action);
            }
        };
    }

    private void grantFixtureWizard() throws SQLException {
        execute(admin, "UPDATE objects SET flags=array_append(flags, 'WIZARD'::object_flag_enum) WHERE name='Explorer'");
    }

    private static String testHash(String password) {
        return com.password4j.BcryptFunction.getInstance(com.password4j.types.Bcrypt.A, 4)
                .hash(password).getResult();
    }

    private void setHash(String sql, String hash) throws SQLException {
        try (PreparedStatement update = admin.prepareStatement(sql)) {
            update.setString(1, hash);
            assertEquals(1, update.executeUpdate());
        }
    }

    private String storedHash(String sql) throws SQLException {
        try (Statement query = admin.createStatement(); ResultSet rows = query.executeQuery(sql)) {
            assertTrue(rows.next());
            return rows.getString(1);
        }
    }

    private static Socket connect(MudServer server) throws IOException {
        Socket socket = new Socket("127.0.0.1", server.getPort());
        socket.setSoTimeout(3000);
        return socket;
    }

    private long dbref(UUID object) throws SQLException {
        try (PreparedStatement query = admin.prepareStatement("SELECT dbref FROM objects WHERE id=?")) {
            query.setObject(1, object);
            try (ResultSet rows = query.executeQuery()) {
                if (!rows.next()) throw new SQLException("Test object is missing");
                return rows.getLong(1);
            }
        }
    }

    private Optional<String> storedPropertyText(UUID object, String path) throws SQLException {
        try (PreparedStatement query = admin.prepareStatement(
                "SELECT prop_text FROM object_properties WHERE object_id=? AND lower(prop_path)=lower(?)")) {
            query.setObject(1, object);
            query.setString(2, path);
            try (ResultSet rows = query.executeQuery()) {
                return rows.next() ? Optional.ofNullable(rows.getString(1)) : Optional.empty();
            }
        }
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

    private UUID objectId(String name) throws SQLException {
        try (PreparedStatement query = admin.prepareStatement("SELECT id FROM objects WHERE name=?")) {
            query.setString(1, name);
            try (ResultSet rows = query.executeQuery()) {
                if (!rows.next()) {
                    throw new SQLException("Test object is missing: " + name);
                }
                return rows.getObject(1, UUID.class);
            }
        }
    }

    private UUID objectId(String name, String locationName) throws SQLException {
        try (PreparedStatement query = admin.prepareStatement("""
                SELECT object.id FROM objects object
                JOIN objects location ON location.id=object.location_id
                WHERE object.name=? AND location.name=?
                """)) {
            query.setString(1, name);
            query.setString(2, locationName);
            try (ResultSet rows = query.executeQuery()) {
                if (!rows.next()) {
                    throw new SQLException("Test object is missing: " + name + " in " + locationName);
                }
                return rows.getObject(1, UUID.class);
            }
        }
    }

    private void grantCapability(UUID principal, String capability) throws SQLException {
        try (PreparedStatement grant = admin.prepareStatement("""
                INSERT INTO capability_grants (principal_id, capability, scope_kind, granted_by)
                VALUES (?, ?, 'GLOBAL', ?)
                """)) {
            grant.setObject(1, principal);
            grant.setString(2, capability);
            grant.setObject(3, objectId("Wizard"));
            grant.executeUpdate();
        }
    }

    private static String command(Socket socket, String text) throws IOException {
        String input = text.equals("help") ? "help\r\n" : text + "\r\nhelp\r\n";
        socket.getOutputStream().write(input.getBytes(StandardCharsets.UTF_8));
        socket.getOutputStream().flush();
        return readUntil(socket, ", quit\r\n");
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
        try (InputStream input = DatabaseWorldIntegrationTest.class.getResourceAsStream(name)) {
            if (input == null) {
                throw new IOException("Missing resource " + name);
            }
            return new String(input.readAllBytes(), StandardCharsets.UTF_8);
        }
    }
}
