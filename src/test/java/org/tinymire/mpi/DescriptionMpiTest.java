package org.tinymire.mpi;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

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
}
