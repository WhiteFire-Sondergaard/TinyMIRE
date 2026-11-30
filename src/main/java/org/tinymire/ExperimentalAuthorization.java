package org.tinymire;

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
    }

    @Override
    public boolean allows(UUID actor, UUID target, String action) {
        return enforcer.enforce(actor.toString(), target.toString(), action);
    }
}
