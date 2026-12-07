#include "shim.h"
#include "property-codec.h"

#include <stdatomic.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#include "lua.h"
#include "lauxlib.h"
#include "lualib.h"

#define OUTPUT_LIMIT (16 * 1024)
#define ERROR_LIMIT (64 * 1024)
#define MESSAGE_LIMIT (128 * 1024)
#define HOOK_INTERVAL 1000
#define UUID_LENGTH 36
#define PATH_LIMIT (64 * 1024)
#define TYPE_LIMIT 32
#define MODULE_SOURCE_LIMIT (1024 * 1024)
#define WORLD_METATABLE "tinymire.world"
#define HANDLE_METATABLE "tinymire.handle"
#define CONTEXT_METATABLE "tinymire.context"
#define MODULE_GUARD_METATABLE "tinymire.module_guard"

enum { TABLE_CONCAT, TABLE_UNPACK, TABLE_MOVE };

static char module_cache_key;
static char module_loading_key;

typedef struct {
  char uuid[UUID_LENGTH];
} ObjectHandle;

typedef struct {
  size_t length;
  char path[];
} ContextNode;

typedef struct {
  int loaded;
} ModuleGuard;

struct tinymire_lua {
  lua_State *lua;
  size_t used;
  size_t memory_limit;
  size_t remaining;
  int terminal;
  int ran;
  atomic_int cancelled;
  tinymire_lua_property_reader property_reader;
  void *property_userdata;
  tinymire_lua_object_reader object_reader;
  void *object_userdata;
  tinymire_lua_environment_reader environment_reader;
  void *environment_userdata;
  tinymire_lua_property_writer property_writer;
  void *property_writer_userdata;
  tinymire_lua_property_atomic property_atomic;
  void *property_atomic_userdata;
  tinymire_lua_property_transfer property_transfer;
  void *property_transfer_userdata;
  tinymire_lua_property_directory property_directory;
  void *property_directory_userdata;
  tinymire_lua_pronoun pronoun;
  void *pronoun_userdata;
  tinymire_lua_matcher matcher;
  void *matcher_userdata;
  tinymire_lua_module_reader module_reader;
  void *module_userdata;
  tinymire_lua_input_reader input_reader;
  void *input_userdata;
  const struct tinymire_context_field *context_fields;
  size_t context_count;
  size_t output_length;
  size_t output_delivered;
  char output[OUTPUT_LIMIT];
  size_t message_length;
  int traceback_captured;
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

static int script_read(lua_State *L) {
  tinymire_lua *state = get_state(L);
  if (state->input_reader == NULL)
    return luaL_error(L, "Interactive input is unavailable.");
  consume_budget(L, 1);
  struct tinymire_lua_input input = {0};
  int status = state->input_reader(state->input_userdata,
      state->output + state->output_delivered,
      state->output_length - state->output_delivered, &input);
  state->output_delivered = state->output_length;
  if (status == 1) stop_execution(L, state, TINYMIRE_LUA_CANCELLED);
  consume_budget(L, 1);
  if (status != 0 || input.text == NULL || input.length > 4096)
    stop_execution(L, state, TINYMIRE_LUA_ERROR);
  lua_pushlstring(L, input.text, input.length);
  return 1;
}

static int bounded_repeat(lua_State *L) {
  size_t length, separator;
  (void)luaL_checklstring(L, 1, &length);
  lua_Integer count = luaL_checkinteger(L, 2);
  (void)luaL_optlstring(L, 3, "", &separator);
  if (count > 0 && (length != 0 || separator != 0)) {
    tinymire_lua *state = get_state(L);
    size_t n = (size_t)count;
    if (length > SIZE_MAX - separator
        || length + separator > SIZE_MAX / n)
      return luaL_error(L, "resulting string too large");
    size_t total = n * (length + separator) - separator;
    if (total > state->remaining || n > state->remaining - total)
      stop_execution(L, state, TINYMIRE_LUA_BUDGET);
    consume_budget(L, total + n);
  } else {
    consume_budget(L, 1);
  }
  int arguments = lua_gettop(L);
  lua_pushvalue(L, lua_upvalueindex(1));
  lua_insert(L, 1);
  lua_call(L, arguments, 1);
  return 1;
}

static int bounded_string_operation(lua_State *L) {
  int arguments = lua_gettop(L);
  int result_only = lua_toboolean(L, lua_upvalueindex(2));
  consume_budget(L, 1);
  for (int i = 1; i <= arguments; i++) {
    if (!(result_only && i == 1) && lua_type(L, i) == LUA_TSTRING)
      consume_budget(L, lua_rawlen(L, i));
  }
  lua_pushvalue(L, lua_upvalueindex(1));
  lua_insert(L, 1);
  lua_call(L, arguments, LUA_MULTRET);
  int results = lua_gettop(L);
  consume_budget(L, (size_t)results);
  for (int i = 1; i <= results; i++) {
    if (lua_type(L, i) == LUA_TSTRING)
      consume_budget(L, lua_rawlen(L, i));
  }
  return results;
}

static void consume_range(lua_State *L, lua_Integer first, lua_Integer last) {
  if (last >= first) {
    lua_Unsigned difference = (lua_Unsigned)last - (lua_Unsigned)first;
    tinymire_lua *state = get_state(L);
    if (difference >= state->remaining)
      stop_execution(L, state, TINYMIRE_LUA_BUDGET);
    consume_budget(L, (size_t)difference + 1);
  } else {
    consume_budget(L, 1);
  }
}

static int bounded_table_range(lua_State *L) {
  int arguments = lua_gettop(L);
  int operation = (int)lua_tointeger(L, lua_upvalueindex(2));
  if (operation == TABLE_CONCAT) {
    lua_Integer length = luaL_len(L, 1);
    consume_range(L, luaL_optinteger(L, 3, 1), luaL_optinteger(L, 4, length));
  } else if (operation == TABLE_UNPACK) {
    lua_Integer length = luaL_len(L, 1);
    consume_range(L, luaL_optinteger(L, 2, 1), luaL_optinteger(L, 3, length));
  } else {
    consume_range(L, luaL_checkinteger(L, 2), luaL_checkinteger(L, 3));
  }
  lua_pushvalue(L, lua_upvalueindex(1));
  lua_insert(L, 1);
  lua_call(L, arguments, LUA_MULTRET);
  int results = lua_gettop(L);
  for (int i = 1; i <= results; i++) {
    if (lua_type(L, i) == LUA_TSTRING)
      consume_budget(L, lua_rawlen(L, i));
  }
  return results;
}

static int bounded_table_shift(lua_State *L) {
  int arguments = lua_gettop(L);
  int insert = lua_tointeger(L, lua_upvalueindex(2)) != 0;
  lua_Integer length = luaL_len(L, 1);
  lua_Integer position = insert && arguments == 2 ? length
      : luaL_optinteger(L, 2, length);
  if (position >= 1 && position <= length)
    consume_range(L, position, length);
  else
    consume_budget(L, 1);
  lua_pushvalue(L, lua_upvalueindex(1));
  lua_insert(L, 1);
  lua_call(L, arguments, LUA_MULTRET);
  return lua_gettop(L);
}

static int bounded_table_create(lua_State *L) {
  int arguments = lua_gettop(L);
  lua_Integer array = luaL_checkinteger(L, 1);
  lua_Integer hash = luaL_optinteger(L, 2, 0);
  if (array > 0) consume_range(L, 1, array);
  if (hash > 0) consume_range(L, 1, hash);
  lua_pushvalue(L, lua_upvalueindex(1));
  lua_insert(L, 1);
  lua_call(L, arguments, LUA_MULTRET);
  return lua_gettop(L);
}

static int bounded_table_pack(lua_State *L) {
  int arguments = lua_gettop(L);
  consume_budget(L, (size_t)arguments + 1);
  lua_pushvalue(L, lua_upvalueindex(1));
  lua_insert(L, 1);
  lua_call(L, arguments, LUA_MULTRET);
  return lua_gettop(L);
}

static int sort_compare(lua_State *L) {
  consume_budget(L, 1);
  if (lua_type(L, 1) == LUA_TSTRING && lua_type(L, 2) == LUA_TSTRING) {
    size_t a = lua_rawlen(L, 1);
    size_t b = lua_rawlen(L, 2);
    consume_budget(L, a < b ? a : b);
  }
  if (lua_isnil(L, lua_upvalueindex(1))) {
    lua_pushboolean(L, lua_compare(L, 1, 2, LUA_OPLT));
  } else {
    lua_pushvalue(L, lua_upvalueindex(1));
    lua_pushvalue(L, 1);
    lua_pushvalue(L, 2);
    lua_call(L, 2, 1);
  }
  return 1;
}

static int bounded_table_sort(lua_State *L) {
  int arguments = lua_gettop(L);
  if (luaL_len(L, 1) > 1 && arguments >= 2 && !lua_isnil(L, 2))
    luaL_checktype(L, 2, LUA_TFUNCTION);
  lua_pushvalue(L, lua_upvalueindex(1));
  lua_pushvalue(L, 1);
  if (arguments >= 2) lua_pushvalue(L, 2);
  else lua_pushnil(L);
  lua_pushcclosure(L, sort_compare, 1);
  lua_call(L, 2, 0);
  return 0;
}

enum { PROPERTY_READ, PROPERTY_TYPE, PROPERTY_EXISTS, PROPERTY_CAN_READ };

static int property_operation(lua_State *L, int operation) {
  ObjectHandle *handle = luaL_checkudata(L, 1, HANDLE_METATABLE);
  luaL_checktype(L, 2, LUA_TSTRING);
  size_t path_length;
  const char *path = lua_tolstring(L, 2, &path_length);
  luaL_argcheck(L, path_length <= PATH_LIMIT, 2, "property path is too long");
  tinymire_lua *state = get_state(L);
  consume_budget(L, 1);
  struct tinymire_lua_property result = {0};
  int status = state->property_reader(state->property_userdata, operation != PROPERTY_READ, handle->uuid, UUID_LENGTH,
                                      path, path_length, &result);
  consume_budget(L, 1);
  if (operation == PROPERTY_CAN_READ && status == TINYMIRE_PROPERTY_DENIED) {
    lua_pushboolean(L, 0);
    return 1;
  }
  if (status == TINYMIRE_PROPERTY_MISSING) {
    if (operation == PROPERTY_EXISTS) lua_pushboolean(L, 0);
    else if (operation == PROPERTY_CAN_READ) lua_pushboolean(L, 1);
    else if (operation == PROPERTY_READ && lua_gettop(L) >= 3) lua_pushvalue(L, 3);
    else lua_pushnil(L);
    return 1;
  }
  if (status == TINYMIRE_PROPERTY_DENIED)
    return luaL_error(L, "Property access denied.");
  if (status != TINYMIRE_PROPERTY_FOUND || result.type == NULL || result.type_length > TYPE_LIMIT)
    return luaL_error(L, "Unable to read property.");
  if (operation == PROPERTY_CAN_READ || operation == PROPERTY_EXISTS) {
    lua_pushboolean(L, 1);
    return 1;
  }
  if (operation == PROPERTY_TYPE) {
    lua_pushlstring(L, result.type, result.type_length);
    return 1;
  }
  if (result.value == NULL || result.value_length > state->memory_limit
      || result.type_length > state->memory_limit - result.value_length)
    return luaL_error(L, "Unable to read property.");
  tinymire_property_push(L, result.type, result.type_length, result.value, result.value_length);
  return 1;
}

static int read_property(lua_State *L) { return property_operation(L, PROPERTY_READ); }
static int read_environment_property(lua_State *L) {
  ObjectHandle *handle = luaL_checkudata(L, 1, HANDLE_METATABLE);
  luaL_checktype(L, 2, LUA_TSTRING);
  size_t path_length;
  const char *path = lua_tolstring(L, 2, &path_length);
  luaL_argcheck(L, path_length <= PATH_LIMIT, 2, "property path is too long");
  tinymire_lua *state = get_state(L);
  if (state->environment_reader == NULL) return luaL_error(L, "Environment lookup is unavailable.");
  struct tinymire_lua_environment_property result = {0};
  consume_budget(L, 1);
  int status = state->environment_reader(state->environment_userdata, 0,
      handle->uuid, UUID_LENGTH, path, path_length, &result);
  consume_budget(L, 1);
  if (status == TINYMIRE_PROPERTY_MISSING) {
    lua_pushnil(L);
    lua_pushnil(L);
    return 2;
  }
  if (status == TINYMIRE_PROPERTY_DENIED) return luaL_error(L, "Property access denied.");
  if (status != TINYMIRE_PROPERTY_FOUND || result.property.type == NULL
      || result.property.value == NULL || result.source == NULL
      || result.property.type_length > TYPE_LIMIT || result.source_length != UUID_LENGTH
      || result.property.value_length > state->memory_limit
      || result.property.type_length > state->memory_limit - result.property.value_length)
    return luaL_error(L, "Unable to read environment property.");
  tinymire_property_push(L, result.property.type, result.property.type_length,
      result.property.value, result.property.value_length);
  tinymire_property_push(L, "REFERENCE", 9, result.source, result.source_length);
  return 2;
}
static int property_type(lua_State *L) { return property_operation(L, PROPERTY_TYPE); }
static int property_exists(lua_State *L) { return property_operation(L, PROPERTY_EXISTS); }
static int property_can_read(lua_State *L) { return property_operation(L, PROPERTY_CAN_READ); }

static int property_mutation(lua_State *L, int operation) {
  ObjectHandle *handle = luaL_checkudata(L, 1, HANDLE_METATABLE);
  luaL_checktype(L, 2, LUA_TSTRING);
  size_t path_length;
  const char *path = lua_tolstring(L, 2, &path_length);
  luaL_argcheck(L, path_length <= PATH_LIMIT, 2, "property path is too long");
  tinymire_lua *state = get_state(L);
  if (state->property_writer == NULL) return luaL_error(L, "Property writes are unavailable.");
  const char *type = "", *value = "";
  size_t value_length = 0;
  if (operation == TINYMIRE_PROPERTY_WRITE) {
    luaL_checkany(L, 3);
    value = tinymire_property_encode(L, 3, &type, &value_length);
    if (value_length > state->memory_limit) return luaL_error(L, "Property value is too large.");
  }
  consume_budget(L, 1);
  int status = state->property_writer(state->property_writer_userdata, operation,
      handle->uuid, UUID_LENGTH, path, path_length, type, strlen(type), value, value_length);
  consume_budget(L, 1);
  if (operation == TINYMIRE_PROPERTY_CAN_WRITE && status == TINYMIRE_PROPERTY_DENIED) {
    lua_pushboolean(L, 0);
    return 1;
  }
  if (status == TINYMIRE_PROPERTY_DENIED) return luaL_error(L, "Property access denied.");
  if (status == TINYMIRE_PROPERTY_MISSING) return luaL_error(L, "Invalid property value or path.");
  if (status != TINYMIRE_PROPERTY_FOUND) return luaL_error(L, "Unable to write property.");
  if (operation == TINYMIRE_PROPERTY_CAN_WRITE) {
    lua_pushboolean(L, 1);
    return 1;
  }
  return 0;
}

static int property_can_write(lua_State *L) { return property_mutation(L, TINYMIRE_PROPERTY_CAN_WRITE); }
static int property_write(lua_State *L) { return property_mutation(L, TINYMIRE_PROPERTY_WRITE); }
static int property_delete(lua_State *L) { return property_mutation(L, TINYMIRE_PROPERTY_DELETE); }
static int property_delete_tree(lua_State *L) { return property_mutation(L, TINYMIRE_PROPERTY_DELETE_TREE); }

static int property_atomic(lua_State *L, int operation) {
  ObjectHandle *handle = luaL_checkudata(L, 1, HANDLE_METATABLE);
  luaL_checktype(L, 2, LUA_TSTRING);
  size_t path_length;
  const char *path = lua_tolstring(L, 2, &path_length);
  luaL_argcheck(L, path_length <= PATH_LIMIT, 2, "property path is too long");
  if (operation == TINYMIRE_ATOMIC_INCREMENT && lua_isnoneornil(L, 3)) {
    lua_settop(L, 2);
    lua_pushinteger(L, 1);
  }
  luaL_checktype(L, 3, operation == TINYMIRE_ATOMIC_INCREMENT ? LUA_TNUMBER : LUA_TTABLE);
  const char *type;
  size_t value_length;
  const char *value = tinymire_property_encode(L, 3, &type, &value_length);
  if (operation == TINYMIRE_ATOMIC_ARRAY_APPEND && strcmp(type, "ARRAY") != 0)
    return luaL_error(L, "Expected an array.");
  tinymire_lua *state = get_state(L);
  if (value_length > state->memory_limit) return luaL_error(L, "Property value is too large.");
  if (state->property_atomic == NULL) return luaL_error(L, "Atomic property updates are unavailable.");
  struct tinymire_lua_property result = {0};
  consume_budget(L, 1);
  int status = state->property_atomic(state->property_atomic_userdata, operation,
      handle->uuid, UUID_LENGTH, path, path_length, type, strlen(type), value, value_length, &result);
  consume_budget(L, 1);
  if (status == TINYMIRE_PROPERTY_DENIED) return luaL_error(L, "Property access denied.");
  if (status == TINYMIRE_PROPERTY_INVALID) return luaL_error(L, "Invalid property value or path.");
  if (status == TINYMIRE_PROPERTY_LIMIT) return luaL_error(L, "Property value is too large.");
  if (status != TINYMIRE_PROPERTY_FOUND || result.type == NULL || result.value == NULL ||
      result.type_length > TYPE_LIMIT || result.value_length > 128)
    return luaL_error(L, "Unable to update property.");
  tinymire_property_push(L, result.type, result.type_length, result.value, result.value_length);
  return 1;
}

static int property_increment(lua_State *L) { return property_atomic(L, TINYMIRE_ATOMIC_INCREMENT); }
static int property_array_append(lua_State *L) { return property_atomic(L, TINYMIRE_ATOMIC_ARRAY_APPEND); }

static int property_transfer(lua_State *L, int move) {
  ObjectHandle *source = luaL_checkudata(L, 1, HANDLE_METATABLE);
  luaL_checktype(L, 2, LUA_TSTRING);
  luaL_checktype(L, 3, LUA_TSTRING);
  size_t source_length, destination_length;
  const char *source_path = lua_tolstring(L, 2, &source_length);
  const char *destination_path = lua_tolstring(L, 3, &destination_length);
  luaL_argcheck(L, source_length <= PATH_LIMIT, 2, "property path is too long");
  luaL_argcheck(L, destination_length <= PATH_LIMIT, 3, "property path is too long");
  ObjectHandle *destination = lua_isnoneornil(L, 4) ? source : luaL_checkudata(L, 4, HANDLE_METATABLE);
  int pattern = 0;
  if (!lua_isnoneornil(L, 5)) {
    luaL_checktype(L, 5, LUA_TTABLE);
    lua_pushnil(L);
    while (lua_next(L, 5) != 0) {
      consume_budget(L, 1);
      size_t length;
      const char *key = lua_type(L, -2) == LUA_TSTRING ? lua_tolstring(L, -2, &length) : NULL;
      if (key == NULL || length != 7 || memcmp(key, "pattern", 7) != 0 ||
          lua_type(L, -1) != LUA_TBOOLEAN)
        return luaL_error(L, "Invalid property transfer option.");
      pattern = lua_toboolean(L, -1);
      lua_pop(L, 1);
    }
  }
  tinymire_lua *state = get_state(L);
  if (state->property_transfer == NULL) return luaL_error(L, "Property transfers are unavailable.");
  int64_t count = 0;
  consume_budget(L, 1);
  int status = state->property_transfer(state->property_transfer_userdata, move, pattern,
      source->uuid, UUID_LENGTH, destination->uuid, UUID_LENGTH,
      source_path, source_length, destination_path, destination_length, &count);
  consume_budget(L, 1);
  if (status == TINYMIRE_PROPERTY_DENIED) return luaL_error(L, "Property access denied.");
  if (status == TINYMIRE_PROPERTY_MISSING) return luaL_error(L, "Source property does not exist.");
  if (status == TINYMIRE_PROPERTY_CONFLICT) return luaL_error(L, "Property transfer conflict.");
  if (status == TINYMIRE_PROPERTY_LIMIT) return luaL_error(L, "Property transfer limit exceeded.");
  if (status == TINYMIRE_PROPERTY_INVALID) return luaL_error(L, "Invalid property transfer.");
  if (status != TINYMIRE_PROPERTY_FOUND || count < 0 || count > 4096)
    return luaL_error(L, "Unable to transfer properties.");
  lua_pushinteger(L, (lua_Integer)count);
  return 1;
}

static int property_copy(lua_State *L) { return property_transfer(L, 0); }
static int property_move(lua_State *L) { return property_transfer(L, 1); }

static int property_directory(lua_State *L, int operation) {
  ObjectHandle *handle = luaL_checkudata(L, 1, HANDLE_METATABLE);
  luaL_checktype(L, 2, LUA_TSTRING);
  size_t path_length, pattern_length = 0;
  const char *path = lua_tolstring(L, 2, &path_length);
  luaL_argcheck(L, path_length <= PATH_LIMIT, 2, "property path is too long");
  const char *pattern = "";
  if (operation == TINYMIRE_DIRECTORY_LIST) {
    if (lua_isnoneornil(L, 3)) {
      pattern = "*";
      pattern_length = 1;
    } else {
      luaL_checktype(L, 3, LUA_TSTRING);
      pattern = lua_tolstring(L, 3, &pattern_length);
      luaL_argcheck(L, pattern_length <= PATH_LIMIT, 3, "property pattern is too long");
    }
  }
  tinymire_lua *state = get_state(L);
  if (state->property_directory == NULL) return luaL_error(L, "Property queries are unavailable.");
  struct tinymire_lua_module result = {0};
  consume_budget(L, 1);
  int status = state->property_directory(state->property_directory_userdata, operation,
      handle->uuid, UUID_LENGTH, path, path_length, pattern, pattern_length, &result);
  consume_budget(L, 1);
  if (status == TINYMIRE_PROPERTY_DENIED) return luaL_error(L, "Property access denied.");
  if (status == TINYMIRE_PROPERTY_LIMIT) return luaL_error(L, "Property query limit exceeded.");
  if (operation == TINYMIRE_DIRECTORY_IS_DIR && status == TINYMIRE_PROPERTY_MISSING) {
    lua_pushboolean(L, 0);
    return 1;
  }
  if (status == TINYMIRE_PROPERTY_INVALID) return luaL_error(L, "Invalid property directory query.");
  if (status != TINYMIRE_PROPERTY_FOUND) return luaL_error(L, "Unable to query properties.");
  if (operation == TINYMIRE_DIRECTORY_IS_DIR) {
    lua_pushboolean(L, 1);
    return 1;
  }
  if (result.source == NULL || result.source_length > 256 * 1024 + 4 * 4096)
    return luaL_error(L, "Unable to query properties.");
  consume_budget(L, result.source_length);
  tinymire_property_new_array(L);
  size_t offset = 0;
  lua_Integer index = 1;
  while (offset < result.source_length) {
    if (result.source_length - offset < 4 || index > 4096) return luaL_error(L, "Unable to query properties.");
    const unsigned char *bytes = (const unsigned char *)result.source + offset;
    size_t length = ((size_t)bytes[0] << 24) | ((size_t)bytes[1] << 16) |
                    ((size_t)bytes[2] << 8) | bytes[3];
    offset += 4;
    if (length > result.source_length - offset) return luaL_error(L, "Unable to query properties.");
    lua_pushlstring(L, result.source + offset, length);
    lua_rawseti(L, -2, index++);
    offset += length;
  }
  return 1;
}

static int property_is_dir(lua_State *L) { return property_directory(L, TINYMIRE_DIRECTORY_IS_DIR); }
static int property_find(lua_State *L) { return property_directory(L, TINYMIRE_DIRECTORY_FIND); }
static int property_list_dir(lua_State *L) { return property_directory(L, TINYMIRE_DIRECTORY_LIST); }

static int pronoun_operation(lua_State *L, int substitution) {
  ObjectHandle *handle = luaL_checkudata(L, 1, HANDLE_METATABLE);
  luaL_checktype(L, 2, LUA_TSTRING);
  size_t input_length;
  const char *input = lua_tolstring(L, 2, &input_length);
  luaL_argcheck(L, input_length <= PATH_LIMIT, 2, "pronoun input is too long");
  tinymire_lua *state = get_state(L);
  if (state->pronoun == NULL) return luaL_error(L, "Pronoun service is unavailable.");
  struct tinymire_lua_module result = {0};
  consume_budget(L, input_length + 1);
  int status = state->pronoun(state->pronoun_userdata, substitution,
      handle->uuid, UUID_LENGTH, input, input_length, &result);
  consume_budget(L, 1);
  if (status == TINYMIRE_PROPERTY_DENIED) return luaL_error(L, "Pronoun access denied.");
  if (status == TINYMIRE_PROPERTY_LIMIT) return luaL_error(L, "Pronoun limit exceeded.");
  if (status == TINYMIRE_PROPERTY_INVALID) return luaL_error(L, "Invalid pronoun input or configuration.");
  if (status != TINYMIRE_PROPERTY_FOUND || result.source == NULL || result.source_length > PATH_LIMIT)
    return luaL_error(L, "Unable to resolve pronouns.");
  consume_budget(L, result.source_length);
  lua_pushlstring(L, result.source, result.source_length);
  return 1;
}

static int object_pronoun(lua_State *L) { return pronoun_operation(L, 0); }
static int object_pronoun_sub(lua_State *L) { return pronoun_operation(L, 1); }

static int object_information(lua_State *L) {
  ObjectHandle *handle = luaL_checkudata(L, 1, HANDLE_METATABLE);
  tinymire_lua *state = get_state(L);
  if (state->object_reader == NULL) return luaL_error(L, "Object information is unavailable.");
  struct tinymire_lua_property result = {0};
  consume_budget(L, 1);
  int status = state->object_reader(state->object_userdata, (int)lua_tointeger(L, lua_upvalueindex(1)),
      handle->uuid, UUID_LENGTH, "", 0, &result);
  consume_budget(L, 1);
  if (status == TINYMIRE_PROPERTY_MISSING) {
    lua_pushnil(L);
    return 1;
  }
  if (status == TINYMIRE_PROPERTY_DENIED) return luaL_error(L, "Object access denied.");
  if (status == TINYMIRE_PROPERTY_LIMIT) return luaL_error(L, "Object information limit exceeded.");
  if (status != TINYMIRE_PROPERTY_FOUND || result.type == NULL || result.value == NULL ||
      result.type_length > TYPE_LIMIT || result.value_length > 256 * 1024)
    return luaL_error(L, "Unable to read object information.");
  consume_budget(L, result.value_length);
  tinymire_property_push(L, result.type, result.type_length, result.value, result.value_length);
  return 1;
}

static void push_object_operation(lua_State *L, int operation) {
  lua_pushinteger(L, operation);
  lua_pushcclosure(L, object_information, 1);
}

static int handle_index(lua_State *L) {
  ObjectHandle *handle = luaL_checkudata(L, 1, HANDLE_METATABLE);
  size_t length;
  const char *key = luaL_checklstring(L, 2, &length);
  if (length == 2 && memcmp(key, "id", 2) == 0)
    lua_pushlstring(L, handle->uuid, UUID_LENGTH);
  else if (length == 4 && memcmp(key, "name", 4) == 0)
    push_object_operation(L, TINYMIRE_OBJECT_NAME);
  else if (length == 4 && memcmp(key, "type", 4) == 0)
    push_object_operation(L, TINYMIRE_OBJECT_TYPE);
  else if (length == 5 && memcmp(key, "dbref", 5) == 0)
    push_object_operation(L, TINYMIRE_OBJECT_DBREF);
  else if (length == 5 && memcmp(key, "owner", 5) == 0)
    push_object_operation(L, TINYMIRE_OBJECT_OWNER);
  else if (length == 8 && memcmp(key, "location", 8) == 0)
    push_object_operation(L, TINYMIRE_OBJECT_LOCATION);
  else if (length == 8 && memcmp(key, "contents", 8) == 0)
    push_object_operation(L, TINYMIRE_OBJECT_CONTENTS);
  else if (length == 5 && memcmp(key, "exits", 5) == 0)
    push_object_operation(L, TINYMIRE_OBJECT_EXITS);
  else if (length == 5 && memcmp(key, "flags", 5) == 0)
    push_object_operation(L, TINYMIRE_OBJECT_FLAGS);
  else if (length == 12 && memcmp(key, "destinations", 12) == 0)
    push_object_operation(L, TINYMIRE_OBJECT_DESTINATIONS);
  else if (length == 4 && memcmp(key, "home", 4) == 0)
    push_object_operation(L, TINYMIRE_OBJECT_HOME);
  else if (length == 7 && memcmp(key, "drop_to", 7) == 0)
    push_object_operation(L, TINYMIRE_OBJECT_DROP_TO);
  else if (length == 7 && memcmp(key, "unparse", 7) == 0)
    push_object_operation(L, TINYMIRE_OBJECT_UNPARSE);
  else if (length == 9 && memcmp(key, "prop_read", 9) == 0)
    lua_pushcfunction(L, read_property);
  else if (length == 8 && memcmp(key, "prop_env", 8) == 0)
    lua_pushcfunction(L, read_environment_property);
  else if (length == 9 && memcmp(key, "prop_type", 9) == 0)
    lua_pushcfunction(L, property_type);
  else if (length == 11 && memcmp(key, "prop_exists", 11) == 0)
    lua_pushcfunction(L, property_exists);
  else if (length == 13 && memcmp(key, "prop_can_read", 13) == 0)
    lua_pushcfunction(L, property_can_read);
  else if (length == 14 && memcmp(key, "prop_can_write", 14) == 0)
    lua_pushcfunction(L, property_can_write);
  else if (length == 10 && memcmp(key, "prop_write", 10) == 0)
    lua_pushcfunction(L, property_write);
  else if (length == 11 && memcmp(key, "prop_delete", 11) == 0)
    lua_pushcfunction(L, property_delete);
  else if (length == 16 && memcmp(key, "prop_delete_tree", 16) == 0)
    lua_pushcfunction(L, property_delete_tree);
  else if (length == 14 && memcmp(key, "prop_increment", 14) == 0)
    lua_pushcfunction(L, property_increment);
  else if (length == 17 && memcmp(key, "prop_array_append", 17) == 0)
    lua_pushcfunction(L, property_array_append);
  else if (length == 9 && memcmp(key, "prop_copy", 9) == 0)
    lua_pushcfunction(L, property_copy);
  else if (length == 9 && memcmp(key, "prop_move", 9) == 0)
    lua_pushcfunction(L, property_move);
  else if (length == 11 && memcmp(key, "prop_is_dir", 11) == 0)
    lua_pushcfunction(L, property_is_dir);
  else if (length == 9 && memcmp(key, "prop_find", 9) == 0)
    lua_pushcfunction(L, property_find);
  else if (length == 13 && memcmp(key, "prop_list_dir", 13) == 0)
    lua_pushcfunction(L, property_list_dir);
  else if (length == 7 && memcmp(key, "pronoun", 7) == 0)
    lua_pushcfunction(L, object_pronoun);
  else if (length == 11 && memcmp(key, "pronoun_sub", 11) == 0)
    lua_pushcfunction(L, object_pronoun_sub);
  else
    lua_pushnil(L);
  return 1;
}

static int valid_uuid(const char *uuid, size_t length) {
  int valid = length == UUID_LENGTH;
  for (size_t i = 0; valid && i < UUID_LENGTH; i++) {
    unsigned char c = (unsigned char)uuid[i];
    if (i == 8 || i == 13 || i == 18 || i == 23)
      valid = c == '-';
    else
      valid = (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F');
  }
  return valid;
}

static int close_module_guard(lua_State *L) {
  ModuleGuard *guard = lua_touserdata(L, 1);
  if (!guard->loaded) {
    lua_getiuservalue(L, 1, 1);
    lua_getiuservalue(L, 1, 2);
    lua_pushnil(L);
    lua_rawset(L, -3);
  }
  return 0;
}

static int require_module(lua_State *L) {
  luaL_checktype(L, 1, LUA_TSTRING);
  size_t length;
  const char *name = lua_tolstring(L, 1, &length);
  char uuid[UUID_LENGTH + 1];
  if (length > 1 && name[0] == '$') {
    tinymire_lua *state = get_state(L);
    if (length > PATH_LIMIT || state->matcher == NULL)
      return luaL_error(L, "Lua library unavailable.");
    consume_budget(L, 1);
    int status = state->matcher(state->matcher_userdata, 1, name + 1, length - 1, NULL, 0, 0, uuid);
    consume_budget(L, 1);
    if (status == 1) return luaL_error(L, "Lua library unavailable.");
    if (status != 0 || !valid_uuid(uuid, UUID_LENGTH))
      return luaL_error(L, "Unable to resolve Lua library.");
  } else {
    luaL_argcheck(L, valid_uuid(name, length), 1, "library must be a canonical UUID or registered name");
    for (size_t i = 0; i < UUID_LENGTH; i++)
      uuid[i] = name[i] >= 'A' && name[i] <= 'F' ? (char)(name[i] + ('a' - 'A')) : name[i];
  }
  uuid[UUID_LENGTH] = '\0';

  lua_settop(L, 1);
  lua_rawgetp(L, LUA_REGISTRYINDEX, &module_cache_key);
  lua_pushlstring(L, uuid, UUID_LENGTH);
  lua_rawget(L, 2);
  if (lua_type(L, -1) == LUA_TLIGHTUSERDATA && lua_touserdata(L, -1) == &module_loading_key)
    return luaL_error(L, "Cyclic Lua library require.");
  if (!lua_isnil(L, -1))
    return 1;
  lua_pop(L, 1);

  tinymire_lua *state = get_state(L);
  consume_budget(L, 1);
  struct tinymire_lua_module module = {0};
  int status = state->module_reader(state->module_userdata, uuid, UUID_LENGTH, &module);
  consume_budget(L, 1);
  if (status == TINYMIRE_MODULE_UNAVAILABLE)
    return luaL_error(L, "Lua library unavailable.");
  if (status != TINYMIRE_MODULE_FOUND || module.source == NULL
      || module.source_length > MODULE_SOURCE_LIMIT)
    return luaL_error(L, "Unable to load Lua library.");

  ModuleGuard *guard = lua_newuserdatauv(L, sizeof(*guard), 2);
  guard->loaded = 0;
  luaL_setmetatable(L, MODULE_GUARD_METATABLE);
  lua_pushvalue(L, 2);
  lua_setiuservalue(L, 3, 1);
  lua_pushlstring(L, uuid, UUID_LENGTH);
  lua_setiuservalue(L, 3, 2);
  /* Clear the loading marker on unwind without hiding library frames in a pcall. */
  lua_toclose(L, 3);
  lua_getiuservalue(L, 3, 2);
  lua_pushlightuserdata(L, &module_loading_key);
  lua_rawset(L, 2);
  char chunk[UUID_LENGTH + 10];
  memcpy(chunk, "@library:", 9);
  memcpy(chunk + 9, uuid, UUID_LENGTH + 1);
  status = luaL_loadbufferx(L, module.source, module.source_length, chunk, "t");
  if (status != LUA_OK) return lua_error(L);
  lua_getiuservalue(L, 3, 2);
  lua_call(L, 1, 1);
  if (lua_isnil(L, -1)) {
    lua_pop(L, 1);
    lua_pushboolean(L, 1);
  }
  lua_getiuservalue(L, 3, 2);
  lua_pushvalue(L, -2);
  lua_rawset(L, 2);
  guard->loaded = 1;
  lua_closeslot(L, 3);
  return 1;
}

static int world_object(lua_State *L) {
  luaL_checkudata(L, 1, WORLD_METATABLE);
  luaL_checktype(L, 2, LUA_TSTRING);
  size_t length;
  const char *uuid = lua_tolstring(L, 2, &length);
  luaL_argcheck(L, valid_uuid(uuid, length), 2, "target must be a canonical UUID");
  ObjectHandle *handle = lua_newuserdatauv(L, sizeof(*handle), 0);
  for (size_t i = 0; i < UUID_LENGTH; i++)
    handle->uuid[i] = uuid[i] >= 'A' && uuid[i] <= 'F' ? (char)(uuid[i] + 'a' - 'A') : uuid[i];
  luaL_setmetatable(L, HANDLE_METATABLE);
  return 1;
}

static int world_match_impl(lua_State *L, int types, int origin_index) {
  luaL_checkudata(L, 1, WORLD_METATABLE);
  size_t length;
  const char *name = luaL_checklstring(L, 2, &length);
  luaL_argcheck(L, length <= PATH_LIMIT, 2, "match input is too long");
  size_t origin_length = 0;
  const char *origin = NULL;
  if (!lua_isnoneornil(L, origin_index)) {
    origin = luaL_checklstring(L, origin_index, &origin_length);
    luaL_argcheck(L, valid_uuid(origin, origin_length), origin_index, "origin must be a canonical UUID");
  }
  tinymire_lua *state = get_state(L);
  if (state->matcher == NULL) return luaL_error(L, "Object matching is unavailable.");
  char uuid[UUID_LENGTH];
  consume_budget(L, 1);
  int status = state->matcher(state->matcher_userdata, 0, name, length, origin, origin_length, types, uuid);
  consume_budget(L, 1);
  if (status == 1 || status == 2) {
    lua_pushnil(L);
    lua_pushstring(L, status == 1 ? "notFound" : "ambiguous");
    return 2;
  }
  if (status == 4) return luaL_error(L, "Match origin access denied.");
  if (status != 0 || !valid_uuid(uuid, UUID_LENGTH))
    return luaL_error(L, "Unable to match object.");
  tinymire_property_push(L, "REFERENCE", 9, uuid, UUID_LENGTH);
  return 1;
}

static int world_match(lua_State *L) {
  return world_match_impl(L, 0, 3);
}

static int world_match_filtered(lua_State *L) {
  luaL_checkudata(L, 1, WORLD_METATABLE);
  luaL_checktype(L, 3, LUA_TTABLE);
  lua_Unsigned length = lua_rawlen(L, 3);
  luaL_argcheck(L, length > 0, 3, "types must be a nonempty dense array");
  lua_Unsigned count = 0;
  int types = 0;
  lua_pushnil(L);
  while (lua_next(L, 3) != 0) {
    consume_budget(L, 1);
    luaL_argcheck(L, lua_isinteger(L, -2) && lua_tointeger(L, -2) > 0
        && (lua_Unsigned)lua_tointeger(L, -2) <= length, 3, "types must be a nonempty dense array");
    luaL_argcheck(L, lua_type(L, -1) == LUA_TSTRING, 3, "object types must be strings");
    size_t name_length;
    const char *name = lua_tolstring(L, -1, &name_length);
    if (name_length == 4 && memcmp(name, "ROOM", 4) == 0) types |= TINYMIRE_MATCH_ROOM;
    else if (name_length == 7 && memcmp(name, "PERSONA", 7) == 0) types |= TINYMIRE_MATCH_PERSONA;
    else if (name_length == 4 && memcmp(name, "EXIT", 4) == 0) types |= TINYMIRE_MATCH_EXIT;
    else if (name_length == 5 && memcmp(name, "THING", 5) == 0) types |= TINYMIRE_MATCH_THING;
    else if (name_length == 6 && memcmp(name, "SCRIPT", 6) == 0) types |= TINYMIRE_MATCH_SCRIPT;
    else if (name_length == 5 && memcmp(name, "GROUP", 5) == 0) types |= TINYMIRE_MATCH_GROUP;
    else return luaL_argerror(L, 3, "unknown object type");
    count++;
    lua_pop(L, 1);
  }
  luaL_argcheck(L, count == length, 3, "types must be a nonempty dense array");
  return world_match_impl(L, types, 4);
}

static int world_index(lua_State *L) {
  luaL_checkudata(L, 1, WORLD_METATABLE);
  size_t length;
  const char *key = luaL_checklstring(L, 2, &length);
  if (length == 6 && memcmp(key, "object", 6) == 0)
    lua_pushcfunction(L, world_object);
  else if (length == 5 && memcmp(key, "match", 5) == 0)
    lua_pushcfunction(L, world_match);
  else if (length == 14 && memcmp(key, "match_filtered", 14) == 0)
    lua_pushcfunction(L, world_match_filtered);
  else if (length == 5 && memcmp(key, "array", 5) == 0)
    lua_pushcfunction(L, tinymire_property_array);
  else if (length == 10 && memcmp(key, "dictionary", 10) == 0)
    lua_pushcfunction(L, tinymire_property_dictionary);
  else if (length == 4 && memcmp(key, "null", 4) == 0)
    tinymire_property_null(L);
  else
    lua_pushnil(L);
  return 1;
}

static int context_field_status(tinymire_lua *state, const char *path, size_t length, int *group) {
  int status = -1;
  *group = 0;
  for (size_t i = 0; i < state->context_count; i++) {
    const struct tinymire_context_field *field = &state->context_fields[i];
    size_t field_length = strlen(field->path);
    if (field_length == length && memcmp(field->path, path, length) == 0)
      return field->status;
    if (field_length > length && memcmp(field->path, path, length) == 0
        && field->path[length] == '.') {
      *group = 1;
      if (field->status == TINYMIRE_CONTEXT_AVAILABLE) return TINYMIRE_CONTEXT_AVAILABLE;
      if (field->status > status) status = field->status;
    }
  }
  return status;
}

static int context_status(lua_State *L) {
  luaL_checkudata(L, 1, CONTEXT_METATABLE);
  size_t length;
  const char *path = luaL_checklstring(L, 2, &length);
  int group;
  int status = context_field_status(get_state(L), path, length, &group);
  static const char *names[] = {"available", "notApplicable", "unavailable", "withheld"};
  if (status < 0 || status > TINYMIRE_CONTEXT_WITHHELD)
    return luaL_error(L, "Unknown context field.");
  lua_pushstring(L, names[status]);
  return 1;
}

static void push_context_node(lua_State *L, const char *path, size_t length) {
  ContextNode *node = lua_newuserdatauv(L, sizeof(*node) + length + 1, 0);
  node->length = length;
  memcpy(node->path, path, length);
  node->path[length] = '\0';
  luaL_setmetatable(L, CONTEXT_METATABLE);
}

static int context_index(lua_State *L) {
  ContextNode *node = luaL_checkudata(L, 1, CONTEXT_METATABLE);
  size_t length;
  const char *key = luaL_checklstring(L, 2, &length);
  if (node->length == 0 && length == 6 && memcmp(key, "status", 6) == 0) {
    lua_pushcfunction(L, context_status);
    return 1;
  }
  if (length == 0 || node->length + length + 1 > 256 || memchr(key, '.', length) != NULL) {
    return luaL_error(L, "Unknown context field.");
  }
  char path[258];
  memcpy(path, node->path, node->length);
  size_t prefix = node->length;
  if (prefix != 0) path[prefix++] = '.';
  memcpy(path + prefix, key, length);
  size_t path_length = prefix + length;
  tinymire_lua *state = get_state(L);
  int group;
  int status = context_field_status(state, path, path_length, &group);
  if (status < 0) return luaL_error(L, "Unknown context field.");
  if (status != TINYMIRE_CONTEXT_AVAILABLE) {
    lua_pushnil(L);
    return 1;
  }
  if (group) {
    push_context_node(L, path, path_length);
    return 1;
  }
  for (size_t i = 0; i < state->context_count; i++) {
    const struct tinymire_context_field *field = &state->context_fields[i];
    if (strlen(field->path) != path_length || memcmp(field->path, path, path_length) != 0) continue;
    if (field->type == TINYMIRE_CONTEXT_HANDLE) {
      ObjectHandle *handle = lua_newuserdatauv(L, sizeof(*handle), 0);
      memcpy(handle->uuid, field->value, UUID_LENGTH);
      luaL_setmetatable(L, HANDLE_METATABLE);
    } else if (field->type == TINYMIRE_CONTEXT_BOOLEAN) {
      lua_pushboolean(L, field->value[0] == '1');
    } else {
      lua_pushlstring(L, field->value, field->value_length);
    }
    return 1;
  }
  return luaL_error(L, "Invalid context field.");
}

static void add_metatable(lua_State *L, const char *name, lua_CFunction index) {
  luaL_newmetatable(L, name);
  lua_pushcfunction(L, index);
  lua_setfield(L, -2, "__index");
  lua_pushliteral(L, "protected");
  lua_setfield(L, -2, "__metatable");
  lua_pop(L, 1);
}

static void remove_global(lua_State *L, const char *name) {
  lua_pushnil(L);
  lua_setglobal(L, name);
}

static void open_library(lua_State *L, const char *name, lua_CFunction open) {
  luaL_requiref(L, name, open, 1);
  lua_pop(L, 1);
}

static void wrap_operation(lua_State *L, const char *name, lua_CFunction wrapper) {
  lua_getfield(L, -1, name);
  lua_pushcclosure(L, wrapper, 1);
  lua_setfield(L, -2, name);
}

static void wrap_table_operation(lua_State *L, const char *name, lua_CFunction wrapper, int operation) {
  lua_getfield(L, -1, name);
  lua_pushinteger(L, operation);
  lua_pushcclosure(L, wrapper, 2);
  lua_setfield(L, -2, name);
}

static int initialize(lua_State *L) {
  open_library(L, LUA_GNAME, luaopen_base);
  open_library(L, LUA_STRLIBNAME, luaopen_string);
  open_library(L, LUA_MATHLIBNAME, luaopen_math);
  open_library(L, LUA_TABLIBNAME, luaopen_table);
  remove_global(L, "dofile");
  remove_global(L, "loadfile");
  remove_global(L, "load");
  remove_global(L, "collectgarbage");
  remove_global(L, "warn");
  remove_global(L, "setmetatable");
  lua_pushcfunction(L, script_print);
  lua_setglobal(L, "print");
  lua_pushcfunction(L, script_read);
  lua_setglobal(L, "read");
  if (get_state(L)->module_reader != NULL) {
    lua_newtable(L);
    lua_rawsetp(L, LUA_REGISTRYINDEX, &module_cache_key);
    luaL_newmetatable(L, MODULE_GUARD_METATABLE);
    lua_pushcfunction(L, close_module_guard);
    lua_setfield(L, -2, "__close");
    lua_pop(L, 1);
    lua_pushcfunction(L, require_module);
    lua_setglobal(L, "require");
  }
  lua_getglobal(L, LUA_STRLIBNAME);
  lua_pushnil(L);
  lua_setfield(L, -2, "dump");
  static const char *bounded[] = {"byte", "char", "format", "lower", "reverse",
                                  "sub", "upper", "pack", "packsize", "unpack", NULL};
  for (const char **name = bounded; *name != NULL; name++) {
    lua_getfield(L, -1, *name);
    lua_pushboolean(L, strcmp(*name, "byte") == 0 || strcmp(*name, "sub") == 0);
    lua_pushcclosure(L, bounded_string_operation, 2);
    lua_setfield(L, -2, *name);
  }
  wrap_operation(L, "rep", bounded_repeat);
  lua_pop(L, 1);
  lua_getglobal(L, LUA_TABLIBNAME);
  wrap_table_operation(L, "concat", bounded_table_range, TABLE_CONCAT);
  wrap_table_operation(L, "unpack", bounded_table_range, TABLE_UNPACK);
  wrap_table_operation(L, "move", bounded_table_range, TABLE_MOVE);
  wrap_table_operation(L, "insert", bounded_table_shift, 1);
  wrap_table_operation(L, "remove", bounded_table_shift, 0);
  wrap_operation(L, "create", bounded_table_create);
  wrap_operation(L, "pack", bounded_table_pack);
  wrap_operation(L, "sort", bounded_table_sort);
  lua_pop(L, 1);
  if (get_state(L)->property_reader != NULL) {
    add_metatable(L, WORLD_METATABLE, world_index);
    add_metatable(L, HANDLE_METATABLE, handle_index);
    tinymire_property_codec_init(L);
    (void)lua_newuserdatauv(L, 1, 0);
    luaL_setmetatable(L, WORLD_METATABLE);
    lua_setglobal(L, "world");
  }
  if (get_state(L)->context_fields != NULL) {
    add_metatable(L, CONTEXT_METATABLE, context_index);
    push_context_node(L, "", 0);
    lua_setglobal(L, "context");
  }
  return 0;
}

static int append_message(tinymire_lua *state, const char *text, size_t length) {
  if (length > MESSAGE_LIMIT - state->message_length) return 0;
  memcpy(state->message + state->message_length, text, length);
  state->message_length += length;
  return 1;
}

static void set_message(tinymire_lua *state, const char *message, size_t length) {
  state->message_length = 0;
  size_t copied = length > ERROR_LIMIT ? ERROR_LIMIT : length;
  append_message(state, message, copied);
  if (copied != length) {
    const char suffix[] = "\n[error message truncated]";
    append_message(state, suffix, sizeof(suffix) - 1);
  }
}

static const char *terminal_message(int status) {
  return status == TINYMIRE_LUA_MEMORY ? "Lua allocation failed"
      : status == TINYMIRE_LUA_BUDGET ? "Lua work budget exhausted"
      : status == TINYMIRE_LUA_CANCELLED ? "Lua execution cancelled"
      : status == TINYMIRE_LUA_OUTPUT_LIMIT ? "Lua output limit exceeded"
      : "Lua execution failed";
}

static int capture_traceback(lua_State *L) {
  /* Capture before Lua unwinds, without executing guest error-formatting code. */
  tinymire_lua *state = get_state(L);
  size_t length;
  const char *message;
  char value[128];
  if (state->terminal != TINYMIRE_LUA_OK) {
    message = terminal_message(state->terminal);
    length = strlen(message);
  } else if (lua_type(L, 1) == LUA_TSTRING) {
    message = lua_tolstring(L, 1, &length);
  } else {
    int type = lua_type(L, 1);
    if (type == LUA_TNUMBER) {
      if (lua_isinteger(L, 1))
        snprintf(value, sizeof(value), "%lld", (long long)lua_tointeger(L, 1));
      else
        snprintf(value, sizeof(value), "%.17g", (double)lua_tonumber(L, 1));
    } else if (type == LUA_TBOOLEAN) {
      snprintf(value, sizeof(value), "%s", lua_toboolean(L, 1) ? "true" : "false");
    } else {
      snprintf(value, sizeof(value), "(error object is a %s value)", lua_typename(L, type));
    }
    message = value;
    length = strlen(value);
  }
  set_message(state, message, length);
  const char header[] = "\nstack traceback:";
  append_message(state, header, sizeof(header) - 1);
  lua_Debug frame;
  int level = 1;
  while (lua_getstack(L, level++, &frame)) {
    if (!lua_getinfo(L, "nSl", &frame)) continue;
    char line[1024];
    int size = snprintf(line, sizeof(line), "\n  %s:%d: in %s%s%s%s",
        frame.short_src, frame.currentline, frame.name ? "function '" : frame.what,
        frame.name ? frame.name : "", frame.name ? "'" : "",
        frame.istailcall ? " (tail calls omitted)" : "");
    const char truncated[] = "\n  [stack traceback truncated]";
    if (size < 0 || (size_t)size >= sizeof(line)
        || (size_t)size > MESSAGE_LIMIT - state->message_length - sizeof(truncated)) {
      append_message(state, truncated, sizeof(truncated) - 1);
      break;
    }
    append_message(state, line, (size_t)size);
  }
  state->traceback_captured = 1;
  lua_pushvalue(L, 1);
  return 1;
}

static int finish(tinymire_lua *state, int lua_status, int traceback) {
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
  if (state->traceback_captured && status != TINYMIRE_LUA_MEMORY
      && status != TINYMIRE_LUA_CANCELLED) {
    return status;
  }
  if (status == TINYMIRE_LUA_ERROR && lua_type(state->lua, -1) == LUA_TSTRING) {
    size_t length;
    message = lua_tolstring(state->lua, -1, &length);
    set_message(state, message, length);
  } else {
    message = terminal_message(status);
    set_message(state, message, strlen(message));
  }
  if (traceback && status != TINYMIRE_LUA_CANCELLED) {
    const char unavailable[] = "\nstack traceback: unavailable";
    append_message(state, unavailable, sizeof(unavailable) - 1);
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

int tinymire_lua_set_property_reader_v2(tinymire_lua *state,
    tinymire_lua_property_reader reader, void *userdata) {
  if (state == NULL || state->ran || reader == NULL) return TINYMIRE_LUA_INVALID;
  state->property_reader = reader;
  state->property_userdata = userdata;
  return TINYMIRE_LUA_OK;
}

int tinymire_lua_set_object_reader(tinymire_lua *state,
    tinymire_lua_object_reader reader, void *userdata) {
  if (state == NULL || state->ran || reader == NULL) return TINYMIRE_LUA_INVALID;
  state->object_reader = reader;
  state->object_userdata = userdata;
  return TINYMIRE_LUA_OK;
}

int tinymire_lua_set_environment_reader(tinymire_lua *state,
    tinymire_lua_environment_reader reader, void *userdata) {
  if (state == NULL || state->ran || reader == NULL) return TINYMIRE_LUA_INVALID;
  state->environment_reader = reader;
  state->environment_userdata = userdata;
  return TINYMIRE_LUA_OK;
}

int tinymire_lua_set_property_writer(tinymire_lua *state,
    tinymire_lua_property_writer writer, void *userdata) {
  if (state == NULL || state->ran || writer == NULL) return TINYMIRE_LUA_INVALID;
  state->property_writer = writer;
  state->property_writer_userdata = userdata;
  return TINYMIRE_LUA_OK;
}

int tinymire_lua_set_property_atomic(tinymire_lua *state,
    tinymire_lua_property_atomic atomic, void *userdata) {
  if (state == NULL || state->ran || atomic == NULL) return TINYMIRE_LUA_INVALID;
  state->property_atomic = atomic;
  state->property_atomic_userdata = userdata;
  return TINYMIRE_LUA_OK;
}

int tinymire_lua_set_property_transfer(tinymire_lua *state,
    tinymire_lua_property_transfer transfer, void *userdata) {
  if (state == NULL || state->ran || transfer == NULL) return TINYMIRE_LUA_INVALID;
  state->property_transfer = transfer;
  state->property_transfer_userdata = userdata;
  return TINYMIRE_LUA_OK;
}

int tinymire_lua_set_property_directory(tinymire_lua *state,
    tinymire_lua_property_directory directory, void *userdata) {
  if (state == NULL || state->ran || directory == NULL) return TINYMIRE_LUA_INVALID;
  state->property_directory = directory;
  state->property_directory_userdata = userdata;
  return TINYMIRE_LUA_OK;
}

int tinymire_lua_set_pronoun(tinymire_lua *state,
    tinymire_lua_pronoun pronoun, void *userdata) {
  if (state == NULL || state->ran || pronoun == NULL) return TINYMIRE_LUA_INVALID;
  state->pronoun = pronoun;
  state->pronoun_userdata = userdata;
  return TINYMIRE_LUA_OK;
}

int tinymire_lua_set_module_reader(tinymire_lua *state,
    tinymire_lua_module_reader reader, void *userdata) {
  if (state == NULL || state->ran || reader == NULL) return TINYMIRE_LUA_INVALID;
  state->module_reader = reader;
  state->module_userdata = userdata;
  return TINYMIRE_LUA_OK;
}

int tinymire_lua_set_matcher_v3(tinymire_lua *state,
    tinymire_lua_matcher matcher, void *userdata) {
  if (state == NULL || state->ran || matcher == NULL) return TINYMIRE_LUA_INVALID;
  state->matcher = matcher;
  state->matcher_userdata = userdata;
  return TINYMIRE_LUA_OK;
}

int tinymire_lua_set_input_reader(tinymire_lua *state,
    tinymire_lua_input_reader reader, void *userdata) {
  if (state == NULL || state->ran || reader == NULL) return TINYMIRE_LUA_INVALID;
  state->input_reader = reader;
  state->input_userdata = userdata;
  return TINYMIRE_LUA_OK;
}

int tinymire_lua_set_context(tinymire_lua *state,
    const struct tinymire_context_field *fields, size_t count) {
  if (state == NULL || state->ran || fields == NULL || count == 0
      || count > 128 || state->property_reader == NULL) return TINYMIRE_LUA_INVALID;
  for (size_t i = 0; i < count; i++) {
    const struct tinymire_context_field *field = &fields[i];
    if (field->path == NULL || field->path[0] == '\0'
        || strlen(field->path) > 256 || field->type < TINYMIRE_CONTEXT_STRING
        || field->type > TINYMIRE_CONTEXT_BOOLEAN || field->status < TINYMIRE_CONTEXT_AVAILABLE
        || field->status > TINYMIRE_CONTEXT_WITHHELD
        || (field->status == TINYMIRE_CONTEXT_AVAILABLE && field->value == NULL)
        || (field->status == TINYMIRE_CONTEXT_AVAILABLE && field->type == TINYMIRE_CONTEXT_HANDLE
            && field->value_length != UUID_LENGTH)
        || (field->status == TINYMIRE_CONTEXT_AVAILABLE && field->type == TINYMIRE_CONTEXT_BOOLEAN
            && (field->value_length != 1 || (field->value[0] != '0' && field->value[0] != '1'))))
      return TINYMIRE_LUA_INVALID;
    for (size_t j = 0; j < i; j++) {
      if (strcmp(field->path, fields[j].path) == 0) return TINYMIRE_LUA_INVALID;
    }
  }
  state->context_fields = fields;
  state->context_count = count;
  return TINYMIRE_LUA_OK;
}

int tinymire_lua_run_v2(tinymire_lua *state, const char *source, size_t length) {
  if (state == NULL || source == NULL || state->ran) return TINYMIRE_LUA_INVALID;
  state->ran = 1;
  if (atomic_load(&state->cancelled)) return finish(state, LUA_OK, 1);
  lua_State *L = state->lua;
  lua_sethook(L, budget_hook, LUA_MASKCOUNT, HOOK_INTERVAL);
  lua_pushcfunction(L, initialize);
  int status = lua_pcall(L, 0, 0, 0);
  if (status == LUA_OK && !atomic_load(&state->cancelled))
    status = luaL_loadbufferx(L, source, length, "=script", "t");
  if (status == LUA_OK && !atomic_load(&state->cancelled)) {
    lua_pushcfunction(L, capture_traceback);
    lua_insert(L, -2);
    status = lua_pcall(L, 0, 0, lua_gettop(L) - 1);
  }
  return finish(state, status, 1);
}

int tinymire_lua_compile(tinymire_lua *state, const char *source, size_t length) {
  if (state == NULL || source == NULL || state->ran) return TINYMIRE_LUA_INVALID;
  state->ran = 1;
  if (atomic_load(&state->cancelled)) return finish(state, LUA_OK, 0);
  int status = luaL_loadbufferx(state->lua, source, length, "=script", "t");
  return finish(state, status, 0);
}

int tinymire_lua_run(tinymire_lua *state, const char *source, size_t length) {
  return tinymire_lua_run_v2(state, source, length);
}

void tinymire_lua_cancel(tinymire_lua *state) {
  if (state != NULL) atomic_store(&state->cancelled, 1);
}

const char *tinymire_lua_output(const tinymire_lua *state, size_t *length) {
  if (state == NULL || length == NULL) return NULL;
  *length = state->output_length - state->output_delivered;
  return state->output + state->output_delivered;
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
