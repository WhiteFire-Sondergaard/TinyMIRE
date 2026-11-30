package org.tinymire;

import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Arrays;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicLong;
import java.util.logging.Logger;

final class LoginService {
    private static final Logger LOG = Logger.getLogger(LoginService.class.getName());
    private final Database database;
    private final ServerConfig.AuthenticationConfig config;
    private final Semaphore checks;
    private final AtomicLong lastCleanup = new AtomicLong();

    private record Candidate(UUID persona, UUID user, String userHash, String personaHash) { }

    LoginService(Database database, ServerConfig.AuthenticationConfig config) {
        this.database = database;
        this.config = config;
        this.checks = new Semaphore(config.maxConcurrentChecks());
    }

    boolean blocked(InetAddress address) throws SQLException {
        try (Connection connection = database.connect();
                PreparedStatement query = connection.prepareStatement("""
                        SELECT EXISTS (SELECT 1 FROM login_ip_blocks
                            WHERE address=?::inet AND expires_at > clock_timestamp())
                        """)) {
            query.setString(1, address.getHostAddress());
            try (ResultSet rows = query.executeQuery()) {
                rows.next();
                return rows.getBoolean(1);
            }
        }
    }

    Optional<UUID> authenticate(String name, String password, InetAddress address) throws SQLException {
        byte[] secret = password.getBytes(StandardCharsets.US_ASCII);
        try (Connection connection = database.connect()) {
            cleanup(connection);
            connection.setAutoCommit(false);
            try {
                String ip = address.getHostAddress();
                try (PreparedStatement lock = connection.prepareStatement(
                        "SELECT pg_advisory_xact_lock(hashtextextended(?::text, 1414348115))")) {
                    lock.setString(1, ip);
                    lock.execute();
                }
                if (isBlocked(connection, ip)) {
                    connection.commit();
                    return Optional.empty();
                }
                Candidate candidate = findCandidate(connection, name);
                boolean personaLocked = candidate != null && isPersonaLocked(connection, candidate.persona());
                if (!checks.tryAcquire()) {
                    throw new SQLException("Password verification capacity exhausted");
                }
                boolean userMatch;
                boolean personaMatch;
                try {
                    userMatch = PasswordHashes.verify(secret, candidate == null ? null : candidate.userHash());
                    personaMatch = PasswordHashes.verify(secret,
                            candidate == null || userMatch ? null : candidate.personaHash());
                } finally {
                    checks.release();
                }
                if (!personaLocked && candidate != null && (userMatch || personaMatch)
                        && stillValid(connection, candidate)) {
                    String matchedHash = userMatch ? candidate.userHash() : candidate.personaHash();
                    if (config.migrateToArgon2id() && PasswordHashes.canMigrate(matchedHash, secret)) {
                        migrate(connection, candidate, userMatch, secret);
                    }
                    connection.commit();
                    return Optional.of(candidate.persona());
                }
                boolean newlyBlocked = recordFailure(connection, ip, candidate == null ? null : candidate.persona());
                connection.commit();
                if (newlyBlocked) {
                    LOG.warning("AUTH_IP_BLOCK ip=" + ip);
                }
                return Optional.empty();
            } catch (SQLException | RuntimeException e) {
                try {
                    connection.rollback();
                } catch (SQLException rollbackError) {
                    e.addSuppressed(rollbackError);
                }
                throw e;
            }
        } finally {
            Arrays.fill(secret, (byte) 0);
        }
    }

    private void cleanup(Connection connection) throws SQLException {
        long now = System.nanoTime();
        long last = lastCleanup.get();
        if (last != 0 && now - last < 60_000_000_000L) {
            return;
        }
        if (!lastCleanup.compareAndSet(last, now)) {
            return;
        }
        try {
            try (PreparedStatement delete = connection.prepareStatement(
                    "DELETE FROM login_failures WHERE failed_at <= clock_timestamp() - ? * interval '1 second'")) {
                delete.setInt(1, config.windowSeconds());
                delete.executeUpdate();
            }
            try (PreparedStatement delete = connection.prepareStatement(
                    "DELETE FROM login_ip_blocks WHERE expires_at <= clock_timestamp()")) {
                delete.executeUpdate();
            }
            try (PreparedStatement delete = connection.prepareStatement(
                    "DELETE FROM login_persona_locks WHERE expires_at <= clock_timestamp()")) {
                delete.executeUpdate();
            }
        } catch (SQLException e) {
            lastCleanup.compareAndSet(now, 0);
            throw e;
        }
    }

    private static boolean isBlocked(Connection connection, String ip) throws SQLException {
        try (PreparedStatement query = connection.prepareStatement("""
                SELECT EXISTS (SELECT 1 FROM login_ip_blocks
                    WHERE address=?::inet AND expires_at > clock_timestamp())
                """)) {
            query.setString(1, ip);
            try (ResultSet rows = query.executeQuery()) {
                rows.next();
                return rows.getBoolean(1);
            }
        }
    }

    private static boolean isPersonaLocked(Connection connection, UUID persona) throws SQLException {
        try (PreparedStatement query = connection.prepareStatement("""
                SELECT EXISTS (SELECT 1 FROM login_persona_locks
                    WHERE persona_id=? AND expires_at > clock_timestamp())
                """)) {
            query.setObject(1, persona);
            try (ResultSet rows = query.executeQuery()) {
                rows.next();
                return rows.getBoolean(1);
            }
        }
    }

    private static Candidate findCandidate(Connection connection, String name) throws SQLException {
        try (PreparedStatement query = connection.prepareStatement("""
                SELECT o.id, u.object_id, u.password_hash, p.legacy_password_hash
                FROM objects o JOIN personas p ON p.object_id=o.id AND p.is_active
                JOIN users u ON u.object_id=o.owner_id AND u.is_active
                JOIN rooms r ON r.object_id=o.location_id
                WHERE o.object_type='PERSONA' AND lower(o.name)=lower(?)
                LIMIT 2
                """)) {
            query.setString(1, name);
            try (ResultSet rows = query.executeQuery()) {
                if (!rows.next()) {
                    return null;
                }
                Candidate result = new Candidate(rows.getObject(1, UUID.class), rows.getObject(2, UUID.class),
                        rows.getString(3), rows.getString(4));
                return rows.next() ? null : result;
            }
        }
    }

    private static boolean stillValid(Connection connection, Candidate candidate) throws SQLException {
        try (PreparedStatement query = connection.prepareStatement("""
                SELECT o.id FROM objects o JOIN personas p ON p.object_id=o.id AND p.is_active
                JOIN users u ON u.object_id=o.owner_id AND u.is_active
                JOIN rooms r ON r.object_id=o.location_id
                WHERE o.id=? AND u.object_id=? AND u.password_hash=?
                  AND p.legacy_password_hash IS NOT DISTINCT FROM ?
                  AND NOT EXISTS (SELECT 1 FROM login_persona_locks l
                      WHERE l.persona_id=o.id AND l.expires_at > clock_timestamp())
                FOR UPDATE OF o, p, u
                """)) {
            query.setObject(1, candidate.persona());
            query.setObject(2, candidate.user());
            query.setString(3, candidate.userHash());
            query.setString(4, candidate.personaHash());
            try (ResultSet rows = query.executeQuery()) {
                return rows.next();
            }
        }
    }

    private void migrate(Connection connection, Candidate candidate, boolean user, byte[] password)
            throws SQLException {
        if (!checks.tryAcquire()) {
            throw new SQLException("Password migration capacity exhausted");
        }
        String upgraded;
        try {
            upgraded = PasswordHashes.argon2id(password);
        } finally {
            checks.release();
        }
        String sql = user ? "UPDATE users SET password_hash=? WHERE object_id=? AND password_hash=?"
                : "UPDATE personas SET legacy_password_hash=? WHERE object_id=? AND legacy_password_hash=?";
        try (PreparedStatement update = connection.prepareStatement(sql)) {
            update.setString(1, upgraded);
            update.setObject(2, user ? candidate.user() : candidate.persona());
            update.setString(3, user ? candidate.userHash() : candidate.personaHash());
            if (update.executeUpdate() != 1) {
                throw new SQLException("Password changed during migration");
            }
        }
    }

    private boolean recordFailure(Connection connection, String ip, UUID persona) throws SQLException {
        try (PreparedStatement insert = connection.prepareStatement(
                "INSERT INTO login_failures (address, persona_id) VALUES (?::inet, ?)")) {
            insert.setString(1, ip);
            insert.setObject(2, persona);
            insert.executeUpdate();
        }
        try (PreparedStatement query = connection.prepareStatement("""
                SELECT count(*) FROM login_failures WHERE address=?::inet
                  AND failed_at > clock_timestamp() - ? * interval '1 second'
                """)) {
            query.setString(1, ip);
            query.setInt(2, config.windowSeconds());
            try (ResultSet rows = query.executeQuery()) {
                rows.next();
                if (rows.getLong(1) < config.failureLimit()) {
                    return false;
                }
            }
        }
        try (PreparedStatement insert = connection.prepareStatement("""
                INSERT INTO login_ip_blocks (address, expires_at)
                VALUES (?::inet, clock_timestamp() + ? * interval '1 second')
                ON CONFLICT (address) DO UPDATE SET expires_at=EXCLUDED.expires_at
                """)) {
            insert.setString(1, ip);
            insert.setInt(2, config.lockSeconds());
            insert.executeUpdate();
        }
        try (PreparedStatement insert = connection.prepareStatement("""
                INSERT INTO login_persona_locks (persona_id, expires_at)
                SELECT attempted.persona_id, clock_timestamp() + ? * interval '1 second'
                FROM (SELECT DISTINCT persona_id FROM login_failures
                    WHERE address=?::inet AND persona_id IS NOT NULL
                      AND failed_at > clock_timestamp() - ? * interval '1 second') attempted
                ORDER BY attempted.persona_id
                ON CONFLICT (persona_id) DO UPDATE SET expires_at=EXCLUDED.expires_at
                  WHERE login_persona_locks.expires_at <= clock_timestamp()
                """)) {
            insert.setInt(1, config.lockSeconds());
            insert.setString(2, ip);
            insert.setInt(3, config.windowSeconds());
            insert.executeUpdate();
        }
        return true;
    }
}
