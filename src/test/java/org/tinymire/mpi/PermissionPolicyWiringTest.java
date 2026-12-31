package org.tinymire.mpi;

import static org.junit.Assert.assertEquals;
import static org.tinymire.mpi.TestWorld.BOX;
import static org.tinymire.mpi.TestWorld.BUILDER;

import java.util.List;
import java.util.Random;
import org.junit.Test;
import org.tinymire.mpi.emulated.InMemoryMatcher;

public class PermissionPolicyWiringTest {
    private static final class RefuseWrites implements PermissionPolicy {
        @Override
        public boolean mayRead(int perms, int dbref) {
            return true;
        }

        @Override
        public boolean mayWrite(int perms, int dbref) {
            return false;
        }

        @Override
        public boolean mayReadProperty(int perms, int dbref, String propName) {
            return true;
        }

        @Override
        public boolean mayWriteProperty(int perms, int dbref, String propName) {
            return true;
        }

        @Override
        public int permsForStoredCode(int holder, String propName, int trigger) {
            return trigger;
        }

        @Override
        public boolean mustNameSpeaker(int player, int trigger, int target, String message) {
            return true;
        }
    }

    @Test
    public void interpreterUsesTheSuppliedPolicyForWrites() {
        TestWorld town = new TestWorld();
        MpiWorld world = new MpiWorld(town.objects, new InMemoryMatcher(town.objects), town.objects,
                town.properties, new RefuseWrites());
        MpiEngine engine = new MpiEngine(world, new Random(1));
        RunResult result = engine.run(MpiRequest.of("{store:x,_t}", BUILDER, BOX));

        assertEquals(List.of("(MPI) {STORE}: Permission denied."), result.linesFor(BUILDER));
        assertEquals("", town.properties.get(BOX, "_t"));
        town.properties.set(BOX, "_t/child", "preserved");
        RunResult deletion = engine.run(MpiRequest.of("{delprop:_t}", BUILDER, BOX));
        assertEquals(List.of("(MPI) {DELPROP}: Permission denied."), deletion.linesFor(BUILDER));
        assertEquals("preserved", town.properties.get(BOX, "_t/child"));
    }
}
