package org.tinymire.mpi;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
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

    @Test
    public void listSetOperationsPreserveOrderAndIgnoreCase() {
        assertEquals("a\rB\rc", town.output("{lunion:{mklist:a,B,a},{mklist:b,c}}"));
        assertEquals("B\ra", town.output("{lcommon:{mklist:a,b},{mklist:B,a,A,c}}"));
        assertEquals("a\rc", town.output("{lremove:{mklist:a,b,A,c},{mklist:B}}"));
        assertEquals("One\rtwo", town.output("{lunique:{mklist:One,two,ONE}}"));
    }

    @Test
    public void listFormattingFoldingAndSortingUseScopedExpressions() {
        assertEquals("a, b and c", town.output("{commas:{mklist:a,b,c}}"));
        assertEquals("A, B or C", town.output("{commas:{mklist:a,b,c}, or ,v,{toupper:{&v}}}"));
        assertEquals("6", town.output("{fold:acc,item,{mklist:1,2,3},{add:{&acc},{&item}}}"));
        assertEquals("outer:6:outer", town.output(
                "{with:acc,outer,{&acc}:{fold:acc,item,1|2|3,{add:{&acc},{&item}},|}:{&acc}}"));
        assertEquals("a2\ra10\ra100", town.output("{lsort:{mklist:a100,a2,a10}}"));
        assertEquals("network007\rnetwork07\rnetwork23\rnetwork100", town.output(
                "{lsort:{mklist:network100,network07,network23,network007}}"));
        assertEquals("3\r2\r1", town.output("{lsort:{mklist:1,3,2},a,b,{lt:{&a},{&b}}}"));
        assertEquals("3", town.output("{fold:x,x,{mklist:1,2,3},{&x}}"));
        assertEquals("0", town.output("{with:c,0,{commas:,{set:c,1}}{&c}}"));
        assertTrue(town.run("{commas:a,b,c}").aborted());
        assertTrue(town.run("{lsort:a,b}").aborted());
        assertTrue(town.run("{fold:a,b,a|b,{&a},}").aborted());
    }

    @Test
    public void wildcardPatternsMatchClassesWordsAndEscapes() {
        assertEquals("1|1|0|1|0|1|1", town.output(
                "{smatch:Hello,h*o}|{smatch:cat,c[ab]t}|{smatch:cot,c[ab]t}|"
                + "{smatch:bat,[^c]at}|{smatch:cat,[^c]at}|"
                + "{smatch:dog,`{cat|dog}`}|{smatch:xyz,`{^cat|dog}`}"));
        assertEquals("1", town.output("{smatch:a*b,a\\\\*b}"));
        assertEquals("0|0", town.output("{smatch:a,[a}|{smatch:a,a\\\\}"));
        assertEquals("0|1|0", town.output(
                "{smatch:a b,`a *{b|c}`}|{smatch:b,[a\\\\-c]}|{smatch:-,[a\\\\-c]}"));
        assertEquals("0", town.output("{smatch:,[^a]}"));
    }

    @Test
    public void listAndPatternWorkAreBounded() {
        String list511 = "x\r".repeat(510) + "x";
        String list512 = list511 + "\rx";
        assertEquals("x", town.output("{lunique:" + list511 + "}"));
        assertTrue(town.run("{lunique:" + list512 + "}").aborted());
        assertTrue(town.run("{lsort:" + list512 + "}").aborted());
        assertTrue(town.run("{commas:" + list512 + "}").aborted());
        assertEquals("x", town.output("{fold:a,b," + list512 + ",{&b}}"));
        assertTrue(town.run("{fold:a,b," + list512 + "\rx,{&b}}").aborted());
        String text = "a".repeat(1000);
        assertTrue(town.run("{smatch:" + text + "," + "?".repeat(1000) + "}").aborted());
        String expression = "{smatch:{&t}," + "?".repeat(700) + "}";
        assertTrue(town.run("{with:t," + "a".repeat(700) + ",{null:"
                + expression + "," + expression + "," + expression + "}}").aborted());
    }
}
