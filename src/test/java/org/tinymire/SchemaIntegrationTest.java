package org.tinymire;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;
import static org.junit.Assume.assumeTrue;

import java.io.InputStream;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Paths;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

public class SchemaIntegrationTest {
    private Database database;
    private Connection connection;
    private String schema;

    @Before
    public void createSchema() throws Exception {
        String path = System.getenv("TINYMIRE_SCHEMA_TEST_DATABASE_CONFIG");
        assumeTrue("Set TINYMIRE_SCHEMA_TEST_DATABASE_CONFIG for disposable schema tests",
                path != null && !path.isEmpty());
        database = new Database(DatabaseConfig.load(Paths.get(path)));
        connection = database.connect();
        schema = "tinymire_test_" + UUID.randomUUID().toString().replace("-", "");
        execute("CREATE SCHEMA " + schema);
        execute("SET search_path TO " + schema + ", public");
        execute(resource("/db/schema.sql"));
    }

    @After
    public void dropSchema() throws Exception {
        if (connection != null) {
            try {
                if (!connection.getAutoCommit()) {
                    connection.rollback();
                    connection.setAutoCommit(true);
                }
                if (schema != null) {
                    execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE");
                }
            } finally {
                connection.close();
            }
        }
    }

    @Test
    public void newWorldSeedIsOptionalAndCannotOverwriteImports() throws Exception {
        assertEquals(0, scalar("SELECT count(*) FROM objects"));
        execute(resource("/db/seed-new-world.sql"));
        assertEquals(5, scalar("SELECT count(*) FROM objects"));
        assertEquals(1, scalar("SELECT count(*) FROM objects WHERE dbref=1 AND object_type='ROOM'"));
        assertEquals(1, scalar("SELECT count(*) FROM objects WHERE dbref=3 AND object_type='USER'"));
        try {
            execute(resource("/db/seed-new-world.sql"));
            fail("Seed must reject a nonempty world");
        } catch (SQLException expected) {
            execute("ROLLBACK");
        }
        assertEquals(5, scalar("SELECT count(*) FROM objects"));
    }

    @Test
    public void accountToolCreatesAndManagesIndependentCredentialsAndActivity() throws Exception {
        execute(resource("/db/seed-new-world.sql"));
        accountCommand(null, "user", "create", "TestLogin");
        accountCommand(null, "persona", "create", "Tester", "testlogin");
        accountCommand(null, "persona", "create", "Sibling", "testlogin");
        assertEquals(1, scalar("""
                SELECT count(*) FROM objects o JOIN personas p ON p.object_id=o.id
                JOIN users u ON u.object_id=o.owner_id CROSS JOIN world_settings w
                WHERE o.name='Tester' AND u.login_name='TestLogin'
                  AND o.location_id=w.player_start_id AND p.home_id=w.player_start_id
                """));
        Database scoped = new Database(DatabaseConfig.load(Paths.get(
                System.getenv("TINYMIRE_SCHEMA_TEST_DATABASE_CONFIG"))), schema);
        LoginService login = new LoginService(scoped, new ServerConfig.AuthenticationConfig(100, 600, 900, 2, false));
        InetAddress ip = InetAddress.getByName("192.0.2.101");
        String userHash = PasswordHashes.bcrypt("userpass".getBytes(StandardCharsets.US_ASCII));
        String personaHash = PasswordHashes.bcrypt("personapass".getBytes(StandardCharsets.US_ASCII));
        assertTrue(login.authenticate("Tester", "userpass", ip).isEmpty());
        accountCommand(userHash, "user", "set-password", "TESTLOGIN");
        accountCommand(personaHash, "persona", "set-password", "tester");
        assertTrue(login.authenticate("Tester", "userpass", ip).isPresent());
        assertTrue(login.authenticate("Tester", "personapass", ip).isPresent());
        accountCommand(null, "user", "clear-password", "testlogin");
        assertTrue(login.authenticate("Tester", "userpass", ip).isEmpty());
        assertTrue(login.authenticate("Tester", "personapass", ip).isPresent());
        accountCommand(userHash, "user", "set-password", "testlogin");
        accountCommand(null, "persona", "clear-password", "tester");
        assertTrue(login.authenticate("Tester", "personapass", ip).isEmpty());
        assertTrue(login.authenticate("Tester", "userpass", ip).isPresent());
        accountCommand(null, "persona", "disable", "tester");
        assertEquals(1, scalar("SELECT count(*) FROM personas p JOIN objects o ON o.id=p.object_id "
                + "WHERE o.name='Sibling' AND p.is_active"));
        assertTrue(login.authenticate("Tester", "userpass", ip).isEmpty());
        accountCommand(null, "persona", "enable", "tester");
        accountCommand(null, "user", "disable", "testlogin");
        assertEquals(2, scalar("SELECT count(*) FROM personas p JOIN objects o ON o.id=p.object_id "
                + "WHERE o.name IN ('Sibling', 'Tester') AND p.is_active"));
        assertTrue(login.authenticate("Tester", "userpass", ip).isEmpty());
        accountCommand(null, "user", "enable", "testlogin");
        assertTrue(login.authenticate("Tester", "userpass", ip).isPresent());
    }

    @Test
    public void accountToolRejectsInvalidCreationWithoutPartialObjects() throws Exception {
        execute(resource("/db/seed-new-world.sql"));
        accountCommand(null, "user", "create", "someone");
        accountCommand(null, "persona", "create", "Existing", "someone");
        for (String[] args : List.of(
                new String[] {"persona", "create", "MissingOwner", "absent"},
                new String[] {"persona", "create", "Invalid Name", "someone"},
                new String[] {"persona", "create", "EXISTING", "someone"},
                new String[] {"user", "create", "SOMEONE"})) {
            try {
                accountCommand(null, args);
                fail("Invalid creation must fail");
            } catch (SQLException | IllegalArgumentException expected) {
                // The caller rolls back the failed transaction.
            }
        }
        assertEquals(7, scalar("SELECT count(*) FROM objects"));
        try {
            accountCommand(null, "user", "disable", "absent");
            fail("Missing accounts must be reported");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("not found"));
        }
    }

    private void accountCommand(String hash, String... args) throws Exception {
        connection.setAutoCommit(false);
        try {
            PasswordTool.execute(connection, PasswordTool.parse(args), hash);
            connection.commit();
        } catch (SQLException | RuntimeException e) {
            connection.rollback();
            throw e;
        } finally {
            connection.setAutoCommit(true);
        }
    }

    @Test
    public void migrationVersionChecksAreOrderedAndTransactional() throws Exception {
        assertEquals(8, scalar("SELECT version FROM tinymire_schema_version"));
        assertTransactionFails("INSERT INTO tinymire_schema_version (version) VALUES (1)");
        assertTransactionFails("SELECT advance_schema_version(9)");
        assertEquals(8, scalar("SELECT version FROM tinymire_schema_version"));
        assertTransactionFails("SELECT advance_schema_version(8); CREATE TABLE migration_probe (id INTEGER); SELECT 1/0");
        assertEquals(8, scalar("SELECT version FROM tinymire_schema_version"));
        assertEquals(0, scalar("SELECT count(*) FROM pg_class WHERE oid=to_regclass('migration_probe')"));
        execute("BEGIN; SELECT advance_schema_version(8); CREATE TABLE migration_probe (id INTEGER); COMMIT");
        assertEquals(9, scalar("SELECT version FROM tinymire_schema_version"));
        assertTransactionFails("SELECT advance_schema_version(8)");
        assertEquals(9, scalar("SELECT version FROM tinymire_schema_version"));
        execute("DELETE FROM tinymire_schema_version");
        assertTransactionFails("SELECT advance_schema_version(9)");
    }

    @Test
    public void executionGateMigrationPreservesEnvpropRulesAndHistory() throws Exception {
        execute(resource("/db/seed-new-world.sql"));
        execute("""
                ALTER TABLE policy_gate_rules DROP CONSTRAINT policy_gate_rules_execution_effect_check;
                ALTER TABLE policy_gate_rules DROP CONSTRAINT policy_gate_rules_policy_name_check;
                ALTER TABLE policy_gate_rules ADD CONSTRAINT policy_gate_rules_policy_name_check
                    CHECK (policy_name='envprop');
                DELETE FROM policy_definitions WHERE name IN ('mpi.macro', 'mpi.property');
                UPDATE tinymire_schema_version SET version=7;
                INSERT INTO policy_gate_rules
                    (policy_name, rule_kind, authority, consumer_kind, source_kind, prop_path, subtree, effect)
                VALUES ('envprop', 'PUBLISH', 'SITE', 'ANY', 'ANY', '/test', true, 'allow');
                """);
        long history = scalar("SELECT count(*) FROM capability_grant_history WHERE capability='policy:envprop'");
        execute(resource("/db/migrate-7-to-8.sql"));
        assertEquals(8, scalar("SELECT version FROM tinymire_schema_version"));
        assertEquals(1, scalar("SELECT count(*) FROM policy_gate_rules WHERE policy_name='envprop'"));
        assertEquals(history, scalar("SELECT count(*) FROM capability_grant_history WHERE capability='policy:envprop'"));
        assertEquals(2, scalar("SELECT count(*) FROM policy_definitions WHERE name IN ('mpi.macro', 'mpi.property')"));
        execute("""
                INSERT INTO policy_gate_rules
                    (policy_name, rule_kind, authority, consumer_kind, source_kind, prop_path, subtree, effect)
                VALUES ('mpi.property', 'PUBLISH', 'SITE', 'ANY', 'ANY', '/test', true, 'allow');
                """);
        assertTransactionFails("""
                INSERT INTO policy_gate_rules
                    (policy_name, rule_kind, authority, consumer_kind, source_kind, prop_path, subtree, effect)
                VALUES ('mpi.macro', 'ACCEPT', 'SITE', 'ANY', 'ANY', '/test', true, 'mandatory_allow')
                """);
    }

    @Test
    public void gateRuleMigrationPreservesRemotePolicyAndRevokesOnlyPositiveRulesOnTransfer() throws Exception {
        execute(resource("/db/seed-new-world.sql"));
        execute(resource("/db/experimental-world.sql"));
        execute("""
                INSERT INTO object_policy_rules (object_id, policy_name, effect)
                    SELECT id, 'look.remote', 'deny' FROM objects WHERE dbref=1;
                DROP TRIGGER after_change_policy_gate_owner ON objects;
                DROP FUNCTION revoke_policy_gates_on_transfer();
                DROP TABLE policy_gate_rules;
                DROP FUNCTION check_policy_gate_selectors();
                DELETE FROM policy_definitions WHERE name IN ('envprop', 'mpi.macro', 'mpi.property');
                ALTER TABLE capability_grant_history DROP CONSTRAINT capability_grant_history_source_kind_check;
                ALTER TABLE capability_grant_history ADD CONSTRAINT capability_grant_history_source_kind_check
                    CHECK (source_kind IN ('PRINCIPAL', 'OBJECT', 'PRINCIPAL_DEFAULT', 'OBJECT_DEFAULT', 'FLAG',
                                           'POLICY_OBJECT', 'POLICY_TYPE_DEFAULT'));
                UPDATE tinymire_schema_version SET version=6;
                """);
        long remoteHistory = scalar("""
                SELECT count(*) FROM capability_grant_history WHERE capability='policy:look.remote'
                """);
        assertTrue(remoteHistory > 0);
        execute(resource("/db/migrate-6-to-7.sql"));
        assertEquals(7, scalar("SELECT version FROM tinymire_schema_version"));
        assertEquals(remoteHistory, scalar("""
                SELECT count(*) FROM capability_grant_history WHERE capability='policy:look.remote'
                """));
        assertEquals(1, scalar("""
                SELECT count(*) FROM object_policy_rules r JOIN objects o ON o.id=r.object_id
                WHERE o.dbref=1 AND r.effect='deny'
                """));
        execute("""
                INSERT INTO policy_gate_rules
                    (policy_name, rule_kind, authority, consumer_kind, consumer_id, source_kind, source_id,
                     prop_path, subtree, effect)
                SELECT 'envprop', 'ACCEPT', 'CONSUMER', 'OBJECT', viewer.id, 'OBJECT', source.id,
                       '/_weather', true, 'allow'
                FROM objects viewer, objects source
                WHERE viewer.name='Explorer' AND source.dbref=1;
                INSERT INTO policy_gate_rules
                    (policy_name, rule_kind, authority, consumer_kind, consumer_id, source_kind, source_id,
                     prop_path, subtree, effect)
                SELECT 'envprop', 'ACCEPT', 'CONSUMER', 'OBJECT', viewer.id, 'OBJECT', source.id,
                       '/_weather/private', true, 'deny'
                FROM objects viewer, objects source WHERE viewer.name='Explorer' AND source.dbref=1;
                UPDATE objects SET owner_id=owner_id WHERE dbref=1;
                """);
        assertEquals(2, scalar("SELECT count(*) FROM policy_gate_rules"));
        execute("UPDATE objects SET owner_id=(SELECT id FROM objects WHERE name='Explorer') WHERE dbref=1");
        assertEquals(1, scalar("SELECT count(*) FROM policy_gate_rules WHERE effect='deny'"));
        assertEquals(1, scalar("""
                SELECT count(*) FROM capability_grant_history
                WHERE source_kind='POLICY_GATE' AND event='REVOKE' AND details->>'effect'='allow'
                """));
        assertTransactionFails("""
                INSERT INTO policy_gate_rules
                    (policy_name, rule_kind, authority, consumer_kind, source_kind, prop_path, subtree, effect)
                VALUES ('envprop', 'ACCEPT', 'CONSUMER', 'ANY', 'ANY', '/_weather', true, 'mandatory_allow')
                """);
        assertTransactionFails("""
                INSERT INTO policy_gate_rules
                    (policy_name, rule_kind, authority, consumer_kind, source_kind, source_id,
                     prop_path, subtree, effect)
                SELECT 'envprop', 'SOURCE', 'SITE', 'ANY', 'OWNER', id, '/_weather', true, 'allow'
                FROM objects WHERE object_type='USER' LIMIT 1
                """);
        assertTransactionFails("SELECT advance_schema_version(6)");
    }

    @Test
    public void remoteLookPolicyMigrationPreservesWorldAndResetsTransferredAllow() throws Exception {
        execute(resource("/db/seed-new-world.sql"));
        execute(resource("/db/experimental-world.sql"));
        execute("""
                CREATE OR REPLACE FUNCTION track_object_owner_generation() RETURNS TRIGGER AS $$
                BEGIN
                    NEW.owner_generation := OLD.owner_generation
                        + CASE WHEN OLD.owner_id IS DISTINCT FROM NEW.owner_id THEN 1 ELSE 0 END;
                    RETURN NEW;
                END;
                $$ LANGUAGE plpgsql;
                ALTER TABLE objects DROP COLUMN IF EXISTS remote_look_policy;
                UPDATE tinymire_schema_version SET version=4;
                """);
        execute(resource("/db/migrate-4-to-5.sql"));
        assertEquals(5, scalar("SELECT version FROM tinymire_schema_version"));
        assertEquals(0, scalar("SELECT count(*) FROM objects WHERE remote_look_policy <> 'inherit'"));
        execute("UPDATE objects SET remote_look_policy='allow' WHERE dbref=1");
        execute("UPDATE objects SET owner_id=(SELECT id FROM objects WHERE name='Explorer') WHERE dbref=1");
        assertEquals(1, scalar("SELECT count(*) FROM objects WHERE dbref=1 AND remote_look_policy='inherit'"));
        execute("UPDATE objects SET remote_look_policy='deny' WHERE dbref=1");
        execute("UPDATE objects SET owner_id=(SELECT id FROM objects WHERE name='Wizard') WHERE dbref=1");
        assertEquals(1, scalar("SELECT count(*) FROM objects WHERE dbref=1 AND remote_look_policy='deny'"));
        try {
            execute(resource("/db/migrate-4-to-5.sql"));
            fail("Migration must reject an already upgraded schema");
        } catch (SQLException expected) {
            execute("ROLLBACK");
        }
    }

    @Test
    public void sharedPolicyMigrationPreservesRulesAndAuditsTransfer() throws Exception {
        execute(resource("/db/seed-new-world.sql"));
        execute(resource("/db/experimental-world.sql"));
        execute("""
                DROP TRIGGER after_change_policy_gate_owner ON objects;
                DROP FUNCTION revoke_policy_gates_on_transfer();
                DROP TABLE policy_gate_rules;
                DROP FUNCTION check_policy_gate_selectors();
                DROP TRIGGER after_change_object_policy_owner ON objects;
                DROP FUNCTION revoke_object_policies_on_transfer();
                DROP TRIGGER before_policy_manage_object ON object_capability_policies;
                DROP TRIGGER before_policy_manage_default ON object_capability_type_defaults;
                DROP FUNCTION check_policy_manage_capability();
                DROP TABLE object_policy_rules, object_policy_type_defaults;
                DROP FUNCTION audit_policy_rule();
                DROP FUNCTION check_object_policy_type();
                DROP TABLE policy_object_types, policy_definitions;
                ALTER TABLE capability_grant_history DROP CONSTRAINT capability_grant_history_source_kind_check;
                ALTER TABLE capability_grant_history ADD CONSTRAINT capability_grant_history_source_kind_check
                    CHECK (source_kind IN ('PRINCIPAL', 'OBJECT', 'PRINCIPAL_DEFAULT', 'OBJECT_DEFAULT', 'FLAG'));
                DELETE FROM capability_allowed_scopes WHERE capability='policy.manage';
                DELETE FROM capability_definitions WHERE name='policy.manage';
                ALTER TABLE objects ADD COLUMN remote_look_policy TEXT NOT NULL DEFAULT 'inherit'
                    CHECK (remote_look_policy IN ('inherit', 'allow', 'deny'));
                UPDATE objects SET remote_look_policy='allow' WHERE dbref=1;
                UPDATE objects SET remote_look_policy='deny' WHERE dbref=0;
                UPDATE objects SET remote_look_policy='allow' WHERE object_type='USER';
                UPDATE tinymire_schema_version SET version=5;
                """);
        try {
            execute(resource("/db/migrate-5-to-6.sql"));
            fail("Unsupported existing settings must be reported");
        } catch (SQLException expected) {
            execute("ROLLBACK");
            assertTrue(expected.getMessage().contains("USER or GROUP"));
        }
        assertEquals(5, scalar("SELECT version FROM tinymire_schema_version"));
        execute("UPDATE objects SET remote_look_policy='inherit' WHERE object_type='USER'");
        execute(resource("/db/migrate-5-to-6.sql"));
        assertEquals(6, scalar("SELECT version FROM tinymire_schema_version"));
        assertEquals(1, scalar("""
                SELECT count(*) FROM object_policy_rules r JOIN objects o ON o.id=r.object_id
                WHERE o.dbref=1 AND r.policy_name='look.remote' AND r.effect='allow'
                """));
        assertEquals(1, scalar("""
                SELECT count(*) FROM object_policy_rules r JOIN objects o ON o.id=r.object_id
                WHERE o.dbref=0 AND r.policy_name='look.remote' AND r.effect='deny'
                """));
        assertEquals(2, scalar("""
                SELECT count(*) FROM capability_grant_history
                WHERE source_kind='POLICY_OBJECT' AND event='BASELINE'
                  AND capability='policy:look.remote' AND changed_by IS NULL
                """));
        execute("UPDATE objects SET owner_id=owner_id WHERE dbref=1");
        assertEquals(1, scalar("""
                SELECT count(*) FROM object_policy_rules r JOIN objects o ON o.id=r.object_id
                WHERE o.dbref=1 AND r.effect='allow'
                """));
        execute("UPDATE objects SET owner_id=(SELECT id FROM objects WHERE name='Explorer') WHERE dbref IN (0,1)");
        assertEquals(0, scalar("""
                SELECT count(*) FROM object_policy_rules r JOIN objects o ON o.id=r.object_id WHERE o.dbref=1
                """));
        assertEquals(1, scalar("""
                SELECT count(*) FROM capability_grant_history
                WHERE source_kind='POLICY_OBJECT' AND event='REVOKE' AND details->>'effect'='allow'
                """));
        assertEquals(1, scalar("""
                SELECT count(*) FROM object_policy_rules r JOIN objects o ON o.id=r.object_id
                WHERE o.dbref=0 AND r.effect='deny'
                """));
        assertTransactionFails("""
                INSERT INTO object_capability_policies (object_id, capability)
                SELECT id, 'policy.manage' FROM objects WHERE dbref=1
                """);
        assertTransactionFails("""
                INSERT INTO object_capability_type_defaults (target_type, capability)
                VALUES ('ROOM', 'policy.manage')
                """);
        assertTransactionFails("""
                INSERT INTO object_policy_rules (object_id, policy_name, effect)
                SELECT id, 'look.remote', 'allow' FROM objects WHERE object_type='USER' LIMIT 1
                """);
        assertTransactionFails("""
                INSERT INTO object_policy_type_defaults (policy_name, object_type, effect)
                VALUES ('look.remote', 'USER', 'allow')
                """);
        try {
            execute(resource("/db/migrate-5-to-6.sql"));
            fail("Migration must reject an already upgraded schema");
        } catch (SQLException expected) {
            execute("ROLLBACK");
        }
    }

    @Test
    public void descriptionPolicyMigrationPreservesWorldAndTracksTransfers() throws Exception {
        execute(resource("/db/seed-new-world.sql"));
        execute(resource("/db/experimental-world.sql"));
        execute("""
                DROP TRIGGER before_change_object_owner_generation ON objects;
                DROP FUNCTION track_object_owner_generation();
                ALTER TABLE objects DROP COLUMN owner_generation;
                ALTER TABLE personas DROP COLUMN requester_name_policy;
                ALTER TABLE world_settings DROP COLUMN requester_name_default;
                UPDATE tinymire_schema_version SET version=3;
                """);
        execute(resource("/db/migrate-3-to-4.sql"));
        assertEquals(4, scalar("SELECT version FROM tinymire_schema_version"));
        assertEquals(1, scalar("SELECT count(*) FROM world_settings WHERE requester_name_default"));
        assertEquals(2, scalar("SELECT count(*) FROM personas WHERE requester_name_policy='inherit'"));
        execute("UPDATE objects SET owner_id=(SELECT id FROM objects WHERE name='Explorer') WHERE dbref=1");
        execute("UPDATE objects SET owner_id=(SELECT id FROM objects WHERE name='Wizard') WHERE dbref=1");
        assertEquals(2, scalar("SELECT owner_generation FROM objects WHERE dbref=1"));
        try {
            execute(resource("/db/migrate-3-to-4.sql"));
            fail("Migration must reject an already upgraded schema");
        } catch (SQLException expected) {
            execute("ROLLBACK");
        }
    }

    @Test
    public void invokerAuthoritySchemaEnforcesTrustAndTransferRules() throws Exception {
        invokerAuthorityFixtures();
        assertInvokerAuthorityRules();
    }

    @Test
    public void invokerAuthorityMigrationIsAtomicAndPreservesExistingTrust() throws Exception {
        execute("""
            DROP TRIGGER before_change_script_approval_policy ON object_capability_policies;
            DROP TRIGGER before_change_script_approval_grant ON capability_grants;
            DROP TRIGGER before_change_script_approval_principal_default ON principal_capability_type_defaults;
            DROP TRIGGER before_change_script_approval_object_default ON object_capability_type_defaults;
            DROP FUNCTION check_script_approval_capability();
            DROP TRIGGER after_change_script_trust_owner ON objects;
            DROP FUNCTION revoke_script_trust_on_owner_change();
            ALTER TABLE exits DROP CONSTRAINT exits_authority_mode_check;
            ALTER TABLE exits ADD CONSTRAINT exits_authority_mode_check
                CHECK (authority_mode IN ('SCRIPT_OWNER', 'EXIT_OWNER'));
            DELETE FROM capability_allowed_scopes WHERE capability IN
                ('script.invoker_allowed', 'script.approve_invoker', 'exit.manage_invoker');
            DELETE FROM capability_definitions WHERE name IN
                ('script.invoker_allowed', 'script.approve_invoker', 'exit.manage_invoker');
            UPDATE tinymire_schema_version SET version=2;
            """);
        invokerAuthorityFixtures();
        execute("""
            INSERT INTO object_capability_policies (object_id, capability, principal_id)
            SELECT s.id, 'script.approved_library', p.id FROM objects s, objects p
            WHERE s.dbref=13 AND p.dbref=2
            """);
        try {
            execute(resource("/db/migrate-2-to-3.sql"));
            fail("Migration must reject malformed existing library trust");
        } catch (SQLException expected) {
            execute("ROLLBACK");
        }
        assertEquals(2, scalar("SELECT version FROM tinymire_schema_version"));
        execute("DELETE FROM object_capability_policies WHERE capability='script.approved_library' "
                + "AND principal_id IS NOT NULL");
        execute("""
            CREATE FUNCTION revoke_script_trust_on_owner_change() RETURNS TRIGGER AS $$
            BEGIN RETURN NEW; END; $$ LANGUAGE plpgsql
            """);
        try {
            execute(resource("/db/migrate-2-to-3.sql"));
            fail("Migration must roll back after a late failure");
        } catch (SQLException expected) {
            execute("ROLLBACK");
        }
        assertEquals(2, scalar("SELECT version FROM tinymire_schema_version"));
        assertEquals(0, scalar("SELECT count(*) FROM capability_definitions WHERE name='script.invoker_allowed'"));
        assertTransactionFails("UPDATE exits SET authority_mode='INVOKER' "
                + "WHERE object_id=(SELECT id FROM objects WHERE dbref=14)");
        execute("DROP FUNCTION revoke_script_trust_on_owner_change()");
        execute(resource("/db/migrate-2-to-3.sql"));
        assertEquals(3, scalar("SELECT version FROM tinymire_schema_version"));
        assertEquals(1, scalar("SELECT count(*) FROM object_capability_policies "
                + "WHERE capability='script.approved_library' AND principal_id IS NULL"));
        try {
            execute(resource("/db/migrate-2-to-3.sql"));
            fail("Migration must reject an already upgraded schema");
        } catch (SQLException expected) {
            execute("ROLLBACK");
        }
        assertInvokerAuthorityRules();
    }

    private void invokerAuthorityFixtures() throws Exception {
        execute(resource("/db/seed-new-world.sql"));
        execute("""
            BEGIN;
            INSERT INTO objects (dbref, object_type, name, owner_id, flags) VALUES
              (10, 'PERSONA', 'OtherWizard', (SELECT id FROM objects WHERE dbref=3), ARRAY['WIZARD']::object_flag_enum[]),
              (11, 'PERSONA', 'Mortal', (SELECT id FROM objects WHERE dbref=3), '{}'),
              (12, 'GROUP', 'team', (SELECT id FROM objects WHERE dbref=2), '{}'),
              (13, 'SCRIPT', 'test script', (SELECT id FROM objects WHERE dbref=2), ARRAY['WIZARD']::object_flag_enum[]),
              (14, 'EXIT', 'test exit', (SELECT id FROM objects WHERE dbref=2), '{}');
            INSERT INTO personas (object_id, home_id)
              SELECT id, (SELECT id FROM objects WHERE dbref=1) FROM objects WHERE dbref IN (10, 11);
            INSERT INTO groups (object_id) SELECT id FROM objects WHERE dbref=12;
            INSERT INTO scripts (object_id) SELECT id FROM objects WHERE dbref=13;
            INSERT INTO exits (object_id) SELECT id FROM objects WHERE dbref=14;
            INSERT INTO exit_links (exit_id, destination_id, link_order)
              SELECT e.id, s.id, 0 FROM objects e, objects s WHERE e.dbref=14 AND s.dbref=13;
            INSERT INTO object_capability_policies (object_id, capability, granted_by)
              SELECT s.id, 'script.approved_library', p.id FROM objects s, objects p
              WHERE s.dbref=13 AND p.dbref=2;
            COMMIT
            """);
    }

    private void assertInvokerAuthorityRules() throws Exception {
        for (String policy : List.of("script.approved_library", "script.invoker_allowed")) {
            assertTransactionFails("INSERT INTO capability_grants (principal_id, capability, scope_kind, scope_object_id) "
                    + "SELECT p.id, '" + policy + "', 'OBJECT', s.id FROM objects p, objects s "
                    + "WHERE p.dbref=2 AND s.dbref=13");
            assertTransactionFails("INSERT INTO object_capability_policies (object_id, capability, principal_id) "
                    + "SELECT s.id, '" + policy + "', p.id FROM objects p, objects s "
                    + "WHERE p.dbref=2 AND s.dbref=13");
            assertTransactionFails("INSERT INTO object_capability_policies (object_id, capability) "
                    + "SELECT id, '" + policy + "' FROM objects WHERE dbref=1");
            assertTransactionFails("INSERT INTO principal_capability_type_defaults "
                    + "(principal_type, capability, scope_kind, scope_object_id) "
                    + "SELECT 'PERSONA', '" + policy + "', 'OBJECT', id FROM objects WHERE dbref=13");
            assertTransactionFails("INSERT INTO object_capability_type_defaults (target_type, capability) "
                    + "VALUES ('SCRIPT', '" + policy + "')");
        }
        assertTransactionFails("""
            UPDATE object_capability_policies SET principal_id=(SELECT id FROM objects WHERE dbref=2)
            WHERE capability='script.approved_library'
            """);
        for (String manager : List.of("script.approve_library", "script.approve_invoker", "exit.manage_invoker")) {
            int target = manager.startsWith("exit.") ? 14 : 13;
            execute("INSERT INTO capability_grants (principal_id, capability, scope_kind, scope_object_id) "
                    + "SELECT p.id, '" + manager + "', 'OBJECT', t.id FROM objects p, objects t "
                    + "WHERE p.dbref=2 AND t.dbref=" + target);
            execute("INSERT INTO capability_grants (principal_id, capability, scope_kind) "
                    + "SELECT id, '" + manager + "', 'GLOBAL' FROM objects WHERE dbref=2");
            execute("INSERT INTO capability_grants (principal_id, capability, scope_kind, scope_group_id) "
                    + "SELECT p.id, '" + manager + "', 'GROUP_OWNED', g.id FROM objects p, objects g "
                    + "WHERE p.dbref=2 AND g.dbref=12");
            execute("INSERT INTO principal_capability_type_defaults (principal_type, capability, scope_kind) "
                    + "VALUES ('PERSONA', '" + manager + "', 'GLOBAL')");
            assertTransactionFails("INSERT INTO principal_capability_type_defaults "
                    + "(principal_type, capability, scope_kind) VALUES ('SCRIPT', '" + manager + "', 'GLOBAL')");
            assertTransactionFails("INSERT INTO capability_grants (principal_id, capability, scope_kind) "
                    + "SELECT id, '" + manager + "', 'GLOBAL' FROM objects WHERE dbref=13");
            assertTransactionFails("INSERT INTO capability_grants (principal_id, capability, scope_kind, scope_object_id) "
                    + "SELECT p.id, '" + manager + "', 'OBJECT', t.id FROM objects p, objects t "
                    + "WHERE p.dbref=2 AND t.dbref=1");
            assertTransactionFails("INSERT INTO object_capability_policies (object_id, capability) "
                    + "SELECT id, '" + manager + "' FROM objects WHERE dbref=" + target);
            assertTransactionFails("INSERT INTO object_capability_type_defaults (target_type, capability) "
                    + "VALUES ('" + (target == 14 ? "EXIT" : "SCRIPT") + "', '" + manager + "')");
        }
        assertTransactionFails("""
            UPDATE capability_grants SET capability='script.invoker_allowed'
            WHERE capability='script.approve_invoker' AND scope_kind='OBJECT'
            """);
        execute("""
            INSERT INTO object_capability_policies (object_id, capability, granted_by)
              SELECT s.id, 'script.invoker_allowed', p.id FROM objects s, objects p
              WHERE s.dbref=13 AND p.dbref=2;
            UPDATE exits SET authority_mode='INVOKER' WHERE object_id=(SELECT id FROM objects WHERE dbref=14);
            UPDATE objects SET owner_id=owner_id WHERE dbref=13;
            """);
        assertEquals(2, scalar("SELECT count(*) FROM object_capability_policies "
                + "WHERE capability IN ('script.approved_library', 'script.invoker_allowed')"));
        execute("SELECT set_config('tinymire.capability_actor', (SELECT id::text FROM objects WHERE dbref=2), false)");
        execute("UPDATE objects SET owner_id=(SELECT id FROM objects WHERE dbref=10) WHERE dbref=13");
        assertEquals(0, scalar("SELECT count(*) FROM object_capability_policies "
                + "WHERE capability IN ('script.approved_library', 'script.invoker_allowed')"));
        assertEquals(1, scalar("SELECT count(*) FROM objects WHERE dbref=13 AND 'WIZARD'=ANY(flags)"));
        assertEquals(2, scalar("SELECT count(*) FROM capability_grant_history WHERE event='REVOKE' "
                + "AND capability IN ('script.approved_library', 'script.invoker_allowed') "
                + "AND changed_by=(SELECT id FROM objects WHERE dbref=2)"));
        execute("""
            INSERT INTO object_capability_policies (object_id, capability)
              SELECT id, c FROM objects CROSS JOIN
              (VALUES ('script.approved_library'), ('script.invoker_allowed')) AS v(c) WHERE dbref=13;
            UPDATE objects SET owner_id=(SELECT id FROM objects WHERE dbref=11) WHERE dbref=13;
            UPDATE objects SET owner_id=(SELECT id FROM objects WHERE dbref=2) WHERE dbref=13;
            """);
        assertEquals(0, scalar("SELECT count(*) FROM object_capability_policies "
                + "WHERE capability IN ('script.approved_library', 'script.invoker_allowed')"));
        assertEquals(0, scalar("SELECT count(*) FROM objects WHERE dbref=13 AND 'WIZARD'=ANY(flags)"));
        assertEquals(1, scalar("SELECT count(*) FROM capability_grant_history WHERE event='FLAG_CLEAR' "
                + "AND source_id=(SELECT id FROM objects WHERE dbref=13) AND details->>'flag'='WIZARD' "
                + "AND changed_by=(SELECT id FROM objects WHERE dbref=2)"));
        execute("UPDATE objects SET flags=ARRAY['WIZARD', 'DARK']::object_flag_enum[] WHERE dbref=13");
        execute("UPDATE objects SET owner_id=(SELECT id FROM objects WHERE dbref=12) WHERE dbref=13");
        assertEquals(1, scalar("SELECT count(*) FROM objects WHERE dbref=13 "
                + "AND NOT ('WIZARD'=ANY(flags)) AND 'DARK'=ANY(flags)"));
        assertEquals(1, scalar("SELECT count(*) FROM exits e JOIN exit_links l ON l.exit_id=e.object_id "
                + "WHERE e.object_id=(SELECT id FROM objects WHERE dbref=14) "
                + "AND e.authority_mode='INVOKER' AND l.destination_id=(SELECT id FROM objects WHERE dbref=13)"));
        execute("UPDATE objects SET owner_id=(SELECT id FROM objects WHERE dbref=11) WHERE dbref=14");
        assertEquals(1, scalar("SELECT count(*) FROM exits WHERE object_id=(SELECT id FROM objects WHERE dbref=14) "
                + "AND authority_mode='SCRIPT_OWNER'"));
    }

    @Test
    public void objectInformationMigrationAddsPoliciesAndAuditsExistingDarkRooms() throws Exception {
        execute("""
                DROP TRIGGER before_change_hide_policy ON object_capability_policies;
                DROP TRIGGER before_change_hide_grant ON capability_grants;
                DROP TRIGGER before_change_hide_principal_default ON principal_capability_type_defaults;
                DROP TRIGGER before_change_hide_object_default ON object_capability_type_defaults;
                DROP FUNCTION check_hide_contents_policy();
                DELETE FROM capability_flag_effects WHERE capability='object.hide_contents';
                DELETE FROM capability_allowed_scopes WHERE capability LIKE 'object.read_%'
                    OR capability='object.hide_contents';
                DELETE FROM capability_definitions WHERE name LIKE 'object.read_%' OR name='object.hide_contents';
                UPDATE tinymire_schema_version SET version=1;
                """);
        execute(resource("/db/seed-new-world.sql"));
        execute("UPDATE objects SET flags=array_append(flags, 'DARK'::object_flag_enum) WHERE dbref=1");
        execute(resource("/db/migrate-1-to-2.sql"));
        assertEquals(2, scalar("SELECT version FROM tinymire_schema_version"));
        assertEquals(4, scalar("SELECT count(*) FROM capability_definitions WHERE name LIKE 'object.read_%' "
                + "OR name='object.hide_contents'"));
        assertEquals(1, scalar("""
                SELECT count(*) FROM capability_grant_history
                WHERE source_kind='FLAG' AND event='BASELINE' AND capability='object.hide_contents'
                  AND details->>'flag'='DARK'
                """));
        assertTransactionFails("""
                INSERT INTO capability_grants (principal_id, capability, scope_kind, scope_object_id)
                SELECT w.id, 'object.hide_contents', 'OBJECT', r.id FROM objects w, objects r
                WHERE w.dbref=2 AND r.dbref=1
                """);
        assertTransactionFails("""
                INSERT INTO object_capability_policies (object_id, capability, principal_id)
                SELECT r.id, 'object.hide_contents', w.id FROM objects r, objects w
                WHERE r.dbref=1 AND w.dbref=2
                """);
        assertTransactionFails("SELECT advance_schema_version(1)");
    }

    @Test(timeout = 15000)
    public void concurrentMigrationsCannotBothAdvanceTheSameVersion() throws Exception {
        ExecutorService executor = Executors.newSingleThreadExecutor();
        CountDownLatch attemptingMigration = new CountDownLatch(1);
        connection.setAutoCommit(false);
        try {
            execute("SELECT advance_schema_version(8)");
            Future<Boolean> second = executor.submit(() -> {
                try (Connection other = database.connect(); Statement statement = other.createStatement()) {
                    statement.execute("SET search_path TO " + schema + ", public");
                    attemptingMigration.countDown();
                    try {
                        statement.execute("SELECT advance_schema_version(8)");
                        return false;
                    } catch (SQLException expected) {
                        return expected.getMessage().contains("expected 8, found 9");
                    }
                }
            });
            assertTrue(attemptingMigration.await(5, TimeUnit.SECONDS));
            try {
                second.get(300, TimeUnit.MILLISECONDS);
                fail("Concurrent migration should wait for the first transaction");
            } catch (TimeoutException expected) {
                // The version row remains locked until the first migration commits.
            }
            connection.commit();
            assertTrue(second.get(5, TimeUnit.SECONDS));
            assertEquals(9, scalar("SELECT version FROM tinymire_schema_version"));
        } finally {
            connection.rollback();
            connection.setAutoCommit(true);
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS));
        }
    }

    @Test
    public void pronounDefaultsMigrationInstallsSeedAndReplacesOnlyGlobalProperty() throws Exception {
        execute(resource("/db/seed-new-world.sql"));
        List<String> expected = List.of(
                "male,m,man,boy,boi,masculine,masc,stallion,buck,bull,todd,tod::he,him,his,his,himself",
                "female,f,woman,girl,feminine,fem,femme,mare,doe,cow,vixen::she,her,her,hers,herself",
                "neuter,neutral,n,it,thing,object,inanimate,none::it,it,its,its,itself",
                "herm,hermaphrodite,shi,hir,shi/hir::shi,hir,hir,hirs,hirself",
                "they,nonbinary,non-binary,nb,enby,both,androgynous,androgyne,genderqueer,fluid,genderfluid,agender,bigender,pangender,intersex,either,other,unspecified::they,them,their,theirs,themself",
                "plural,they/them (plural),they/them,group,swarm,hive,collective::they,them,their,theirs,themselves",
                "spivak,e,ey,e/em,ey/em::ey,em,eir,eirs,emself",
                "xe,xem,xe/xem,ze,zir,ze/zir::xe,xem,xyr,xyrs,xemself",
                "ze/hir,sie::ze,hir,hir,hirs,hirself",
                "fae,faer,fae/faer::fae,faer,faer,faers,faerself",
                "thon,thons::thon,thon,thons,thons,thonself",
                "*::they,them,their,theirs,themself");
        assertEquals(expected, globalPronounDefaults());
        execute("""
            INSERT INTO object_properties (object_id, prop_path, prop_type, prop_text)
            SELECT id, '/_pronoun_defaults', 'STRING', 'other room' FROM objects WHERE dbref=1
            """);
        execute("DELETE FROM object_properties WHERE object_id=(SELECT global_room_id FROM world_settings) "
                + "AND lower(prop_path)='/_pronoun_defaults'");
        String migration = resource("/db/install-pronoun-defaults.sql");
        execute(migration);
        assertEquals(expected, globalPronounDefaults());
        execute("""
            UPDATE object_properties SET prop_path='/_PRONOUN_DEFAULTS', prop_type='REFERENCE',
                prop_json=NULL, prop_reference_id=(SELECT id FROM objects WHERE dbref=1)
            WHERE object_id=(SELECT global_room_id FROM world_settings) AND lower(prop_path)='/_pronoun_defaults'
            """);
        execute(migration);
        assertEquals(expected, globalPronounDefaults());
        assertEquals(1, scalar("""
            SELECT count(*) FROM object_properties
            WHERE object_id=(SELECT global_room_id FROM world_settings) AND prop_path='/_PRONOUN_DEFAULTS'
              AND prop_type='ARRAY' AND prop_reference_id IS NULL
            """));
        execute(migration);
        assertEquals(expected, globalPronounDefaults());
        assertEquals(1, scalar("""
            SELECT count(*) FROM object_properties WHERE object_id=(SELECT id FROM objects WHERE dbref=1)
              AND prop_path='/_pronoun_defaults' AND prop_text='other room'
            """));

        execute("DELETE FROM world_settings");
        try {
            execute(migration);
            fail("Migration must reject missing world settings");
        } catch (SQLException expectedFailure) {
            assertTrue(expectedFailure.getMessage().contains("configured global environment"));
            execute("ROLLBACK");
        }
        assertEquals(1, scalar("""
            SELECT count(*) FROM object_properties WHERE object_id=(SELECT id FROM objects WHERE dbref=0)
              AND prop_path='/_PRONOUN_DEFAULTS' AND prop_type='ARRAY'
            """));
    }

    @Test
    public void remoteDescriptionMigrationPreservesValuesAndRejectsConflictsAtomically() throws Exception {
        execute(resource("/db/seed-new-world.sql"));
        execute("""
            INSERT INTO object_properties (object_id, prop_path, prop_type, prop_text)
            SELECT id, '/_REMOTE_DESC', 'STRING'::property_type_enum, 'remote text' FROM objects WHERE dbref=0
            UNION ALL
            SELECT id, '/_remote_desc/child', 'STRING', 'child' FROM objects WHERE dbref=0
            UNION ALL
            SELECT id, '/_remote_desc', 'STRING', 'same' FROM objects WHERE dbref=2
            UNION ALL
            SELECT id, '/_/RDE', 'STRING', 'same' FROM objects WHERE dbref=2;
            INSERT INTO object_properties (object_id, prop_path, prop_type, prop_integer)
            SELECT id, '/_remote_desc', 'INTEGER', 42 FROM objects WHERE dbref=1;
            """);
        String migration = resource("/db/migrate-remote-descriptions.sql");
        execute(migration);
        execute(migration);
        assertEquals(1, scalar("""
            SELECT count(*) FROM object_properties p JOIN objects o ON o.id=p.object_id
            WHERE o.dbref=0 AND p.prop_path='/_/rde' AND p.prop_type='STRING' AND p.prop_text='remote text'
            """));
        assertEquals(2, scalar("""
            SELECT count(*) FROM object_properties p JOIN objects o ON o.id=p.object_id
            WHERE o.dbref=0 AND lower(p.prop_path) IN ('/_remote_desc', '/_remote_desc/child')
            """));
        assertEquals(1, scalar("""
            SELECT count(*) FROM object_properties p JOIN objects o ON o.id=p.object_id
            WHERE o.dbref=1 AND p.prop_path='/_/rde' AND p.prop_type='INTEGER' AND p.prop_integer=42
            """));
        assertEquals(1, scalar("""
            SELECT count(*) FROM object_properties p JOIN objects o ON o.id=p.object_id
            WHERE o.dbref=2 AND p.prop_path='/_/RDE' AND p.prop_text='same'
            """));

        execute("""
            UPDATE object_properties SET prop_integer=99
            WHERE object_id=(SELECT id FROM objects WHERE dbref=1) AND prop_path='/_/rde';
            INSERT INTO object_properties (object_id, prop_path, prop_type, prop_text)
            SELECT id, '/_remote_desc', 'STRING', 'not copied' FROM objects WHERE dbref=3;
            """);
        try {
            execute(migration);
            fail("Conflicting destination must abort the whole migration");
        } catch (SQLException expected) {
            assertTrue(expected.getMessage().contains("Conflicting remote descriptions on object #1"));
            execute("ROLLBACK");
        }
        assertEquals(0, scalar("""
            SELECT count(*) FROM object_properties p JOIN objects o ON o.id=p.object_id
            WHERE o.dbref=3 AND lower(p.prop_path)='/_/rde'
            """));
        assertEquals(1, scalar("""
            SELECT count(*) FROM object_properties p JOIN objects o ON o.id=p.object_id
            WHERE o.dbref=1 AND p.prop_path='/_/rde' AND p.prop_integer=99
            """));
    }

    private List<String> globalPronounDefaults() throws SQLException {
        List<String> result = new ArrayList<>();
        try (Statement statement = connection.createStatement();
                ResultSet rows = statement.executeQuery("""
                    SELECT entry FROM object_properties p
                    CROSS JOIN LATERAL jsonb_array_elements_text(p.prop_json) WITH ORDINALITY AS e(entry, n)
                    WHERE p.object_id=(SELECT global_room_id FROM world_settings)
                      AND lower(p.prop_path)='/_pronoun_defaults' AND p.prop_type='ARRAY'
                    ORDER BY n
                    """)) {
            while (rows.next()) result.add(rows.getString(1));
        }
        return result;
    }

    @Test
    public void namesEnforceLegacyRulesAndSeparateUniquePersonaAndLoginNamespaces() throws Exception {
        execute(resource("/db/seed-new-world.sql"));
        execute(resource("/db/experimental-world.sql"));
        assertTransactionFails("UPDATE objects SET name='wIZaRD' WHERE name='Explorer'");
        assertTransactionFails("UPDATE users SET login_name='ROOT' WHERE login_name='test'");
        for (String name : new String[] {"bad=name", "bad&name", "bad|name", "bad !name",
                "#name", "$name", "*name", "here"}) {
            assertTransactionFails("UPDATE objects SET name='" + name + "' WHERE dbref=1");
        }
        assertTransactionFails("UPDATE objects SET name='bad' || chr(13) || 'name' WHERE dbref=1");
        for (String name : new String[] {"two words", "12345678901234567", "Caf\u00e9"}) {
            assertTransactionFails("UPDATE objects SET name='" + name + "' WHERE dbref=2");
        }
        execute("UPDATE objects SET name='1234567890123456' WHERE dbref=2");
        execute("UPDATE objects SET name='root' WHERE dbref=2");
        execute("""
            BEGIN;
            INSERT INTO objects (dbref, object_type, name, owner_id, location_id)
              SELECT 100, 'ROOM', 'root', id, NULL FROM objects WHERE dbref=2;
            INSERT INTO objects (dbref, object_type, name, owner_id, location_id)
              SELECT 101, 'ROOM', 'root', id, NULL FROM objects WHERE dbref=2;
            INSERT INTO objects (dbref, object_type, name, owner_id, location_id)
              SELECT n, t::object_type_enum, 'root', id, NULL FROM objects
              CROSS JOIN (VALUES (102, 'THING'), (103, 'THING'), (104, 'EXIT'), (105, 'EXIT'),
                                 (106, 'SCRIPT'), (107, 'SCRIPT'), (108, 'GROUP'), (109, 'GROUP')) AS x(n, t)
              WHERE dbref=2;
            INSERT INTO rooms (object_id) SELECT id FROM objects WHERE dbref IN (100, 101);
            INSERT INTO things (object_id, home_id)
              SELECT id, (SELECT id FROM objects WHERE dbref=1) FROM objects WHERE dbref IN (102, 103);
            INSERT INTO exits (object_id) SELECT id FROM objects WHERE dbref IN (104, 105);
            INSERT INTO scripts (object_id) SELECT id FROM objects WHERE dbref IN (106, 107);
            INSERT INTO groups (object_id) SELECT id FROM objects WHERE dbref IN (108, 109);
            COMMIT
            """);
        assertEquals(12, scalar("SELECT count(*) FROM objects WHERE lower(name)='root'"));
    }

    @Test
    public void nameMigrationRejectsExistingDuplicatesAndThenProtectsNames() throws Exception {
        execute(resource("/db/seed-new-world.sql"));
        execute(resource("/db/experimental-world.sql"));
        execute("""
            DROP INDEX idx_objects_persona_name;
            ALTER TABLE objects DROP CONSTRAINT objects_legacy_name_check,
                                DROP CONSTRAINT personas_legacy_name_check;
            UPDATE objects SET name='WIZARD' WHERE name='Explorer'
            """);
        try {
            execute(resource("/db/legacy/object-names-migration.sql"));
            fail("Migration must reject existing duplicate persona names");
        } catch (SQLException expected) {
            execute("ROLLBACK");
        }
        assertEquals(0, scalar("""
            SELECT count(*) FROM pg_constraint WHERE conrelid='objects'::regclass
              AND conname IN ('objects_legacy_name_check', 'personas_legacy_name_check')
            """));
        execute("UPDATE objects SET name='Explorer' WHERE dbref=7");
        execute("UPDATE objects SET name='room !bad' WHERE dbref=1");
        try {
            execute(resource("/db/legacy/object-names-migration.sql"));
            fail("Migration must reject invalid existing names");
        } catch (SQLException expected) {
            execute("ROLLBACK");
        }
        execute("UPDATE objects SET name='Start/Limbo' WHERE dbref=1");
        execute(resource("/db/legacy/object-names-migration.sql"));
        assertTransactionFails("UPDATE objects SET name='wizard' WHERE name='Explorer'");
        assertTransactionFails("UPDATE objects SET name='room !bad' WHERE dbref=1");
    }

    @Test
    public void capabilityConstraintsAndRecycledReferencesAreSafe() throws Exception {
        createScripts();
        execute("""
            INSERT INTO capability_grants (principal_id, capability, scope_kind)
            SELECT id, 'grant.manage', 'GLOBAL' FROM objects WHERE dbref=10
            """);
        assertTransactionFails("""
            INSERT INTO capability_grants (principal_id, capability, scope_kind)
            SELECT id, 'grant.manage', 'GLOBAL' FROM objects WHERE dbref=10
            """);
        assertTransactionFails("""
            INSERT INTO capability_grants (principal_id, capability, scope_kind, scope_object_id)
            SELECT id, 'grant.manage', 'OBJECT', id FROM objects WHERE dbref=10
            """);
        assertTransactionFails("""
            INSERT INTO capability_grants (principal_id, capability, scope_kind, scope_object_id)
            SELECT id, 'script.publish_delegated', 'OBJECT', (SELECT id FROM objects WHERE dbref=1)
            FROM objects WHERE dbref=10
            """);
        assertTransactionFails("""
            INSERT INTO capability_grants (principal_id, capability, scope_kind, scope_object_id)
            SELECT id, 'script.publish_delegated', 'GLOBAL', id FROM objects WHERE dbref=10
            """);
        assertTransactionFails("""
            INSERT INTO capability_grants (principal_id, capability, scope_kind)
            SELECT id, 'not.registered', 'GLOBAL' FROM objects WHERE dbref=10
            """);
        execute("""
            BEGIN;
            INSERT INTO objects (dbref, object_type, name, owner_id)
              SELECT 12, 'GROUP', 'team', id FROM objects WHERE dbref=2;
            INSERT INTO groups (object_id) SELECT id FROM objects WHERE dbref=12;
            COMMIT
            """);
        assertTransactionFails("""
            INSERT INTO capability_grants (principal_id, capability, scope_kind, scope_group_id)
            SELECT id, 'grant.view', 'GROUP_OWNED', (SELECT id FROM objects WHERE dbref=12)
            FROM objects WHERE dbref=10
            """);
        execute("""
            INSERT INTO capability_grants (principal_id, capability, scope_kind, scope_object_id)
            SELECT id, 'script.publish_delegated', 'OBJECT', (SELECT id FROM objects WHERE dbref=11)
            FROM objects WHERE dbref=2
            """);
        execute("""
            INSERT INTO capability_grants (principal_id, capability, scope_kind, scope_group_id)
            SELECT id, 'script.publish_delegated', 'GROUP_OWNED', (SELECT id FROM objects WHERE dbref=12)
            FROM objects WHERE dbref=2
            """);
        execute("""
            INSERT INTO object_capability_policies (object_id, capability, principal_id)
            SELECT target.id, 'script.publish_delegated', principal.id
            FROM objects target CROSS JOIN objects principal WHERE target.dbref=11 AND principal.dbref=10
            """);
        execute("""
            INSERT INTO object_capability_policies (object_id, capability)
            SELECT id, 'script.publish_delegated' FROM objects WHERE dbref=11
            """);
        execute("DELETE FROM objects WHERE dbref IN (10, 11, 12)");
        assertEquals(0, scalar("SELECT count(*) FROM capability_grants"));
        assertEquals(0, scalar("SELECT count(*) FROM object_capability_policies "
                + "WHERE capability <> 'registration.environment'"));
        execute("""
            BEGIN;
            INSERT INTO objects (dbref, object_type, name, owner_id)
              SELECT 10, 'SCRIPT', 'reused principal', id FROM objects WHERE dbref=2;
            INSERT INTO scripts (object_id) SELECT id FROM objects WHERE dbref=10;
            INSERT INTO objects (dbref, object_type, name, owner_id)
              SELECT 11, 'SCRIPT', 'reused target', id FROM objects WHERE dbref=2;
            INSERT INTO scripts (object_id) SELECT id FROM objects WHERE dbref=11;
            INSERT INTO objects (dbref, object_type, name, owner_id)
              SELECT 12, 'GROUP', 'reused group', id FROM objects WHERE dbref=2;
            INSERT INTO groups (object_id) SELECT id FROM objects WHERE dbref=12;
            COMMIT
            """);
        assertEquals(0, scalar("SELECT count(*) FROM capability_grants"));
    }

    @Test
    public void typeDefaultsEnforceCapabilityAndRecipientBoundaries() throws Exception {
        execute(resource("/db/seed-new-world.sql"));
        assertTransactionFails("""
            INSERT INTO principal_capability_type_defaults (principal_type, capability, scope_kind)
            VALUES ('PERSONA', 'exit.override_builtin', 'GLOBAL')
            """);
        assertTransactionFails("""
            INSERT INTO object_capability_type_defaults (target_type, capability)
            VALUES ('THING', 'room.parent')
            """);
        assertTransactionFails("""
            INSERT INTO object_capability_type_defaults (target_type, capability)
            VALUES ('SCRIPT', 'script.approved_library')
            """);
        assertTransactionFails("""
            INSERT INTO object_capability_type_defaults (target_type, capability)
            VALUES ('ROOM', 'registration.environment')
            """);
        assertTransactionFails("""
            INSERT INTO property_type_defaults (target_type, recipient_kind, operation, prop_path, subtree,
                restricted, granted_by)
            SELECT 'ROOM', 'TYPE', 'READ', '/_data', true, false, id FROM objects WHERE dbref=2
            """);
    }

    @Test
    public void capabilityMigrationAppliesToEarlierSchemaWithoutChangingWorld() throws Exception {
        execute(resource("/db/seed-new-world.sql"));
        execute("DROP TABLE principal_capability_type_defaults, object_capability_type_defaults");
        execute("DROP TABLE object_capability_policies, capability_flag_effects, capability_grants, "
                + "capability_allowed_scopes, capability_definitions");
        execute("DROP FUNCTION trg_check_object_capability_policy()");
        execute("DROP FUNCTION trg_check_capability_scope()");
        execute(resource("/db/legacy/capability-grants-migration.sql"));
        assertEquals(5, scalar("SELECT count(*) FROM objects"));
        assertEquals(3, scalar("SELECT count(*) FROM capability_definitions"));
        execute("""
            INSERT INTO capability_grants (principal_id, capability, scope_kind)
            SELECT id, 'grant.manage', 'GLOBAL' FROM objects WHERE dbref=2
            """);
        assertEquals(1, scalar("SELECT count(*) FROM capability_grants"));
        assertTransactionFails("""
            INSERT INTO capability_grants (principal_id, capability, scope_kind)
            SELECT id, 'grant.manage', 'GLOBAL' FROM objects WHERE dbref=2
            """);
        execute(resource("/db/legacy/build-capability-migration.sql"));
        execute(resource("/db/legacy/object-capability-policies-migration.sql"));
            execute(resource("/db/legacy/exit-dispatch-capabilities-migration.sql"));
        assertEquals(16, scalar("SELECT count(*) FROM capability_flag_effects"));
        assertTransactionFails("""
            INSERT INTO object_capability_policies (object_id, capability)
            SELECT id, 'grant.manage' FROM objects WHERE dbref=1
            """);
        assertTransactionFails("""
            INSERT INTO object_capability_policies (object_id, capability)
            SELECT id, 'script.publish_delegated' FROM objects WHERE dbref=1
            """);
        assertEquals(2, scalar("""
            SELECT count(*) FROM capability_definitions
            WHERE name IN ('exit.dispatch_priority', 'exit.override_builtin')
              AND principal_type='EXIT'
            """));
        assertEquals(1, scalar("""
            SELECT count(*) FROM capability_definitions
            WHERE name='room.randomize_exit_ambiguity' AND principal_type='ROOM'
            """));
        assertEquals(3, scalar("""
            SELECT count(*) FROM capability_allowed_scopes
            WHERE capability IN ('exit.dispatch_priority', 'exit.override_builtin',
                                 'room.randomize_exit_ambiguity')
              AND scope_kind='GLOBAL'
            """));
        assertEquals(0, scalar("""
            SELECT count(*) FROM capability_definitions
            WHERE name IN ('exit.dispatch_priority', 'exit.override_builtin',
                           'room.randomize_exit_ambiguity')
              AND owner_manageable
            """));
        execute(resource("/db/legacy/exit-arguments-migration.sql"));
        execute(resource("/db/legacy/exit-arguments-migration.sql"));
        assertEquals(1, scalar("""
            SELECT count(*) FROM capability_flag_effects
            WHERE flag='HAVEN' AND object_type='EXIT'
              AND capability='exit.accept_arguments' AND effect='PUBLIC_OBJECT'
            """));
    }

    @Test
    public void scriptPublicationSnapshotsDraftAndProtectsHistory() throws Exception {
        createScripts();
        assertEquals(2, scalar("SELECT count(*) FROM scripts WHERE published_revision_id IS NULL"));
        execute("SELECT publish_script((SELECT id FROM objects WHERE dbref=10), 'v1')");
        execute("""
            UPDATE scripts SET source_code='second draft', language='MPI'
            WHERE object_id=(SELECT id FROM objects WHERE dbref=10)
            """);
        assertEquals(1, scalar("""
            SELECT count(*) FROM scripts s JOIN script_revisions r
              ON r.revision_id=s.published_revision_id
            WHERE s.source_code='second draft' AND s.language='MPI'
              AND r.source_code='first draft' AND r.language='JS' AND r.version_label='v1'
            """));
        assertTransactionFails("UPDATE script_revisions SET source_code='changed'");
        assertTransactionFails("DELETE FROM script_revisions");
        assertTransactionFails("""
            UPDATE scripts SET published_revision_id=(SELECT revision_id FROM script_revisions)
            WHERE object_id=(SELECT id FROM objects WHERE dbref=11)
            """);
        assertTransactionFails("SELECT publish_script((SELECT id FROM objects WHERE dbref=10), 'v1')");
        assertTransactionFails("SELECT publish_script((SELECT id FROM objects WHERE dbref=10), ' ')");
        assertTransactionFails("SELECT publish_script(uuidv7())");
        assertEquals(1, scalar("SELECT count(*) FROM script_revisions"));
        assertEquals(1, scalar("""
            SELECT count(*) FROM scripts s JOIN script_revisions r
              ON r.revision_id=s.published_revision_id WHERE r.version_label='v1'
            """));
        execute("SELECT publish_script((SELECT id FROM objects WHERE dbref=10))");
        assertEquals(1, scalar("""
            SELECT count(*) FROM scripts s JOIN script_revisions r
              ON r.revision_id=s.published_revision_id
            WHERE r.source_code='second draft' AND r.language='MPI'
            """));
        assertEquals(2, scalar("SELECT count(*) FROM script_revisions"));
        assertEquals(1, scalar("""
            SELECT count(*) FROM script_revisions
            WHERE source_code='first draft' AND language='JS' AND version_label='v1'
            """));
        execute("DELETE FROM script_revisions WHERE version_label='v1'");
        assertEquals(1, scalar("SELECT count(*) FROM script_revisions"));
        assertTransactionFails("DELETE FROM script_revisions");
        execute("SELECT recycle_world_object((SELECT id FROM objects WHERE dbref=10))");
        assertEquals(0, scalar("SELECT count(*) FROM script_revisions"));
    }

    @Test(timeout = 15000)
    public void concurrentScriptPublicationsSerialize() throws Exception {
        createScripts();
        ExecutorService executor = Executors.newSingleThreadExecutor();
        CountDownLatch attemptingPublish = new CountDownLatch(1);
        connection.setAutoCommit(false);
        try {
            execute("SELECT publish_script((SELECT id FROM objects WHERE dbref=10), 'first')");
            Future<?> publishing = executor.submit(() -> {
                try (Connection other = database.connect(); Statement statement = other.createStatement()) {
                    statement.execute("SET search_path TO " + schema + ", public");
                    attemptingPublish.countDown();
                    statement.execute("SELECT publish_script((SELECT id FROM objects WHERE dbref=10), 'second')");
                }
                return null;
            });
            assertTrue(attemptingPublish.await(5, TimeUnit.SECONDS));
            try {
                publishing.get(300, TimeUnit.MILLISECONDS);
                fail("Concurrent publication should wait for the first transaction");
            } catch (TimeoutException expected) {
                // Publication holds the draft row lock until commit.
            }
            connection.commit();
            publishing.get(5, TimeUnit.SECONDS);
            assertEquals(2, scalar("SELECT count(*) FROM script_revisions"));
            assertEquals(1, scalar("""
                SELECT count(*) FROM scripts s JOIN script_revisions r
                  ON r.revision_id=s.published_revision_id WHERE r.version_label='second'
                """));
        } finally {
            connection.rollback();
            connection.setAutoCommit(true);
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS));
        }
    }

    @Test
    public void scriptRevisionMigrationPreservesUnpublishedDrafts() throws Exception {
        execute("""
            DROP FUNCTION publish_script(UUID, TEXT);
            DROP TRIGGER before_change_script_revision ON script_revisions;
            DROP FUNCTION trg_guard_script_revision();
            ALTER TABLE scripts DROP CONSTRAINT scripts_published_revision_fk;
            ALTER TABLE scripts DROP COLUMN published_revision_id;
            DROP TABLE script_revisions;
            """);
        createScripts();
        execute(resource("/db/legacy/script-revisions-migration.sql"));
        assertEquals(2, scalar("SELECT count(*) FROM scripts WHERE published_revision_id IS NULL"));
        assertEquals(1, scalar("SELECT count(*) FROM scripts WHERE source_code='first draft'"));
        execute("SELECT publish_script((SELECT id FROM objects WHERE dbref=10), 'v1')");
        assertEquals(1, scalar("SELECT count(*) FROM script_revisions WHERE source_code='first draft'"));
        assertTransactionFails("UPDATE script_revisions SET source_code='changed'");
        assertTransactionFails("DELETE FROM script_revisions");
        assertTransactionFails("""
            UPDATE scripts SET published_revision_id=(SELECT revision_id FROM script_revisions)
            WHERE object_id=(SELECT id FROM objects WHERE dbref=11)
            """);
        execute(resource("/db/legacy/script-revision-deletion-migration.sql"));
        execute("SELECT publish_script((SELECT id FROM objects WHERE dbref=10), 'v2')");
        execute("DELETE FROM script_revisions WHERE version_label='v1'");
        assertEquals(1, scalar("SELECT count(*) FROM script_revisions"));
        assertTransactionFails("UPDATE script_revisions SET source_code='changed'");
        assertTransactionFails("DELETE FROM script_revisions");
    }

    private void createScripts() throws Exception {
        execute(resource("/db/seed-new-world.sql"));
        execute("""
            BEGIN;
            INSERT INTO objects (dbref, object_type, name, owner_id)
              SELECT 10, 'SCRIPT', 'first script', id FROM objects WHERE dbref=2;
            INSERT INTO objects (dbref, object_type, name, owner_id)
              SELECT 11, 'SCRIPT', 'second script', id FROM objects WHERE dbref=2;
            INSERT INTO scripts (object_id, source_code)
              SELECT id, CASE dbref WHEN 10 THEN 'first draft' ELSE 'other draft' END
              FROM objects WHERE dbref IN (10, 11);
            COMMIT
            """);
    }

    @Test
    public void propertiesEnforceTheirTypeAndExactlyOneValue() throws Exception {
        execute(resource("/db/seed-new-world.sql"));
        execute("""
            INSERT INTO object_properties (object_id, prop_path, prop_type, prop_text)
              SELECT id, '/text', 'STRING', '' FROM objects WHERE dbref=1;
            INSERT INTO object_properties (object_id, prop_path, prop_type, prop_integer)
              SELECT id, '/integer', 'INTEGER', 0 FROM objects WHERE dbref=1;
            INSERT INTO object_properties (object_id, prop_path, prop_type, prop_float)
              SELECT id, '/float', 'FLOAT', 1.5 FROM objects WHERE dbref=1;
            INSERT INTO object_properties (object_id, prop_path, prop_type, prop_boolean)
              SELECT id, '/boolean', 'BOOLEAN', false FROM objects WHERE dbref=1;
            INSERT INTO object_properties (object_id, prop_path, prop_type, prop_json)
              SELECT id, '/array', 'ARRAY', '[1, "two"]'::jsonb FROM objects WHERE dbref=1;
            INSERT INTO object_properties (object_id, prop_path, prop_type, prop_json)
              SELECT id, '/dictionary', 'DICTIONARY', '{"key": "value"}'::jsonb FROM objects WHERE dbref=1;
            """);
        assertEquals(6, scalar("SELECT count(*) FROM object_properties WHERE object_id=(SELECT id FROM objects WHERE dbref=1)"));
        assertTransactionFails("""
            INSERT INTO object_properties (object_id, prop_path, prop_type)
              SELECT id, '/empty', 'STRING' FROM objects WHERE dbref=1
            """);
        assertTransactionFails("""
            INSERT INTO object_properties (object_id, prop_path, prop_type, prop_text, prop_integer)
              SELECT id, '/multiple', 'STRING', 'x', 1 FROM objects WHERE dbref=1
            """);
        assertTransactionFails("""
            INSERT INTO object_properties (object_id, prop_path, prop_type, prop_integer)
              SELECT id, '/wrong', 'STRING', 1 FROM objects WHERE dbref=1
            """);
        assertTransactionFails("""
            INSERT INTO object_properties (object_id, prop_path, prop_type, prop_json)
              SELECT id, '/wrong-json', 'ARRAY', '{}'::jsonb FROM objects WHERE dbref=1
            """);
        assertTransactionFails("""
            INSERT INTO object_properties (object_id, prop_path, prop_type, prop_json)
              SELECT id, '/null-json', 'DICTIONARY', 'null'::jsonb FROM objects WHERE dbref=1
            """);
        assertTransactionFails("""
            INSERT INTO object_properties (object_id, prop_path, prop_type, prop_text)
              SELECT id, '/TEXT', 'STRING', 'duplicate' FROM objects WHERE dbref=1
            """);
        for (String path : new String[] {"text", "/", "/foo//bar", "/foo/", "/foo:bar"}) {
            assertTransactionFails("INSERT INTO object_properties (object_id, prop_path, prop_type, prop_text) "
                    + "SELECT id, '" + path + "', 'STRING', 'x' FROM objects WHERE dbref=1");
        }
    }

    @Test
    public void propertyPathMigrationRejectsConflictsWithoutChangingData() throws Exception {
        execute(resource("/db/seed-new-world.sql"));
        execute("ALTER TABLE object_properties DROP CONSTRAINT object_properties_canonical_path_check");
        execute("DROP INDEX idx_object_properties_canonical_path");
        execute("""
            INSERT INTO object_properties (object_id, prop_path, prop_type, prop_text)
            SELECT id, '/bad//path', 'STRING', 'invalid' FROM objects WHERE dbref=1
            """);
        try {
            execute(resource("/db/legacy/property-path-migration.sql"));
            fail("Invalid paths must fail migration");
        } catch (SQLException expected) {
            execute("ROLLBACK");
        }
        assertEquals(1, scalar("SELECT count(*) FROM object_properties WHERE object_id=(SELECT id FROM objects WHERE dbref=1)"));
        execute("DELETE FROM object_properties WHERE prop_path='/bad//path'");
        execute("""
            INSERT INTO object_properties (object_id, prop_path, prop_type, prop_text)
            SELECT id, '/Color', 'STRING', 'one' FROM objects WHERE dbref=1;
            INSERT INTO object_properties (object_id, prop_path, prop_type, prop_text)
            SELECT id, '/color', 'STRING', 'two' FROM objects WHERE dbref=1;
            """);
        try {
            execute(resource("/db/legacy/property-path-migration.sql"));
            fail("Conflicting paths must fail migration");
        } catch (SQLException expected) {
            execute("ROLLBACK");
        }
        assertEquals(2, scalar("SELECT count(*) FROM object_properties WHERE object_id=(SELECT id FROM objects WHERE dbref=1)"));
        execute("DELETE FROM object_properties WHERE prop_path='/color'");
        execute(resource("/db/legacy/property-path-migration.sql"));
        assertTransactionFails("""
            INSERT INTO object_properties (object_id, prop_path, prop_type, prop_text)
            SELECT id, '/color', 'STRING', 'duplicate' FROM objects WHERE dbref=1
            """);
    }

    @Test
    public void referencePropertiesRetainUuidAfterRecyclingAndDbrefReuse() throws Exception {
        execute(resource("/db/seed-new-world.sql"));
        execute("""
            BEGIN;
            INSERT INTO objects (dbref, object_type, name, owner_id, location_id)
              SELECT 5, 'EXIT', 'old', id, (SELECT id FROM objects WHERE dbref=1)
              FROM objects WHERE dbref=2;
            INSERT INTO exits (object_id) SELECT id FROM objects WHERE dbref=5;
            COMMIT;
            INSERT INTO object_properties (object_id, prop_path, prop_type, prop_reference_id)
              SELECT id, '/reference', 'REFERENCE', (SELECT id FROM objects WHERE dbref=5)
              FROM objects WHERE dbref=1;
            """);
        assertTransactionFails("""
            INSERT INTO object_properties (object_id, prop_path, prop_type, prop_reference_id)
              SELECT id, '/invalid', 'REFERENCE', uuidv7() FROM objects WHERE dbref=1
            """);
        execute("SELECT recycle_world_object((SELECT id FROM objects WHERE dbref=5))");
        assertEquals(1, scalar("""
            SELECT count(*) FROM object_properties p
            LEFT JOIN objects o ON o.id=p.prop_reference_id
            WHERE p.prop_path='/reference' AND o.id IS NULL
            """));
        execute("UPDATE object_properties SET updated_at=clock_timestamp() WHERE prop_path='/reference'");
        assertTransactionFails("""
            UPDATE object_properties SET prop_reference_id=uuidv7() WHERE prop_path='/reference'
            """);
        assertTransactionFails("""
            UPDATE object_properties SET prop_path='/other' WHERE prop_path='/reference'
            """);
        execute("""
            BEGIN;
            INSERT INTO objects (object_type, name, owner_id, location_id)
              SELECT 'EXIT', 'new', id, (SELECT id FROM objects WHERE dbref=1)
              FROM objects WHERE dbref=2;
            INSERT INTO exits (object_id) SELECT id FROM objects WHERE name='new';
            COMMIT;
            """);
        assertEquals(1, scalar("""
            SELECT count(*) FROM object_properties p JOIN objects o ON o.dbref=5
            WHERE p.prop_path='/reference' AND p.prop_reference_id<>o.id
            """));
    }

    @Test(timeout = 15000)
    public void assigningReferenceAndRecyclingTargetAreSerialized() throws Exception {
        execute(resource("/db/seed-new-world.sql"));
        execute("""
            BEGIN;
            INSERT INTO objects (dbref, object_type, name, owner_id, location_id)
              SELECT 5, 'EXIT', 'target', id, (SELECT id FROM objects WHERE dbref=1)
              FROM objects WHERE dbref=2;
            INSERT INTO exits (object_id) SELECT id FROM objects WHERE dbref=5;
            COMMIT
            """);
        ExecutorService executor = Executors.newSingleThreadExecutor();
        CountDownLatch attemptingRecycle = new CountDownLatch(1);
        connection.setAutoCommit(false);
        try {
            execute("""
                INSERT INTO object_properties (object_id, prop_path, prop_type, prop_reference_id)
                  SELECT id, '/reference', 'REFERENCE', (SELECT id FROM objects WHERE dbref=5)
                  FROM objects WHERE dbref=1
                """);
            Future<?> recycling = executor.submit(() -> {
                try (Connection other = database.connect(); Statement statement = other.createStatement()) {
                    statement.execute("SET search_path TO " + schema + ", public");
                    attemptingRecycle.countDown();
                    statement.execute("SELECT recycle_world_object((SELECT id FROM objects WHERE dbref=5))");
                }
                return null;
            });
            assertTrue(attemptingRecycle.await(5, TimeUnit.SECONDS));
            try {
                recycling.get(300, TimeUnit.MILLISECONDS);
                fail("Recycling should wait for the reference assignment");
            } catch (TimeoutException expected) {
                // The reference assignment holds a lock on the target.
            }
            connection.commit();
            recycling.get(5, TimeUnit.SECONDS);
            assertEquals(1, scalar("""
                SELECT count(*) FROM object_properties p
                LEFT JOIN objects o ON o.id=p.prop_reference_id
                WHERE p.prop_path='/reference' AND o.id IS NULL
                """));
        } finally {
            connection.rollback();
            connection.setAutoCommit(true);
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS));
        }
    }

    @Test
    public void explicitAndRecycledDbrefsDoNotCollide() throws Exception {
        execute(resource("/db/seed-new-world.sql"));
        execute("BEGIN; INSERT INTO objects (dbref, object_type, name, owner_id) "
                + "SELECT 100, 'GROUP', 'import', id FROM objects WHERE dbref=2; "
                + "INSERT INTO groups (object_id) SELECT id FROM objects WHERE dbref=100; COMMIT");
        execute("BEGIN; INSERT INTO objects (object_type, name, owner_id) "
                + "SELECT 'GROUP', 'auto', id FROM objects WHERE dbref=2; "
                + "INSERT INTO groups (object_id) SELECT id FROM objects WHERE name='auto'; COMMIT");
        assertEquals(101, scalar("SELECT dbref FROM objects WHERE name='auto'"));
        execute("DELETE FROM objects WHERE dbref=100");
        assertEquals(1, scalar("SELECT count(*) FROM recycled_dbrefs WHERE dbref=100"));
        execute("BEGIN; INSERT INTO objects (dbref, object_type, name, owner_id) "
                + "SELECT 100, 'GROUP', 'reimport', id FROM objects WHERE dbref=2; "
                + "INSERT INTO groups (object_id) SELECT id FROM objects WHERE dbref=100; COMMIT");
        assertEquals(0, scalar("SELECT count(*) FROM recycled_dbrefs WHERE dbref=100"));
        execute("BEGIN; INSERT INTO objects (object_type, name, owner_id) "
                + "SELECT 'GROUP', 'next', id FROM objects WHERE dbref=2; "
                + "INSERT INTO groups (object_id) SELECT id FROM objects WHERE name='next'; COMMIT");
        assertEquals(102, scalar("SELECT dbref FROM objects WHERE name='next'"));
        execute("DELETE FROM objects WHERE dbref=100");
        execute("BEGIN; INSERT INTO objects (object_type, name, owner_id) "
                + "SELECT 'GROUP', 'reused', id FROM objects WHERE dbref=2; "
                + "INSERT INTO groups (object_id) SELECT id FROM objects WHERE name='reused'; COMMIT");
        assertEquals(100, scalar("SELECT dbref FROM objects WHERE name='reused'"));
    }

    @Test(timeout = 15000)
    public void concurrentImportAndAutomaticAllocationAreSerialized() throws Exception {
        execute(resource("/db/seed-new-world.sql"));
        ExecutorService executor = Executors.newSingleThreadExecutor();
        CountDownLatch attemptingInsert = new CountDownLatch(1);
        connection.setAutoCommit(false);
        try {
            execute("INSERT INTO objects (dbref, object_type, name, owner_id) "
                    + "SELECT 100, 'GROUP', 'concurrent import', id FROM objects WHERE dbref=2");
            execute("INSERT INTO groups (object_id) SELECT id FROM objects WHERE dbref=100");
            Future<Long> allocation = executor.submit(() -> {
                try (Connection other = database.connect(); Statement statement = other.createStatement()) {
                    statement.execute("SET search_path TO " + schema + ", public");
                    other.setAutoCommit(false);
                    attemptingInsert.countDown();
                    statement.execute("INSERT INTO objects (object_type, name, owner_id) "
                            + "SELECT 'GROUP', 'concurrent auto', id FROM objects WHERE dbref=2");
                    statement.execute("INSERT INTO groups (object_id) "
                            + "SELECT id FROM objects WHERE name='concurrent auto'");
                    long result;
                    try (ResultSet rows = statement.executeQuery(
                            "SELECT dbref FROM objects WHERE name='concurrent auto'")) {
                        if (!rows.next()) {
                            throw new SQLException("Allocated object was not found");
                        }
                        result = rows.getLong(1);
                    }
                    other.commit();
                    return result;
                }
            });
            assertTrue(attemptingInsert.await(5, TimeUnit.SECONDS));
            try {
                allocation.get(300, TimeUnit.MILLISECONDS);
                fail("Concurrent allocation should wait for the import transaction");
            } catch (TimeoutException expected) {
                // The first transaction holds the allocator lock.
            }
            connection.commit();
            assertEquals(101L, allocation.get(5, TimeUnit.SECONDS).longValue());
        } finally {
            connection.rollback();
            connection.setAutoCommit(true);
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS));
        }
    }

    @Test
    public void validatesObjectTypesAndRejectsUnsafeDeletion() throws Exception {
        execute(resource("/db/seed-new-world.sql"));
        assertTransactionFails("INSERT INTO objects (object_type, name, owner_id) "
                + "SELECT 'THING', 'missing', id FROM objects WHERE dbref=2");
        assertTransactionFails("INSERT INTO things (object_id, home_id) "
                + "SELECT id, id FROM objects WHERE dbref=2");
        assertTransactionFails("DELETE FROM rooms WHERE object_id=(SELECT id FROM objects WHERE dbref=1)");
        assertTransactionFails("UPDATE objects SET object_type='THING' WHERE dbref=1");
        assertTransactionFails("UPDATE objects SET dbref=50 WHERE dbref=1");
        assertTransactionFails("DELETE FROM objects WHERE dbref=1");
        assertEquals(5, scalar("SELECT count(*) FROM objects"));
    }

    @Test
    public void supportsHomeLinksAndUpdatesArrivalOrder() throws Exception {
        execute(resource("/db/seed-new-world.sql"));
        execute("BEGIN; INSERT INTO objects (dbref, object_type, name, owner_id, location_id) "
                + "SELECT 5, 'EXIT', 'door', id, (SELECT id FROM objects WHERE dbref=1) "
                + "FROM objects WHERE dbref=2; "
                + "INSERT INTO exits (object_id) SELECT id FROM objects WHERE dbref=5; COMMIT");
        execute("INSERT INTO exit_links (exit_id, destination_kind, link_order) "
                + "SELECT id, 'HOME', 0 FROM objects WHERE dbref=5");
        assertEquals(1, scalar("SELECT count(*) FROM exit_links WHERE destination_kind='HOME' AND destination_id IS NULL"));
        assertTransactionFails("INSERT INTO exit_links (exit_id, destination_kind, destination_id, link_order) "
                + "SELECT id, 'HOME', id, 1 FROM objects WHERE dbref=5");
        assertTransactionFails("INSERT INTO exit_links (exit_id, destination_kind, link_order) "
                + "SELECT id, 'OBJECT', 1 FROM objects WHERE dbref=5");
        assertTransactionFails("INSERT INTO exit_links (exit_id, destination_kind, link_order) "
                + "SELECT id, 'HOME', 0 FROM objects WHERE dbref=5");
        long before = scalar("SELECT location_order FROM objects WHERE dbref=5");
        execute("UPDATE objects SET location_id=(SELECT id FROM objects WHERE dbref=0) WHERE dbref=5");
        long moved = scalar("SELECT location_order FROM objects WHERE dbref=5");
        assertTrue(moved > before);
        execute("UPDATE objects SET name='renamed' WHERE dbref=5");
        assertEquals(moved, scalar("SELECT location_order FROM objects WHERE dbref=5"));
        execute("UPDATE objects SET location_id=NULL WHERE dbref=5");
        assertTrue(scalar("SELECT location_order FROM objects WHERE dbref=5") > moved);
    }

    @Test
    public void enforcesOwnerHierarchy() throws Exception {
        execute(resource("/db/seed-new-world.sql"));
        assertEquals(1, scalar("SELECT count(*) FROM objects WHERE dbref=3 AND owner_id IS NULL"));
        assertEquals(1, scalar("SELECT count(*) FROM objects p JOIN objects u ON p.owner_id=u.id "
                + "WHERE p.dbref=2 AND u.object_type='USER'"));
        assertTransactionFails("UPDATE objects SET owner_id=(SELECT id FROM objects WHERE dbref=2) WHERE dbref=3");
        assertTransactionFails("UPDATE objects SET owner_id=(SELECT id FROM objects WHERE dbref=2) WHERE dbref=2");
        assertTransactionFails("UPDATE objects SET owner_id=(SELECT id FROM objects WHERE dbref=3) WHERE dbref=0");
        assertTransactionFails("UPDATE objects SET owner_id=NULL WHERE dbref=0");
        assertTransactionFails("DELETE FROM objects WHERE dbref=2");
        assertTransactionFails("DELETE FROM objects WHERE dbref=3");
    }

    @Test
    public void recyclesRoomsAndRemovesPersonasAndUsersWithExplicitPolicies() throws Exception {
        execute(resource("/db/seed-new-world.sql"));
        execute("""
            BEGIN;
            INSERT INTO objects (dbref, object_type, name, owner_id, location_id)
            VALUES
              (10, 'USER', 'other user', NULL, NULL),
              (11, 'PERSONA', 'removed', (SELECT id FROM objects WHERE dbref=3), NULL),
              (12, 'PERSONA', 'replacement', (SELECT id FROM objects WHERE dbref=3), NULL);
            UPDATE objects SET owner_id=(SELECT id FROM objects WHERE dbref=10) WHERE dbref=11;
            INSERT INTO users (object_id, login_name, password_hash)
              SELECT id, 'other', 'locked' FROM objects WHERE dbref=10;
            INSERT INTO personas (object_id, home_id)
              SELECT id, (SELECT id FROM objects WHERE dbref=1) FROM objects WHERE dbref IN (11,12);
            INSERT INTO objects (dbref, object_type, name, owner_id, location_id)
            VALUES
              (13, 'GROUP', 'team', (SELECT id FROM objects WHERE dbref=11), NULL),
              (14, 'ROOM', 'old room', (SELECT id FROM objects WHERE dbref=11), (SELECT id FROM objects WHERE dbref=0)),
              (19, 'ROOM', 'other room', (SELECT id FROM objects WHERE dbref=12), (SELECT id FROM objects WHERE dbref=0));
            INSERT INTO groups (object_id) SELECT id FROM objects WHERE dbref=13;
            INSERT INTO rooms (object_id, drop_to_id)
              SELECT id, CASE WHEN dbref=19 THEN (SELECT id FROM objects WHERE dbref=14) ELSE NULL END
              FROM objects WHERE dbref IN (14,19);
            INSERT INTO objects (dbref, object_type, name, owner_id, location_id)
            VALUES
              (15, 'THING', 'owned thing', (SELECT id FROM objects WHERE dbref=11), (SELECT id FROM objects WHERE dbref=14)),
              (16, 'EXIT', 'old exit', (SELECT id FROM objects WHERE dbref=11), (SELECT id FROM objects WHERE dbref=14)),
              (17, 'THING', 'guest thing', (SELECT id FROM objects WHERE dbref=12), (SELECT id FROM objects WHERE dbref=14)),
              (18, 'PERSONA', 'guest', (SELECT id FROM objects WHERE dbref=10), (SELECT id FROM objects WHERE dbref=14)),
              (20, 'EXIT', 'incoming', (SELECT id FROM objects WHERE dbref=12), (SELECT id FROM objects WHERE dbref=19));
            INSERT INTO things (object_id, home_id)
              SELECT id, (SELECT id FROM objects WHERE dbref=14) FROM objects WHERE dbref IN (15,17);
            INSERT INTO personas (object_id, home_id)
              SELECT id, (SELECT id FROM objects WHERE dbref=14) FROM objects WHERE dbref=18;
            INSERT INTO exits (object_id) SELECT id FROM objects WHERE dbref IN (16,20);
            INSERT INTO exit_links (exit_id, destination_id, link_order)
              VALUES ((SELECT id FROM objects WHERE dbref=20), (SELECT id FROM objects WHERE dbref=14), 0);
            COMMIT
            """);
        assertTransactionFails("SELECT remove_persona((SELECT id FROM objects WHERE dbref=11), 'TRANSFER', "
                + "(SELECT id FROM objects WHERE dbref=12))");
        execute("SELECT deactivate_account_object((SELECT id FROM objects WHERE dbref=11))");
        assertTransactionFails("SELECT remove_persona((SELECT id FROM objects WHERE dbref=11), 'TRANSFER', "
                + "(SELECT id FROM objects WHERE dbref=12))");
        execute("UPDATE objects SET owner_id=(SELECT id FROM objects WHERE dbref=12) WHERE dbref=13");
        assertTransactionFails("SELECT remove_persona((SELECT id FROM objects WHERE dbref=11), 'TRANSFER', "
                + "(SELECT id FROM objects WHERE dbref=10))");
        execute("SELECT recycle_world_object((SELECT id FROM objects WHERE dbref=14))");
        assertEquals(0, scalar("SELECT count(*) FROM objects WHERE dbref IN (14,16)"));
        assertEquals(2, scalar("SELECT count(*) FROM objects WHERE dbref IN (15,17) "
                + "AND location_id=(SELECT id FROM objects WHERE dbref=1)"));
        assertEquals(2, scalar("SELECT count(*) FROM things WHERE object_id IN "
                + "(SELECT id FROM objects WHERE dbref IN (15,17)) AND home_id=(SELECT id FROM objects WHERE dbref=1)"));
        assertEquals(1, scalar("SELECT count(*) FROM personas WHERE object_id=(SELECT id FROM objects WHERE dbref=18) "
                + "AND home_id=(SELECT id FROM objects WHERE dbref=1)"));
        assertEquals(0, scalar("SELECT count(*) FROM exit_links"));
        assertEquals(1, scalar("SELECT count(*) FROM rooms WHERE object_id=(SELECT id FROM objects WHERE dbref=19) "
                + "AND drop_to_id IS NULL"));
        assertTransactionFails("SELECT recycle_world_object((SELECT id FROM objects WHERE dbref=1))");
        execute("SELECT remove_persona((SELECT id FROM objects WHERE dbref=11), 'TRANSFER', "
                + "(SELECT id FROM objects WHERE dbref=12))");
        assertEquals(1, scalar("SELECT count(*) FROM objects WHERE dbref=15 "
                + "AND owner_id=(SELECT id FROM objects WHERE dbref=12)"));
        execute("SELECT deactivate_account_object((SELECT id FROM objects WHERE dbref=10))");
        assertTransactionFails("SELECT remove_user((SELECT id FROM objects WHERE dbref=10))");
        assertTransactionFails("SELECT remove_persona((SELECT id FROM objects WHERE dbref=18), 'RECYCLE')");
        execute("SELECT deactivate_account_object((SELECT id FROM objects WHERE dbref=18))");
        execute("SELECT remove_persona((SELECT id FROM objects WHERE dbref=18), 'RECYCLE')");
        execute("SELECT remove_user((SELECT id FROM objects WHERE dbref=10))");
        assertEquals(0, scalar("SELECT count(*) FROM objects WHERE dbref IN (10,11,18)"));
    }

    @Test
    public void recyclingOwnedObjectsIsAtomicWhenProtectedRoomsAreOwned() throws Exception {
        execute(resource("/db/seed-new-world.sql"));
        execute("SELECT deactivate_account_object((SELECT id FROM objects WHERE dbref=2))");
        assertTransactionFails("SELECT remove_persona((SELECT id FROM objects WHERE dbref=2), 'RECYCLE')");
        assertEquals(5, scalar("SELECT count(*) FROM objects"));
        assertEquals(0, scalar("SELECT count(*) FROM recycled_dbrefs"));
    }

    @Test
    public void personaRemovalCanRecycleOwnedWorldObjectsAndMoveOtherContents() throws Exception {
        execute(resource("/db/seed-new-world.sql"));
        execute("""
            BEGIN;
            INSERT INTO objects (dbref, object_type, name, owner_id, location_id)
              VALUES (10, 'PERSONA', 'owner', (SELECT id FROM objects WHERE dbref=3), NULL);
            INSERT INTO personas (object_id, home_id)
              SELECT id, (SELECT id FROM objects WHERE dbref=1) FROM objects WHERE dbref=10;
            INSERT INTO objects (dbref, object_type, name, owner_id, location_id)
              VALUES (11, 'ROOM', 'owned room', (SELECT id FROM objects WHERE dbref=10),
                      (SELECT id FROM objects WHERE dbref=0));
            INSERT INTO rooms (object_id) SELECT id FROM objects WHERE dbref=11;
            INSERT INTO objects (dbref, object_type, name, owner_id, location_id) VALUES
              (12, 'THING', 'owned', (SELECT id FROM objects WHERE dbref=10),
               (SELECT id FROM objects WHERE dbref=11)),
              (13, 'THING', 'guest', (SELECT id FROM objects WHERE dbref=2),
               (SELECT id FROM objects WHERE dbref=11));
            INSERT INTO things (object_id, home_id)
              SELECT id, (SELECT id FROM objects WHERE dbref=11) FROM objects WHERE dbref IN (12,13);
            COMMIT
            """);
        execute("SELECT deactivate_account_object((SELECT id FROM objects WHERE dbref=10))");
        execute("SELECT remove_persona((SELECT id FROM objects WHERE dbref=10), 'RECYCLE')");
        assertEquals(0, scalar("SELECT count(*) FROM objects WHERE dbref IN (10,11,12)"));
        assertEquals(3, scalar("SELECT count(*) FROM recycled_dbrefs WHERE dbref IN (10,11,12)"));
        assertEquals(1, scalar("SELECT count(*) FROM objects WHERE dbref=13 "
                + "AND location_id=(SELECT id FROM objects WHERE dbref=1)"));
        assertEquals(1, scalar("SELECT count(*) FROM things WHERE object_id=(SELECT id FROM objects WHERE dbref=13) "
                + "AND home_id=(SELECT id FROM objects WHERE dbref=1)"));
    }

    @Test
    public void groupOwnedThingUsesOwningPersonasHomeWhenRoomIsRecycled() throws Exception {
        execute(resource("/db/seed-new-world.sql"));
        execute("""
            BEGIN;
            INSERT INTO objects (dbref, object_type, name, owner_id, location_id) VALUES
              (10, 'GROUP', 'group', (SELECT id FROM objects WHERE dbref=2), NULL),
              (11, 'ROOM', 'old', (SELECT id FROM objects WHERE dbref=2), (SELECT id FROM objects WHERE dbref=0));
            INSERT INTO groups (object_id) SELECT id FROM objects WHERE dbref=10;
            INSERT INTO rooms (object_id) SELECT id FROM objects WHERE dbref=11;
            INSERT INTO objects (dbref, object_type, name, owner_id, location_id)
              VALUES (12, 'THING', 'group item', (SELECT id FROM objects WHERE dbref=10),
                      (SELECT id FROM objects WHERE dbref=11));
            INSERT INTO things (object_id, home_id)
              SELECT id, (SELECT id FROM objects WHERE dbref=11) FROM objects WHERE dbref=12;
            COMMIT
            """);
        assertTransactionFails("SELECT remove_empty_group((SELECT id FROM objects WHERE dbref=10))");
        execute("SELECT recycle_world_object((SELECT id FROM objects WHERE dbref=11))");
        assertEquals(1, scalar("SELECT count(*) FROM things WHERE object_id=(SELECT id FROM objects WHERE dbref=12) "
                + "AND home_id=(SELECT id FROM objects WHERE dbref=1)"));
        assertEquals(1, scalar("SELECT count(*) FROM objects WHERE dbref=12 "
                + "AND location_id=(SELECT id FROM objects WHERE dbref=1)"));
    }

    private void assertTransactionFails(String sql) throws SQLException {
        connection.setAutoCommit(false);
        boolean failed = false;
        try {
            execute(sql);
            execute("SET CONSTRAINTS ALL IMMEDIATE");
            connection.commit();
        } catch (SQLException expected) {
            failed = true;
            connection.rollback();
        } finally {
            connection.setAutoCommit(true);
        }
        assertTrue("Expected database constraint failure: " + sql, failed);
    }

    private void execute(String sql) throws SQLException {
        try (Statement statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }

    private long scalar(String sql) throws SQLException {
        try (Statement statement = connection.createStatement();
                ResultSet result = statement.executeQuery(sql)) {
            assertTrue(result.next());
            long value = result.getLong(1);
            assertFalse(result.wasNull());
            return value;
        }
    }

    private String resource(String name) throws Exception {
        try (InputStream input = getClass().getResourceAsStream(name)) {
            if (input == null) {
                throw new IllegalStateException("Missing resource " + name);
            }
            return new String(input.readAllBytes(), StandardCharsets.UTF_8);
        }
    }
}
