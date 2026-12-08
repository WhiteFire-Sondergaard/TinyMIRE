package org.tinymire;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;

import org.junit.Test;

public class PropertyCommandTest {
    @Test
    public void messageShortcutsUseSetSemanticsAndPreserveTheEntireValue() {
        assertEquals(PropertyCommand.parse("here=/_/de:  text:=  ", false),
                PropertyCommand.parseMessage("here=  text:=  ", "/_/de"));
        assertEquals(PropertyCommand.parse("me=/_/sc:^42", false),
                PropertyCommand.parseMessage("me=^42", "/_/sc"));
        assertEquals(PropertyCommand.Operation.DELETE,
                PropertyCommand.parseMessage("me=", "/_/fl").operation());
        for (String invalid : new String[] {"", "here", "=text", "  =text"}) {
            assertThrows(invalid, IllegalArgumentException.class,
                    () -> PropertyCommand.parseMessage(invalid, "/_/de"));
        }
    }

    @Test
    public void parsesLegacyAndTypedFormsWithoutTrimmingValues() {
        assertEquals(new PropertyCommand("here", "/Folder/Name", PropertyCommand.Operation.SET,
                PropertyCommand.Type.STRING, "  text:=  "),
                PropertyCommand.parse("here= Folder//Name/ :  text:=  ", false));
        assertEquals(new PropertyCommand("me", "/zero", PropertyCommand.Operation.SET,
                PropertyCommand.Type.INTEGER, "0"), PropertyCommand.parse("me=zero:^0", false));
        assertEquals(new PropertyCommand("me", "/literal", PropertyCommand.Operation.SET,
                PropertyCommand.Type.STRING, "^word"), PropertyCommand.parse("me=literal:^word", false));
        assertEquals(new PropertyCommand("me", "/empty", PropertyCommand.Operation.SET,
                PropertyCommand.Type.STRING, ""), PropertyCommand.parse("me=string:empty:", true));
        assertEquals(PropertyCommand.Type.REFERENCE, PropertyCommand.parse("me=d:x:#1", true).type());
        assertEquals(PropertyCommand.Type.DICTIONARY, PropertyCommand.parse("me=dict:x:{}", true).type());
    }

    @Test
    public void distinguishesWholeTreeValueAndObjectDeletion() {
        assertEquals(PropertyCommand.Operation.DELETE, PropertyCommand.parse("me=folder:", false).operation());
        assertEquals(PropertyCommand.Operation.DELETE, PropertyCommand.parse("me=erase:folder", true).operation());
        assertEquals(PropertyCommand.Operation.DELETE_VALUE, PropertyCommand.parse("me=clear:folder", true).operation());
        assertEquals(PropertyCommand.Operation.CLEAR, PropertyCommand.parse("me=:clear", false).operation());
        for (String invalid : new String[] {"me=erase:folder:value", "me=clear:folder:value",
                "me=erase:/", "me=string:folder", "me=lock:folder:value"}) {
            assertThrows(invalid, IllegalArgumentException.class, () -> PropertyCommand.parse(invalid, true));
        }
        assertThrows(IllegalArgumentException.class, () -> PropertyCommand.parse("me=WIZARD", false));
    }
}
