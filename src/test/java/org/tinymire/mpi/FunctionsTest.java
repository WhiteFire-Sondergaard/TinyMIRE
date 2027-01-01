package org.tinymire.mpi;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.tinymire.mpi.TestWorld.BOX;
import static org.tinymire.mpi.TestWorld.BUILDER;
import static org.tinymire.mpi.TestWorld.VISITOR;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.Random;
import org.junit.Test;
import org.tinymire.mpi.emulated.EmulatedWorld;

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
    public void propertyDeletionRemovesSubtreesButEmptyStoreClearsOnlyValue() {
        town.properties.set(BOX, "outfit", "coat");
        town.properties.set(BOX, "outfit/color", "blue");
        town.properties.set(BOX, "outfit/accessory/1", "scarf");
        town.properties.set(BOX, "outfit1", "flat");
        town.properties.set(BOX, "outfit#/1", "numbered");
        assertEquals("|blue", town.output("{store:,OUTFIT/}|{prop!:outfit/color}"));
        assertEquals("", town.output("{delprop:/OUTFIT//}"));
        assertEquals("", town.boxProp("outfit/color"));
        assertEquals("", town.boxProp("outfit/accessory/1"));
        assertEquals("flat", town.boxProp("outfit1"));
        assertEquals("numbered", town.boxProp("outfit#/1"));
        assertEquals("", town.output("{delprop:outfit#}{delprop:missing}"));
        assertEquals("", town.boxProp("outfit#/1"));
        assertEquals("hat|hat", town.output("{store:hat,//new//item/}|{prop!:/new/item}"));
        assertTrue(town.run("{delprop:/}").aborted());
    }

    @Test
    public void propertyDeletionDeniesTheWholeSubtreeWhenAnyPathIsProtected() {
        town.properties.set(BOX, "tree", "root");
        town.properties.set(BOX, "tree/visible", "visible");
        town.properties.set(BOX, "tree/@hidden", "protected");
        assertTrue(town.run("{delprop:tree}").aborted());
        assertEquals("root", town.boxProp("tree"));
        assertEquals("visible", town.boxProp("tree/visible"));
        assertEquals("protected", town.boxProp("tree/@hidden"));
    }

    @Test
    public void propertyReadsCanInheritButStrictReadsCannot() {
        town.properties.set(TestWorld.ROOM, "_weather", "rain");
        assertEquals("rain|", town.output("{prop:_weather}|{prop!:_weather}"));
    }

    @Test
    public void propertyDiscoveryUsesDirectDirectoriesAndLegacyPatterns() {
        town.properties.set(BOX, "mixed/Alpha", "a");
        town.properties.set(BOX, "mixed/beta/leaf", "b");
        town.properties.set(BOX, "mixed/cat", "c");
        town.properties.set(BOX, "mixed/star*", "d");
        town.properties.set(BOX, "mixed/@hidden", "hidden");
        town.properties.set(TestWorld.ROOM, "inherited/child", "outside");
        assertEquals("1|1|0|0|0", town.output(
                "{propdir:/}|{propdir:MIXED/}|{propdir:mixed/alpha}|{propdir:inherited}|{propdir:missing}"));
        assertEquals("MIXED/alpha\rMIXED/beta\rMIXED/cat\rMIXED/star*",
                town.output("{listprops:MIXED}"));
        assertEquals("/mixed/alpha\r/mixed/beta", town.output("{listprops:/mixed/,this,[ab]*}"));
        assertEquals("mixed/cat", town.output("{listprops:mixed,this,`{cat|dog}`}"));
        assertEquals("mixed/star*", town.output("{listprops:mixed,this,star\\\\*}"));
        assertEquals("", town.output("{listprops:mixed,this,mixed/*}"));
        assertEquals("/mixed", town.output("{listprops:,this,mixed}"));
        assertTrue(town.run("{listprops:mixed/@hidden}").aborted());
        assertEquals("a", town.boxProp("mixed/Alpha"));
    }

    @Test
    public void propertyDiscoveryEnforcesLegacyOutputLimit() {
        town.properties.set(BOX, "p/" + "x".repeat(508), "a");
        assertEquals("p/" + "x".repeat(508), town.output("{listprops:p}"));
        town.properties.set(BOX, "p/" + "y".repeat(509), "b");
        assertTrue(town.run("{listprops:p}").aborted());
    }

    @Test
    public void propertyDiscoveryReportsUnsupportedStores() {
        PropertyStore store = new PropertyStore() {
            protected Optional<String> read(int dbref, String path) { return Optional.empty(); }
            protected void write(int dbref, String path, String value) { }
            protected void remove(int dbref, String path) { }
        };
        MpiWorld original = EmulatedWorld.of(town.objects, town.properties);
        MpiEngine engine = new MpiEngine(new MpiWorld(original.objects(), original.matcher(),
                original.authority(), store, original.permissions()), new Random(1));
        RunResult result = engine.run(MpiRequest.of("{listprops:test}", BUILDER, BOX));
        assertTrue(result.aborted());
        assertTrue(result.linesFor(BUILDER).getFirst().contains("discovery is unavailable"));
        RunResult deletion = engine.run(MpiRequest.of("{delprop:test}", BUILDER, BOX));
        assertTrue(deletion.aborted());
        assertTrue(deletion.linesFor(BUILDER).getFirst().contains("deletion is unavailable"));
        RunResult list = engine.run(MpiRequest.of("{list:test}", BUILDER, BOX));
        assertTrue(list.aborted());
        assertTrue(list.linesFor(BUILDER).getFirst().contains("list discovery is unavailable"));
    }

    @Test
    public void standaloneDiscoveryFiltersImplicitDirectoriesByPolicy() {
        town.properties.set(BOX, "public/allowed/leaf", "a");
        town.properties.set(BOX, "public/blocked/leaf", "b");
        MpiWorld original = EmulatedWorld.of(town.objects, town.properties);
        PermissionPolicy delegate = original.permissions();
        boolean[] readable = {true};
        PermissionPolicy policy = new PermissionPolicy() {
            public boolean mayRead(int perms, int dbref) { return readable[0] && delegate.mayRead(perms, dbref); }
            public boolean mayWrite(int perms, int dbref) { return delegate.mayWrite(perms, dbref); }
            public boolean mayReadProperty(int perms, int dbref, String path) {
                return !path.equalsIgnoreCase("public/blocked") && delegate.mayReadProperty(perms, dbref, path);
            }
            public boolean mayWriteProperty(int perms, int dbref, String path) {
                return delegate.mayWriteProperty(perms, dbref, path);
            }
            public int permsForStoredCode(int holder, String path, int trigger) {
                return delegate.permsForStoredCode(holder, path, trigger);
            }
            public boolean mustNameSpeaker(int player, int trigger, int target, String message) {
                return delegate.mustNameSpeaker(player, trigger, target, message);
            }
        };
        MpiEngine engine = new MpiEngine(new MpiWorld(original.objects(), original.matcher(),
                original.authority(), original.properties(), policy), new Random(1));
        assertEquals("public/allowed", engine.run(MpiRequest.of("{listprops:public}", BUILDER, BOX)).output());
        readable[0] = false;
        assertTrue(engine.run(MpiRequest.of("{listprops:public}", BUILDER, BOX)).aborted());
        assertTrue(engine.run(MpiRequest.of("{propdir:public}", BUILDER, BOX)).aborted());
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
    public void propertyListSelectorsPreserveLegacyEvaluationAndSparseIndices() {
        TestWorld fixed = new TestWorld(Clock.fixed(Instant.ofEpochSecond(15), ZoneOffset.UTC));
        fixed.properties.set(BOX, "_sparse#/0", "zero");
        fixed.properties.set(BOX, "_sparse#/-3", "negative");
        fixed.properties.set(BOX, "_sparse#/1", "one");
        fixed.properties.set(BOX, "_sparse/5", "{add:2,3}");
        fixed.properties.set(BOX, "_single#", "1");
        fixed.properties.set(BOX, "_single#/1", "{add:2,3}");
        fixed.properties.set(BOX, "_clock#", "4");
        for (int i = 1; i <= 4; i++) fixed.properties.set(BOX, "_clock#/" + i, "item" + i);
        assertEquals("one|one|zero|negative", fixed.output(
                "{select:8,_sparse}|{select:4,_sparse}|{select:0,_sparse}|{select:-3,_sparse}"));
        assertEquals("{add:2,3}|", fixed.output("{select:1000,_single}|{select:1001,_single}"));
        assertEquals("5|5|item4|item2", fixed.output(
                "{rand:_single}|{timesub:10,0,_single}|{timesub:20,0,_clock}|{timesub:20,-20,_clock}"));
        assertTrue(fixed.run("{rand:_missing}").aborted());
        assertTrue(fixed.run("{timesub:0,0,_single}").aborted());
        assertTrue(fixed.run("{timesub:10,0,_missing}").aborted());
    }

    @Test
    public void propertyListsPinTheNearestSourceAndIndependentlyChooseFormats() {
        town.properties.set(BOX, "mixed/#", "3");
        town.properties.set(BOX, "mixed#/1", "near one");
        town.properties.set(BOX, "mixed#/3", "near three");
        town.properties.set(BOX, "mixed/2", "wrong format");
        town.properties.set(TestWorld.ROOM, "mixed#/2", "wrong ancestor");
        assertEquals("near one\r\rnear three|near one near three|near one|near one",
                town.output("{list:mixed}|{concat:mixed}|{select:2,mixed}|{timesub:1,0,mixed}"));

        town.properties.set(BOX, "mixed#", "1");
        assertEquals("near one", town.output("{list:mixed}"));

        town.properties.set(BOX, "sparse#/5", "new format");
        town.properties.set(BOX, "sparse/1", "old format");
        assertEquals("new format|", town.output("{select:5,sparse}|{select:1,sparse}"));
        town.properties.set(BOX, "nonpositive#/-3", "negative");
        town.properties.set(BOX, "nonpositive/1", "old format");
        assertEquals("|negative", town.output("{select:1,nonpositive}|{select:-3,nonpositive}"));

        town.properties.set(BOX, "countonly#", "2");
        town.properties.set(TestWorld.ROOM, "countonly#/1", "ancestor");
        assertEquals("|", town.output("{list:countonly}|{select:1,countonly}"));

        town.properties.set(BOX, "partial#/1", "near");
        town.properties.set(TestWorld.ROOM, "partial#/2", "ancestor");
        assertEquals("near", town.output("{list:partial}"));

        town.properties.set(BOX, "code#/1", "near");
        town.properties.set(TestWorld.ROOM, "code#/2", "ancestor");
        assertEquals("near", town.output("{lexec:code}"));

        town.properties.set(TestWorld.ROOM, "inherited", "{add:2,3}");
        assertEquals("5|", town.output("{exec:inherited}|{exec!:inherited}"));
        town.properties.set(BOX, "inherited", "{add:3,4}");
        assertEquals("7", town.output("{exec!:inherited}"));
    }

    @Test
    public void timeConversionsUseServerZoneAndExplicitOffsets() {
        ZoneId zone = ZoneId.of("America/Los_Angeles");
        TestWorld winter = new TestWorld(Clock.fixed(Instant.parse("2024-01-15T20:05:06Z"), zone));
        TestWorld summer = new TestWorld(Clock.fixed(Instant.parse("2024-07-15T20:05:06Z"), zone));
        assertEquals("-28800|-25200", winter.output("{tzoffset}") + "|" + summer.output("{tzoffset}"));
        assertEquals("12:05:06|01/15/24|14:05:06|01/14/24",
                winter.output("{time}|{date}|{time:2}|{date:-20}"));
        assertEquals("2024-01-15 12:05:06 PST|2024-07-15 13:05:06 PDT",
                winter.output("{ftime:%Y-%m-%d %H:%M:%S %Z}") + "|"
                        + summer.output("{ftime:%Y-%m-%d %H:%M:%S %Z}"));
        assertEquals("21:05|1970-01-01 01:00|1970-01-01 05:30|1969-12-31 16:00",
                winter.output("{ftime:%H:%M,3600}|{ftime:%Y-%m-%d %H:%M,3600,0}|"
                        + "{ftime:%Y-%m-%d %H:%M,19800,0}|{ftime:%Y-%m-%d %H:%M,-28800,0}"));
        assertEquals("1970-01-01 18:00|1969-12-31 06:00", winter.output(
                "{ftime:%Y-%m-%d %H:%M,64800,0}|{ftime:%Y-%m-%d %H:%M,-64800,0}"));
        assertEquals("Wed Dec 31 16:00:00 1969|28800|3155760000",
                winter.output("{convsecs:0}|{convtime:00:00:00 01/01/70}|"
                        + "{convtime:16:00:00 12/31/69}"));
        assertEquals("1704067200", new TestWorld(Clock.fixed(Instant.EPOCH, ZoneOffset.UTC))
                .output("{convtime:00:00:00 01/01/24}"));
        assertEquals("1710064799|1710066600|1730622600", winter.output(
                "{convtime:01:59:59 03/10/24}|{convtime:02:30:00 03/10/24}|"
                        + "{convtime:01:30:00 11/03/24}"));
        assertEquals("1709380800", new TestWorld(Clock.fixed(Instant.EPOCH, ZoneOffset.UTC))
                .output("{convtime:12:00:00 02/31/24}"));
        assertTrue(winter.run("{ftime:%Y,64801,0}").aborted());
        assertTrue(winter.run("{ftime:%Y,-64801,0}").aborted());
        assertTrue(winter.run("{ftime:%Y,4294967296,0}").aborted());
        assertTrue(winter.run("{ftime:%Y,18446744073709551616,0}").aborted());
        assertTrue(winter.run("{convsecs:9223372036854775807}").aborted());
        assertTrue(winter.run("{convsecs:18446744073709551616}").aborted());
        assertTrue(winter.run("{convtime:24:00:00 01/01/24}").aborted());
        assertTrue(winter.run("{convtime:not a date}").aborted());
    }

    @Test
    public void timezoneOffsetsUseNamedZoneRulesAtTheRequestedInstant() {
        TestWorld winter = new TestWorld(Clock.fixed(Instant.parse("2024-01-15T20:05:06Z"), ZoneOffset.UTC));
        TestWorld summer = new TestWorld(Clock.fixed(Instant.parse("2024-07-15T20:05:06Z"), ZoneOffset.UTC));
        assertEquals("-18000|-14400", winter.output("{tzoffset:America/New_York}") + "|"
                + summer.output("{tzoffset:America/New_York}"));
        assertEquals("-18000|-14400|20700|0", winter.output(
                "{tzoffset:America/New_York,1710053999}|{tzoffset:America/New_York,1710054000}|"
                + "{tzoffset:Asia/Kathmandu,1704067200}|{tzoffset:UTC,-1}"));
        assertEquals("-18000", winter.output("{tzoffset:{if:1,America/New_York,UTC}}"));
        assertEquals("2024-01-01 05:45", winter.output(
                "{ftime:%Y-%m-%d %H:%M,{tzoffset:Asia/Kathmandu,1704067200},1704067200}"));
        assertTrue(winter.run("{tzoffset:Not/A_Zone}").aborted());
        assertTrue(winter.run("{tzoffset:UTC,not-a-time}").aborted());
        assertTrue(winter.run("{tzoffset:UTC,9223372036854775807}").aborted());
        assertTrue(winter.run("{tzoffset:UTC,18446744073709551616}").aborted());
        assertTrue(winter.run("{tzoffset:UTC,0,extra}").aborted());
    }

    @Test
    public void timeFormatsAndDurationsFollowTheDocumentedLegacyVocabulary() {
        TestWorld fixed = new TestWorld(Clock.fixed(Instant.parse("2024-01-01T00:05:06Z"), ZoneOffset.UTC));
        assertEquals("Mon Monday Jan January| 1 01  0 12 001|01/01/24 00:05:06|"
                + "12:05:06 AM 00:05 00:05:06|00 1 01|% %q %",
                fixed.output("{ftime:%a %A %b %B}|{ftime:%e %d %k %l %j}|{ftime:%c}|"
                        + "{ftime:%r %R %T}|{ftime:%U %w %W}|{ftime:%% %q %}"));
        assertEquals("Monday January  1, 2024|01/01/24 01/01/24 Jan|12 01 05 AM 06 24",
                fixed.output("{ftime:%C}|{ftime:%D %x %h}|{ftime:%I %m %M %p %S %y}"));
        assertEquals("00:00|01:01|9d 12:56|00:00",
                fixed.output("{timestr:0}|{timestr:3661}|{timestr:824160}|{timestr:-1}"));
        assertEquals("0s|59s|1m|1h|1d", fixed.output(
                "{stimestr:0}|{stimestr:59}|{stimestr:60}|{stimestr:3600}|{stimestr:86400}"));
        assertEquals("0 secs|1 sec|1 min, 1 sec|1 week, 2 days, 10 hours, 52 mins, 52 secs|-1 secs",
                fixed.output("{ltimestr:0}|{ltimestr:1}|{ltimestr:61}|"
                        + "{ltimestr:816772}|{ltimestr:-1}"));
        assertTrue(fixed.run("{ftime:" + "%A".repeat(900) + "}").aborted());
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
