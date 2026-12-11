package org.tinymire.mpi;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.tinymire.mpi.TestWorld.BOX;
import static org.tinymire.mpi.TestWorld.BUILDER;

import java.util.List;
import org.junit.Test;

/** Parsing, limits and variables, checked against the C source of msgparse.c and mfuns*.c. */
public class ParserTest {
    private final TestWorld town = new TestWorld();

    @Test
    public void plainTextPassesThrough() {
        assertEquals("Hello, world.", town.output("Hello, world."));
    }

    @Test
    public void nestedCallsEvaluateInsideOut() {
        assertEquals("14", town.output("{add:2,{mult:3,4}}"));
    }

    @Test
    public void doubleBraceIsALiteralBrace() {
        assertEquals("{add:1,2}", town.output("{{add:1,2}"));
    }

    @Test
    public void backslashEscapesAndBackslashRIsANewline() {
        assertEquals("a,b\rc", town.output("a\\,b\\rc"));
    }

    @Test
    public void backticksDisableParsingAndVanish() {
        assertEquals("{add:1,2} 3", town.output("`{add:1,2}` {add:1,2}"));
    }

    @Test
    public void braceNotFollowedByANameDropsTheNextCharacter() {
        assertEquals("[{x}]", town.output("[{ x}]"));
    }

    @Test
    public void unknownFunctionAbortsWithAMessage() {
        RunResult result = town.engine.run(MpiRequest.of("before {nosuch:1}", BUILDER, BOX).withHow("(@Succ)"));
        assertTrue(result.aborted());
        assertEquals("", result.output());
        assertEquals(List.of("(@Succ) {nosuch}: Unrecognized function."), result.linesFor(BUILDER));
    }

    @Test
    public void missingEndBraceAborts() {
        assertEquals(List.of("(MPI) {add}: End brace not found."), town.run("{add:1,2").linesFor(BUILDER));
    }

    @Test
    public void commasPastTheNinthArgumentStayInTheLast() {
        assertEquals("x", town.output("{null:1,2,3,4,5,6,7,8,9,10}x"));
        assertTrue(town.output("{mklist:1,2,3,4,5,6,7,8,9,10}").endsWith("\r9,10"));
    }

    @Test
    public void litKeepsCommasAndDoesNotEvaluate() {
        assertEquals("a,{add:1,2},b", town.output("{lit:a,{add:1,2},b}"));
    }

    @Test
    public void evalParsesItsResultAgain() {
        assertEquals("3", town.output("{eval:{lit:{add:1,2}}}"));
    }

    @Test
    public void functionNamesIgnoreCase() {
        assertEquals("5", town.output("{ADD:2,3}"));
    }

    @Test
    public void nestingBeyond26LevelsComesOutAsText() {
        int depth = 30;
        String output = town.output("{if:1,".repeat(depth) + "deep" + "}".repeat(depth));
        assertTrue(output, output.startsWith("{if:1,") && output.endsWith("deep}}}}"));
    }

    @Test
    public void tooDeepTextReadsAsZeroInArithmetic() {
        int depth = 30;
        assertEquals("26", town.output("{add:1,".repeat(depth) + "0" + "}".repeat(depth)));
    }

    @Test
    public void nestingWithinTheLimitEvaluates() {
        int depth = 20;
        assertEquals("20", town.output("{add:1,".repeat(depth) + "0" + "}".repeat(depth)));
    }

    @Test
    public void parsingStopsSilentlyOnceTheOutputBufferIsFull() {
        assertEquals("", town.output("{null:{right:x,4000,y}{right:x,200,y}{store:ran,_t}}"));
        assertEquals("", town.boxProp("_t"));
    }

    @Test
    public void instructionLimitAborts() {
        RunResult result = new TestWorld(10).run("{for:i,1,20,1,{add:1,1}}");
        assertTrue(result.aborted());
        assertEquals("(MPI) {ADD}: Instruction limit exceeded.", result.linesFor(BUILDER).getFirst());
    }

    @Test
    public void instructionsAreCounted() {
        assertEquals(3, town.run("{add:{add:1,1},{add:1,1}}").instructions());
    }

    @Test
    public void loopsStopAt512Iterations() {
        assertEquals("511", town.output("{for:i,1,511,1,{&i}}"));
        RunResult result = town.run("{for:i,1,512,1,{&i}}");
        assertTrue(result.aborted());
        assertEquals("(MPI) {FOR}: Iteration limit exceeded", result.linesFor(BUILDER).getFirst());
    }

    @Test
    public void runsDoNotShareVariables() {
        town.output("{func:leak,x}");
        assertEquals(List.of("(MPI) {leak}: Unrecognized function."), town.run("{leak}").linesFor(BUILDER));
    }

    @Test
    public void withScopesAVariable() {
        assertEquals("566", town.output("{with:x,5,{&x}{set:x,6}{&x}}"));
    }

    @Test
    public void setReturnsTheNewValue() {
        assertEquals("7", town.output("{with:x,0,{set:x,7}}"));
    }

    @Test
    public void withValueSeesItsOwnVariableAsEmpty() {
        assertEquals("[]", town.output("{with:x,outer,{with:x,[{&x}],{&x}}}"));
    }

    @Test
    public void variablesAreDynamicallyScopedIntoFuncBodies() {
        assertEquals("42", town.output("{func:show,{&secret}}{with:secret,42,{show}}"));
    }

    @Test
    public void funcArgumentsAreSubstitutedUnevaluated() {
        assertEquals("44", town.output("{func:twice,x,{&x}{&x}}{with:n,3,{twice:{add:{&n},1}}}"));
    }

    @Test
    public void ampersandWithAnIndexTakesAListItem() {
        assertEquals("b", town.output("{with:l,{mklist:a,b,c},{&l:2}}"));
    }

    @Test
    public void requestVariablesAreSet() {
        MpiRequest request = MpiRequest.of("{&arg}/{&cmd}/{&how}", BUILDER, BOX)
                .withArg("socks").withCmd("addgift").withHow("(@Cmd)");
        assertEquals("socks/addgift/(@Cmd)", town.engine.run(request).output());
    }

    @Test
    public void macroPropertiesOnTheTriggerOwnerAreFunctions() {
        town.properties.set(BUILDER, "_msgmacs/greet", "Hello, {:1}!");
        assertEquals("Hello, Ada!", town.output("{greet:Ada}"));
    }

    @Test
    public void unimplementedFunctionsAbortByName() {
        assertEquals(List.of("(MPI) {FORCE}: Not implemented."), town.run("{force:me,look}").linesFor(BUILDER));
    }
}
