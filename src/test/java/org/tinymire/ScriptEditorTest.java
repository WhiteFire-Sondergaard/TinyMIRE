package org.tinymire;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.util.List;
import java.util.UUID;
import org.junit.Test;

public class ScriptEditorTest {
    @Test
    public void preservesSourceAndEditsLinesWithoutCommandParsing() {
        ScriptEditor editor = new ScriptEditor(new World.ScriptDraft(
                UUID.randomUUID(), "test", World.ScriptLanguage.JS, "  first  \nlast"));
        assertEquals("  first  \nlast", editor.source());
        editor.input(".i 2");
        editor.input("  \"quoted\"  ");
        editor.input("..literal");
        editor.input(":literal");
        assertEquals("  first  \n  \"quoted\"  \n.literal\n:literal\nlast", editor.source());
        assertEquals(List.of("2:   \"quoted\"  ", "3: .literal", "4: :literal",
                "Listed lines 2-4 of 5."), editor.input(".p 2 4").lines());
        editor.input(".del 2 4");
        assertEquals("  first  \nlast", editor.source());
        editor.input(".i $");
        editor.input("");
        assertEquals("  first  \nlast\n\n", editor.source());
    }

    @Test
    public void enforcesExactSourceLimitAndLeavesBufferIntactOnFailure() {
        String full = ("x".repeat(4095) + "\n").repeat(256);
        assertEquals(ScriptText.MAX_BYTES, full.length());
        ScriptEditor editor = new ScriptEditor(new World.ScriptDraft(UUID.randomUUID(), "test", World.ScriptLanguage.JS, full));
        assertThrows(IllegalArgumentException.class, () -> editor.input("x"));
        assertEquals(full, editor.source());
        editor.input(".del 1");
        editor.input("x");
        assertTrue(editor.source().length() < ScriptText.MAX_BYTES);
        ScriptEditor boundary = new ScriptEditor(new World.ScriptDraft(
                UUID.randomUUID(), "test", World.ScriptLanguage.JS, full.substring(0, full.length() - 2)));
        boundary.input("");
        assertEquals(ScriptText.MAX_BYTES, boundary.source().length());
        assertThrows(IllegalArgumentException.class, () -> boundary.input(""));
        assertThrows(IllegalArgumentException.class,
                () -> new ScriptEditor(new World.ScriptDraft(UUID.randomUUID(), "test", World.ScriptLanguage.JS, "a\u001bb")));
    }
}
