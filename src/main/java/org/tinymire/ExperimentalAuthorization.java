package org.tinymire;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.UUID;
import org.casbin.jcasbin.main.Enforcer;
import org.casbin.jcasbin.model.Model;

final class ExperimentalAuthorization implements WorldAuthorization {
    private final Enforcer enforcer;

    private record Facts(boolean active, boolean targetValid, boolean wizard, boolean manager,
            boolean owner, boolean member, boolean granted) { }

    ExperimentalAuthorization() {
        this(createEnforcer());
    }

    ExperimentalAuthorization(Enforcer enforcer) {
        this.enforcer = Objects.requireNonNull(enforcer);
    }

    private static Enforcer createEnforcer() {
        Model model = Model.newModelFromString("""
            [request_definition]
            r = sub, obj, act, cap, active, targetValid, wizard, manager, owner, member, granted
            [policy_definition]
            p = act, cap, condition
            [policy_effect]
            e = some(where (p.eft == allow))
            [matchers]
            m = r.act == p.act && (p.cap == "*" || r.cap == p.cap) && \
                (p.condition == "any" || (r.active && r.targetValid && \
                    (p.condition == "active" || \
                     (p.condition == "wizard" && r.wizard) || \
                     (p.condition == "manager" && r.manager) || \
                     (p.condition == "owner" && r.owner) || \
                     (p.condition == "grant" && r.granted) || \
                     (p.condition == "member_grant" && r.member && r.granted))))
            """);
        Enforcer enforcer = new Enforcer(model);
        for (String action : List.of("look", "move", "examine", "set_property", "delete_property_tree",
                "delete_property_value", "clear_properties", "create_room", "create_thing", "create_exit",
                "link", "unlink", "teleport", "attach", "create_script", "read_script", "edit_script",
                "publish_script", "drop_script_revision", "send_room_message", "receive_room_message",
                "notify", "receive_notification")) {
            enforcer.addPolicy(action, "*", "any");
        }
        enforcer.addPolicy("capability.catalog", "*", "active");
        for (String action : List.of("capability.grant", "capability.revoke", "capability.list", "capability.check")) {
            enforcer.addPolicy(action, "*", "wizard");
            enforcer.addPolicy(action, "*", "manager");
        }
        for (String action : List.of("capability.list", "capability.check")) {
            enforcer.addPolicy(action, "*", "owner");
            enforcer.addPolicy(action, "*", "member_grant");
        }
        enforcer.addPolicy("capability.has", "grant.manage", "wizard");
        enforcer.addPolicy("capability.has", "grant.manage", "grant");
        enforcer.addPolicy("capability.has", "grant.view", "wizard");
        enforcer.addPolicy("capability.has", "grant.view", "manager");
        enforcer.addPolicy("capability.has", "grant.view", "owner");
        enforcer.addPolicy("capability.has", "grant.view", "member_grant");
        enforcer.addPolicy("capability.has", "script.publish_delegated", "grant");
        return enforcer;
    }

    @Override
    public boolean allows(UUID actor, UUID target, String action) {
        return enforcer.enforce(actor.toString(), target.toString(), action, "",
                false, false, false, false, false, false, false);
    }

    @Override
    public boolean allowsCapabilityCommand(Connection connection, UUID actor, UUID subject, String action)
            throws SQLException {
        return enforce(actor, subject, "capability." + action, "grant.view",
                facts(connection, actor, subject, "grant.view"));
    }

    @Override
    public boolean hasCapability(Connection connection, UUID principal, String capability, UUID target)
            throws SQLException {
        String normalized = capability.toLowerCase(Locale.ROOT);
        CapabilityGrants.validateCapability(connection, normalized, target);
        return enforce(principal, target, "capability.has", normalized,
                facts(connection, principal, target, normalized));
    }

    private boolean enforce(UUID principal, UUID target, String action, String capability, Facts facts) {
        return enforcer.enforce(principal.toString(), target == null ? "" : target.toString(), action, capability,
                facts.active(), facts.targetValid(), facts.wizard(), facts.manager(), facts.owner(),
                facts.member(), facts.granted());
    }

    private Facts facts(Connection connection, UUID principal, UUID target, String capability) throws SQLException {
        try (PreparedStatement query = connection.prepareStatement("""
                WITH request AS (
                    SELECT ?::uuid AS principal, ?::uuid AS target, ?::text AS capability
                )
                SELECT
                    EXISTS (SELECT 1 FROM objects o WHERE o.id=r.principal
                        AND (o.object_type <> 'PERSONA' OR EXISTS (
                            SELECT 1 FROM personas p JOIN users u ON u.object_id=o.owner_id
                            WHERE p.object_id=o.id AND p.is_active AND u.is_active))),
                    r.target IS NULL OR EXISTS (SELECT 1 FROM objects WHERE id=r.target),
                    EXISTS (SELECT 1 FROM objects o JOIN personas p ON p.object_id=o.id
                        WHERE o.id=r.principal AND 'WIZARD'::object_flag_enum=ANY(o.flags)),
                    EXISTS (SELECT 1 FROM capability_grants g WHERE g.principal_id=r.principal
                        AND g.capability='grant.manage' AND g.scope_kind='GLOBAL'),
                    EXISTS (SELECT 1 FROM objects o
                        LEFT JOIN objects owner ON owner.id=o.owner_id AND owner.object_type='GROUP'
                        WHERE o.id=r.target AND (o.id=r.principal OR o.owner_id=r.principal
                            OR owner.owner_id=r.principal)),
                    EXISTS (SELECT 1 FROM objects o JOIN group_members m ON m.group_id=o.owner_id
                        WHERE o.id=r.target AND m.persona_id=r.principal),
                    EXISTS (SELECT 1 FROM capability_grants g WHERE g.principal_id=r.principal
                        AND g.capability=r.capability AND (
                            g.scope_kind='GLOBAL'
                            OR (g.scope_kind='OBJECT' AND g.scope_object_id=r.target)
                            OR (g.scope_kind='GROUP_OWNED' AND EXISTS (
                                SELECT 1 FROM objects o WHERE o.id=r.target AND o.owner_id=g.scope_group_id))))
                FROM request r
                """)) {
            query.setObject(1, principal);
            query.setObject(2, target);
            query.setString(3, capability);
            try (ResultSet rows = query.executeQuery()) {
                if (!rows.next()) {
                    throw new SQLException("Unable to load capability authorization facts");
                }
                return new Facts(rows.getBoolean(1), rows.getBoolean(2), rows.getBoolean(3), rows.getBoolean(4),
                        rows.getBoolean(5), rows.getBoolean(6), rows.getBoolean(7));
            }
        }
    }
}
