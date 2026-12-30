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

final class DatabaseAuthorization implements WorldAuthorization {
    private final Enforcer enforcer;
    private final boolean wizardAuthority;

    private record Facts(boolean active, boolean targetValid, boolean wizard, boolean manager,
            boolean owner, boolean member, boolean granted, boolean ownerManageable, boolean selfWizard) { }

    DatabaseAuthorization() {
        this(createEnforcer());
    }

    DatabaseAuthorization(Enforcer enforcer) {
        this(enforcer, true);
    }

    private DatabaseAuthorization(Enforcer enforcer, boolean wizardAuthority) {
        this.enforcer = Objects.requireNonNull(enforcer);
        this.wizardAuthority = wizardAuthority;
    }

    @Override
    public WorldAuthorization forScript(boolean wizardAuthority) {
        return new DatabaseAuthorization(enforcer, wizardAuthority);
    }

    private static Enforcer createEnforcer() {
        Model model = Model.newModelFromString("""
            [request_definition]
            r = sub, obj, act, cap, active, targetValid, wizard, manager, owner, member, granted, ownerManageable, selfWizard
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
                     (p.condition == "owner_manageable" && r.owner && r.ownerManageable) || \
                     (p.condition == "self_wizard" && r.selfWizard))))
            """);
        Enforcer enforcer = new Enforcer(model);
        for (String action : List.of("look", "move", "examine", "send_room_message", "receive_room_message",
                "notify", "receive_notification")) {
            enforcer.addPolicy(action, "*", "any");
        }
        enforcer.addPolicy("invoke_script", "*", "active");
        for (String action : List.of("property.read.owner", "property.write.owner", "flag.ordinary",
                "create_exit", "link", "unlink", "teleport", "attach", "read_script", "edit_script",
                "publish_script", "drop_script_revision", "rename")) {
            enforcer.addPolicy(action, "*", "wizard");
            enforcer.addPolicy(action, "*", "owner");
        }
        for (String action : List.of("property.read.hidden", "property.write.hidden", "flag.privileged", "chown",
                "search.global")) {
            enforcer.addPolicy(action, "*", "wizard");
        }
        for (String action : List.of("property.read.public", "property.read.owner", "property.read.hidden",
                "property.write.owner", "property.write.hidden")) {
            enforcer.addPolicy(action, "*", "grant");
        }
        enforcer.addPolicy("property.read.public", "*", "active");
        enforcer.addPolicy("flag.quell", "*", "wizard");
        enforcer.addPolicy("flag.quell", "*", "self_wizard");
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
        enforcer.addPolicy("capability.has", "policy.manage", "grant");
        enforcer.addPolicy("capability.has", "script.publish_delegated", "grant");
        enforcer.addPolicy("capability.has", "script.approve_library", "grant");
        enforcer.addPolicy("capability.has", "script.approved_library", "grant");
        enforcer.addPolicy("capability.has", "script.approve_invoker", "grant");
        enforcer.addPolicy("capability.has", "script.invoker_allowed", "grant");
        enforcer.addPolicy("capability.has", "exit.manage_invoker", "grant");
        enforcer.addPolicy("capability.has", "registration.environment", "grant");
        enforcer.addPolicy("capability.has", "build.create", "wizard");
        enforcer.addPolicy("capability.has", "build.create", "grant");
        for (String capability : List.of("link.destination", "exit.destination", "room.parent",
                "teleport.destination", "exit.dispatch_priority", "exit.override_builtin",
                "room.randomize_exit_ambiguity")) {
            enforcer.addPolicy("capability.has", capability, "wizard");
            enforcer.addPolicy("capability.has", capability, "owner");
            enforcer.addPolicy("capability.has", capability, "grant");
        }
        enforcer.addPolicy("capability.has", "exit.accept_arguments", "grant");
        for (String capability : List.of("object.read_identity", "object.read_relationships",
                "object.read_flags", "object.hide_contents")) {
            enforcer.addPolicy("capability.has", capability, "grant");
        }
        enforcer.addPolicy("capability.manage_object", "*", "wizard");
        enforcer.addPolicy("capability.manage_object", "*", "manager");
        enforcer.addPolicy("capability.manage_object", "*", "owner_manageable");
        return enforcer;
    }

    @Override
    public boolean allows(UUID actor, UUID target, String action) {
        return enforcer.enforce(actor.toString(), target.toString(), action, "",
                false, false, false, false, false, false, false, false, false);
    }

    @Override
    public boolean allows(Connection connection, UUID actor, UUID target, String action) throws SQLException {
        String capability = switch (action) {
            case "build.create" -> "build.create";
            case "link_destination" -> "link.destination";
            case "create_room" -> "room.parent";
            case "exit_destination" -> "exit.destination";
            case "teleport_destination" -> "teleport.destination";
            default -> "";
        };
        if (!capability.isEmpty()) {
            return hasCapability(connection, actor, capability, target);
        }
        return enforce(actor, target, action, capability, facts(connection, actor, target, capability));
    }

    @Override
    public boolean allowsRemoteLook(Connection connection, UUID actor, UUID container, UUID target)
            throws SQLException {
        try (PreparedStatement query = connection.prepareStatement("""
                SELECT COALESCE(cr.effect, cd.effect, 'inherit'),
                       COALESCE(ir.effect, idf.effect, 'inherit')
                FROM objects viewer
                JOIN personas p ON p.object_id=viewer.id AND p.is_active
                JOIN users u ON u.object_id=viewer.owner_id AND u.is_active
                JOIN objects c ON c.id=? AND c.object_type IN ('ROOM', 'THING', 'PERSONA')
                JOIN policy_object_types ct ON ct.policy_name='look.remote' AND ct.object_type=c.object_type
                LEFT JOIN object_policy_rules cr ON cr.object_id=c.id AND cr.policy_name=ct.policy_name
                LEFT JOIN object_policy_type_defaults cd
                    ON cd.policy_name=ct.policy_name AND cd.object_type=c.object_type
                LEFT JOIN objects item ON item.id=? AND item.location_id=c.id
                    AND item.object_type IN ('THING', 'PERSONA', 'SCRIPT', 'EXIT')
                LEFT JOIN policy_object_types it ON it.policy_name='look.remote' AND it.object_type=item.object_type
                LEFT JOIN object_policy_rules ir ON ir.object_id=item.id AND ir.policy_name=it.policy_name
                LEFT JOIN object_policy_type_defaults idf
                    ON idf.policy_name=it.policy_name AND idf.object_type=item.object_type
                WHERE viewer.id=? AND (c.location_id=viewer.id OR c.location_id=viewer.location_id)
                    AND (?::uuid IS NULL OR (item.id IS NOT NULL AND it.policy_name IS NOT NULL))
                """)) {
            query.setObject(1, container);
            query.setObject(2, target);
            query.setObject(3, actor);
            query.setObject(4, target);
            try (ResultSet rows = query.executeQuery()) {
                if (!rows.next()) return false;
                GateDecision.Effect containerPolicy = GateDecision.Effect.fromStorage(rows.getString(1));
                GateDecision.Effect targetPolicy = GateDecision.Effect.fromStorage(rows.getString(2));
                boolean controller = enforce(actor, container, "flag.ordinary", "",
                        facts(connection, actor, container, ""));
                return GateDecision.remoteLook(containerPolicy, targetPolicy, controller, target != null);
            }
        }
    }

    @Override
    public boolean allowsProperty(Connection connection, UUID actor, UUID target, String path, String action)
            throws SQLException {
        return allowsProperty(connection, actor, null, null, target, path, action);
    }

    @Override
    public boolean allowsBaseProperty(Connection connection, UUID actor, UUID target, String path, String action)
            throws SQLException {
        return allows(connection, actor, target, propertyAction(path, action));
    }

    @Override
    public boolean allowsScriptProperty(Connection connection, UUID actor, UUID script, UUID invoker, UUID target,
            String path, String action) throws SQLException {
        return allowsProperty(connection, actor, script, invoker, target, path, action);
    }

    @Override
    public boolean allowsMethodProperty(Connection connection, UUID actor, UUID receiver, UUID target,
            String path, String action) throws SQLException {
        return allowsProperty(connection, actor, receiver, null, target, path, action);
    }

    private boolean allowsProperty(Connection connection, UUID actor, UUID script, UUID invoker, UUID target,
            String path, String action) throws SQLException {
        Facts facts = facts(connection, actor, target, "");
        String policy = propertyAction(path, action);
        if (enforce(actor, target, policy, "", facts)) return true;
        if (!facts.active() || !facts.targetValid()
                || !PropertyGrants.allows(connection, actor, script, invoker, target, path,
                        action.equals("read_property"))) {
            return false;
        }
        Facts granted = new Facts(facts.active(), facts.targetValid(), facts.wizard(), facts.manager(),
                facts.owner(), facts.member(), true, facts.ownerManageable(), facts.selfWizard());
        return enforce(actor, target, policy, "", granted);
    }

    private static String propertyAction(String path, String action) {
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
        return "property." + (read ? "read." : "write.") + category;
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

    @Override
    public boolean canManageObjectCapability(Connection connection, UUID actor, UUID target, String capability)
            throws SQLException {
        return enforce(actor, target, "capability.manage_object", capability,
                facts(connection, actor, target, capability));
    }

    @Override
    public boolean canManagePrincipalCapability(Connection connection, UUID actor, UUID subject,
            String capability, boolean revoke) throws SQLException {
        return enforce(actor, subject, revoke ? "capability.revoke" : "capability.grant", capability,
                facts(connection, actor, subject, capability));
    }

    private boolean enforce(UUID principal, UUID target, String action, String capability, Facts facts) {
        return enforcer.enforce(principal.toString(), target == null ? "" : target.toString(), action, capability,
                facts.active(), facts.targetValid(), facts.wizard(), facts.manager(), facts.owner(),
                facts.member(), facts.granted(), facts.ownerManageable(), facts.selfWizard());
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
                    (EXISTS (SELECT 1 FROM capability_grants g WHERE g.principal_id=r.principal
                        AND g.capability='grant.manage' AND g.scope_kind='GLOBAL')
                     OR EXISTS (SELECT 1 FROM principal_capability_type_defaults d
                        JOIN objects o ON o.id=r.principal AND o.object_type=d.principal_type
                        WHERE d.capability='grant.manage' AND d.scope_kind='GLOBAL')),
                    EXISTS (SELECT 1 FROM objects o
                        LEFT JOIN objects owner ON owner.id=o.owner_id AND owner.object_type='GROUP'
                        WHERE o.id=r.target AND (o.id=r.principal OR o.owner_id=r.principal
                            OR owner.owner_id=r.principal)),
                    EXISTS (SELECT 1 FROM objects o JOIN group_members m ON m.group_id=o.owner_id
                        WHERE o.id=r.target AND m.persona_id=r.principal),
                    (EXISTS (SELECT 1 FROM capability_grants g WHERE g.principal_id=r.principal
                        AND g.capability=r.capability AND (
                            g.scope_kind='GLOBAL'
                            OR (g.scope_kind='OBJECT' AND g.scope_object_id=r.target)
                            OR (g.scope_kind='GROUP_OWNED' AND EXISTS (
                                SELECT 1 FROM objects o WHERE o.id=r.target AND o.owner_id=g.scope_group_id))))
                     OR EXISTS (SELECT 1 FROM objects o JOIN capability_flag_effects f
                        ON f.object_type=o.object_type AND f.flag=ANY(o.flags)
                        WHERE f.capability=r.capability AND
                          ((f.effect='PRINCIPAL' AND o.id=r.principal)
                           OR (f.effect='PUBLIC_OBJECT' AND o.id=r.target)))
                     OR EXISTS (SELECT 1 FROM object_capability_policies p
                        JOIN capability_definitions d ON d.name=p.capability
                        JOIN objects principal ON principal.id=r.principal
                        WHERE p.object_id=r.target AND p.capability=r.capability
                          AND (p.principal_id IS NULL OR p.principal_id=r.principal)
                          AND (d.principal_type IS NULL OR d.principal_type=principal.object_type))
                     OR EXISTS (SELECT 1 FROM principal_capability_type_defaults d
                        JOIN objects principal ON principal.id=r.principal
                          AND principal.object_type=d.principal_type
                        WHERE d.capability=r.capability AND (
                            d.scope_kind='GLOBAL'
                            OR (d.scope_kind='OBJECT' AND d.scope_object_id=r.target)
                            OR (d.scope_kind='GROUP_OWNED' AND EXISTS (
                                SELECT 1 FROM objects o WHERE o.id=r.target AND o.owner_id=d.scope_group_id))))
                     OR EXISTS (SELECT 1 FROM object_capability_type_defaults p
                        JOIN objects target ON target.id=r.target AND target.object_type=p.target_type
                        JOIN objects principal ON principal.id=r.principal
                        JOIN capability_definitions d ON d.name=p.capability
                        WHERE p.capability=r.capability
                          AND (p.principal_id IS NULL OR p.principal_id=r.principal)
                          AND (d.principal_type IS NULL OR d.principal_type=principal.object_type))),
                    EXISTS (SELECT 1 FROM capability_definitions d
                        WHERE d.name=r.capability AND d.owner_manageable),
                    EXISTS (SELECT 1 FROM objects o JOIN personas p ON p.object_id=o.id
                        WHERE o.id=r.principal AND o.id=r.target AND 'WIZARD'::object_flag_enum=ANY(o.flags))
                FROM request r
                """)) {
            query.setObject(1, principal);
            query.setObject(2, target);
            query.setString(3, capability);
            try (ResultSet rows = query.executeQuery()) {
                if (!rows.next()) {
                    throw new SQLException("Unable to load capability authorization facts");
                }
                return new Facts(rows.getBoolean(1), rows.getBoolean(2), wizardAuthority && rows.getBoolean(3), rows.getBoolean(4),
                        rows.getBoolean(5), rows.getBoolean(6), rows.getBoolean(7), rows.getBoolean(8),
                        wizardAuthority && rows.getBoolean(9));
            }
        }
    }
}
