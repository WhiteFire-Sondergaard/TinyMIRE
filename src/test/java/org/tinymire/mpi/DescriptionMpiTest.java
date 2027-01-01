package org.tinymire.mpi;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.Test;

public class DescriptionMpiTest {
    private static String identity(String operation, String target) {
        return operation + ":" + target;
    }

    @Test
    public void evaluatesPureExpressionsAndBuffersPrints() {
        assertEquals("BDACE", DescriptionMpi.evaluate("A{print:B}C{print:D}E", DescriptionMpiTest::identity));
        assertEquals("Hello 5 NAME:me REF:this",
                DescriptionMpi.evaluate("Hello {add:2,3} {name:me} {ref:this}", DescriptionMpiTest::identity));
        assertEquals("selected", DescriptionMpi.evaluate("{if:1,selected,{store:x,y}}",
                DescriptionMpiTest::identity));
    }

    @Test
    public void timeConversionsAreAvailableInDescriptions() {
        assertEquals("1970-01-01 05:30|1 min, 1 sec|1h", DescriptionMpi.evaluate(
                "{ftime:%Y-%m-%d %H:%M,19800,0}|{ltimestr:61}|{stimestr:3601}",
                DescriptionMpiTest::identity));
        assertEquals("2024-01-01 05:45", DescriptionMpi.evaluate(
                "{ftime:%Y-%m-%d %H:%M,{tzoffset:Asia/Kathmandu,1704067200},1704067200}",
                DescriptionMpiTest::identity));
        assertThrows(IllegalArgumentException.class, () -> DescriptionMpi.evaluate(
                "{tzoffset:Not/A_Zone}", DescriptionMpiTest::identity));
        assertThrows(IllegalArgumentException.class, () -> DescriptionMpi.evaluate(
                "{ftime:%Y,64801,0}", DescriptionMpiTest::identity));
        String format = "%A".repeat(682);
        assertEquals("Monday".repeat(682) + "xxx", DescriptionMpi.evaluate(
                "{ftime:" + format + "xxx,0,1704067200}", DescriptionMpiTest::identity));
        assertThrows(IllegalArgumentException.class, () -> DescriptionMpi.evaluate(
                "{ftime:" + format + "xxxx,0,1704067200}", DescriptionMpiTest::identity));
    }

    @Test
    public void evaluatesInternalFunctionsAndExplicitlyEvaluatesPropertyText() {
        DescriptionMpi.Property properties = (operation, path, target) -> switch (path) {
            case "_wearing" -> "coat";
            case "_descs/coat/" -> "{toupper:warm}\r{add:2,3}";
            default -> throw new AssertionError(path);
        };
        assertEquals("{toupper:warm}\r{add:2,3}",
                DescriptionMpi.evaluate("{list:_descs/{prop:_wearing}/}", DescriptionMpiTest::identity, properties));
        assertEquals("WARM\r5",
                DescriptionMpi.evaluate("{eval:{list:_descs/{prop:_wearing}/}}",
                        DescriptionMpiTest::identity, properties));
        assertEquals("GREEN 3",
                DescriptionMpi.evaluate("{with:x,green,{toupper:{&x}} {max:2,3}}", DescriptionMpiTest::identity));
        assertEquals("hello ADA",
                DescriptionMpi.evaluate("{func:greet,n,hello {toupper:{&n}}}{greet:Ada}",
                        DescriptionMpiTest::identity));
        assertEquals("3", DescriptionMpi.evaluate("{for:i,1,3,1,{&i}}", DescriptionMpiTest::identity));
        assertThrows(IllegalArgumentException.class,
                () -> DescriptionMpi.evaluate("{func:again,{again}}{again}", DescriptionMpiTest::identity));
        assertThrows(IllegalArgumentException.class,
                () -> DescriptionMpi.evaluate("{eval:{list:_descs/{prop:_wearing}/}}",
                        DescriptionMpiTest::identity, (op, path, target) -> "{store:x,y}"));
    }

    @Test
    public void rejectsUnavailableFunctionsWithoutEvaluatingArguments() {
        int[] calls = {0};
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> DescriptionMpi.evaluate("{tell:{name:me}}", (operation, target) -> {
                    calls[0]++;
                    return "unexpected";
                }));
        assertTrue(error.getMessage().contains("unavailable"));
        assertEquals(0, calls[0]);
        assertThrows(IllegalArgumentException.class,
                () -> DescriptionMpi.evaluate("{unknown}", DescriptionMpiTest::identity));
        assertThrows(IllegalArgumentException.class,
                () -> DescriptionMpi.evaluate("{print:visible}{add:1}", DescriptionMpiTest::identity));
    }

    @Test
    public void rejectsLimitsInsteadOfReturningTruncatedText() {
        assertEquals("x".repeat(4095), DescriptionMpi.evaluate("x".repeat(4095), DescriptionMpiTest::identity));
        assertEquals("x".repeat(4095), DescriptionMpi.evaluate("{name:me}{print:}",
                (operation, target) -> "x".repeat(4095)));
        assertThrows(IllegalArgumentException.class,
                () -> DescriptionMpi.evaluate("x".repeat(4096), DescriptionMpiTest::identity));
        assertThrows(IllegalArgumentException.class,
                () -> DescriptionMpi.evaluate("é".repeat(2048), DescriptionMpiTest::identity));
        assertThrows(IllegalArgumentException.class,
                () -> DescriptionMpi.evaluate("{print:{name:me}}{name:this}",
                        (operation, target) -> "x".repeat(2048)));
        String nested = "{if:1,".repeat(27) + "ok" + "}".repeat(27);
        assertThrows(IllegalArgumentException.class,
                () -> DescriptionMpi.evaluate(nested, DescriptionMpiTest::identity));
    }

    @Test
    public void executionContextIsReadOnlyDataWithExplicitStatuses() {
        MpiEnvironment environment = new MpiEnvironment(Map.of(
                "command.arguments", MpiEnvironment.Value.available("{add:2,3}"),
                "command.name", MpiEnvironment.Value.available(""),
                "authority.principal", MpiEnvironment.Value.absent(MpiEnvironment.Status.WITHHELD)));
        DescriptionMpi.Property properties = (operation, path, target) -> "";
        String source = "{exenv:command.arguments}|{exenv:command.name,status}|"
                + "{exenv:authority.principal}|{exenv:authority.principal,status}|"
                + "{exenv:event,status}|{with:cmd,changed,{exenv:command.arguments}}";
        assertEquals("{add:2,3}|available||withheld|unavailable|{add:2,3}",
                DescriptionMpi.evaluate(MpiRequest.of(source, 0, 1), DescriptionMpiTest::identity,
                        properties, environment));
        assertEquals("5", DescriptionMpi.evaluate(MpiRequest.of("{eval:{exenv:command.arguments}}", 0, 1),
                DescriptionMpiTest::identity, properties, environment));
        for (String invalid : new String[] {"{exenv:command.typo}", "{exenv:command.name,wrong}"}) {
            assertThrows(IllegalArgumentException.class, () -> DescriptionMpi.evaluate(
                    MpiRequest.of(invalid, 0, 1), DescriptionMpiTest::identity, properties, environment));
        }
    }

    @Test
    public void newListFunctionsUseDescriptionLimitsAndPermissions() {
        assertEquals("A and B|3|b\ra|1", DescriptionMpi.evaluate(
                "{commas:{mklist:a,b}, and ,v,{toupper:{&v}}}|"
                + "{fold:a,b,{mklist:1,2},{add:{&a},{&b}}}|"
                + "{lsort:{mklist:a,b},x,y,{lt:{&x},{&y}}}|{smatch:cat,c?t}",
                DescriptionMpiTest::identity));
        assertThrows(IllegalArgumentException.class, () -> DescriptionMpi.evaluate(
                "{commas:{mklist:a,b}, and ,v,{store:{&v},x}}", DescriptionMpiTest::identity));
        assertThrows(IllegalArgumentException.class, () -> DescriptionMpi.evaluate(
                "{fold:a,b,{mklist:1,2},{store:x,y}}", DescriptionMpiTest::identity));
        assertThrows(IllegalArgumentException.class, () -> DescriptionMpi.evaluate(
                "{lsort:{mklist:a,b},x,y,{store:x,y}}", DescriptionMpiTest::identity));
        assertEquals("ABa and b", DescriptionMpi.evaluate(
                "{commas:{mklist:a,b}, and ,v,{print:{toupper:{&v}}}{&v}}",
                DescriptionMpiTest::identity));
    }

    @Test
    public void propertyListSelectorsUseTheAdapterAndOnlyPostparseSelectedFunctions() {
        DescriptionMpi.Property properties = new DescriptionMpi.Property() {
            public String read(String operation, String path, String target) {
                throw new AssertionError(operation);
            }

            public int listCount(String path, String target) {
                assertEquals("me", target);
                return 1;
            }

            public String listItem(String path, String target, int position) {
                assertEquals("me", target);
                return position == 1 ? "{add:2,3}" : "";
            }

            public DescriptionMpi.ListSource openExecutionList(String path, String target) {
                return new DescriptionMpi.ListSource() {
                    public int count() { return listCount(path, target); }
                    public String item(int position) { return listItem(path, target, position); }
                    public String executableItem(int position) { return listItem(path, target, position); }
                };
            }
        };
        assertEquals("{add:2,3}|5|5", DescriptionMpi.evaluate(
                "{select:2,items,me}|{rand:items,me}|{timesub:1,0,items,me}",
                DescriptionMpiTest::identity, properties));
        assertThrows(IllegalArgumentException.class, () -> DescriptionMpi.evaluate(
                "{rand:items}", DescriptionMpiTest::identity));
        assertThrows(IllegalArgumentException.class, () -> DescriptionMpi.evaluate(
                "{timesub:0,0,items,me}", DescriptionMpiTest::identity, properties));
    }

    @Test
    public void executableScopeClosesWhenNestedParsingFails() {
        int[] closed = {0};
        DescriptionMpi.Property properties = new DescriptionMpi.Property() {
            public String read(String operation, String path, String target) { return ""; }

            public DescriptionMpi.Executable openExecutable(String operation, String path, String target) {
                return new DescriptionMpi.Executable() {
                    public String text() { return "{tell:unavailable}"; }
                    public void close() { closed[0]++; }
                };
            }
        };
        assertThrows(IllegalArgumentException.class, () -> DescriptionMpi.evaluate(
                "{exec:code}", DescriptionMpiTest::identity, properties));
        assertEquals(1, closed[0]);
    }

    @Test
    public void propertyDiscoveryUsesAdapterAndLegacyChildMatching() {
        DescriptionMpi.Property properties = new DescriptionMpi.Property() {
            public String read(String operation, String path, String target) {
                throw new AssertionError(operation);
            }

            @Test
            public void propertyMutationsUseAdapterAndLegacyReturnValues() {
                List<String> calls = new ArrayList<>();
                DescriptionMpi.Property properties = new DescriptionMpi.Property() {
                    public String read(String operation, String path, String target) { return ""; }

                    public void store(String value, String path, String target) {
                        calls.add("store:" + value + ":" + path + ":" + target);
                    }

                    public void delete(String path, String target) {
                        calls.add("delete:" + path + ":" + target);
                    }
                };
                assertEquals("hello|||", DescriptionMpi.evaluate(
                        "{store:hello,one}|{store:,two,me}|{delprop:one}|{delprop:two,me}",
                        DescriptionMpiTest::identity, properties));
                assertEquals(List.of("store:hello:one:this", "store::two:me", "delete:one:this", "delete:two:me"), calls);
                assertThrows(IllegalArgumentException.class,
                        () -> DescriptionMpi.evaluate("{delprop:one}", DescriptionMpiTest::identity));
            }

            public boolean isDirectory(String path, String target) {
                assertEquals("me", target);
                return path.equals("Mixed");
            }

            public List<String> listDirectory(String path, String target) {
                assertEquals("me", target);
                return List.of("/Mixed/Alpha", "/Mixed/beta", "/Mixed/star*");
            }
        };
        assertEquals("1|Mixed/Alpha\rMixed/beta|Mixed/star*",
                DescriptionMpi.evaluate("{propdir:Mixed,me}|{listprops:Mixed,me,[ab]*}|"
                        + "{listprops:Mixed,me,star\\\\*}", DescriptionMpiTest::identity, properties));
        assertThrows(IllegalArgumentException.class,
                () -> DescriptionMpi.evaluate("{propdir:missing}", DescriptionMpiTest::identity));
    }

    @Test
    public void discoveryPatternMatchingSharesTheInvocationWorkBudget() {
        DescriptionMpi.Property properties = new DescriptionMpi.Property() {
            public String read(String operation, String path, String target) { return ""; }

            public List<String> listDirectory(String path, String target) {
                return List.of("/x/" + "a".repeat(701), "/x/" + "b".repeat(701), "/x/" + "c".repeat(701));
            }
        };
        assertThrows(IllegalArgumentException.class, () -> DescriptionMpi.evaluate(
                "{listprops:x,this," + "?".repeat(700) + "z}", DescriptionMpiTest::identity, properties));
    }
}
