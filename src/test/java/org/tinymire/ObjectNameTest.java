package org.tinymire;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.fail;

import java.util.List;
import org.junit.Test;

public class ObjectNameTest {
    @Test
    public void rejectsLegacySyntaxTokensInNamesAndAliases() {
        for (String name : List.of("box !trap", "box=key", "box\rkey", "box\r", "#42", "$thing", "*person",
                "here", "box&key", "box|key")) {
            reject(name, false);
        }
        for (String name : List.of("north;!south", "north;room !trap", "north;;south")) {
            reject(name, true);
        }
        assertEquals("box!trap", ExperimentalBuilding.validName("box!trap", false));
        assertEquals("north;n", ExperimentalBuilding.validName("north;n", true));
    }

    private static void reject(String name, boolean aliases) {
        try {
            ExperimentalBuilding.validName(name, aliases);
            fail("Expected name to be rejected: " + name);
        } catch (IllegalArgumentException expected) {
            assertEquals("Invalid object name or exit alias.", expected.getMessage());
        }
    }
}
