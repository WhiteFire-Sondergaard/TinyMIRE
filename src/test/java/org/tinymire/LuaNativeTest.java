package org.tinymire;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;
import static org.junit.Assume.assumeTrue;
import static org.tinymire.LuaNative.ContextStatus.*;
import static org.tinymire.LuaNative.ContextType.*;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.List;
import java.util.ArrayList;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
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
    public void compilationChecksSyntaxWithoutExecutingCode() {
        LuaNative.Result valid = lua.compile("error('must not execute')\nwhile true do end", lua.new Cancellation());
        assertEquals(valid.message(), LuaNative.OK, valid.status());
        assertEquals("", valid.output());
        LuaNative.Result invalid = lua.compile("local value = 1\nif then\n", lua.new Cancellation());
        assertEquals(LuaNative.ERROR, invalid.status());
        assertTrue(invalid.message(), invalid.message().contains("script:2:"));
        assertTrue(invalid.message(), !invalid.message().contains("stack traceback"));
        LuaNative.Cancellation cancellation = lua.new Cancellation();
        cancellation.cancel();
        assertEquals(LuaNative.CANCELLED, lua.compile("return 1", cancellation).status());
    }

    @Test
    public void interactiveReadsDeliverPromptsAndReturnUnmodifiedLines() {
        List<String> prompts = new ArrayList<>();
        LuaNative.Result result = lua.execute("""
                print("first")
                local a = read()
                print("second")
                local b = read()
                assert(a == "  @q " and b == "")
                print("done")
                """, (id, path) -> Optional.empty(), lua.new Cancellation(), List.of(), null, output -> {
                    prompts.add(output);
                    return prompts.size() == 1 ? "  @q " : "";
                });
        assertEquals(result.message(), LuaNative.OK, result.status());
        assertEquals(List.of("first\n", "second\n"), prompts);
        assertEquals("done\n", result.output());
    }

    @Test
    public void interactiveCancellationIsTerminalEvenThroughPcall() {
        LuaNative.Result result = lua.execute("""
                print("prompt")
                while true do pcall(read) end
                """, (id, path) -> Optional.empty(), lua.new Cancellation(), List.of(), null, output -> null);
        assertEquals(LuaNative.CANCELLED, result.status());
        assertEquals("", result.output());
        LuaNative.Result unavailable = lua.execute("read()", (id, path) -> Optional.empty(), lua.new Cancellation());
        assertEquals(LuaNative.ERROR, unavailable.status());
        assertTrue(unavailable.message().contains("Interactive input is unavailable"));
    }

    @Test
    public void interactiveOutputStillCountsTowardsTotalLimit() {
        LuaNative.Result result = lua.execute("""
                print(string.rep('x', 10000))
                read()
                print(string.rep('x', 10000))
                """, (id, path) -> Optional.empty(), lua.new Cancellation(), List.of(), null, output -> "ok");
        assertEquals(LuaNative.OUTPUT_LIMIT, result.status());
    }

    @Test
    public void cmdparseWorksWithTheRestrictedStandardLibraries() throws Exception {
        String library = Files.readString(Path.of("lua", "lib-cmdparse.lua"));
        UUID libraryId = UUID.fromString("01234567-89ab-cdef-0123-456789abcdef");
        LuaNative.Result result = lua.execute("""
                local cmdparse = require('01234567-89ab-cdef-0123-456789abcdef')
                local schema = {options = {
                    verbose = {type = 'flag'}, count = {type = 'integer'},
                    color = {type = 'string'}, command = {type = 'flag'}
                }}
                local parsed, err = cmdparse.parse('#verbose #count=12 "hello world"', schema)
                assert(parsed, err)
                assert(parsed.options.verbose and parsed.options.count == 12)
                assert(parsed.args[1] == 'hello world')
                assert(cmdparse.is_reference('#01234567-89AB-CDEF-0123-456789ABCDEF'))
                local value, failure = cmdparse.parse('#co', schema)
                assert(value == nil and failure:find("Ambiguous option", 1, true))
                value, failure = cmdparse.parse('#count=abc', schema)
                assert(value == nil and failure:find("expects an integer", 1, true))
                local long = string.rep('a', 4096)
                parsed, err = cmdparse.parse(long)
                assert(parsed and parsed.args[1] == long, err)
                """, (id, path) -> Optional.empty(), lua.new Cancellation(), List.of(),
                id -> id.equals(libraryId) ? Optional.of(library) : Optional.empty());
        assertEquals(result.message(), LuaNative.OK, result.status());
    }

    @Test
    public void proplistReadsLegacyListsAndWritesArrays() throws Exception {
        String library = Files.readString(Path.of("lua", "lib-proplist.lua"));
        UUID libraryId = UUID.fromString("01234567-89ab-cdef-0123-456789abcdef");
        LuaNative.Result result = lua.execute("""
                local proplist = require('01234567-89ab-cdef-0123-456789abcdef')
                local function object()
                  local obj = {data = {}, denied = {}}
                  function obj:prop_can_read(path) return true end
                  function obj:prop_can_write(path) return not self.denied[path] end
                  function obj:prop_type(path)
                    local entry = self.data[path]
                    return entry and entry.type or nil
                  end
                  function obj:prop_exists(path) return self.data[path] ~= nil end
                  function obj:prop_read(path) return self.data[path].value end
                  function obj:prop_write(path, value)
                    local kind = type(value) == 'table' and 'ARRAY'
                      or type(value) == 'number' and 'INTEGER' or 'STRING'
                    self.data[path] = {type = kind, value = value}
                  end
                  function obj:prop_delete(path) self.data[path] = nil end
                  return obj
                end
                local function same(lines, expected)
                  assert(#lines == #expected)
                  for i = 1, #expected do assert(lines[i] == expected[i]) end
                end
                for _, prefix in ipairs({'list', 'list/', 'list#/'}) do
                  local obj = object()
                  obj:prop_write(prefix .. '1', 'first')
                  obj:prop_write(prefix .. '2', 'second')
                  local lines, info = proplist.read(obj, '/list/')
                  same(lines, {'first', 'second'})
                  assert(info.legacy and info.elem_prefix == prefix)
                end
                for _, fixture in ipairs({
                  {count = 'list/#', prefix = 'list/'},
                  {count = 'list#', prefix = 'list#/'},
                  {count = 'list#', prefix = 'list'}
                }) do
                  local obj = object()
                  obj:prop_write(fixture.count, 3)
                  obj:prop_write(fixture.prefix .. '1', 'first')
                  obj:prop_write(fixture.prefix .. '3', 'third')
                  local lines, info = proplist.read(obj, 'list')
                  same(lines, {'first', '', 'third'})
                  assert(info.count_path == fixture.count and info.elem_prefix == fixture.prefix)
                  local tooMany, err = proplist.read(obj, 'list', {max_lines = 2})
                  assert(tooMany == nil and err:find('maximum line limit', 1, true))
                end
                for _, fixture in ipairs({
                  {count = 'list/#', prefix = 'list/'},
                  {count = 'list#', prefix = 'list#/'},
                  {count = 'list#', prefix = 'list'}
                }) do
                  local sparse = object()
                  sparse:prop_write(fixture.count, '3')
                  sparse:prop_write(fixture.prefix .. '3', 'third')
                  local sparseLines, sparseInfo = proplist.read(sparse, 'list')
                  same(sparseLines, {'', '', 'third'})
                  assert(sparseInfo.elem_prefix == fixture.prefix)
                  assert(proplist.write(sparse, 'list', sparseLines))
                  assert(not sparse:prop_exists(fixture.prefix .. '3'))
                  assert(not sparse:prop_exists(fixture.count))
                end
                local empty = object()
                empty:prop_write('list/#', 2)
                local emptyLines = proplist.read(empty, 'list')
                same(emptyLines, {'', ''})
                local obj = object()
                obj:prop_write('list/1', 'old')
                obj:prop_write('list/2', 'lines')
                assert(proplist.write(obj, 'list', {'new', 'lines'}))
                assert(obj:prop_type('list') == 'ARRAY')
                assert(not obj:prop_exists('list/1') and not obj:prop_exists('list/2'))
                local lines, info = proplist.read(obj, 'list')
                same(lines, {'new', 'lines'})
                assert(info.format == 'array' and not info.legacy)
                assert(proplist.write_legacy(obj, 'list', {'one', 'two'}))
                assert(not obj:prop_exists('list') and obj:prop_read('list#') == 2)
                assert(obj:prop_read('list#/1') == 'one' and obj:prop_read('list#/2') == 'two')
                lines, info = proplist.read(obj, 'list')
                same(lines, {'one', 'two'})
                assert(info.legacy and info.count_path == 'list#')
                assert(proplist.write(obj, 'list', {'array'}, {migrate = false}))
                assert(obj:prop_exists('list#') and obj:prop_exists('list#/1'))
                lines, info = proplist.read(obj, 'list')
                same(lines, {'array'})
                assert(info.format == 'array')
                assert(proplist.write(obj, 'list', {'updated'}))
                assert(obj:prop_exists('list#') and obj:prop_exists('list#/1'))
                assert(proplist.delete(obj, 'list'))
                assert(not obj:prop_exists('list') and obj:prop_exists('list#'))
                assert(obj:prop_exists('list#/1'))

                local mixed = object()
                mixed:prop_write('list#', 3)
                mixed:prop_write('list#/1', 'chosen')
                mixed:prop_write('list#/3', 'third')
                mixed:prop_write('list/1', 'other')
                mixed:prop_write('list/#', 1)
                mixed:prop_write('list1', 'unrelated')
                assert(proplist.write(mixed, 'list', {'new'}))
                assert(not mixed:prop_exists('list#/3') and not mixed:prop_exists('list#'))
                assert(mixed:prop_read('list/1') == 'other' and mixed:prop_read('list1') == 'unrelated')
                assert(mixed:prop_read('list/#') == 1)

                local denied = object()
                denied:prop_write('list#', 3)
                denied:prop_write('list#/3', 'third')
                denied.denied['list#/3'] = true
                local ok, err = proplist.write(denied, 'list', {'new'})
                assert(not ok and err:find('Permission denied', 1, true))
                assert(not denied:prop_exists('list') and denied:prop_read('list#') == 3)
                denied.denied['list#/3'] = nil
                ok, err = proplist.delete(denied, 'list', 2)
                assert(not ok and err:find('maximum line limit', 1, true))
                assert(denied:prop_exists('list#/3') and denied:prop_exists('list#'))
                assert(proplist.delete(denied, 'list'))
                assert(not denied:prop_exists('list#/3') and not denied:prop_exists('list#'))

                local legacy = object()
                legacy:prop_write('list#', 4)
                legacy:prop_write('list#/2', 'old')
                legacy:prop_write('list#/4', 'stale')
                assert(proplist.write_legacy(legacy, 'list', {'new'}))
                assert(legacy:prop_read('list#') == 1 and legacy:prop_read('list#/1') == 'new')
                assert(not legacy:prop_exists('list#/2') and not legacy:prop_exists('list#/4'))

                local older = object()
                older:prop_write('list/#', 3)
                older:prop_write('list/1', 'old')
                older:prop_write('list/3', 'old third')
                older:prop_write('list1', 'unrelated')
                assert(proplist.write_legacy(older, 'list', {'new'}))
                assert(older:prop_read('list#') == 1 and older:prop_read('list#/1') == 'new')
                assert(not older:prop_exists('list/#') and not older:prop_exists('list/3'))
                assert(older:prop_read('list1') == 'unrelated')

                local uncounted = object()
                uncounted:prop_write('list/1', 'one')
                uncounted:prop_write('list/2', 'two')
                ok, err = proplist.write(uncounted, 'list', {'new'}, {max_scan = 1})
                assert(not ok and err:find('maximum line limit', 1, true))
                assert(not uncounted:prop_exists('list') and uncounted:prop_exists('list/2'))
                local invalid, invalidErr = proplist.read(uncounted, 'list', {max_lines = math.huge})
                assert(not invalid and invalidErr:find('non%-negative integer'))
                """, (id, path) -> Optional.empty(), lua.new Cancellation(), List.of(),
                id -> id.equals(libraryId) ? Optional.of(library) : Optional.empty());
        assertEquals(result.message(), LuaNative.OK, result.status());
    }

    @Test
    public void requireCachesPerExecutionAndRejectsCyclesAndInvalidModules() {
        UUID value = UUID.fromString("01234567-89ab-cdef-0123-456789abcdef");
        UUID empty = UUID.fromString("11234567-89ab-cdef-0123-456789abcdef");
        UUID cycle = UUID.fromString("21234567-89ab-cdef-0123-456789abcdef");
        UUID broken = UUID.fromString("31234567-89ab-cdef-0123-456789abcdef");
        UUID binary = UUID.fromString("41234567-89ab-cdef-0123-456789abcdef");
        Map<UUID, String> modules = Map.of(
                value, "return {count=0}",
                empty, "return nil",
                cycle, "return require('21234567-89ab-cdef-0123-456789abcdef')",
                broken, "error('library failure')",
                binary, "\u001bLua");
        AtomicInteger reads = new AtomicInteger();
        LuaNative.ModuleReader reader = id -> {
            reads.incrementAndGet();
            return Optional.ofNullable(modules.get(id));
        };
        String script = """
                local a=require('01234567-89AB-CDEF-0123-456789ABCDEF')
                a.count=a.count+1
                assert(require('01234567-89ab-cdef-0123-456789abcdef')==a and a.count==1)
                assert(require('11234567-89ab-cdef-0123-456789abcdef')==true)
                local ok,e=pcall(require, 'invalid')
                assert(not ok and e:find('canonical UUID', 1, true))
                ok,e=pcall(require, '51234567-89ab-cdef-0123-456789abcdef')
                assert(not ok and e:find('unavailable', 1, true))
                for i=1,2 do
                  ok,e=pcall(require, '21234567-89ab-cdef-0123-456789abcdef')
                  assert(not ok and e:find('Cyclic', 1, true))
                  ok,e=pcall(require, '31234567-89ab-cdef-0123-456789abcdef')
                  assert(not ok and e:find('library failure', 1, true))
                end
                ok,e=pcall(require, '41234567-89ab-cdef-0123-456789abcdef')
                assert(not ok)
                """;
        for (int i = 0; i < 2; i++) {
            LuaNative.Result result = lua.execute(script, (id, path) -> Optional.empty(),
                    lua.new Cancellation(), List.of(), reader);
            assertEquals(result.message(), LuaNative.OK, result.status());
        }
        assertEquals(16, reads.get());
    }

    @Test
    public void uncaughtErrorsIncludeLibraryAndCallerFramesWithoutChangingCaughtErrors() {
        UUID library = UUID.fromString("01234567-89ab-cdef-0123-456789abcdef");
        LuaNative.ModuleReader reader = id -> Optional.of("""
                local function inner()
                  error('library failure')
                end
                inner()
                """);
        LuaNative.Result result = lua.execute("""
                local function outer()
                  require('01234567-89ab-cdef-0123-456789abcdef')
                end
                outer()
                """, (id, path) -> Optional.empty(), lua.new Cancellation(), List.of(), reader);
        assertEquals(LuaNative.ERROR, result.status());
        assertTrue(result.message(), result.message().contains("library failure"));
        assertTrue(result.message(), result.message().contains("stack traceback:"));
        assertTrue(result.message(), result.message().contains("library:" + library + ":2"));
        assertTrue(result.message(), result.message().contains("script:2"));
        assertTrue(result.message(), result.message().contains("script:4"));

        AtomicInteger loads = new AtomicInteger();
        result = lua.execute("""
                marker = {}
                for i = 1, 2 do
                  local ok, err = pcall(require, '01234567-89ab-cdef-0123-456789abcdef')
                  assert(not ok and err == marker)
                end
                """, (id, path) -> Optional.empty(), lua.new Cancellation(), List.of(),
                id -> {
                    loads.incrementAndGet();
                    return Optional.of("error(marker)");
                });
        assertEquals(result.message(), LuaNative.OK, result.status());
        assertEquals(2, loads.get());
    }

    @Test
    public void errorReportsRetainLongMessagesAndMarkTruncation() {
        LuaNative.Result result = lua.execute("error(string.rep('x', 5000))",
                (id, path) -> Optional.empty(), lua.new Cancellation());
        assertEquals(LuaNative.ERROR, result.status());
        assertTrue(result.message(), result.message().contains("x".repeat(5000)));
        assertTrue(result.message(), result.message().contains("stack traceback:"));

        result = lua.execute("error(string.rep('x', 70000))",
                (id, path) -> Optional.empty(), lua.new Cancellation());
        assertEquals(LuaNative.ERROR, result.status());
        assertTrue(result.message().contains("[error message truncated]"));
        assertTrue(result.message().contains("stack traceback:"));

        result = lua.execute("local = 1", (id, path) -> Optional.empty(), lua.new Cancellation());
        assertEquals(LuaNative.ERROR, result.status());
        assertTrue(result.message(), result.message().contains("stack traceback: unavailable"));
        result = lua.execute("error(false)", (id, path) -> Optional.empty(), lua.new Cancellation());
        assertEquals(LuaNative.ERROR, result.status());
        assertTrue(result.message(), result.message().startsWith("false\nstack traceback:"));
    }

    @Test
    public void tracebackRetainsDeepFramesAndMarksItsLimit() {
        String script = """
                local function descend(n)
                  if n == 0 then error('bottom') end
                  local value = descend(n - 1)
                  return value + 1
                end
                descend(%d)
                """;
        LuaNative.Result result = lua.execute(script.formatted(80),
                (id, path) -> Optional.empty(), lua.new Cancellation());
        assertEquals(LuaNative.ERROR, result.status());
        assertEquals(result.message(), 80, result.message().split("script:3:", -1).length - 1);
        result = lua.execute(script.formatted(6000),
                (id, path) -> Optional.empty(), lua.new Cancellation());
        assertEquals(LuaNative.ERROR, result.status());
        assertTrue(result.message().contains("[stack traceback truncated]"));
    }

    @Test(timeout = 5000)
    public void budgetExhaustionInsideRequiredLibraryRemainsTerminal() {
        LuaNative.Result result = lua.execute("""
                while true do
                  pcall(require, '01234567-89ab-cdef-0123-456789abcdef')
                end
                """, (id, path) -> Optional.empty(), lua.new Cancellation(), List.of(),
                id -> Optional.of("while true do end"));
        assertEquals(LuaNative.BUDGET, result.status());
        assertTrue(result.message(), result.message().contains("Lua work budget exhausted"));
    }

    @Test
    public void requireKeepsLoadedValueUntilTheNextExecution() {
        AtomicReference<String> source = new AtomicReference<>("return {version=1}");
        LuaNative.ModuleReader reader = id -> Optional.of(source.get());
        LuaNative.PropertyReader changeVersion = (id, path) -> {
            source.set("return {version=2}");
            return Optional.empty();
        };
        String script = """
                local a=require('01234567-89ab-cdef-0123-456789abcdef')
                world:object('01234567-89ab-cdef-0123-456789abcdef'):prop_read('/switch')
                assert(a==require('01234567-89ab-cdef-0123-456789abcdef'))
                print(a.version)
                """;
        LuaNative.Result first = lua.execute(script, changeVersion, lua.new Cancellation(), List.of(), reader);
        LuaNative.Result second = lua.execute(script, changeVersion, lua.new Cancellation(), List.of(), reader);
        assertEquals(first.message(), LuaNative.OK, first.status());
        assertEquals(second.message(), LuaNative.OK, second.status());
        assertEquals("1\n", first.output());
        assertEquals("2\n", second.output());
    }

    @Test(timeout = 10000)
    public void cancellationWaitsForBlockedModuleReader() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        LuaNative.Cancellation cancellation = lua.new Cancellation();
        try (var workers = Executors.newSingleThreadExecutor()) {
            try {
                var result = workers.submit(() -> lua.execute(
                        "require('01234567-89ab-cdef-0123-456789abcdef')",
                        (id, path) -> Optional.empty(), cancellation, List.of(), id -> {
                            entered.countDown();
                            try {
                                release.await();
                            } catch (InterruptedException e) {
                                Thread.currentThread().interrupt();
                                throw new SQLException("interrupted", e);
                            }
                            return Optional.of("return 1");
                        }));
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
    public void propertyCallbacksCopyValuesAndSurfaceFailures() {
        UUID target = UUID.fromString("01234567-89ab-cdef-0123-456789abcdef");
        AtomicInteger failures = new AtomicInteger();
        String script = """
                local h=world:object('01234567-89ab-cdef-0123-456789abcdef')
                local first=h:prop_read('/first')
                assert(first=='first')
                assert(h:prop_read('/missing')==nil)
                assert(first=='first')
                local p=h:prop_read('/unicode')
                assert(p=='caf\\195\\169')
                local ok,e=pcall(h.prop_read,h,'/denied')
                assert(not ok and e:find('Property access denied.',1,true))
                ok,e=pcall(h.prop_read,h,'/sql')
                assert(not ok and e:find('Unable to read property.',1,true))
                ok,e=pcall(h.prop_read,h,'/invalid')
                assert(not ok and e:find('Unable to read property.',1,true))
                print(first, p)
                """;
        LuaNative.Result result = lua.execute(script, (id, path) -> {
            assertEquals(target, id);
            return switch (path) {
                case "/first" -> Optional.of(new DatabaseWorld.ScriptProperty(PropertyCommand.Type.STRING, "first"));
                case "/unicode" -> Optional.of(new DatabaseWorld.ScriptProperty(PropertyCommand.Type.STRING, "caf\u00e9"));
                case "/missing" -> Optional.empty();
                case "/denied" -> throw new ScriptPermissionException("denied");
                case "/sql" -> throw new SQLException("synthetic database failure");
                default -> throw new IllegalArgumentException("invalid path");
            };
        }, lua.new Cancellation(), List.of(), null, null, null, failures::incrementAndGet);
        assertEquals(result.message(), LuaNative.OK, result.status());
        assertEquals("first\tcaf\u00e9\n", result.output());
        assertEquals(1, failures.get());
    }

    @Test
    public void objectCallbacksDecodeResultsAndSurfaceFailures() {
        UUID target = UUID.fromString("01234567-89ab-cdef-0123-456789abcdef");
        AtomicInteger failures = new AtomicInteger();
        LuaNative.PropertyReader reader = new LuaNative.PropertyReader() {
            public Optional<DatabaseWorld.ScriptProperty> read(UUID id, String path) {
                return Optional.empty();
            }

            public Optional<DatabaseWorld.ScriptProperty> objectInformation(UUID id,
                    ObjectInformation.Operation operation) throws SQLException {
                assertEquals(target, id);
                return switch (operation) {
                    case NAME -> Optional.of(new DatabaseWorld.ScriptProperty(PropertyCommand.Type.STRING, "Example"));
                    case DBREF -> Optional.of(new DatabaseWorld.ScriptProperty(PropertyCommand.Type.INTEGER, "42"));
                    case OWNER -> Optional.empty();
                    case CONTENTS -> Optional.of(new DatabaseWorld.ScriptProperty(PropertyCommand.Type.ARRAY,
                            "[\"#" + target + "\"]"));
                    case DESTINATIONS -> Optional.of(new DatabaseWorld.ScriptProperty(PropertyCommand.Type.ARRAY,
                            "[\"HOME\",\"#" + target + "\"]"));
                    case FLAGS -> throw new ScriptPermissionException("denied");
                    case EXITS -> throw new ObjectInformation.Limit();
                    case LOCATION -> throw new SQLException("synthetic object information failure");
                    default -> throw new IllegalArgumentException("Unexpected operation.");
                };
            }
        };
        LuaNative.Result result = lua.execute("""
                local h=world:object('01234567-89ab-cdef-0123-456789abcdef')
                assert(h:name() == 'Example' and h:dbref() == 42 and h:owner() == nil)
                assert(h:contents()[1].id == h.id)
                local links=h:destinations()
                assert(links[1] == 'HOME' and links[2].id == h.id)
                local ok,e=pcall(h.flags,h)
                assert(not ok and e:find('Object access denied.',1,true))
                ok,e=pcall(h.exits,h)
                assert(not ok and e:find('Object information limit exceeded.',1,true))
                ok,e=pcall(h.location,h)
                assert(not ok and e:find('Unable to read object information.',1,true))
                """, reader, lua.new Cancellation(), List.of(), null, null, null, failures::incrementAndGet);
        assertEquals(result.message(), LuaNative.OK, result.status());
        assertEquals(1, failures.get());
    }

    @Test
    public void environmentCallbackReturnsValueAndSourceAndSurfacesFailures() {
        UUID source = UUID.fromString("01234567-89ab-cdef-0123-456789abcdef");
        AtomicInteger failures = new AtomicInteger();
        LuaNative.PropertyReader reader = new LuaNative.PropertyReader() {
            @Override
            public Optional<DatabaseWorld.ScriptProperty> read(UUID target, String path) {
                return Optional.empty();
            }

            @Override
            public Optional<DatabaseWorld.EnvironmentProperty> readEnvironment(UUID target, String path)
                    throws SQLException {
                return switch (path) {
                    case "/found" -> Optional.of(new DatabaseWorld.EnvironmentProperty(source,
                            new DatabaseWorld.ScriptProperty(PropertyCommand.Type.BOOLEAN, "false")));
                    case "/missing" -> Optional.empty();
                    case "/denied" -> throw new ScriptPermissionException("denied");
                    default -> throw new SQLException("synthetic environment failure");
                };
            }
        };
        LuaNative.Result result = lua.execute("""
                local h=world:object('01234567-89ab-cdef-0123-456789abcdef')
                local value, source=h:prop_env('/found')
                assert(value==false and source.id==h.id)
                local missing, where=h:prop_env('/missing')
                assert(missing==nil and where==nil)
                local ok, err=pcall(h.prop_env,h,'/denied')
                assert(not ok and err:find('Property access denied.',1,true))
                ok, err=pcall(h.prop_env,h,'/error')
                assert(not ok and err:find('Unable to read environment property.',1,true))
                """, reader, lua.new Cancellation(), List.of(), null, null, null, failures::incrementAndGet);
        assertEquals(result.message(), LuaNative.OK, result.status());
        assertEquals(1, failures.get());
    }

    @Test
    public void caughtLibraryAndMatcherSqlFailuresAreReported() {
        AtomicInteger failures = new AtomicInteger();
        LuaNative.Result result = lua.execute("""
                local ok = pcall(require, '01234567-89ab-cdef-0123-456789abcdef')
                assert(not ok)
                pcall(world.match, world, 'me')
                """, (id, path) -> Optional.empty(), lua.new Cancellation(), List.of(),
                id -> { throw new SQLException("synthetic library failure"); }, null,
                (library, name, origin, types) -> { throw new SQLException("synthetic match failure"); },
                failures::incrementAndGet);
        assertEquals(result.message(), LuaNative.OK, result.status());
        assertEquals(2, failures.get());
    }

    @Test
    public void filteredMatchingValidatesTypesAndPassesOriginAndResults() {
        UUID id = UUID.fromString("01234567-89ab-cdef-0123-456789abcdef");
        AtomicInteger calls = new AtomicInteger();
        LuaNative.Result result = lua.execute("""
                local id='01234567-89ab-cdef-0123-456789abcdef'
                local matched,reason=world:match('plain',id)
                assert(type(matched)=='userdata' and matched.id==id and reason==nil)
                assert(matched:prop_read('/missing','fallback')=='fallback')
                assert(world:match_filtered('script',{'SCRIPT'}).id==id)
                assert(world:match_filtered('multiple',{'THING','SCRIPT','THING'},id).id==id)
                assert(world:match_filtered('all',{'ROOM','PERSONA','EXIT','THING','SCRIPT','GROUP'}).id==id)
                local missing
                missing,reason=world:match('plain-missing')
                assert(missing==nil and reason=='notFound')
                missing,reason=world:match('plain-ambiguous')
                assert(missing==nil and reason=='ambiguous')
                missing,reason=world:match_filtered('missing',{'SCRIPT'})
                assert(missing==nil and reason=='notFound')
                missing,reason=world:match_filtered('ambiguous',{'SCRIPT'})
                assert(missing==nil and reason=='ambiguous')
                assert(require('$library'))
                for _,types in ipairs({
                    {}, {'USER'}, {'PROGRAM'}, {'SCRIPT\\0'}, {true}, {1},
                    {[1]='SCRIPT',[3]='THING'}, {kind='SCRIPT'}, {'SCRIPT',extra='THING'}
                }) do
                    assert(not pcall(world.match_filtered,world,'invalid',types))
                end
                assert(not pcall(world.match_filtered,world,'invalid'))
                assert(not pcall(world.match_filtered,world,'invalid','SCRIPT'))
                assert(not pcall(world.match_filtered,world,'invalid',{'SCRIPT'},'bad origin'))
                """, (target, path) -> Optional.empty(), lua.new Cancellation(), List.of(),
                target -> Optional.of("return {}"), null, (library, name, origin, types) -> {
                    calls.incrementAndGet();
                    switch (name) {
                        case "plain" -> {
                            assertEquals(id, origin);
                            assertEquals(Set.of(World.ObjectType.values()), types);
                        }
                        case "script", "missing", "ambiguous" -> {
                            assertEquals(null, origin);
                            assertEquals(Set.of(World.ObjectType.SCRIPT), types);
                        }
                        case "multiple" -> {
                            assertEquals(id, origin);
                            assertEquals(Set.of(World.ObjectType.THING, World.ObjectType.SCRIPT), types);
                        }
                        case "all", "library", "plain-missing", "plain-ambiguous" ->
                                assertEquals(Set.of(World.ObjectType.values()), types);
                        default -> fail("Unexpected matcher call: " + name);
                    }
                    assertEquals(name.equals("library"), library);
                    return switch (name) {
                        case "missing", "plain-missing" ->
                                new ObjectExamination.Target(null, "I don't see that here.");
                        case "ambiguous", "plain-ambiguous" ->
                                new ObjectExamination.Target(null, "I don't know which one you mean.");
                        default -> new ObjectExamination.Target(id, null);
                    };
                });
        assertEquals(result.message(), LuaNative.OK, result.status());
        assertEquals(9, calls.get());
    }

    @Test
    public void propertyCollectionsDecodeReferencesNullsAndRejectUnrepresentableNumbers() {
        String script = """
                local h=world:object('01234567-89ab-cdef-0123-456789abcdef')
                local value=h:prop_read('/json')
                assert(value.emoji==string.char(240,159,152,128))
                assert(value.ref.id=='01234567-89ab-cdef-0123-456789abcdef')
                assert(value.nil_value==world.null and value.integer==-9223372036854775807-1)
                assert(type(value.array)=='table' and type(value.object)=='table')
                assert(not pcall(h.prop_read,h,'/overflow'))
                assert(not pcall(h.prop_read,h,'/invalid_json'))
                assert(h:prop_read('/missing', false)==false)
                """;
        LuaNative.Result result = lua.execute(script, (id, path) -> switch (path) {
            case "/json" -> Optional.of(new DatabaseWorld.ScriptProperty(PropertyCommand.Type.DICTIONARY,
                    "{\"emoji\":\"\\ud83d\\ude00\",\"ref\":\"#01234567-89AB-CDEF-0123-456789ABCDEF\","
                    + "\"nil_value\":null,\"integer\":-9223372036854775808,\"array\":[],\"object\":{}}"));
            case "/overflow" -> Optional.of(new DatabaseWorld.ScriptProperty(PropertyCommand.Type.ARRAY,
                    "[9223372036854775808]"));
            case "/invalid_json" -> Optional.of(new DatabaseWorld.ScriptProperty(PropertyCommand.Type.ARRAY,
                    "[\"\\ud800\"]"));
            default -> Optional.empty();
        }, lua.new Cancellation());
        assertEquals(result.message(), LuaNative.OK, result.status());
    }

    @Test
    public void directoryCallbacksPreservePathsAndSurfaceLimits() {
        LuaNative.PropertyReader reader = new LuaNative.PropertyReader() {
            @Override
            public Optional<DatabaseWorld.ScriptProperty> read(UUID target, String path) {
                return Optional.empty();
            }

            @Override
            public PropertyDirectories.Result directory(UUID target,
                    PropertyDirectories.Operation operation, String path, String pattern) {
                if (path.equals("/limit")) throw new PropertyTree.LimitException();
                if (path.equals("/invalid")) throw new IllegalArgumentException("Invalid path");
                if (operation == PropertyDirectories.Operation.IS_DIR) {
                    return new PropertyDirectories.Result(false, List.of());
                }
                return new PropertyDirectories.Result(false, List.of("/a\nb", "/\u00e9"));
            }
        };
        LuaNative.Result result = lua.execute("""
                local h=world:object('01234567-89ab-cdef-0123-456789abcdef')
                local paths=h:prop_find('*')
                assert(#paths==2 and paths[1]=='/a\\nb' and paths[2]=='/\\195\\169')
                assert(not h:prop_is_dir('/empty'))
                local ok,e=pcall(h.prop_find,h,'/limit')
                assert(not ok and e:find('Property query limit exceeded.',1,true))
                ok,e=pcall(h.prop_is_dir,h,'/invalid')
                assert(not ok and e:find('Invalid property directory query.',1,true))
                """, reader, lua.new Cancellation());
        assertEquals(result.message(), LuaNative.OK, result.status());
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
                assert(context.initiator.object:prop_read('/ok') == 'read')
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
            return Optional.of(new DatabaseWorld.ScriptProperty(PropertyCommand.Type.STRING, "read"));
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
                        world:object('01234567-89ab-cdef-0123-456789abcdef'):prop_read('/blocked')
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
