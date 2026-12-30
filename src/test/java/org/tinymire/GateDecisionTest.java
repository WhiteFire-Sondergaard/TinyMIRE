package org.tinymire;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.util.List;
import org.junit.Test;

public class GateDecisionTest {
    @Test
    public void envpropRequiresEligibilityEvenForMandatoryAcceptance() {
        assertFalse(GateDecision.envprop(false, true, List.of(GateDecision.Effect.MANDATORY_ALLOW)));
    }

    @Test
    public void envpropMandatoryAcceptanceOverridesOrdinaryRejection() {
        assertTrue(GateDecision.envprop(true, false,
                List.of(GateDecision.Effect.DENY, GateDecision.Effect.MANDATORY_ALLOW)));
    }

    @Test
    public void envpropRejectsOverlappingOrdinaryAllowsAndDefaults() {
        assertFalse(GateDecision.envprop(true, true,
                List.of(GateDecision.Effect.ALLOW, GateDecision.Effect.DENY)));
    }

    @Test
    public void envpropUsesDefaultWhenNoRuleMakesADecision() {
        assertTrue(GateDecision.envprop(true, true, List.of(GateDecision.Effect.INHERIT)));
        assertFalse(GateDecision.envprop(true, false, List.of()));
        assertTrue(GateDecision.envprop(true, false, List.of(GateDecision.Effect.ALLOW)));
    }

    @Test
    public void remoteLookRejectsUnsupportedMandatoryEffects() {
        assertThrows(IllegalStateException.class, () -> GateDecision.remoteLook(
                GateDecision.Effect.MANDATORY_ALLOW, GateDecision.Effect.INHERIT, false, false));
    }

    @Test
    public void unknownStoredEffectIsAnError() {
        assertThrows(IllegalStateException.class, () -> GateDecision.Effect.fromStorage("unknown"));
    }
}
