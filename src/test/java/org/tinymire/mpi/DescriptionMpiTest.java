package org.tinymire.mpi;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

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
                () -> DescriptionMpi.evaluate("{store:{name:me},x}", (operation, target) -> {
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
}
