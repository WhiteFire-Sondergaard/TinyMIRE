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
      "assert(dofile==nil and loadfile==nil and load==nil and collectgarbage==nil and warn==nil)\n"
      "assert(string.dump==nil and ('').dump==nil and coroutine.close==nil)\n"
      "assert(type(string.find)=='function' and type(table.concat)=='function')\n"
      "assert(type(math.abs)=='function' and type(utf8.len)=='function')\n"
      "assert(coroutine.resume(coroutine.create(function() return true end)))\n"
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
  RUN("coroutine instruction limit",
      "local c=coroutine.create(function() while true do end end); while true do coroutine.resume(c) end",
      TINYMIRE_LUA_BUDGET);
  RUN("coroutine wrap limit", "local c=coroutine.wrap(function() while true do end end); while true do pcall(c) end",
      TINYMIRE_LUA_BUDGET);
  RUN("matcher limit", "string.find(string.rep('a', 20000), '(.-)%$')", TINYMIRE_LUA_BUDGET);
  RUN("match limit", "string.match(string.rep('a', 20000), '(.-)%$')", TINYMIRE_LUA_BUDGET);
  RUN("gmatch limit", "for x in string.gmatch(string.rep('a', 20000), '(.-)%$') do end",
      TINYMIRE_LUA_BUDGET);
  RUN("gsub limit", "string.gsub(string.rep('a', 20000), '(.-)%$', 'x')", TINYMIRE_LUA_BUDGET);
  RUN("protected matcher limit",
      "local s=string.rep('a', 20000); while true do pcall(string.find, s, '(.-)%$') end",
      TINYMIRE_LUA_BUDGET);
  RUN("allocation limit", "local t={}; while true do t[#t+1]=string.rep('x', 100000) end",
      TINYMIRE_LUA_MEMORY);
  RUN("output at limit", "print(string.rep('a', 16383))", TINYMIRE_LUA_OK);
  RUN("output exceeds limit", "print(string.rep('a', 16384))", TINYMIRE_LUA_OUTPUT_LIMIT);
  RUN("protected output limit", "while true do pcall(print, string.rep('a', 16384)) end",
      TINYMIRE_LUA_OUTPUT_LIMIT);
  RUN("bounded tostring", "print(setmetatable({}, {__tostring=function() while true do end end}))",
      TINYMIRE_LUA_BUDGET);
  RUN("script finalizer disabled", "local t=setmetatable({}, {__gc=function() while true do end end}); t=nil",
      TINYMIRE_LUA_OK);
  RUN("close on exhaustion",
      "local t <close> = setmetatable({}, {__close=function() while true do end end}); while true do end",
      TINYMIRE_LUA_BUDGET);
  test_cancellation("cancel instruction loop", "while true do pcall(function() while true do end end) end");
  test_cancellation("cancel matcher",
      "local s=string.rep('a', 200000); while true do pcall(string.find, s, '(.-)%$') end");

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
    check(message != NULL && length == 1024, "error message limit");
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
