package org.tinymire;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;
import java.util.UUID;

final class RemoteLookPolicy {
    private RemoteLookPolicy() { }

    static List<String> command(Connection connection, UUID actor, String targetText, String argument,
            WorldAuthorization authorization) throws SQLException {
        return ObjectPolicies.objectCommand(connection, actor, targetText, "look.remote", argument, authorization);
    }
}
