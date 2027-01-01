package org.tinymire;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.tinymire.mpi.DescriptionMpi;
import org.tinymire.mpi.MpiEnvironment;
import org.tinymire.mpi.MpiRequest;

final class ObjectMethods {
    record Frame(UUID initiator, UUID requester, UUID receiver, UUID principal, long ownerGeneration) { }
    private record Start(Frame frame, Optional<String> source, MpiEnvironment environment) { }

    private static final class NameUse {
        boolean requester;
        final Set<UUID> identities = new HashSet<>();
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
        return describe(requester, receiver, null);
    }

    Optional<String> describe(UUID requester, UUID receiver, World.LookCommand command) throws SQLException {
        return describe(requester, receiver, "/_/de", false, false, null, command);
    }

    Optional<String> describeRemote(UUID requester, UUID receiver, UUID container) throws SQLException {
        return describeRemote(requester, receiver, container, null);
    }

    Optional<String> describeRemote(UUID requester, UUID receiver, UUID container, World.LookCommand command)
            throws SQLException {
        return describe(requester, receiver, "/_/de", false, false, container, command);
    }

    String describeDetail(UUID requester, UUID receiver, String path) throws SQLException {
        return describeDetail(requester, receiver, path, false);
    }

    String describeDetail(UUID requester, UUID receiver, String path, boolean remote) throws SQLException {
        return describeDetail(requester, receiver, path, remote, null);
    }

    String describeDetail(UUID requester, UUID receiver, String path, boolean remote, World.LookCommand command)
            throws SQLException {
        if (!DetailLookup.approvedPath(path)) throw new IllegalArgumentException("Invalid detail path.");
        coordinated(() -> {
            authorizeDetail(requester, receiver, null, remote);
            return null;
        });
        return describe(requester, receiver, path, true, remote, null, command)
                .orElseThrow(() -> new IllegalArgumentException("Detail is no longer available."));
    }

    private Optional<String> describe(UUID requester, UUID receiver, String sourcePath, boolean detail, boolean remote,
            UUID container, World.LookCommand command)
            throws SQLException {
        Start start = coordinated(() -> {
            Frame frame = authorizeDescription(requester, receiver, null, detail, remote, container);
            Optional<String> source = container == null ? Optional.empty()
                    : staticDescription(receiver, "/_/rde");
            if (source.isEmpty() || source.orElseThrow().isEmpty()) source = staticDescription(receiver, sourcePath);
            return new Start(frame, source, environment(frame, command, detail, remote, container));
        });
        Frame frame = start.frame();
        NameUse nameUse = new NameUse();
        DescriptionProperties properties = new DescriptionProperties(connection, authorization,
                frame.principal(), frame.requester(), frame.receiver());
        Optional<String> result;
        try {
            boolean validCommand = command != null && !command.input().truncated() && !command.input().rejected();
            result = start.source().map(source -> DescriptionMpi.evaluate(
                    new MpiRequest(source, 0, 1, validCommand ? command.arguments() : "",
                            detail ? "(@detail)" : "(@Desc)", validCommand ? command.name() : ""),
                    (operation, target) -> {
                try {
                    return coordinated(() -> identity(frame, operation, target, properties.executionTarget(),
                            nameUse, detail, remote, container));
                } catch (SQLException e) {
                    throw new DatabaseFailure(e);
                }
            }, new DescriptionMpi.Property() {
                @Override
                public String read(String operation, String path, String target) {
                    return access(() -> properties.read(operation, path, target));
                }

                @Override
                public Optional<String> findMacro(String name) {
                    return access(() -> properties.findMacro(name));
                }

                @Override
                public DescriptionMpi.ListSource openList(String path, String target) {
                    DescriptionProperties.ListSource source = access(() -> properties.resolveList(path, target));
                    return new DescriptionMpi.ListSource() {
                        public int count() { return access(() -> properties.listCount(source)); }
                        public String item(int position) { return access(() -> properties.listItem(source, position)); }
                    };
                }

                @Override
                public DescriptionMpi.ListSource openExecutionList(String path, String target) {
                    DescriptionProperties.ListSource source = access(() -> properties.resolveExecutionList(path, target));
                    return new DescriptionMpi.ListSource() {
                        public int count() { return access(() -> properties.listCount(source)); }
                        public String item(int position) { return access(() -> properties.listItem(source, position)); }
                        public String executableItem(int position) {
                            return access(() -> properties.executeListItem(source, position));
                        }
                    };
                }

                @Override
                public DescriptionMpi.Executable openExecutable(String operation, String path, String target) {
                    DescriptionProperties.Executable code = access(() -> properties.resolveExecutable(operation, path, target));
                    UUID previous = properties.executionTarget();
                    properties.executionTarget(code.target());
                    return new DescriptionMpi.Executable() {
                        public String text() { return code.text(); }
                        public void close() { properties.executionTarget(previous); }
                    };
                }

                @Override
                public String listSelect(String path, String target, int position) {
                    return access(() -> properties.listSelect(path, target, position));
                }

                @Override
                public boolean isDirectory(String path, String target) {
                    return access(() -> properties.isDirectory(path, target));
                }

                @Override
                public List<String> listDirectory(String path, String target) {
                    return access(() -> properties.listDirectory(path, target));
                }

                @Override
                public void store(String value, String path, String target) {
                    mutate(() -> {
                        properties.store(value, path, target);
                        return null;
                    });
                }

                @Override
                public void delete(String path, String target) {
                    mutate(() -> {
                        properties.delete(path, target);
                        return null;
                    });
                }

                private <T> T access(Checked<T> action) {
                    return access(action, false);
                }

                private void mutate(Checked<Void> action) {
                    access(action, true);
                }

                private <T> T access(Checked<T> action, boolean mutation) {
                    try {
                        return coordinated(() -> {
                            authorizeDescription(frame.requester(), frame.receiver(), frame, detail, remote, container);
                            if (mutation) recheckDisclosures(frame, nameUse, start.environment(), properties);
                            return action.run();
                        });
                    } catch (SQLException e) {
                        throw new DatabaseFailure(e);
                    }
                }
            }, start.environment()));
        } catch (DatabaseFailure e) {
            throw e.failure;
        }
        coordinated(() -> {
            authorizeDescription(requester, receiver, frame, detail, remote, container);
            recheckDisclosures(frame, nameUse, start.environment(), properties);
            return null;
        });
        return result;
    }

    private void recheckDisclosures(Frame frame, NameUse nameUse, MpiEnvironment environment,
            DescriptionProperties properties) throws SQLException {
        if (nameUse.requester && !canReadRequesterName(frame)) {
            throw new IllegalArgumentException("Requester name access was revoked.");
        }
        for (UUID object : nameUse.identities) {
            if (!information(frame).canIdentity(object)) {
                throw new IllegalArgumentException("Description identity access was revoked.");
            }
        }
        if (environment.principalVisible() && !canReadPrincipal(frame)) {
            throw new IllegalArgumentException("Description principal access was revoked.");
        }
        properties.recheck();
    }

    private boolean canReadPrincipal(Frame frame) throws SQLException {
        return frame.receiver().equals(frame.principal())
                || information(frame).canRelationships(frame.receiver()) && information(frame).canIdentity(frame.principal());
    }

    private MpiEnvironment environment(Frame frame, World.LookCommand command, boolean detail, boolean remote,
            UUID container)
            throws SQLException {
        Map<String, MpiEnvironment.Value> fields = new HashMap<>();
        fields.put("invocation.kind", MpiEnvironment.Value.available("description"));
        String requester = dbref(frame.requester());
        fields.put("initiator", MpiEnvironment.Value.available(requester));
        fields.put("requester", MpiEnvironment.Value.available(requester));
        fields.put("receiver", MpiEnvironment.Value.available(dbref(frame.receiver())));
        fields.put("script", MpiEnvironment.Value.absent(MpiEnvironment.Status.NOT_APPLICABLE));
        fields.put("script.owner", MpiEnvironment.Value.absent(MpiEnvironment.Status.NOT_APPLICABLE));
        fields.put("script.revisionid", MpiEnvironment.Value.absent(MpiEnvironment.Status.NOT_APPLICABLE));
        if (command != null) {
            fields.put("origin.kind", MpiEnvironment.Value.available("command"));
            fields.put("invocation.caller", MpiEnvironment.Value.absent(MpiEnvironment.Status.NOT_APPLICABLE));
            fields.put("command.name", MpiEnvironment.Value.available(command.name()));
            fields.put("command.truncated", MpiEnvironment.Value.available(command.input().truncated() ? "1" : "0"));
            fields.put("command.rejected", MpiEnvironment.Value.available(command.input().rejected() ? "1" : "0"));
            if (!command.input().truncated() && !command.input().rejected()) {
                fields.put("command.line", MpiEnvironment.Value.available(command.input().line()));
                fields.put("command.arguments", MpiEnvironment.Value.available(command.arguments()));
            }
        }
        return new MpiEnvironment(fields, () -> {
            try {
                return coordinated(() -> {
                    authorizeDescription(frame.requester(), frame.receiver(), frame, detail, remote, container);
                    return canReadPrincipal(frame)
                            ? MpiEnvironment.Value.available(dbref(frame.principal()))
                            : MpiEnvironment.Value.absent(MpiEnvironment.Status.WITHHELD);
                });
            } catch (SQLException e) {
                throw new DatabaseFailure(e);
            }
        });
    }

    private String dbref(UUID object) throws SQLException {
        try (PreparedStatement query = connection.prepareStatement(
                "SELECT dbref FROM objects WHERE id=? AND object_type <> 'USER'")) {
            query.setObject(1, object);
            try (ResultSet rows = query.executeQuery()) {
                if (!rows.next()) throw new SQLException("Description context identity is unavailable.");
                return "#" + rows.getLong(1);
            }
        }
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

    private String identity(Frame frame, String operation, String target, UUID executionTarget, NameUse nameUse, boolean detail,
            boolean remote, UUID container)
            throws SQLException {
        authorizeDescription(frame.requester(), frame.receiver(), frame, detail, remote, container);
        target = target.strip();
        boolean requester = target.equalsIgnoreCase("me");
        if (!requester && !target.equalsIgnoreCase("this")) {
            throw new IllegalArgumentException("MPI description identity requires me or this.");
        }
        UUID object = requester ? frame.requester() : executionTarget;
        if (!requester && !object.equals(frame.receiver())) {
            if (!information(frame).canIdentity(object)) {
                throw new IllegalArgumentException("Execution target identity access denied.");
            }
            nameUse.identities.add(object);
        }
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
