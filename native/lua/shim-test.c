#include "shim.h"

#include <stdatomic.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <threads.h>
#include <time.h>

#define MEMORY_LIMIT (8 * 1024 * 1024)
#define WORK_BUDGET 500000

static int failures;

static void check(int condition, const char *name) {
  if (!condition) {
    fprintf(stderr, "FAIL %s\n", name);
    failures++;
  }
}

static void run(const char *name, const char *source, size_t length, int expected,
                const char *expected_output, size_t output_length) {
  tinymire_lua *state = NULL;
  int status = tinymire_lua_create(MEMORY_LIMIT, WORK_BUDGET, &state);
  if (status != TINYMIRE_LUA_OK) {
    fprintf(stderr, "FAIL %s: create returned %d\n", name, status);
    failures++;
    return;
  }
  status = tinymire_lua_run(state, source, length);
  if (status != expected) {
    size_t message_length;
    const char *message = tinymire_lua_message(state, &message_length);
    fprintf(stderr, "FAIL %s: status %d, expected %d: %.*s\n", name, status,
            expected, (int)message_length, message);
    failures++;
  } else {
    printf("PASS %s\n", name);
  }
  if (expected_output != NULL) {
    size_t actual_length;
    const char *actual = tinymire_lua_output(state, &actual_length);
    check(actual_length == output_length && memcmp(actual, expected_output, output_length) == 0, name);
  }
  size_t message_length;
  (void)tinymire_lua_message(state, &message_length);
  check(expected == TINYMIRE_LUA_OK ? message_length == 0 : message_length > 0, name);
  check(tinymire_lua_run(state, "", 0) == TINYMIRE_LUA_INVALID, "state is single-use");
  tinymire_lua_close(state);
}

#define RUN(name, source, expected) run(name, source, sizeof(source) - 1, expected, NULL, 0)

static int module_reader(void *userdata, const char *uuid, size_t uuid_length,
                         struct tinymire_lua_module *result) {
  int *calls = userdata;
  (*calls)++;
  if (uuid_length != 36) return TINYMIRE_MODULE_FAILED;
  const char *source;
  switch (uuid[0]) {
    case '0': source = "return {value=42}"; break;
    case '1': source = "error('module failure')"; break;
    case '2': source = "return require('21234567-89ab-cdef-0123-456789abcdef')"; break;
    case '3': source = "\x1bLua"; break;
    case '4': source = "return nil"; break;
    case '5': source = "return false"; break;
    default: return TINYMIRE_MODULE_UNAVAILABLE;
  }
  result->source = source;
  result->source_length = strlen(source);
  return TINYMIRE_MODULE_FOUND;
}

static void test_modules(void) {
  tinymire_lua *state = NULL;
  int calls = 0;
  check(tinymire_lua_create(MEMORY_LIMIT, WORK_BUDGET, &state) == TINYMIRE_LUA_OK, "module state");
  if (state == NULL) return;
  check(tinymire_lua_set_module_reader(state, module_reader, &calls) == TINYMIRE_LUA_OK,
      "install module reader");
  const char *source =
      "local a=require('01234567-89AB-CDEF-0123-456789ABCDEF')\n"
      "assert(a.value==42 and a==require('01234567-89ab-cdef-0123-456789abcdef'))\n"
      "assert(require('41234567-89ab-cdef-0123-456789abcdef')==true)\n"
      "assert(require('51234567-89ab-cdef-0123-456789abcdef')==false)\n"
      "assert(require('51234567-89ab-cdef-0123-456789abcdef')==false)\n"
      "for i=1,2 do\n"
      " local ok,e=pcall(require,'11234567-89ab-cdef-0123-456789abcdef')\n"
      " assert(not ok and e:find('module failure',1,true))\n"
      " ok,e=pcall(require,'21234567-89ab-cdef-0123-456789abcdef')\n"
      " assert(not ok and e:find('Cyclic',1,true))\n"
      "end\n"
      "assert(not pcall(require,'31234567-89ab-cdef-0123-456789abcdef'))\n"
      "assert(not pcall(require,'61234567-89ab-cdef-0123-456789abcdef'))\n";
  int status = tinymire_lua_run(state, source, strlen(source));
  if (status != TINYMIRE_LUA_OK) {
    size_t length;
    const char *message = tinymire_lua_message(state, &length);
    fprintf(stderr, "FAIL Lua modules: %.*s\n", (int)length, message);
    failures++;
  }
  check(calls == 9, "module caching and error retry");
  check(tinymire_lua_set_module_reader(state, module_reader, &calls) == TINYMIRE_LUA_INVALID,
      "reject module reader change after execution");
  tinymire_lua_close(state);
}

static void test_compile_memory_limit(void) {
  tinymire_lua *state = NULL;
  check(tinymire_lua_create(64 * 1024, WORK_BUDGET, &state) == TINYMIRE_LUA_OK, "compile state");
  if (state == NULL) return;
  char source[128 * 1024 + 9];
  memcpy(source, "return '", 8);
  memset(source + 8, 'x', sizeof(source) - 9);
  source[sizeof(source) - 1] = '\'';
  check(tinymire_lua_compile(state, source, sizeof(source)) == TINYMIRE_LUA_MEMORY,
      "compilation respects memory limit");
  check(tinymire_lua_run(state, "", 0) == TINYMIRE_LUA_INVALID, "compiled state is single-use");
  tinymire_lua_close(state);
}

static int property_reader(void *userdata, int metadata_only, const char *uuid, size_t uuid_length,
                           const char *path, size_t path_length, struct tinymire_lua_property *result) {
  int *calls = userdata;
  (*calls)++;
  if (uuid_length != 36 || memcmp(uuid, "01234567-89ab-cdef-0123-456789abcdef", 36) != 0)
    return TINYMIRE_PROPERTY_FAILED;
  if (path_length == 8 && memcmp(path, "/missing", 8) == 0) return TINYMIRE_PROPERTY_MISSING;
  if (path_length == 7 && memcmp(path, "/denied", 7) == 0) return TINYMIRE_PROPERTY_DENIED;
  if (path_length == 6 && memcmp(path, "/error", 6) == 0) return TINYMIRE_PROPERTY_FAILED;
  if (path_length == 5 && memcmp(path, "/huge", 5) == 0) {
    result->type = "STRING";
    result->type_length = 6;
    result->value = "x";
    result->value_length = metadata_only ? 0 : MEMORY_LIMIT + 1;
    return TINYMIRE_PROPERTY_FOUND;
  }
  result->type = "STRING";
  result->type_length = 6;
  result->value = "sample";
  result->value_length = 6;
  return TINYMIRE_PROPERTY_FOUND;
}

static void test_properties(void) {
  tinymire_lua *state = NULL;
  int calls = 0;
  check(tinymire_lua_create(MEMORY_LIMIT, WORK_BUDGET, &state) == TINYMIRE_LUA_OK, "callback state");
  if (state == NULL) return;
  check(tinymire_lua_set_property_reader_v2(state, property_reader, &calls) == TINYMIRE_LUA_OK,
      "install property reader");
  const char *source =
      "assert(getmetatable(world)=='protected')\n"
      "assert(not pcall(function() world.object=1 end))\n"
      "assert(not pcall(function() return world:object('01234567-89ab-cdef-0123-456789abcdeg') end))\n"
      "assert(not pcall(function() return world:object('1-2-3-4-5') end))\n"
      "local h=world:object('01234567-89ab-cdef-0123-456789abcdef')\n"
      "assert(getmetatable(h)=='protected' and not pcall(function() h.prop_read=1 end))\n"
      "assert(h:prop_read('/ok')=='sample' and h.property==nil)\n"
      "assert(h:prop_read('/missing')==nil and h:prop_read('/missing', false)==false)\n"
      "local ok, err=pcall(h.prop_read, h, '/denied'); assert(not ok and err:find('Property access denied.', 1, true))\n"
      "ok, err=pcall(h.prop_read, h, '/error'); assert(not ok and err:find('Unable to read property.', 1, true))\n"
      "ok, err=pcall(h.prop_read, h, '/huge'); assert(not ok and err:find('Unable to read property.', 1, true))\n"
      "assert(h:prop_exists('/huge') and h:prop_type('/huge')=='STRING' and h:prop_can_read('/huge'))\n"
      "assert(not h:prop_exists('/missing') and h:prop_type('/missing')==nil and h:prop_can_read('/missing'))\n"
      "assert(not h:prop_can_read('/denied'))\n"
      "assert(not pcall(h.prop_exists,h,'/denied') and not pcall(h.prop_type,h,'/denied'))\n"
      "assert(not pcall(h.prop_can_read,h,'/error'))\n"
      "assert(not pcall(h.prop_read, {}, '/ok'))\n"
      "assert(not pcall(h.prop_read, h, string.rep('x', 65537)))\n";
  int status = tinymire_lua_run(state, source, strlen(source));
  if (status != TINYMIRE_LUA_OK) {
    size_t length;
    const char *message = tinymire_lua_message(state, &length);
    fprintf(stderr, "FAIL property callbacks: %.*s\n", (int)length, message);
    failures++;
  }
  check(calls == 16, "property callbacks and validation");
  check(tinymire_lua_set_property_reader_v2(state, property_reader, &calls) == TINYMIRE_LUA_INVALID,
      "reject callback change after execution");
  tinymire_lua_close(state);
}

typedef struct {
  atomic_uintptr_t state;
  atomic_int started;
  atomic_int cancelled;
  atomic_int finished;
  const char *source;
  int status;
} CancellationTest;

static int cancellation_worker(void *arg) {
  CancellationTest *test = arg;
  tinymire_lua *state = NULL;
  test->status = tinymire_lua_create(MEMORY_LIMIT, SIZE_MAX, &state);
  if (test->status != TINYMIRE_LUA_OK) {
    atomic_store(&test->finished, 1);
    return 0;
  }
  atomic_store(&test->state, (uintptr_t)state);
  atomic_store(&test->started, 1);
  test->status = tinymire_lua_run(state, test->source, strlen(test->source));
  atomic_store(&test->finished, 1);
  while (!atomic_load(&test->cancelled)) thrd_yield();
  tinymire_lua_close(state);
  return 0;
}

static void test_cancellation(const char *name, const char *source) {
  CancellationTest test = {.source = source};
  atomic_init(&test.state, 0);
  atomic_init(&test.started, 0);
  atomic_init(&test.cancelled, 0);
  atomic_init(&test.finished, 0);
  thrd_t worker;
  if (thrd_create(&worker, cancellation_worker, &test) != thrd_success) {
    check(0, "start cancellation worker");
    return;
  }
  while (!atomic_load(&test.started) && !atomic_load(&test.finished)) thrd_yield();
  struct timespec delay = {.tv_sec = 0, .tv_nsec = 100000000};
  thrd_sleep(&delay, NULL);
  check(atomic_load(&test.started) && !atomic_load(&test.finished), name);
  tinymire_lua *state = (tinymire_lua *)atomic_load(&test.state);
  tinymire_lua_cancel(state);
  atomic_store(&test.cancelled, 1);
  int result;
  check(thrd_join(worker, &result) == thrd_success, "join cancellation worker");
  check(test.status == TINYMIRE_LUA_CANCELLED, name);
}

int main(void) {
  const char *whitelist =
      "assert(io==nil and os==nil and package==nil and require==nil and debug==nil)\n"
      "assert(dofile==nil and loadfile==nil and load==nil and collectgarbage==nil and warn==nil and setmetatable==nil)\n"
      "assert(string.dump==nil and ('').dump==nil and coroutine==nil and utf8==nil)\n"
      "assert(type(math.max)=='function' and type(math.min)=='function')\n"
      "assert(math.max(-4, 10, 2)==10 and math.min(-4, 10, 2)==-4)\n"
      "assert(('ABC'):lower()=='abc' and ('abc'):sub(2)=='bc')\n"
      "assert(string.format('%s=%d', 'value', 12)=='value=12')\n"
      "local bytes=string.pack('<I2', 513); assert(string.unpack('<I2', bytes)==513)\n"
      "assert(string.packsize('<I2')==2 and string.char(string.byte('a'))=='a')\n"
      "assert(('abc'):reverse()=='cba' and ('abc'):upper()=='ABC')\n"
      "local t=table.create(3); table.insert(t, 'c'); table.insert(t, 1, 'a')\n"
      "table.insert(t, 'b'); table.sort(t); assert(table.concat(t, ',')=='a,b,c')\n"
      "table.sort(t, function(a,b) return a>b end); assert(table.remove(t, 2)=='b')\n"
      "table.move(t, 1, 2, 2); assert(table.concat(t, ',')=='c,c,a')\n"
      "local packed=table.pack(table.unpack(t)); assert(packed.n==3 and packed[3]=='a')\n"
      "table.sort({}, false)\n"
      "assert(type(string.find)=='function' and type(math.abs)=='function')\n"
      "assert(string.rep('ab', 3, ':') == 'ab:ab:ab')\n"
      "print('hello', 42, true)\n";
  const char output[] = "hello\t42\ttrue\n";
  run("restricted libraries and output", whitelist, strlen(whitelist), TINYMIRE_LUA_OK,
      output, sizeof(output) - 1);
  const char binary_output_source[] = "print('a\\0b')";
  const char binary_output[] = {'a', '\0', 'b', '\n'};
  run("binary output", binary_output_source, sizeof(binary_output_source) - 1,
      TINYMIRE_LUA_OK, binary_output, sizeof(binary_output));
  RUN("syntax failure", "local = 1", TINYMIRE_LUA_ERROR);
  RUN("non-string error", "error({})", TINYMIRE_LUA_ERROR);
  RUN("binary chunks refused", "\x1bLua", TINYMIRE_LUA_ERROR);
  RUN("instruction limit", "while true do end", TINYMIRE_LUA_BUDGET);
  RUN("protected instruction limit", "while true do pcall(function() while true do end end) end",
      TINYMIRE_LUA_BUDGET);
  RUN("xpcall instruction limit", "while true do xpcall(function() while true do end end, function() end) end",
      TINYMIRE_LUA_BUDGET);
  RUN("matcher limit", "string.find(string.rep('a', 20000), '(.-)%$')", TINYMIRE_LUA_BUDGET);
  RUN("match limit", "string.match(string.rep('a', 20000), '(.-)%$')", TINYMIRE_LUA_BUDGET);
  RUN("gmatch limit", "for x in string.gmatch(string.rep('a', 20000), '(.-)%$') do end",
      TINYMIRE_LUA_BUDGET);
  RUN("gsub limit", "string.gsub(string.rep('a', 20000), '(.-)%$', 'x')", TINYMIRE_LUA_BUDGET);
  RUN("protected matcher limit",
      "local s=string.rep('a', 20000); while true do pcall(string.find, s, '(.-)%$') end",
      TINYMIRE_LUA_BUDGET);
  RUN("repeat work limit", "string.rep('x', 1000000)", TINYMIRE_LUA_BUDGET);
  RUN("string work limit", "local s=string.rep('X', 240000); s:lower()", TINYMIRE_LUA_BUDGET);
  RUN("table move range limit", "table.move({}, math.mininteger, math.maxinteger, 1)",
      TINYMIRE_LUA_BUDGET);
  RUN("protected table move range limit",
      "pcall(table.move, {}, math.mininteger, math.maxinteger, 1)", TINYMIRE_LUA_BUDGET);
  RUN("table unpack range limit",
      "table.unpack({}, math.mininteger, math.maxinteger)", TINYMIRE_LUA_BUDGET);
  RUN("table create limit", "table.create(math.maxinteger)", TINYMIRE_LUA_BUDGET);
  RUN("sort comparison limit",
      "local s=string.rep('x', 100000); table.sort({s,s,s,s,s,s,s,s})", TINYMIRE_LUA_BUDGET);
  RUN("output at limit", "print(string.rep('a', 16383))", TINYMIRE_LUA_OK);
  RUN("output exceeds limit", "print(string.rep('a', 16384))", TINYMIRE_LUA_OUTPUT_LIMIT);
  RUN("protected output limit", "while true do pcall(print, string.rep('a', 16384)) end",
      TINYMIRE_LUA_OUTPUT_LIMIT);
  test_cancellation("cancel instruction loop", "while true do pcall(function() while true do end end) end");
  test_cancellation("cancel matcher",
      "local s=string.rep('a', 200000); while true do pcall(string.find, s, '(.-)%$') end");
  test_properties();
  test_modules();
  test_compile_memory_limit();

  tinymire_lua *state = NULL;
  check(tinymire_lua_create(0, 1, &state) == TINYMIRE_LUA_INVALID && state == NULL, "invalid memory limit");
  check(tinymire_lua_create(1, 0, &state) == TINYMIRE_LUA_INVALID && state == NULL, "invalid work budget");
  check(tinymire_lua_create(1, 1, &state) == TINYMIRE_LUA_MEMORY && state == NULL, "state allocation failure");
  int observed_initialization_failure = 0;
  for (size_t limit = 1024; limit <= 16000; limit += 256) {
    state = NULL;
    if (tinymire_lua_create(limit, WORK_BUDGET, &state) == TINYMIRE_LUA_OK) {
      if (tinymire_lua_run(state, "", 0) == TINYMIRE_LUA_MEMORY)
        observed_initialization_failure = 1;
      tinymire_lua_close(state);
      if (observed_initialization_failure) break;
    }
  }
  check(observed_initialization_failure, "protected library initialization failure");
  state = NULL;
  check(tinymire_lua_create(MEMORY_LIMIT, WORK_BUDGET, &state) == TINYMIRE_LUA_OK, "recursion state");
  if (state != NULL) {
    const char *source = "local function f() return 1+f() end; f()";
    check(tinymire_lua_run(state, source, strlen(source)) != TINYMIRE_LUA_OK, "deep recursion stops");
    tinymire_lua_close(state);
  }
  state = NULL;
  check(tinymire_lua_create(128 * 1024, WORK_BUDGET, &state) == TINYMIRE_LUA_OK, "allocation limit state");
  if (state != NULL) {
    const char *source = "local t={}; while true do t[#t+1]=string.rep('x', 10000) end";
    check(tinymire_lua_run(state, source, strlen(source)) == TINYMIRE_LUA_MEMORY, "allocation limit");
    tinymire_lua_close(state);
  }
  state = NULL;
  check(tinymire_lua_create(MEMORY_LIMIT, WORK_BUDGET, &state) == TINYMIRE_LUA_OK, "pre-cancel state");
  if (state != NULL) {
    tinymire_lua_cancel(state);
    check(tinymire_lua_run(state, "", 0) == TINYMIRE_LUA_CANCELLED, "cancel before execution");
    tinymire_lua_close(state);
  }
  state = NULL;
  check(tinymire_lua_create(MEMORY_LIMIT, WORK_BUDGET, &state) == TINYMIRE_LUA_OK, "bounded message state");
  if (state != NULL) {
    const char *source = "error(string.rep('x', 5000))";
    check(tinymire_lua_run(state, source, strlen(source)) == TINYMIRE_LUA_ERROR, "long error status");
    size_t length;
    const char *message = tinymire_lua_message(state, &length);
    check(message != NULL && length > 5000, "long error and traceback retained");
    tinymire_lua_close(state);
  }
  state = NULL;
  check(tinymire_lua_create(MEMORY_LIMIT, WORK_BUDGET, &state) == TINYMIRE_LUA_OK, "bounded output state");
  if (state != NULL) {
    const char *source = "print(string.rep('a', 16383))";
    check(tinymire_lua_run(state, source, strlen(source)) == TINYMIRE_LUA_OK, "exact output limit status");
    size_t length;
    const char *output = tinymire_lua_output(state, &length);
    check(output != NULL && length == 16384 && output[0] == 'a' && output[16382] == 'a'
        && output[16383] == '\n', "exact output limit bytes");
    tinymire_lua_close(state);
  }
  for (int i = 0; i < 100; i++) {
    state = NULL;
    int status = tinymire_lua_create(MEMORY_LIMIT, WORK_BUDGET, &state);
    check(status == TINYMIRE_LUA_OK, "repeated state creation");
    if (state != NULL) {
      check(tinymire_lua_run(state, "error('failure')", 16) == TINYMIRE_LUA_ERROR, "repeated failure");
      tinymire_lua_close(state);
    }
  }
  return failures ? EXIT_FAILURE : EXIT_SUCCESS;
}
