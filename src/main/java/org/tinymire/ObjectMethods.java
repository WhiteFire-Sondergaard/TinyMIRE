package org.tinymire;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Optional;
import java.util.UUID;
import org.tinymire.mpi.DescriptionMpi;

final class ObjectMethods {
    record Frame(UUID initiator, UUID requester, UUID receiver, UUID principal, long ownerGeneration) { }
    private record Start(Frame frame, Optional<String> source) { }

    private static final class NameUse {
        boolean requester;
    }

    @FunctionalInterface
    interface Checked<T> {
        T run() throws SQLException;
    }

    private static final class DatabaseFailure extends RuntimeException {
        private final SQLException failure;

        DatabaseFailure(SQLException cause) {
            super(cause);
            this.failure = cause;
        }
    }

    private final Connection connection;
    private final WorldAuthorization authorization;

    ObjectMethods(Connection connection, WorldAuthorization authorization) {
        this.connection = connection;
        this.authorization = authorization;
    }

    Optional<String> describe(UUID requester, UUID receiver) throws SQLException {
        return describe(requester, receiver, "/_/de", false, false, null);
    }

    Optional<String> describeRemote(UUID requester, UUID receiver, UUID container) throws SQLException {
        return describe(requester, receiver, "/_/de", false, false, container);
    }

    String describeDetail(UUID requester, UUID receiver, String path) throws SQLException {
        return describeDetail(requester, receiver, path, false);
    }

    String describeDetail(UUID requester, UUID receiver, String path, boolean remote) throws SQLException {
        if (!DetailLookup.approvedPath(path)) throw new IllegalArgumentException("Invalid detail path.");
        coordinated(() -> {
            authorizeDetail(requester, receiver, null, remote);
            return null;
        });
        return describe(requester, receiver, path, true, remote, null)
                .orElseThrow(() -> new IllegalArgumentException("Detail is no longer available."));
    }

    private Optional<String> describe(UUID requester, UUID receiver, String sourcePath, boolean detail, boolean remote,
            UUID container)
            throws SQLException {
        Start start = coordinated(() -> {
            Frame frame = authorizeDescription(requester, receiver, null, detail, remote, container);
            Optional<String> source = container == null ? Optional.empty()
                    : staticDescription(receiver, "/_remote_desc");
            if (source.isEmpty() || source.orElseThrow().isEmpty()) source = staticDescription(receiver, sourcePath);
            return new Start(frame, source);
        });
        Frame frame = start.frame();
        NameUse nameUse = new NameUse();
        DescriptionProperties properties = new DescriptionProperties(connection, authorization,
                frame.principal(), frame.requester(), frame.receiver());
        Optional<String> result;
        try {
            result = start.source().map(source -> DescriptionMpi.evaluate(source, (operation, target) -> {
                try {
                    return coordinated(() -> identity(frame, operation, target, nameUse, detail, remote, container));
                } catch (SQLException e) {
                    throw new DatabaseFailure(e);
                }
            }, (operation, path, target) -> {
                try {
                    return coordinated(() -> {
                        authorizeDescription(frame.requester(), frame.receiver(), frame, detail, remote, container);
                        return properties.read(operation, path, target);
                    });
                } catch (SQLException e) {
                    throw new DatabaseFailure(e);
                }
            }));
        } catch (DatabaseFailure e) {
            throw e.failure;
        }
        coordinated(() -> {
            authorizeDescription(requester, receiver, frame, detail, remote, container);
            if (nameUse.requester && !canReadRequesterName(frame)) {
                throw new IllegalArgumentException("Requester name access was revoked.");
            }
            properties.recheck();
            return null;
        });
        return result;
    }

    private Frame authorizeDescription(UUID requester, UUID receiver, Frame expected, boolean detail, boolean remote,
            UUID container)
            throws SQLException {
        return detail ? authorizeDetail(requester, receiver, expected, remote)
                : authorize(requester, receiver, expected, container);
    }

    Frame authorizeDetail(UUID requester, UUID receiver, Frame expected, boolean remote) throws SQLException {
        Frame frame = authorize(requester, receiver, expected);
        if (remote) {
            if (!authorization.allowsRemoteLook(connection, requester, receiver, null)) {
                throw new IllegalArgumentException("Remote detail access denied.");
            }
        } else if (!LocalLook.currentRoom(connection, requester, receiver)) {
            throw new IllegalArgumentException("Detail requires the current room.");
        }
        return frame;
    }

    Frame authorize(UUID requester, UUID receiver, Frame expected) throws SQLException {
        return authorize(requester, receiver, expected, null);
    }

    Frame authorize(UUID requester, UUID receiver, Frame expected, UUID container) throws SQLException {
        DatabaseWorld.requirePersona(connection, requester, false);
        if (container == null && !LocalLook.local(connection, requester, receiver)) {
            throw new SQLException("Describe requires a local receiver");
        }
        if (container != null) {
            ObjectInformation information = new ObjectInformation(connection, authorization, requester, requester);
            if (!LocalLook.local(connection, requester, container) || !information.canIdentity(container)
                    || !information.canSeeDark(receiver)
                    || !authorization.allowsRemoteLook(connection, requester, container, receiver)) {
                throw new IllegalArgumentException("Remote object access denied.");
            }
        }
        Frame frame;
        try (PreparedStatement query = connection.prepareStatement("""
                SELECT CASE WHEN receiver.object_type='PERSONA' THEN receiver.id ELSE receiver.owner_id END,
                       receiver.owner_generation
                FROM objects receiver WHERE receiver.id=?
                """)) {
            query.setObject(1, receiver);
            try (ResultSet rows = query.executeQuery()) {
                if (!rows.next()) {
                    throw new SQLException("Describe requires a local receiver");
                }
                frame = new Frame(requester, requester, receiver, rows.getObject(1, UUID.class), rows.getLong(2));
            }
        }
        if (expected != null && (!frame.principal().equals(expected.principal())
                || frame.ownerGeneration() != expected.ownerGeneration())) {
            throw new IllegalArgumentException("Description receiver ownership changed.");
        }
        if (!authorization.allows(connection, requester, receiver, "look")) {
            throw new SQLException("Policy denied looking at the object");
        }
        try {
            ExecutionContext.requirePrincipal(connection, frame.principal());
        } catch (ScriptPermissionException e) {
            throw new IllegalArgumentException("Description principal is unavailable.", e);
        }
        return frame;
    }

    private String identity(Frame frame, String operation, String target, NameUse nameUse, boolean detail,
            boolean remote, UUID container)
            throws SQLException {
        authorizeDescription(frame.requester(), frame.receiver(), frame, detail, remote, container);
        target = target.strip();
        boolean requester = target.equalsIgnoreCase("me");
        if (!requester && !target.equalsIgnoreCase("this")) {
            throw new IllegalArgumentException("MPI description identity requires me or this.");
        }
        UUID object = requester ? frame.requester() : frame.receiver();
        if (operation.equals("NAME")) {
            if (requester) {
                if (!canReadRequesterName(frame)) {
                    throw new IllegalArgumentException("Requester name access denied.");
                }
                nameUse.requester = true;
            } else if (!information(frame).canIdentity(object)) {
                throw new IllegalArgumentException("Receiver identity access denied.");
            }
        }
        try (PreparedStatement query = connection.prepareStatement(
                "SELECT name, dbref FROM objects WHERE id=? AND object_type <> 'USER'")) {
            query.setObject(1, object);
            try (ResultSet rows = query.executeQuery()) {
                if (!rows.next()) throw new SQLException("Description identity is unavailable");
                return operation.equals("NAME") ? rows.getString(1) : "#" + rows.getLong(2);
            }
        }
    }

    private boolean canReadRequesterName(Frame frame) throws SQLException {
        return RequesterNamePolicy.allows(connection, frame.requester())
                || information(frame).canIdentity(frame.requester())
                || authorization.forScript(false).hasCapability(connection, frame.receiver(),
                        "object.read_identity", frame.requester());
    }

    private ObjectInformation information(Frame frame) {
        return new ObjectInformation(connection, authorization.forScript(false), frame.principal(), frame.receiver());
    }

    <T> T coordinated(Checked<T> action) throws SQLException {
        if (!connection.getAutoCommit()) {
            throw new IllegalStateException("Description requires an unallocated database transaction.");
        }
        connection.setAutoCommit(false);
        Throwable failure = null;
        try {
            Building.lockStructure(connection);
            try (PreparedStatement lock = connection.prepareStatement("SELECT pg_advisory_xact_lock(1414348114, 3)")) {
                lock.execute();
            }
            T result = action.run();
            connection.commit();
            return result;
        } catch (SQLException | RuntimeException | Error e) {
            failure = e;
            try {
                connection.rollback();
            } catch (SQLException rollbackError) {
                e.addSuppressed(rollbackError);
            }
            throw e;
        } finally {
            try {
                connection.setAutoCommit(true);
            } catch (SQLException e) {
                if (failure != null) failure.addSuppressed(e);
                else throw e;
            }
        }
    }

    private Optional<String> staticDescription(UUID receiver, String path) throws SQLException {
        try (PreparedStatement query = connection.prepareStatement("""
                SELECT prop_type, prop_text FROM object_properties
                WHERE object_id=? AND lower(prop_path)=lower(?)
                """)) {
            query.setObject(1, receiver);
            query.setString(2, path);
            try (ResultSet rows = query.executeQuery()) {
                if (!rows.next()) return Optional.empty();
                if (!rows.getString(1).equals("STRING")) {
                    throw new SQLException("Description must be a STRING property");
                }
                return Optional.of(rows.getString(2));
            }
        }
    }
}
