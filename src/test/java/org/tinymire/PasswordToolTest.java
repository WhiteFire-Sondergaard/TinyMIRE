package org.tinymire;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.nio.file.Path;
import org.junit.Test;

public class PasswordToolTest {
    @Test
    public void parsesCommandsAndRetainsExistingPasswordSyntax() {
        PasswordTool.Command old = PasswordTool.parse(new String[] {"root", "test.properties"});
        assertEquals("user", old.type());
        assertTrue(old.needsPassword());
        assertEquals(Path.of("test.properties"), old.database());
        assertEquals("user", PasswordTool.parse(new String[] {"user"}).name());
        PasswordTool.Command persona = PasswordTool.parse(
                new String[] {"--database", "test.properties", "persona", "create", "Explorer", "test"});
        assertEquals("test", persona.owner());
        assertEquals(Path.of("test.properties"), persona.database());
    }

    @Test
    public void rejectsWrongArgumentsAndPasswordArguments() {
        for (String[] args : new String[][] {
                {}, {"user", "set-password", "test", "secret"},
                {"persona", "create", "name"}, {"user", "create", ""},
                {"persona", "unknown", "name"}, {"--database", "config"}
        }) {
            assertThrows(IllegalArgumentException.class, () -> PasswordTool.parse(args));
        }
    }
}
