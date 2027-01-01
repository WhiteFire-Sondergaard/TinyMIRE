package org.tinymire;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

final class PermissionInspection {
    private static final String CAPABILITIES = """
            WITH target AS (SELECT id, owner_id, object_type, flags FROM objects WHERE id=?),
            viewer AS (SELECT ?::uuid AS id, ?::boolean AS manager),
            entries AS (
              SELECT 'capability grant' AS kind,
                     CASE WHEN g.principal_id=t.id OR g.scope_object_id=t.id OR g.scope_group_id=t.id
                          THEN 'direct' ELSE 'indirect' END AS relation,
                     g.id::text AS id, 'capability='||g.capability||' scope='||lower(g.scope_kind) AS detail,
                     'principal' AS label1, g.principal_id AS ref1,
                     CASE WHEN g.scope_kind='OBJECT' THEN 'object'
                          WHEN g.scope_kind='GROUP_OWNED' THEN 'group' END AS label2,
                     COALESCE(g.scope_object_id, g.scope_group_id) AS ref2,
                     NULL::text AS label3, NULL::uuid AS ref3, NULL::text AS path, NULL::uuid AS path_target
              FROM capability_grants g CROSS JOIN target t CROSS JOIN viewer v
              WHERE g.principal_id=t.id OR g.scope_object_id=t.id OR g.scope_group_id IN (t.id, t.owner_id)
                 OR (g.scope_kind='GLOBAL' AND (g.principal_id=v.id OR v.manager))
              UNION ALL
              SELECT 'object capability', 'direct',
                     p.object_id::text||':'||p.capability||':'||COALESCE(p.principal_id::text, '*'),
                     'capability='||p.capability,
                     'target', p.object_id, 'principal', p.principal_id, NULL, NULL, NULL, NULL
              FROM object_capability_policies p CROSS JOIN target t
              WHERE p.object_id=t.id OR p.principal_id=t.id
              UNION ALL
              SELECT 'principal type default',
                     CASE WHEN d.scope_object_id=t.id OR d.scope_group_id=t.id THEN 'direct' ELSE 'indirect' END,
                     d.principal_type::text||':'||d.capability||':'||d.scope_kind||':'
                         ||COALESCE(d.scope_object_id::text, d.scope_group_id::text, '*'),
                     'type='||lower(d.principal_type::text)||' capability='||d.capability
                         ||' scope='||lower(d.scope_kind),
                     CASE WHEN d.scope_kind='OBJECT' THEN 'object'
                          WHEN d.scope_kind='GROUP_OWNED' THEN 'group' END,
                     COALESCE(d.scope_object_id, d.scope_group_id), NULL, NULL, NULL, NULL, NULL, NULL
              FROM principal_capability_type_defaults d CROSS JOIN target t
              WHERE d.principal_type=t.object_type OR d.scope_kind='GLOBAL' OR d.scope_object_id=t.id
                 OR d.scope_group_id IN (t.id, t.owner_id)
              UNION ALL
              SELECT 'object type default', CASE WHEN d.principal_id=t.id THEN 'direct' ELSE 'indirect' END,
                     d.target_type::text||':'||d.capability||':'||COALESCE(d.principal_id::text, '*'),
                     'type='||lower(d.target_type::text)||' capability='||d.capability,
                     'principal', d.principal_id, NULL, NULL, NULL, NULL, NULL, NULL
              FROM object_capability_type_defaults d CROSS JOIN target t
              WHERE d.target_type=t.object_type OR d.principal_id=t.id
              UNION ALL
              SELECT 'flag mapping', 'direct', f.flag::text||':'||f.capability||':'||f.effect,
                     'flag='||f.flag::text||' capability='||f.capability||' role='||lower(f.effect),
                     NULL, NULL, NULL, NULL, NULL, NULL, NULL, NULL
              FROM capability_flag_effects f CROSS JOIN target t
              WHERE f.object_type=t.object_type AND f.flag=ANY(t.flags)
              UNION ALL
              SELECT 'flag authority', 'direct', flag::text,
                     'flag='||flag::text||CASE WHEN flag::text='WIZARD'
                          THEN ' (authority when active and unquelled)'
                          ELSE ' (suppresses wizard-derived authority)' END,
                     NULL, NULL, NULL, NULL, NULL, NULL, NULL, NULL
              FROM target t CROSS JOIN unnest(t.flags) flag
              WHERE t.object_type='PERSONA' AND flag::text IN ('WIZARD', 'QUELL')
            )
            SELECT * FROM entries WHERE NOT ? OR relation='direct'
            ORDER BY kind, id LIMIT ? OFFSET ?
            """;

    private static final String PROPERTIES = """
            WITH target AS (SELECT id, object_type FROM objects WHERE id=?),
            entries AS (
              SELECT 'property grant' AS kind, 'direct' AS relation, g.id::text AS id,
                     'operation='||lower(g.operation)||' scope='||CASE WHEN g.subtree THEN 'tree' ELSE 'exact' END
                         ||' protection='||CASE WHEN g.restricted THEN 'restricted' ELSE 'normal' END AS detail,
                     CASE WHEN g.target_id IS NULL THEN NULL ELSE 'target' END AS label1, g.target_id AS ref1,
                     CASE WHEN g.invoker_script_id IS NULL THEN 'recipient' ELSE 'script' END AS label2,
                     COALESCE(g.recipient_id, g.invoker_script_id) AS ref2,
                     NULL::text AS label3, NULL::uuid AS ref3, g.prop_path AS path, g.target_id AS path_target
              FROM property_access_grants g CROSS JOIN target t
              WHERE t.id IN (g.target_id, g.recipient_id, g.invoker_script_id)
              UNION ALL
              SELECT 'property type default', CASE WHEN d.recipient_id=t.id THEN 'direct' ELSE 'indirect' END,
                     d.id::text, 'target-type='||lower(d.target_type::text)||' recipient='||lower(d.recipient_kind)
                         ||COALESCE(':'||lower(d.recipient_type::text), '')
                         ||' operation='||lower(d.operation)||' scope='||CASE WHEN d.subtree THEN 'tree' ELSE 'exact' END
                         ||' protection='||CASE WHEN d.restricted THEN 'restricted' ELSE 'normal' END,
                     CASE WHEN d.recipient_kind='OBJECT' THEN 'recipient' END, d.recipient_id,
                     NULL, NULL, NULL, NULL, d.prop_path,
                     CASE WHEN d.target_type=t.object_type THEN t.id END
              FROM property_type_defaults d CROSS JOIN target t
              WHERE d.target_type=t.object_type OR d.recipient_id=t.id
                 OR (d.recipient_kind='TYPE' AND d.recipient_type=t.object_type)
                 OR d.recipient_kind='PUBLIC'
              UNION ALL
              SELECT 'property delegation',
                     CASE WHEN t.id IN (d.delegate_id, d.target_id, d.recipient_id)
                          THEN 'direct' ELSE 'indirect' END,
                     d.id::text, 'target='||lower(d.target_kind)||COALESCE(':'||lower(d.target_type::text), '')
                         ||' recipient='||lower(d.recipient_kind)||COALESCE(':'||lower(d.recipient_type::text), '')
                         ||' operation='||lower(d.operation)||' scope='||CASE WHEN d.subtree THEN 'tree' ELSE 'exact' END
                         ||' protection='||CASE WHEN d.restricted THEN 'restricted' ELSE 'normal' END,
                     'delegate', d.delegate_id, CASE WHEN d.target_id IS NOT NULL THEN 'target' END, d.target_id,
                     CASE WHEN d.recipient_id IS NOT NULL THEN 'recipient' END, d.recipient_id, d.prop_path,
                     CASE WHEN d.target_id IS NOT NULL THEN d.target_id
                          WHEN d.target_kind='GLOBAL' OR (d.target_kind='TYPE' AND d.target_type=t.object_type)
                          THEN t.id END
              FROM property_grant_delegations d CROSS JOIN target t
              WHERE t.id IN (d.delegate_id, d.target_id, d.recipient_id)
                 OR d.target_kind='GLOBAL' OR (d.target_kind='TYPE' AND d.target_type=t.object_type)
                 OR d.recipient_kind IN ('ANY', 'PUBLIC')
                 OR (d.recipient_kind='TYPE' AND d.recipient_type=t.object_type)
            )
            SELECT * FROM entries WHERE NOT ? OR relation='direct'
            ORDER BY kind, id LIMIT ? OFFSET ?
            """;

    private PermissionInspection() { }

    static List<String> command(Connection connection, UUID actor, String targetText, String argument,
            WorldAuthorization authorization) throws SQLException {
        UUID target = CapabilityGrants.resolve(connection, actor, targetText);
        if (!authorization.hasCapability(connection, actor, "grant.manage", null)
                && !authorization.allows(connection, actor, target, "flag.ordinary")) {
            throw new IllegalArgumentException("Permission denied.");
        }
        String[] parts = argument.isBlank() ? new String[0] : argument.trim().split("\\s+");
        if (parts.length > 2) throw usage();
        String section = parts.length == 0 ? "all" : parts[0].toLowerCase(Locale.ROOT);
        if (!List.of("all", "capability", "property", "gate").contains(section)
                || (section.equals("all") && parts.length > 1)) throw usage();
        int offset = parts.length < 2 ? 0 : CapabilityGrants.offset(parts[1]);
        int limit = section.equals("all") ? 5 : 50;
        List<String> result = new ArrayList<>();
        if (section.equals("all") || section.equals("capability")) {
            append(result, "Capabilities:", entries(connection, actor, target, authorization,
                    CAPABILITIES, false, offset, limit), "capability");
            result.add("An object, its owner, or the owner of its owning group may control it; "
                    + "group membership alone does not grant control. Active state and execution context also matter.");
        }
        if (section.equals("all") || section.equals("property")) {
            append(result, "Property permissions:", entries(connection, actor, target, authorization,
                    PROPERTIES, false, offset, limit), "property");
        }
        if (section.equals("all") || section.equals("gate")) {
            result.add("Policy gates:");
            result.addAll(policyDefaults(connection, actor, target, authorization, false));
            result.add("Envprop defaults: same-owner sources are eligible; other sources need approval. "
                    + "Source denials and consumer rules can override defaults; @ paths need site approval.");
            result.add("MPI execution defaults: same-owner sources are eligible, including @ paths; "
                    + "other sources need independent source permission and consumer trust.");
            List<String> gates = PolicyGates.relevant(connection, actor, target, false, offset, limit, true,
                    authorization);
            if (gates.isEmpty()) result.add("No matching gate rules.");
            else result.addAll(gates);
        }
        result.add("Potentially applicable rules, not an access decision; other context and hidden details may apply.");
        return result;
    }

    static List<String> direct(Connection connection, UUID actor, UUID target, WorldAuthorization authorization)
            throws SQLException {
        List<String> result = new ArrayList<>();
        result.addAll(entries(connection, actor, target, authorization, CAPABILITIES, true, 0, 3));
        result.addAll(entries(connection, actor, target, authorization, PROPERTIES, true, 0, 3));
        result.addAll(policyDefaults(connection, actor, target, authorization, true));
        return result;
    }

    private static List<String> entries(Connection connection, UUID actor, UUID target,
            WorldAuthorization authorization, String sql, boolean direct, int offset, int limit) throws SQLException {
        boolean manager = authorization.hasCapability(connection, actor, "grant.manage", null);
        ObjectInformation information = new ObjectInformation(connection, authorization, actor, actor);
        List<String> result = new ArrayList<>();
        try (PreparedStatement query = connection.prepareStatement(sql)) {
            query.setObject(1, target);
            int parameter = 2;
            if (sql.equals(CAPABILITIES)) {
                query.setObject(parameter++, actor);
                query.setBoolean(parameter++, manager);
            }
            query.setBoolean(parameter++, direct);
            query.setInt(parameter++, limit + 1);
            query.setInt(parameter, offset);
            try (ResultSet rows = query.executeQuery()) {
                while (rows.next()) {
                    if (result.size() == limit) {
                        String section = sql.equals(CAPABILITIES) ? "capability" : "property";
                        result.add("More " + section + " entries: use offset " + ((long) offset + limit) + ".");
                        break;
                    }
                    StringBuilder line = new StringBuilder(rows.getString(2)).append(' ')
                            .append(rows.getString(1)).append(' ').append(rows.getString(4));
                    if (rows.getString(1).equals("capability grant")
                            || rows.getString(1).startsWith("property ")) {
                        line.append(" id=").append(rows.getString(3));
                    }
                    boolean referencesVisible = true;
                    for (int i = 5; i <= 9; i += 2) {
                        String label = rows.getString(i);
                        if (label == null) continue;
                        UUID id = rows.getObject(i + 1, UUID.class);
                        boolean visible = id == null || manager || information.canIdentity(id);
                        referencesVisible &= visible;
                        line.append(' ').append(label).append('=');
                        if (id == null) line.append('*');
                        else if (!visible) line.append("(hidden)");
                        else line.append(reference(connection, id));
                    }
                    String path = rows.getString(11);
                    if (path != null) {
                        UUID holder = rows.getObject(12, UUID.class);
                        boolean visible = manager || (referencesVisible && holder != null
                                && !EnvironmentPropertyGate.wizardReadPath(path)
                                && information.canIdentity(holder)
                                && authorization.allowsProperty(connection, actor, holder, path, "read_property"));
                        line.append(" path=").append(visible ? path : "(hidden)");
                    }
                    result.add(line.toString());
                }
            }
        }
        return result;
    }

    private static String reference(Connection connection, UUID id) throws SQLException {
        try (PreparedStatement query = connection.prepareStatement("SELECT dbref FROM objects WHERE id=?")) {
            query.setObject(1, id);
            try (ResultSet rows = query.executeQuery()) {
                if (!rows.next()) throw new SQLException("Permission reference is unavailable.");
                return "#" + rows.getLong(1);
            }
        }
    }

    private static List<String> policyDefaults(Connection connection, UUID actor, UUID target,
            WorldAuthorization authorization, boolean direct) throws SQLException {
        List<String> result = new ArrayList<>();
        try (PreparedStatement query = connection.prepareStatement("""
                SELECT r.effect, d.effect, p.requester_name_policy, s.requester_name_default,
                       o.object_type::text
                FROM objects o
                LEFT JOIN policy_object_types t ON t.object_type=o.object_type AND t.policy_name='look.remote'
                LEFT JOIN object_policy_rules r ON r.object_id=o.id AND r.policy_name=t.policy_name
                LEFT JOIN object_policy_type_defaults d ON d.object_type=o.object_type AND d.policy_name=t.policy_name
                LEFT JOIN personas p ON p.object_id=o.id
                CROSS JOIN world_settings s WHERE o.id=? AND s.singleton
                """)) {
            query.setObject(1, target);
            try (ResultSet rows = query.executeQuery()) {
                if (!rows.next()) throw new SQLException("Inspection target is unavailable.");
                String rule = rows.getString(1);
                String defaultRule = rows.getString(2);
                if (rule != null) result.add("direct object policy look.remote=" + rule);
                if (!direct && !"GROUP".equals(rows.getString(5))) {
                    if (rule == null) result.add("default object policy look.remote=inherit");
                    result.add("indirect look.remote type-default="
                            + (defaultRule == null ? "inherit" : defaultRule) + " built-in=inherit");
                }
                String requester = rows.getString(3);
                if (requester != null && (actor.equals(target)
                        || authorization.hasCapability(connection, actor, "grant.manage", null))) {
                    if (!direct || !requester.equals("inherit")) {
                        result.add((requester.equals("inherit") ? "indirect" : "direct")
                                + " requester-name=" + requester
                                + (direct ? "" : " site-default=" + (rows.getBoolean(4) ? "allow" : "deny")));
                    }
                }
            }
        }
        return result;
    }

    private static void append(List<String> result, String heading, List<String> entries, String section) {
        result.add(heading);
        if (entries.isEmpty()) result.add("No matching " + section + " rules.");
        else result.addAll(entries);
    }

    private static IllegalArgumentException usage() {
        return new IllegalArgumentException("Use @capability #inspect <object>[=<capability|property|gate> [offset]].");
    }
}
