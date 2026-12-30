package org.tinymire;

import java.util.Collection;

final class GateDecision {
    enum Effect {
        INHERIT, ALLOW, DENY, MANDATORY_ALLOW;

        static Effect fromStorage(String value) {
            return switch (value) {
                case "inherit" -> INHERIT;
                case "allow" -> ALLOW;
                case "deny" -> DENY;
                case "mandatory_allow" -> MANDATORY_ALLOW;
                default -> throw new IllegalStateException("Unknown policy gate effect: " + value);
            };
        }
    }

    private GateDecision() { }

    static boolean remoteLook(Effect container, Effect target, boolean controller, boolean hasTarget) {
        if (container == Effect.MANDATORY_ALLOW || target == Effect.MANDATORY_ALLOW) {
            throw new IllegalStateException("Remote look does not support mandatory acceptance.");
        }
        if (controller) return true;
        if (container == Effect.DENY) return false;
        return !hasTarget || container == Effect.ALLOW || target == Effect.ALLOW;
    }

    static boolean envprop(boolean eligible, boolean defaultAcceptance, Collection<Effect> effects) {
        if (!eligible) return false;
        if (effects.contains(Effect.MANDATORY_ALLOW)) return true;
        if (effects.contains(Effect.DENY)) return false;
        return effects.contains(Effect.ALLOW) || defaultAcceptance;
    }
}
