package org.tinymire;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.UUID;

final class EnvironmentPropertyGate {
    private EnvironmentPropertyGate() { }

    static boolean allows(Connection connection, UUID principal, UUID receiver, UUID source, String path)
            throws SQLException {
        PropertyGateLookup.Facts rules = PropertyGateLookup.read(
                connection, "envprop", principal, receiver, source, path, true);
        boolean ownerPublished = !wizardReadPath(path) && rules.publishAllow()
                && !rules.publishDeny() && rules.ownerAllow();
        boolean ownershipDefault = !wizardReadPath(path) && rules.sameOwner();
        boolean eligible = !rules.sourceDeny() && (rules.siteAllow() || ownerPublished || ownershipDefault);
        return GateDecision.envprop(eligible, ownershipDefault || rules.siteAllow() || ownerPublished,
                rules.acceptance());
    }

    static boolean wizardReadPath(String path) {
        for (String component : path.split("/")) {
            if (component.startsWith("@")) return true;
        }
        return false;
    }
}
