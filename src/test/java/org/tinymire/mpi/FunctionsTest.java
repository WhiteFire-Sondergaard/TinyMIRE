package org.tinymire.mpi;

import static org.junit.Assert.assertEquals;
import static org.tinymire.mpi.TestWorld.BOX;
import static org.tinymire.mpi.TestWorld.BUILDER;
import static org.tinymire.mpi.TestWorld.VISITOR;

import java.util.List;
import org.junit.Test;

public class FunctionsTest {
    private final TestWorld town = new TestWorld();

    @Test
    public void legacyTruthAndIntegerArithmeticArePreserved() {
        assertEquals("F|F|F|T", town.output(
                "{if:{lit: 0},T,F}|{if:{lit:-0},T,F}|{if:{lit:},T,F}|{if:{lit:0 },T,F}"));
        assertEquals("-3|-1|0|-2147483648", town.output(
                "{div:-7,2}|{mod:-7,2}|{div:5,0}|{add:2147483647,1}"));
    }

    @Test
    public void conditionalsAreLazyAndFalsePropertyReadsRemainEmpty() {
        assertEquals("absent|", town.output("{if:{prop:_missing},present,absent}|{prop:_missing}"));
        assertEquals("yes", town.output("{if:1,yes,{store:unexpected,_should_not_exist}}"));
        assertEquals("", town.boxProp("_should_not_exist"));
    }

    @Test
    public void settingEmptyPropertyUsesLegacyUnsetBehavior() {
        town.properties.set(BOX, "_present", "value");
        town.properties.set(BOX, "_present", "");
        assertEquals("", town.output("{prop:_present}"));
        assertEquals("absent", town.output("{if:{prop:_present},present,absent}"));
    }

    @Test
    public void propertyReadsCanInheritButStrictReadsCannot() {
        town.properties.set(TestWorld.ROOM, "_weather", "rain");
        assertEquals("rain|", town.output("{prop:_weather}|{prop!:_weather}"));
    }

    @Test
    public void rejectsWritesToObjectsOwnedBySomeoneElse() {
        assertEquals(List.of("(MPI) {STORE}: Permission denied."),
                town.run("{store:x,_t,#3}").linesFor(BUILDER));
        assertEquals("", town.boxProp("_t"));
    }

    @Test
    public void privatePropertiesAreNotReadableAcrossOwners() {
        town.properties.set(VISITOR, ".secret", "x");
        assertEquals(List.of("PropFetch: Permission denied.", "(MPI) {PROP}: Failed read."),
                town.run("{prop:.secret,#3}").linesFor(BUILDER));
    }

    @Test
    public void tellRemainsAnOrderedNotificationAndReturnsItsMessage() {
        RunResult result = town.run("{tell:one{nl}two}");
        assertEquals("one\rtwo", result.output());
        assertEquals(List.of("one", "two"), result.linesFor(BUILDER));
    }

    @Test
    public void outputAndNotificationsAreSeparate() {
        RunResult result = town.run("returned{tell:notified}");
        assertEquals("returnednotified", result.output());
        assertEquals(List.of("notified"), result.linesFor(BUILDER));
    }
}
