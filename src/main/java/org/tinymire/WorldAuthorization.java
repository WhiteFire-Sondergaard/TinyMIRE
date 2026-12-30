package org.tinymire;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.UUID;

interface WorldAuthorization {
    boolean allows(UUID actor, UUID target, String action);

    default WorldAuthorization forScript(boolean wizardAuthority) {
        throw new IllegalStateException("Authorization policy does not support script authority.");
    }

    default boolean allows(Connection connection, UUID actor, UUID target, String action) throws SQLException {
        return allows(actor, target, action);
    }

    // Future callers must coordinate and recheck this decision before disclosing information.
    default boolean allowsRemoteLook(Connection connection, UUID actor, UUID container, UUID target)
            throws SQLException {
        return false;
    }

    default boolean allowsProperty(UUID actor, UUID target, String path, String action) {
        return allows(actor, target, action);
    }

    default boolean allowsProperty(Connection connection, UUID actor, UUID target, String path, String action)
            throws SQLException {
        return allowsProperty(actor, target, path, action);
    }

    default boolean allowsScriptProperty(Connection connection, UUID actor, UUID script, UUID invoker, UUID target,
            String path, String action) throws SQLException {
        return allowsProperty(connection, actor, target, path, action);
    }

    default boolean allowsMethodProperty(Connection connection, UUID actor, UUID receiver, UUID target,
            String path, String action) throws SQLException {
        return allowsProperty(connection, actor, target, path, action);
    }

    default boolean allowsBaseProperty(Connection connection, UUID actor, UUID target, String path, String action)
            throws SQLException {
        return allowsProperty(connection, actor, target, path, action);
    }

    default boolean allowsCapabilityCommand(Connection connection, UUID actor, UUID subject, String action)
            throws SQLException {
        return false;
    }

    default boolean hasCapability(Connection connection, UUID principal, String capability, UUID target)
            throws SQLException {
        return false;
    }

    default boolean canManageObjectCapability(Connection connection, UUID actor, UUID target, String capability)
            throws SQLException {
        return false;
    }

    default boolean canManagePrincipalCapability(Connection connection, UUID actor, UUID subject,
            String capability, boolean revoke) throws SQLException {
        return false;
    }
}
