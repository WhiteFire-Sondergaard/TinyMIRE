package org.tinymire;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.UUID;

/** Source eligibility and consumer trust for future MPI property execution. */
final class ExecutionPropertyGate {
    enum Policy {
        MACRO("mpi.macro"), PROPERTY("mpi.property");

        private final String name;

        Policy(String name) {
            this.name = name;
        }
    }

    private ExecutionPropertyGate() { }

    /** The principal is the consuming object's server-selected owner, not a nested lookup target. */
    static boolean allows(Connection connection, Policy policy, UUID principal, UUID receiver,
            UUID source, String path) throws SQLException {
        PropertyGateLookup.Facts rules = PropertyGateLookup.read(
                connection, policy.name, principal, receiver, source, path, false);
        if (rules.acceptance().contains(GateDecision.Effect.MANDATORY_ALLOW)) {
            throw new IllegalStateException("MPI execution gates do not support mandatory acceptance.");
        }
        boolean eligible = !rules.sourceDeny() && (rules.sameOwner() || rules.siteAllow()
                || (rules.publishAllow() && !rules.publishDeny() && rules.ownerAllow()));
        return eligible && !rules.acceptance().contains(GateDecision.Effect.DENY)
                && (rules.sameOwner() || rules.acceptance().contains(GateDecision.Effect.ALLOW));
    }
}
