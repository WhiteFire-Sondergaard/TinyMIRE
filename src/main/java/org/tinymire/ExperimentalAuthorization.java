package org.tinymire;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.UUID;
import org.casbin.jcasbin.main.Enforcer;
import org.casbin.jcasbin.model.Model;

final class ExperimentalAuthorization implements WorldAuthorization {
    private final Enforcer enforcer;

    ExperimentalAuthorization() {
        Model model = Model.newModelFromString("""
            [request_definition]
            r = sub, obj, act
            [policy_definition]
            p = act
            [policy_effect]
            e = some(where (p.eft == allow))
            [matchers]
            m = r.act == p.act
            """);
        enforcer = new Enforcer(model);
        enforcer.addPolicy("look");
        enforcer.addPolicy("move");
        enforcer.addPolicy("examine");
        enforcer.addPolicy("set_property");
        enforcer.addPolicy("delete_property_tree");
        enforcer.addPolicy("delete_property_value");
        enforcer.addPolicy("clear_properties");
        enforcer.addPolicy("create_room");
        enforcer.addPolicy("create_thing");
        enforcer.addPolicy("create_exit");
        enforcer.addPolicy("link");
        enforcer.addPolicy("unlink");
        enforcer.addPolicy("teleport");
        enforcer.addPolicy("attach");
        enforcer.addPolicy("create_script");
        enforcer.addPolicy("read_script");
        enforcer.addPolicy("edit_script");
        enforcer.addPolicy("publish_script");
        enforcer.addPolicy("drop_script_revision");
        enforcer.addPolicy("send_room_message");
        enforcer.addPolicy("receive_room_message");
        enforcer.addPolicy("notify");
        enforcer.addPolicy("receive_notification");
    }

    @Override
    public boolean allows(UUID actor, UUID target, String action) {
        return enforcer.enforce(actor.toString(), target.toString(), action);
    }

    @Override
    public boolean hasCapability(Connection connection, UUID principal, String capability, UUID target)
            throws SQLException {
        return CapabilityGrants.has(connection, principal, capability, target);
    }
}
