package org.tinymire;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.List;
import org.junit.Test;

public class CommandMatcherTest {
    @Test
    public void matchesUniquePrefixesAliasesAndExactNames() {
        CommandMatcher matcher = new CommandMatcher(List.of(
                new CommandMatcher.Command("examine", false, List.of("@examine", "@ex")),
                new CommandMatcher.Command("go", false, List.of()),
                new CommandMatcher.Command("gossip", false, List.of())));

        assertEquals(new CommandMatcher.Result(CommandMatcher.Status.MATCH, "examine"), matcher.match("EX"));
        assertEquals(new CommandMatcher.Result(CommandMatcher.Status.MATCH, "examine"), matcher.match("@e"));
        assertEquals(new CommandMatcher.Result(CommandMatcher.Status.MATCH, "examine"), matcher.match("@ex"));
        assertEquals(new CommandMatcher.Result(CommandMatcher.Status.MATCH, "go"), matcher.match("go"));
        assertEquals(new CommandMatcher.Result(CommandMatcher.Status.AMBIGUOUS, null), matcher.match("g"));
        assertEquals(new CommandMatcher.Result(CommandMatcher.Status.UNKNOWN, null), matcher.match("unknown"));
        assertTrue(matcher.isExactMatch("go"));
        assertTrue(matcher.isExactMatch("@ex"));
        assertFalse(matcher.isExactMatch("ex"));
    }

    @Test
    public void fullNameOnlyCommandsStillContributeToAmbiguity() {
        CommandMatcher matcher = new CommandMatcher(List.of(
                new CommandMatcher.Command("delete", true, List.of("del")),
                new CommandMatcher.Command("describe", false, List.of(), true)));

        assertEquals(new CommandMatcher.Result(CommandMatcher.Status.AMBIGUOUS, null), matcher.match("de"));
        assertEquals(new CommandMatcher.Result(CommandMatcher.Status.FULL_NAME_REQUIRED, "delete"),
                matcher.match("del"));
        assertEquals(new CommandMatcher.Result(CommandMatcher.Status.FULL_NAME_REQUIRED, "delete"),
                matcher.match("dele"));
        assertEquals(new CommandMatcher.Result(CommandMatcher.Status.MATCH, "delete"), matcher.match("delete"));
        assertEquals(new CommandMatcher.Result(CommandMatcher.Status.MATCH, "describe"), matcher.match("des"));
        assertTrue(matcher.hasProtectedCandidate("de"));
        assertFalse(matcher.hasProtectedCandidate("des"));
    }
}
