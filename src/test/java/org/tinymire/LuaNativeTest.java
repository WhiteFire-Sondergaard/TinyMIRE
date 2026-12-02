package org.tinymire;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assume.assumeTrue;
import static org.tinymire.LuaNative.ContextStatus.*;
import static org.tinymire.LuaNative.ContextType.*;

import java.nio.file.Path;
import java.sql.SQLException;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.Before;
import org.junit.Test;

public class LuaNativeTest {
    private LuaNative lua;

    @Before
    public void loadLibrary() {
        String path = System.getProperty("tinymire.lua.testLibrary");
        assumeTrue("Set tinymire.lua.testLibrary to run Lua native tests", path != null && !path.isBlank());
        lua = new LuaNative(Path.of(path));
    }

    @Test
    public void propertyCallbacksCopyValuesAndSurfaceFailures() {
        UUID target = UUID.fromString("01234567-89ab-cdef-0123-456789abcdef");
        String script = """
                local h=world:object('01234567-89ab-cdef-0123-456789abcdef')
                local first=h:property('/first')
                assert(first.type=='STRING' and first.value=='first')
                assert(h:property('/missing')==nil)
                assert(first.value=='first')
                local p=h:property('/unicode')
                assert(p.value=='caf\\195\\169')
                local ok,e=pcall(h.property,h,'/denied')
                assert(not ok and e:find('Property access denied.',1,true))
                ok,e=pcall(h.property,h,'/sql')
                assert(not ok and e:find('Unable to read property.',1,true))
                ok,e=pcall(h.property,h,'/invalid')
                assert(not ok and e:find('Unable to read property.',1,true))
                print(first.value, p.value)
                """;
        LuaNative.Result result = lua.execute(script, (id, path) -> {
            assertEquals(target, id);
            return switch (path) {
                case "/first" -> Optional.of(new ExperimentalWorld.ScriptProperty(PropertyCommand.Type.STRING, "first"));
                case "/unicode" -> Optional.of(new ExperimentalWorld.ScriptProperty(PropertyCommand.Type.STRING, "caf\u00e9"));
                case "/missing" -> Optional.empty();
                case "/denied" -> throw new ScriptPermissionException("denied");
                case "/sql" -> throw new SQLException("synthetic database failure");
                default -> throw new IllegalArgumentException("invalid path");
            };
        }, lua.new Cancellation());
        assertEquals(result.message(), LuaNative.OK, result.status());
        assertEquals("first\tcaf\u00e9\n", result.output());
    }

    @Test
    public void contextProvidesReadOnlyValuesHandlesAndAvailability() {
        String id = "01234567-89ab-cdef-0123-456789abcdef";
        List<LuaNative.ContextField> fields = List.of(
                new LuaNative.ContextField("origin.kind", "command", STRING, AVAILABLE),
                new LuaNative.ContextField("initiator.id", id, STRING, AVAILABLE),
                new LuaNative.ContextField("initiator.object", id, HANDLE, AVAILABLE),
                new LuaNative.ContextField("command.line", "  run caf\u00e9", STRING, AVAILABLE),
                new LuaNative.ContextField("command.empty", "", STRING, AVAILABLE),
                new LuaNative.ContextField("command.truncated", "0", BOOLEAN, AVAILABLE),
                new LuaNative.ContextField("command.arguments", null, STRING, UNAVAILABLE),
                new LuaNative.ContextField("invocation.caller.id", null, STRING, NOT_APPLICABLE),
                new LuaNative.ContextField("invocation.caller.object", null, HANDLE, NOT_APPLICABLE),
                new LuaNative.ContextField("event", null, STRING, WITHHELD));
        LuaNative.Result result = lua.execute("""
                assert(context.origin.kind == 'command')
                assert(context.initiator.id == '01234567-89ab-cdef-0123-456789abcdef')
                assert(context.initiator.object:property('/ok').value == 'read')
                assert(context.command.line == '  run caf\\195\\169')
                assert(context.command.empty == '' and context:status('command.empty') == 'available')
                assert(context.command.truncated == false)
                assert(context.command.arguments == nil)
                assert(context:status('command.arguments') == 'unavailable')
                assert(context.invocation == nil)
                assert(context:status('invocation.caller.id') == 'notApplicable')
                assert(context.event == nil and context:status('event') == 'withheld')
                assert(context:status('initiator') == 'available')
                assert(not pcall(function() return context:status('command.typo') end))
                assert(not pcall(function() return context.command.typo end))
                assert(not pcall(function() context.initiator.id = 'forged' end))
                assert(not pcall(function() rawset(context.command, 'line', 'forged') end))
                print('ok')
                """, (target, path) -> {
            assertEquals(UUID.fromString(id), target);
            assertEquals("/ok", path);
            return Optional.of(new ExperimentalWorld.ScriptProperty(PropertyCommand.Type.STRING, "read"));
        }, lua.new Cancellation(), fields);
        assertEquals(result.message(), LuaNative.OK, result.status());
        assertEquals("ok\n", result.output());
    }

    @Test(timeout = 10000)
    public void cancellationWaitsForBlockedCallbackAndStopsLuaAfterItReturns() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        LuaNative.Cancellation cancellation = lua.new Cancellation();
        try (var workers = Executors.newSingleThreadExecutor()) {
            try {
                var result = workers.submit(() -> lua.execute("""
                        world:object('01234567-89ab-cdef-0123-456789abcdef'):property('/blocked')
                        print('unexpected')
                        """, (id, path) -> {
                    entered.countDown();
                    try {
                        release.await();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new SQLException("interrupted", e);
                    }
                    return Optional.empty();
                }, cancellation));
                assertTrue(entered.await(3, TimeUnit.SECONDS));
                cancellation.cancel();
                assertTrue(!result.isDone());
                release.countDown();
                assertEquals(LuaNative.CANCELLED, result.get(3, TimeUnit.SECONDS).status());
            } finally {
                release.countDown();
            }
        }
    }

    @Test
    public void cancellationBeforeRegistrationDoesNotRunTheScript() {
        LuaNative.Cancellation cancellation = lua.new Cancellation();
        cancellation.cancel();
        LuaNative.Result result = lua.execute("print('unexpected')", (id, path) -> Optional.empty(), cancellation);
        assertEquals(LuaNative.CANCELLED, result.status());
        assertEquals("", result.output());
    }

    @Test(timeout = 10000)
    public void cancellationCanRaceStateCleanup() throws Exception {
        try (var workers = Executors.newSingleThreadExecutor()) {
            for (int i = 0; i < 100; i++) {
                LuaNative.Cancellation cancellation = lua.new Cancellation();
                var result = workers.submit(() -> lua.execute("print('done')",
                        (id, path) -> Optional.empty(), cancellation));
                cancellation.cancel();
                int status = result.get(2, TimeUnit.SECONDS).status();
                assertTrue(status == LuaNative.OK || status == LuaNative.CANCELLED);
                cancellation.cancel();
            }
        }
    }
}
