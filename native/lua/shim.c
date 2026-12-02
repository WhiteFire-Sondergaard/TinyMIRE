#include "shim.h"

#include <stdatomic.h>
#include <stdlib.h>
#include <string.h>

#include "lua.h"
#include "lauxlib.h"
#include "lualib.h"

#define OUTPUT_LIMIT (16 * 1024)
#define MESSAGE_LIMIT 1024
#define HOOK_INTERVAL 1000

struct tinymire_lua {
  lua_State *lua;
  size_t used;
  size_t memory_limit;
  size_t remaining;
  int terminal;
  int ran;
  atomic_int cancelled;
  size_t output_length;
  char output[OUTPUT_LIMIT];
  size_t message_length;
  char message[MESSAGE_LIMIT];
};

static void *limited_alloc(void *ud, void *ptr, size_t oldsize, size_t newsize) {
  tinymire_lua *state = ud;
  if (ptr == NULL) oldsize = 0;
  if (newsize == 0) {
    free(ptr);
    state->used -= oldsize;
    return NULL;
  }
  if (newsize > oldsize && newsize - oldsize > state->memory_limit - state->used)
    return NULL;
  void *result = realloc(ptr, newsize);
  if (result != NULL) state->used = state->used - oldsize + newsize;
  return result;
}

static tinymire_lua *get_state(lua_State *L) {
  void *ud;
  lua_getallocf(L, &ud);
  return ud;
}

static void budget_hook(lua_State *L, lua_Debug *debug);

static void stop_execution(lua_State *L, tinymire_lua *state, int reason) {
  if (state->terminal == TINYMIRE_LUA_OK) state->terminal = reason;
  lua_sethook(L, budget_hook, LUA_MASKCOUNT, 1);
  luaL_error(L, "script execution stopped");
}

static void consume_budget(lua_State *L, size_t cost) {
  tinymire_lua *state = get_state(L);
  if (state->terminal != TINYMIRE_LUA_OK)
    stop_execution(L, state, state->terminal);
  if (atomic_load(&state->cancelled))
    stop_execution(L, state, TINYMIRE_LUA_CANCELLED);
  if (cost > state->remaining)
    stop_execution(L, state, TINYMIRE_LUA_BUDGET);
  state->remaining -= cost;
}

void tinymire_pattern_step(lua_State *L, size_t cost) {
  consume_budget(L, cost);
}

static void budget_hook(lua_State *L, lua_Debug *debug) {
  (void)debug;
  consume_budget(L, HOOK_INTERVAL);
}

static void append_output(lua_State *L, const char *text, size_t length) {
  tinymire_lua *state = get_state(L);
  if (length > OUTPUT_LIMIT - state->output_length)
    stop_execution(L, state, TINYMIRE_LUA_OUTPUT_LIMIT);
  memcpy(state->output + state->output_length, text, length);
  state->output_length += length;
}

static int script_print(lua_State *L) {
  int count = lua_gettop(L);
  for (int i = 1; i <= count; i++) {
    size_t length;
    const char *text = luaL_tolstring(L, i, &length);
    if (i > 1) append_output(L, "\t", 1);
    append_output(L, text, length);
    lua_pop(L, 1);
  }
  append_output(L, "\n", 1);
  return 0;
}

static void remove_global(lua_State *L, const char *name) {
  lua_pushnil(L);
  lua_setglobal(L, name);
}

static void open_library(lua_State *L, const char *name, lua_CFunction open) {
  luaL_requiref(L, name, open, 1);
  lua_pop(L, 1);
}

static int initialize(lua_State *L) {
  open_library(L, LUA_GNAME, luaopen_base);
  open_library(L, LUA_STRLIBNAME, luaopen_string);
  open_library(L, LUA_TABLIBNAME, luaopen_table);
  open_library(L, LUA_MATHLIBNAME, luaopen_math);
  open_library(L, LUA_UTF8LIBNAME, luaopen_utf8);
  open_library(L, LUA_COLIBNAME, luaopen_coroutine);
  remove_global(L, "dofile");
  remove_global(L, "loadfile");
  remove_global(L, "load");
  remove_global(L, "collectgarbage");
  remove_global(L, "warn");
  lua_pushcfunction(L, script_print);
  lua_setglobal(L, "print");
  lua_getglobal(L, LUA_STRLIBNAME);
  lua_pushnil(L);
  lua_setfield(L, -2, "dump");
  lua_pop(L, 1);
  lua_getglobal(L, LUA_COLIBNAME);
  lua_pushnil(L);
  lua_setfield(L, -2, "close");
  lua_pop(L, 1);
  return 0;
}

static void set_message(tinymire_lua *state, const char *message, size_t length) {
  if (length > MESSAGE_LIMIT) length = MESSAGE_LIMIT;
  memcpy(state->message, message, length);
  state->message_length = length;
}

static int finish(tinymire_lua *state, int lua_status) {
  int status;
  const char *message;
  if (state->terminal != TINYMIRE_LUA_OK) {
    status = state->terminal;
  } else if (atomic_load(&state->cancelled)) {
    status = TINYMIRE_LUA_CANCELLED;
  } else if (lua_status == LUA_ERRMEM) {
    status = TINYMIRE_LUA_MEMORY;
  } else if (lua_status != LUA_OK) {
    status = TINYMIRE_LUA_ERROR;
  } else {
    return TINYMIRE_LUA_OK;
  }
  if (status == TINYMIRE_LUA_ERROR && lua_type(state->lua, -1) == LUA_TSTRING) {
    size_t length;
    message = lua_tolstring(state->lua, -1, &length);
    set_message(state, message, length);
  } else {
    message = status == TINYMIRE_LUA_MEMORY ? "Lua allocation failed"
        : status == TINYMIRE_LUA_BUDGET ? "Lua work budget exhausted"
        : status == TINYMIRE_LUA_CANCELLED ? "Lua execution cancelled"
        : status == TINYMIRE_LUA_OUTPUT_LIMIT ? "Lua output limit exceeded"
        : "Lua execution failed";
    set_message(state, message, strlen(message));
  }
  return status;
}

int tinymire_lua_create(size_t memory_limit, size_t work_budget, tinymire_lua **result) {
  if (result == NULL) return TINYMIRE_LUA_INVALID;
  *result = NULL;
  if (memory_limit == 0 || work_budget == 0) return TINYMIRE_LUA_INVALID;
  tinymire_lua *state = calloc(1, sizeof(*state));
  if (state == NULL) return TINYMIRE_LUA_MEMORY;
  state->memory_limit = memory_limit;
  state->remaining = work_budget;
  atomic_init(&state->cancelled, 0);
  state->lua = lua_newstate(limited_alloc, state, luaL_makeseed(NULL));
  if (state->lua == NULL) {
    free(state);
    return TINYMIRE_LUA_MEMORY;
  }
  *result = state;
  return TINYMIRE_LUA_OK;
}

int tinymire_lua_run(tinymire_lua *state, const char *source, size_t length) {
  if (state == NULL || source == NULL || state->ran) return TINYMIRE_LUA_INVALID;
  state->ran = 1;
  if (atomic_load(&state->cancelled)) return finish(state, LUA_OK);
  lua_State *L = state->lua;
  lua_sethook(L, budget_hook, LUA_MASKCOUNT, HOOK_INTERVAL);
  lua_pushcfunction(L, initialize);
  int status = lua_pcall(L, 0, 0, 0);
  if (status == LUA_OK && !atomic_load(&state->cancelled))
    status = luaL_loadbufferx(L, source, length, "=script", "t");
  if (status == LUA_OK && !atomic_load(&state->cancelled))
    status = lua_pcall(L, 0, 0, 0);
  return finish(state, status);
}

void tinymire_lua_cancel(tinymire_lua *state) {
  if (state != NULL) atomic_store(&state->cancelled, 1);
}

const char *tinymire_lua_output(const tinymire_lua *state, size_t *length) {
  if (state == NULL || length == NULL) return NULL;
  *length = state->output_length;
  return state->output;
}

const char *tinymire_lua_message(const tinymire_lua *state, size_t *length) {
  if (state == NULL || length == NULL) return NULL;
  *length = state->message_length;
  return state->message;
}

void tinymire_lua_close(tinymire_lua *state) {
  if (state != NULL) {
    lua_close(state->lua);
    free(state);
  }
}
