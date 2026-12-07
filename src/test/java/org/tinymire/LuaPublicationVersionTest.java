package org.tinymire;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.Test;

public class LuaPublicationVersionTest {
    @Test
    public void detectsLibraryHeadersAndIndividualDeclarations() throws Exception {
        assertEquals("1.0.0", LuaPublicationVersion.find(Files.readString(Path.of("lua/lib-cmdparse.lua"))));
        assertEquals("1.1.0", LuaPublicationVersion.find(Files.readString(Path.of("lua/lib-proplist.lua"))));
        assertEquals("1.0.1", LuaPublicationVersion.find(Files.readString(Path.of("lua/lib-lineedit.lua"))));
        assertEquals("beta 2", LuaPublicationVersion.find("--@version beta 2\n"));
        assertEquals("beta 2", LuaPublicationVersion.find("local _VERSION = 'beta 2'; -- note\n"));
        assertEquals("", LuaPublicationVersion.find("print('hello')\n"));
    }

    @Test
    public void respectsLineLimitAndIgnoresLongStringsAndComments() {
        assertEquals("thirty", LuaPublicationVersion.find("\n".repeat(29) + "--@version thirty\n"
                + "_VERSION = 'ignored'\n"));
        assertEquals("", LuaPublicationVersion.find("\n".repeat(30) + "--@version ignored\n"));
        assertEquals("real", LuaPublicationVersion.find("""
                --[=[
                --@version fake
                _VERSION = "fake"
                ]=]
                local text = [=[
                --@version fake
                _VERSION = "fake"
                ]=]
                local text2 = "continued\\z
                _VERSION = 'fake'
                "
                ---@version real
                """));
    }

    @Test
    public void rejectsConflictsAndUnusableDeclarations() {
        assertTrue(assertThrows(IllegalArgumentException.class, () -> LuaPublicationVersion.find(
                "---@version one\n_VERSION = \"two\",\n")).getMessage().contains("do not match"));
        assertTrue(assertThrows(IllegalArgumentException.class, () -> LuaPublicationVersion.find(
                "--@version one\n--@version two\n")).getMessage().contains("do not match"));
        assertThrows(IllegalArgumentException.class, () -> LuaPublicationVersion.find("--@version\n"));
        assertThrows(IllegalArgumentException.class, () -> LuaPublicationVersion.find("_VERSION = \"\"\n"));
        assertThrows(IllegalArgumentException.class, () -> LuaPublicationVersion.find("_VERSION = \"a\\nb\"\n"));
        assertThrows(IllegalArgumentException.class, () -> LuaPublicationVersion.find("_VERSION = \"a\" .. \"b\"\n"));
    }
}
