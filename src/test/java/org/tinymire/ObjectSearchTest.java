package org.tinymire;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.util.Set;
import org.junit.Test;

public class ObjectSearchTest {
    @Test
    public void parsesSharedFiltersNegationAndLegacyOutputPrefixes() {
        ObjectSearch.Options options = ObjectSearch.parse(" needle =RT!R D! S!!M!U=li");
        assertEquals("needle", options.selector());
        assertEquals(World.ObjectType.THING, options.type());
        assertEquals(Set.of(World.ObjectType.ROOM), options.excludedTypes());
        assertEquals(Set.of(FlagCommand.Flag.DARK, FlagCommand.Flag.MUCKER), options.setFlags());
        assertEquals(Set.of(FlagCommand.Flag.STICKY), options.clearFlags());
        assertEquals(Boolean.TRUE, options.linked());
        assertEquals(ObjectSearch.Output.LINKS, options.output());
        assertEquals(ObjectSearch.Output.LOCATIONS, ObjectSearch.parse("==l").output());
        assertEquals(ObjectSearch.Output.COUNT, ObjectSearch.parse("=F!E=co").output());
        assertEquals(Boolean.FALSE, ObjectSearch.parse("=U").linked());
        assertEquals(World.ObjectType.GROUP, ObjectSearch.parse("=G").type());
        assertEquals(Set.of(FlagCommand.Flag.ZONE), ObjectSearch.parse("=Z").setFlags());
    }

    @Test
    public void unsupportedOrMalformedOptionsFailInsteadOfSilentlyChangingTheSearch() {
        for (String invalid : new String[] {"=0", "=1", "=2", "=3", "=@",
                "=~100", "=^100", "=K", "=V", "=X", "=!", "==size", "==unknown", "a=b=c=d"}) {
            assertThrows(invalid, IllegalArgumentException.class, () -> ObjectSearch.parse(invalid));
        }
    }

    @Test
    public void reusesBudgetedWildcardsWithoutTreatingObjectNamesAsPaths() {
        var matches = PropertyTree.wildcardMatcher("*{red|blue} [a-z]?/file\\**", 100_000);
        assertTrue(matches.test("a red ab/file* test"));
        assertTrue(matches.test("blue cd/file*"));
        assertFalse(matches.test("a redwood ab/file* test"));
        var limited = PropertyTree.wildcardMatcher("*", 10);
        assertThrows(PropertyTree.LimitException.class, () -> limited.test("x".repeat(100)));
    }
}
