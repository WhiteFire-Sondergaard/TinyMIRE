#include <stdio.h>
#include <stdlib.h>
#include <stdatomic.h>
#include <string.h>
#include <threads.h>

#include "lua.h"
#include "lauxlib.h"
#include "lualib.h"

typedef struct {
  size_t used;
  size_t limit;
  size_t remaining;
  int exhausted;
  unsigned int finalized[2];
  atomic_int cancelled;
  atomic_int pattern_started;
  atomic_int started;
  atomic_int done;
} Budget;

static void *limited_alloc(void *ud, void *ptr, size_t oldsize, size_t newsize) {
  Budget *budget = ud;
  if (ptr == NULL) oldsize = 0;
  if (newsize == 0) {
    free(ptr);
    budget->used -= oldsize;
    return NULL;
  }
  if (newsize > oldsize && newsize - oldsize > budget->limit - budget->used)
    return NULL;
  void *result = realloc(ptr, newsize);
  if (result != NULL) budget->used = budget->used - oldsize + newsize;
  return result;
}

static Budget *get_budget(lua_State *L) {
  void *ud;
  lua_getallocf(L, &ud);
  return ud;
}

static void budget_hook(lua_State *L, lua_Debug *debug);

static void consume_budget(lua_State *L, Budget *budget, size_t cost) {
  if (budget->exhausted || atomic_load(&budget->cancelled) || cost > budget->remaining) {
    budget->exhausted = 1;
    lua_sethook(L, budget_hook, LUA_MASKCOUNT, 1);
    luaL_error(L, "execution budget exhausted");
  }
  budget->remaining -= cost;
}

void tinymire_pattern_step(lua_State *L, size_t cost) {
  Budget *budget = get_budget(L);
  if (!atomic_load(&budget->pattern_started)) atomic_store(&budget->pattern_started, 1);
  consume_budget(L, budget, cost);
}

static void budget_hook(lua_State *L, lua_Debug *debug) {
  (void)debug;
  consume_budget(L, get_budget(L), 1000);
}

enum Expected { SUCCESS, BUDGET, MEMORY };

static void install_finalizer_guard(lua_State *L) {
  lua_pushnil(L);
  lua_setglobal(L, "debug");
  lua_pushnil(L);
  lua_setglobal(L, "package");
  lua_pushnil(L);
  lua_setglobal(L, "require");
  lua_pushnil(L);
  lua_setglobal(L, "io");
}

#define HOST_HANDLE_METATABLE "tinymire.probe.handle"

static int host_handle_value(lua_State *L) {
  int *id = luaL_checkudata(L, 1, HOST_HANDLE_METATABLE);
  lua_pushinteger(L, *id);
  return 1;
}

static int host_handle_index(lua_State *L) {
  luaL_checkudata(L, 1, HOST_HANDLE_METATABLE);
  size_t len;
  const char *key = luaL_checklstring(L, 2, &len);
  if (len == 5 && memcmp(key, "value", len) == 0) lua_pushcfunction(L, host_handle_value);
  else lua_pushnil(L);
  return 1;
}

static int host_handle_finalize(lua_State *L) {
  int *id = lua_touserdata(L, 1);
  void *ud;
  lua_getallocf(L, &ud);
  Budget *budget = ud;
  budget->finalized[*id - 1]++;
  return 0;
}

static int new_host_handle(lua_State *L) {
  lua_Integer id = luaL_checkinteger(L, 1);
  luaL_argcheck(L, id == 1 || id == 2, 1, "expected fixture ID 1 or 2");
  int *handle = lua_newuserdatauv(L, sizeof(*handle), 0);
  *handle = (int)id;
  luaL_setmetatable(L, HOST_HANDLE_METATABLE);
  return 1;
}

static int finalized_count(lua_State *L) {
  lua_Integer id = luaL_checkinteger(L, 1);
  luaL_argcheck(L, id == 1 || id == 2, 1, "expected fixture ID 1 or 2");
  void *ud;
  lua_getallocf(L, &ud);
  Budget *budget = ud;
  lua_pushinteger(L, budget->finalized[id - 1]);
  return 1;
}

static int leak_host_metatable(lua_State *L) {
  luaL_getmetatable(L, HOST_HANDLE_METATABLE);
  return 1;
}

static void install_host_fixture(lua_State *L, int leak) {
  luaL_newmetatable(L, HOST_HANDLE_METATABLE);
  lua_pushcfunction(L, host_handle_finalize);
  lua_setfield(L, -2, "__gc");
  lua_pushcfunction(L, host_handle_index);
  lua_setfield(L, -2, "__index");
  lua_pushliteral(L, "protected host handle");
  lua_setfield(L, -2, "__metatable");
  lua_pop(L, 1);
  lua_pushcfunction(L, new_host_handle);
  lua_setglobal(L, "newHandle");
  lua_pushcfunction(L, finalized_count);
  lua_setglobal(L, "finalizedCount");
  if (leak) {
    lua_pushcfunction(L, leak_host_metatable);
    lua_setglobal(L, "leakedMetatable");
  }
}

static int run(const char *name, const char *source, enum Expected expected, int guard_finalizers) {
  Budget budget = {.limit = 8 * 1024 * 1024, .remaining = 500000};
  lua_State *L = lua_newstate(limited_alloc, &budget, 1);
  if (L == NULL) {
    fprintf(stderr, "%s: could not create state\n", name);
    return 1;
  }
  luaL_openlibs(L);
  if (guard_finalizers) install_finalizer_guard(L);
  lua_sethook(L, budget_hook, LUA_MASKCOUNT, 1000);
  int status = luaL_loadbufferx(L, source, strlen(source), name, "t");
  if (status == LUA_OK) status = lua_pcall(L, 0, 0, 0);
  int failed = expected == BUDGET ? status == LUA_OK || !budget.exhausted
      : expected == MEMORY ? status != LUA_ERRMEM : status != LUA_OK;
  if (failed)
    fprintf(stderr, "%s: unexpected status %d: %s\n", name, status,
            status == LUA_OK ? "success" : lua_tostring(L, -1) != NULL
                    ? lua_tostring(L, -1) : "(non-string error)");
  lua_close(L);
  if (budget.used != 0) {
    fprintf(stderr, "%s: %zu allocated bytes remain\n", name, budget.used);
    failed = 1;
  }
  if (!failed) printf("PASS %s\n", name);
  return failed;
}

enum HostTest { PROTECTED_HANDLE, LEAKED_METATABLE, AUTOMATIC_CLEANUP, EXHAUSTED_CLEANUP, MEMORY_CLEANUP };

static int run_host_test(enum HostTest test) {
  const char *name = test == PROTECTED_HANDLE ? "protected host userdata"
      : test == LEAKED_METATABLE ? "leaked metatable control"
      : test == AUTOMATIC_CLEANUP ? "automatic host cleanup"
      : test == EXHAUSTED_CLEANUP ? "host cleanup after exhaustion" : "host cleanup after memory failure";
  const char *source = test == PROTECTED_HANDLE
      ? "local h=newHandle(1); assert(h:value()==1); "
        "assert(getmetatable(h)=='protected host handle'); "
        "assert(not pcall(setmetatable, h, {})); "
        "assert(not pcall(rawset, getmetatable(h), '__gc', function() while true do end end)); "
        "assert(not pcall(h.value, {})); "
        "h=nil; collectgarbage('collect'); assert(finalizedCount(1)==1); "
        "hold=newHandle(2); assert(hold:value()==2 and finalizedCount(2)==0)"
      : test == LEAKED_METATABLE
      ? "local h=newHandle(1); assert(getmetatable(h)=='protected host handle'); "
        "local mt=leakedMetatable(); local ran=false; "
        "mt.__gc=function() local x=0; for i=1,2000000 do x=x+i end; ran=x>0 end; "
        "h=nil; collectgarbage('collect'); assert(not ran and finalizedCount(1)==0)"
      : test == AUTOMATIC_CLEANUP
      ? "local h=newHandle(1); h=nil; "
        "while finalizedCount(1)==0 do local t={} end; "
        "assert(finalizedCount(1)==1); hold=newHandle(2)"
      : test == EXHAUSTED_CLEANUP
      ? "hold=newHandle(2); while true do end"
      : "hold=newHandle(2); local t={}; while true do t[#t+1]=string.rep('x', 100000) end";
  Budget budget = {.limit = 8 * 1024 * 1024, .remaining = 500000};
  lua_State *L = lua_newstate(limited_alloc, &budget, 1);
  if (L == NULL) {
    fprintf(stderr, "%s: could not create state\n", name);
    return 1;
  }
  luaL_openlibs(L);
  install_finalizer_guard(L);
  install_host_fixture(L, test == LEAKED_METATABLE);
  lua_sethook(L, budget_hook, LUA_MASKCOUNT, 1000);
  int status = luaL_loadbufferx(L, source, strlen(source), name, "t");
  if (status == LUA_OK) status = lua_pcall(L, 0, 0, 0);
  int failed = test == EXHAUSTED_CLEANUP ? status == LUA_OK || !budget.exhausted
      : test == MEMORY_CLEANUP ? status != LUA_ERRMEM : status != LUA_OK;
  if (failed)
    fprintf(stderr, "%s: unexpected execution status %d\n", name, status);
  lua_close(L);
  unsigned int expected_first = test == PROTECTED_HANDLE || test == AUTOMATIC_CLEANUP ? 1 : 0;
  unsigned int expected_second = test == LEAKED_METATABLE ? 0 : 1;
  if (budget.used != 0 || budget.finalized[0] != expected_first
      || budget.finalized[1] != expected_second) {
    fprintf(stderr, "%s: cleanup counts %u, %u; allocated bytes %zu\n", name,
            budget.finalized[0], budget.finalized[1], budget.used);
    failed = 1;
  }
  if (!failed) printf("PASS %s\n", name);
  return failed;
}

typedef struct {
  Budget budget;
  const char *source;
  int status;
} CancellationTest;

static int cancellation_worker(void *arg) {
  CancellationTest *test = arg;
  lua_State *L = lua_newstate(limited_alloc, &test->budget, 1);
  if (L == NULL) {
    test->status = LUA_ERRMEM;
    atomic_store(&test->budget.done, 1);
    return 0;
  }
  luaL_openlibs(L);
  lua_sethook(L, budget_hook, LUA_MASKCOUNT, 1000);
  test->status = luaL_loadbufferx(L, test->source, strlen(test->source), "cancellation", "t");
  atomic_store(&test->budget.started, 1);
  if (test->status == LUA_OK) test->status = lua_pcall(L, 0, 0, 0);
  lua_close(L);
  atomic_store(&test->budget.done, 1);
  return 0;
}

static int run_cancellation(int pattern) {
  const char *name = pattern ? "cancel native matching" : "cancel protected Lua loop";
  CancellationTest test = {
    .budget = {.limit = 8 * 1024 * 1024, .remaining = 500000000},
    .source = pattern
        ? "local s=string.rep('a', 200000); while true do pcall(string.find, s, '(.-)%$') end"
        : "while true do pcall(function() while true do end end) end"
  };
  thrd_t worker;
  if (thrd_create(&worker, cancellation_worker, &test) != thrd_success) {
    fprintf(stderr, "%s: could not start worker\n", name);
    return 1;
  }
  atomic_int *started = pattern ? &test.budget.pattern_started : &test.budget.started;
  while (!atomic_load(started) && !atomic_load(&test.budget.done)) thrd_yield();
  int observed = atomic_load(started);
  atomic_store(&test.budget.cancelled, 1);
  int result;
  if (thrd_join(worker, &result) != thrd_success) {
    fprintf(stderr, "%s: could not join worker\n", name);
    return 1;
  }
  int failed = !observed || result != 0 || test.status == LUA_OK
      || !test.budget.exhausted || test.budget.used != 0;
  if (failed)
    fprintf(stderr, "%s: observed=%d status=%d exhausted=%d allocated=%zu\n", name,
            observed, test.status, test.budget.exhausted, test.budget.used);
  else printf("PASS %s\n", name);
  return failed;
}

int main(void) {
  int failures = 0;
  failures += run("ordinary patterns",
      "assert(string.find('abc123', '%d+') == 4)\n"
      "assert(string.match('(xy)', '%b()') == '(xy)')\n"
      "assert(string.match('cat cat', '(%a+)%s+%1') == 'cat')\n"
      "assert(string.match(' cat!', '%f[%a]cat%f[%A]') == 'cat')\n"
      "assert(string.gsub('a1b2', '%d', 'x') == 'axbx')\n"
      "assert(string.gsub('a1', '(%d)', function(x) return tonumber(x)+1 end) == 'a2')\n"
      "local t = {}; for x in string.gmatch('a,b', '[^,]+') do t[#t+1]=x end\n"
      "assert(table.concat(t, ':') == 'a:b')\n"
      "assert(string.find('ab\\0cd', '\\0c', 1, true) == 3)\n"
      "assert(string.find('ab\\0cd', '\\0c') == 3)\n"
      "assert(string.find('abc', '', 3) == 3)\n", SUCCESS, 0);
  failures += run("instruction loop", "while true do end", BUDGET, 0);
  failures += run("finite instruction loop",
      "local x=0; for i=1,2000000 do x=x+i end; assert(x>0)", BUDGET, 0);
  failures += run("protected calls",
      "while true do pcall(function() while true do end end) end", BUDGET, 0);
  failures += run("nested protected calls",
      "while true do pcall(function() pcall(function() while true do end end) end) end", BUDGET, 0);
  failures += run("error handler",
      "while true do xpcall(function() while true do end end, function() return 'caught' end) end", BUDGET, 0);
  failures += run("coroutine",
      "local c = coroutine.create(function() while true do pcall(function() while true do end end) end end); "
      "while true do coroutine.resume(c) end", BUDGET, 0);
  failures += run("existing coroutine after exhaustion",
      "local c = coroutine.create(function() while true do coroutine.yield() end end); "
      "pcall(function() while true do end end); while true do coroutine.resume(c) end", BUDGET, 0);
  failures += run("close on exhaustion",
      "local t <close> = setmetatable({}, {__close=function() while true do end end}); "
      "while true do end", BUDGET, 0);
  failures += run("memory ceiling",
      "local t={}; while true do t[#t+1]=string.rep('x', 100000) end", MEMORY, 0);
  failures += run("find", "string.find(string.rep('a', 20000), '(.-)%$')", BUDGET, 0);
  failures += run("match", "string.match(string.rep('a', 20000), '(.-)%$')", BUDGET, 0);
  failures += run("gmatch", "for x in string.gmatch(string.rep('a', 20000), '(.-)%$') do end", BUDGET, 0);
  failures += run("gsub", "string.gsub(string.rep('a', 20000), '(.-)%$', 'x')", BUDGET, 0);
  failures += run("plain find",
      "string.find(string.rep('a', 20000), string.rep('a', 1000)..'b', 1, true)", BUDGET, 0);
  failures += run("balanced match", "string.match('('..string.rep('x', 600000), '%b()')", BUDGET, 0);
  failures += run("character class scan",
      "string.match('z', '['..string.rep('a', 600000)..']')", BUDGET, 0);
  failures += run("replacement scan",
      "string.gsub('a', 'a', string.rep('x', 600000))", BUDGET, 0);
  failures += run("repeated protected matcher",
      "local s=string.rep('a', 20000); while true do pcall(string.find, s, '(.-)%$') end", BUDGET, 0);
  failures += run("script table finalizer is not registered",
      "local ran=false; do local t=setmetatable({}, {__gc=function() "
      "local x=0; for i=1,2000000 do x=x+i end; ran=true end}) end; "
      "collectgarbage('collect'); assert(not ran)", SUCCESS, 0);
  failures += run("infinite script finalizers do not run",
      "local f=function() while true do end end; "
      "do local t=setmetatable({}, {__gc=f}) end; "
      "local mt={}; do local t=setmetatable({}, mt); mt.__gc=f end; "
      "do local t=setmetatable({}, {__gc=pcall}) end; "
      "collectgarbage('collect'); "
      "local mt={__index={answer=42}}; local t=setmetatable({}, mt); assert(t.answer==42); "
      "local protected=setmetatable({}, {__metatable='locked'}); "
      "assert(getmetatable(protected)=='locked' and not pcall(setmetatable, protected, nil))", SUCCESS, 1);
  failures += run("close under finalizer guard",
      "local t <close> = setmetatable({}, {__close=function() while true do end end}); "
      "while true do end", BUDGET, 1);
  failures += run_host_test(PROTECTED_HANDLE);
  failures += run_host_test(LEAKED_METATABLE);
  failures += run_host_test(AUTOMATIC_CLEANUP);
  failures += run_host_test(EXHAUSTED_CLEANUP);
  failures += run_host_test(MEMORY_CLEANUP);
  failures += run_cancellation(0);
  failures += run_cancellation(1);
  return failures ? EXIT_FAILURE : EXIT_SUCCESS;
}
