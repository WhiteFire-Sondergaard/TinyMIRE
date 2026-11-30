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
            boolean owner, boolean member, boolean granted, boolean builder, boolean linkable,
            boolean jumpOk, boolean selfWizard, boolean linkOk) { }

    ExperimentalAuthorization() {
        this(createEnforcer());
    }

    ExperimentalAuthorization(Enforcer enforcer) {
        this.enforcer = Objects.requireNonNull(enforcer);
    }

    private static Enforcer createEnforcer() {
        Model model = Model.newModelFromString("""
            [request_definition]
            r = sub, obj, act, cap, active, targetValid, wizard, manager, owner, member, granted, builder, linkable, jumpOk, selfWizard, linkOk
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
                     (p.condition == "member_grant" && r.member && r.granted) || \
                     (p.condition == "builder" && r.builder) || \
                     (p.condition == "linkable" && r.linkable) || \
                     (p.condition == "jump" && r.jumpOk) || \
                     (p.condition == "self_wizard" && r.selfWizard) || \
                     (p.condition == "link_ok" && r.linkOk))))
            """);
        Enforcer enforcer = new Enforcer(model);
        for (String action : List.of("look", "move", "examine", "send_room_message", "receive_room_message",
                "notify", "receive_notification")) {
            enforcer.addPolicy(action, "*", "any");
        }
        enforcer.addPolicy("build.create", "*", "wizard");
        enforcer.addPolicy("build.create", "*", "builder");
        enforcer.addPolicy("build.create", "*", "grant");
        enforcer.addPolicy("invoke_script", "*", "wizard");
        for (String action : List.of("property.read.owner", "property.write.owner", "flag.ordinary",
                "create_exit", "link", "unlink", "teleport", "attach", "read_script", "edit_script",
                "publish_script", "drop_script_revision")) {
            enforcer.addPolicy(action, "*", "wizard");
            enforcer.addPolicy(action, "*", "owner");
        }
        for (String action : List.of("property.read.hidden", "property.write.hidden", "flag.privileged")) {
            enforcer.addPolicy(action, "*", "wizard");
        }
        enforcer.addPolicy("property.read.public", "*", "active");
        enforcer.addPolicy("flag.quell", "*", "wizard");
        enforcer.addPolicy("flag.quell", "*", "self_wizard");
        for (String action : List.of("link_destination", "create_room")) {
            enforcer.addPolicy(action, "*", "wizard");
            enforcer.addPolicy(action, "*", "owner");
            enforcer.addPolicy(action, "*", "linkable");
        }
        enforcer.addPolicy("exit_destination", "*", "wizard");
        enforcer.addPolicy("exit_destination", "*", "owner");
        enforcer.addPolicy("exit_destination", "*", "link_ok");
        enforcer.addPolicy("teleport_destination", "*", "wizard");
        enforcer.addPolicy("teleport_destination", "*", "owner");
        enforcer.addPolicy("teleport_destination", "*", "jump");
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
        enforcer.addPolicy("capability.has", "build.create", "wizard");
        enforcer.addPolicy("capability.has", "build.create", "builder");
        enforcer.addPolicy("capability.has", "build.create", "grant");
        return enforcer;
    }

    @Override
    public boolean allows(UUID actor, UUID target, String action) {
        return enforcer.enforce(actor.toString(), target.toString(), action, "",
                false, false, false, false, false, false, false, false, false, false, false, false);
    }

    @Override
    public boolean allows(Connection connection, UUID actor, UUID target, String action) throws SQLException {
        return enforce(actor, target, action, "build.create", facts(connection, actor, target, "build.create"));
    }

    @Override
    public boolean allowsProperty(Connection connection, UUID actor, UUID target, String path, String action)
            throws SQLException {
        boolean hidden = false;
        boolean privatePath = false;
        boolean seeOnly = false;
        for (String part : path.split("/")) {
            if (!part.isEmpty()) {
                hidden |= part.charAt(0) == '@';
                privatePath |= part.charAt(0) == '.' || part.charAt(0) == '_' || part.charAt(0) == '%';
                seeOnly |= part.charAt(0) == '~';
            }
        }
        boolean read = action.equals("read_property");
        String category = hidden || (!read && seeOnly) ? "hidden" : privatePath || !read ? "owner" : "public";
        return allows(connection, actor, target, "property." + (read ? "read." : "write.") + category);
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
                facts.member(), facts.granted(), facts.builder(), facts.linkable(), facts.jumpOk(), facts.selfWizard(),
                facts.linkOk());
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
                        WHERE o.id=r.principal AND 'WIZARD'::object_flag_enum=ANY(o.flags)
                          AND NOT 'QUELL'::object_flag_enum=ANY(o.flags)),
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
                                SELECT 1 FROM objects o WHERE o.id=r.target AND o.owner_id=g.scope_group_id)))),
                    EXISTS (SELECT 1 FROM objects o WHERE o.id=r.principal
                        AND 'BUILDER'::object_flag_enum=ANY(o.flags)),
                    EXISTS (SELECT 1 FROM objects o WHERE o.id=r.target
                        AND ('LINK_OK'::object_flag_enum=ANY(o.flags)
                            OR (o.object_type <> 'THING' AND 'ABODE'::object_flag_enum=ANY(o.flags)))),
                    EXISTS (SELECT 1 FROM objects o WHERE o.id=r.target AND 'JUMP_OK'::object_flag_enum=ANY(o.flags)),
                    EXISTS (SELECT 1 FROM objects o JOIN personas p ON p.object_id=o.id
                        WHERE o.id=r.principal AND o.id=r.target AND 'WIZARD'::object_flag_enum=ANY(o.flags)),
                    EXISTS (SELECT 1 FROM objects o WHERE o.id=r.target AND 'LINK_OK'::object_flag_enum=ANY(o.flags))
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
                        rows.getBoolean(5), rows.getBoolean(6), rows.getBoolean(7), rows.getBoolean(8),
                        rows.getBoolean(9), rows.getBoolean(10), rows.getBoolean(11), rows.getBoolean(12));
            }
        }
    }
}
