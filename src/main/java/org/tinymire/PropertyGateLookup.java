package org.tinymire;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.EnumSet;
import java.util.Set;
import java.util.UUID;

/** Loads matching path-scoped rules; each policy applies its own precedence. */
final class PropertyGateLookup {
    record Facts(boolean sameOwner, boolean publishAllow, boolean publishDeny,
            boolean siteAllow, boolean ownerAllow, boolean sourceDeny, Set<GateDecision.Effect> acceptance) { }

    private PropertyGateLookup() { }

    static Facts read(Connection connection, String policy, UUID principal, UUID receiver, UUID source, String path,
            boolean principalIsConsumerObject) throws SQLException {
        boolean sameOwner;
        boolean publishAllow = false;
        boolean publishDeny = false;
        boolean siteAllow = false;
        boolean ownerAllow = false;
        boolean sourceDeny = false;
        Set<GateDecision.Effect> acceptance = EnumSet.noneOf(GateDecision.Effect.class);
        try (PreparedStatement query = connection.prepareStatement("""
                SELECT source.owner_id, source_owner.object_type::text, source_owner.owner_id,
                       r.rule_kind, r.authority, r.effect
                FROM objects source
                JOIN objects principal ON principal.id=? AND principal.object_type IN ('PERSONA', 'GROUP')
                LEFT JOIN objects source_owner ON source_owner.id=source.owner_id
                LEFT JOIN policy_gate_rules r ON r.policy_name=?
                    AND (r.prop_path=?::citext OR (r.subtree AND
                         (r.prop_path='/' OR left(lower(?), char_length(r.prop_path::text)+1)
                             =lower(r.prop_path::text)||'/')))
                    AND (r.rule_kind='PUBLISH' OR (
                        (r.source_kind='ANY'
                         OR (r.source_kind='OBJECT' AND r.source_id=source.id)
                         OR (r.source_kind='OWNER' AND r.source_id IN (source.id, source.owner_id)))
                        AND (r.consumer_kind='ANY'
                         OR ((r.consumer_kind='OWNER' OR (? AND r.consumer_kind='OBJECT'))
                             AND (r.consumer_id=principal.id
                                  OR (principal.object_type='GROUP' AND r.consumer_id=principal.owner_id)))
                         OR (r.consumer_kind='OBJECT' AND r.consumer_id=?))))
                WHERE source.id=? AND source.object_type <> 'USER'
                """)) {
            query.setObject(1, principal);
            query.setString(2, policy);
            query.setString(3, path);
            query.setString(4, path);
            query.setBoolean(5, principalIsConsumerObject);
            query.setObject(6, receiver);
            query.setObject(7, source);
            try (ResultSet rows = query.executeQuery()) {
                if (!rows.next()) throw new SQLException("Property gate context is unavailable.");
                UUID owner = rows.getObject(1, UUID.class);
                sameOwner = source.equals(principal) || principal.equals(owner)
                        || ("GROUP".equals(rows.getString(2))
                            && principal.equals(rows.getObject(3, UUID.class)));
                do {
                    String kind = rows.getString(4);
                    if (kind == null) continue;
                    String authority = rows.getString(5);
                    GateDecision.Effect effect = GateDecision.Effect.fromStorage(rows.getString(6));
                    switch (kind) {
                        case "PUBLISH" -> {
                            if (effect == GateDecision.Effect.ALLOW) publishAllow = true;
                            else if (effect == GateDecision.Effect.DENY) publishDeny = true;
                            else throw new IllegalStateException("Invalid publication gate effect.");
                        }
                        case "SOURCE" -> {
                            if (effect == GateDecision.Effect.DENY) sourceDeny = true;
                            else if (effect == GateDecision.Effect.ALLOW) {
                                if (authority.equals("SITE")) siteAllow = true;
                                else if (authority.equals("SOURCE")) ownerAllow = true;
                                else throw new IllegalStateException("Invalid source gate authority.");
                            } else throw new IllegalStateException("Invalid source gate effect.");
                        }
                        case "ACCEPT" -> {
                            if (effect == GateDecision.Effect.INHERIT) {
                                throw new IllegalStateException("Invalid acceptance gate effect.");
                            }
                            acceptance.add(effect);
                        }
                        default -> throw new IllegalStateException("Unknown property gate rule kind.");
                    }
                } while (rows.next());
            }
        }
        return new Facts(sameOwner, publishAllow, publishDeny, siteAllow, ownerAllow, sourceDeny, acceptance);
    }
}
