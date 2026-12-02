#include "shim.h"

#include <stdatomic.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>

#include "lua.h"
#include "lauxlib.h"
#include "lualib.h"

#define OUTPUT_LIMIT (16 * 1024)
#define MESSAGE_LIMIT 1024
#define HOOK_INTERVAL 1000
#define UUID_LENGTH 36
#define PATH_LIMIT (64 * 1024)
#define TYPE_LIMIT 32
#define WORLD_METATABLE "tinymire.world"
#define HANDLE_METATABLE "tinymire.handle"
#define PROPERTY_METATABLE "tinymire.property"
#define CONTEXT_METATABLE "tinymire.context"

typedef struct {
  char uuid[UUID_LENGTH];
} ObjectHandle;

typedef struct {
  size_t type_length;
  size_t value_length;
  char data[];
} Property;

typedef struct {
  size_t length;
  char path[];
} ContextNode;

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
  const struct tinymire_context_field *context_fields;
  size_t context_count;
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

static int property_index(lua_State *L) {
  Property *property = luaL_checkudata(L, 1, PROPERTY_METATABLE);
  size_t length;
  const char *key = luaL_checklstring(L, 2, &length);
  if (length == 4 && memcmp(key, "type", 4) == 0)
    lua_pushlstring(L, property->data, property->type_length);
  else if (length == 5 && memcmp(key, "value", 5) == 0)
    lua_pushlstring(L, property->data + property->type_length, property->value_length);
  else
    lua_pushnil(L);
  return 1;
}

static int read_property(lua_State *L) {
  ObjectHandle *handle = luaL_checkudata(L, 1, HANDLE_METATABLE);
  luaL_checktype(L, 2, LUA_TSTRING);
  size_t path_length;
  const char *path = lua_tolstring(L, 2, &path_length);
  luaL_argcheck(L, path_length <= PATH_LIMIT, 2, "property path is too long");
  tinymire_lua *state = get_state(L);
  consume_budget(L, 1);
  struct tinymire_lua_property result = {0};
  int status = state->property_reader(state->property_userdata, handle->uuid, UUID_LENGTH,
                                      path, path_length, &result);
  consume_budget(L, 1);
  if (status == TINYMIRE_PROPERTY_MISSING) {
    lua_pushnil(L);
    return 1;
  }
  if (status == TINYMIRE_PROPERTY_DENIED)
    return luaL_error(L, "Property access denied.");
  if (status != TINYMIRE_PROPERTY_FOUND || result.type == NULL || result.value == NULL
      || result.type_length > TYPE_LIMIT || result.value_length > state->memory_limit
      || result.type_length > state->memory_limit - result.value_length
      || result.value_length > SIZE_MAX - sizeof(Property) - result.type_length)
    return luaL_error(L, "Unable to read property.");
  Property *property = lua_newuserdatauv(L, sizeof(*property) + result.type_length + result.value_length, 0);
  property->type_length = result.type_length;
  property->value_length = result.value_length;
  memcpy(property->data, result.type, result.type_length);
  memcpy(property->data + result.type_length, result.value, result.value_length);
  luaL_setmetatable(L, PROPERTY_METATABLE);
  return 1;
}

static int handle_index(lua_State *L) {
  luaL_checkudata(L, 1, HANDLE_METATABLE);
  size_t length;
  const char *key = luaL_checklstring(L, 2, &length);
  if (length == 8 && memcmp(key, "property", 8) == 0)
    lua_pushcfunction(L, read_property);
  else
    lua_pushnil(L);
  return 1;
}

static int world_object(lua_State *L) {
  luaL_checkudata(L, 1, WORLD_METATABLE);
  luaL_checktype(L, 2, LUA_TSTRING);
  size_t length;
  const char *uuid = lua_tolstring(L, 2, &length);
  int valid = length == UUID_LENGTH;
  for (size_t i = 0; valid && i < UUID_LENGTH; i++) {
    unsigned char c = (unsigned char)uuid[i];
    if (i == 8 || i == 13 || i == 18 || i == 23)
      valid = c == '-';
    else
      valid = (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F');
  }
  luaL_argcheck(L, valid, 2, "target must be a canonical UUID");
  ObjectHandle *handle = lua_newuserdatauv(L, sizeof(*handle), 0);
  memcpy(handle->uuid, uuid, UUID_LENGTH);
  luaL_setmetatable(L, HANDLE_METATABLE);
  return 1;
}

static int world_index(lua_State *L) {
  luaL_checkudata(L, 1, WORLD_METATABLE);
  size_t length;
  const char *key = luaL_checklstring(L, 2, &length);
  if (length == 6 && memcmp(key, "object", 6) == 0)
    lua_pushcfunction(L, world_object);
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

static int initialize(lua_State *L) {
  open_library(L, LUA_GNAME, luaopen_base);
  open_library(L, LUA_STRLIBNAME, luaopen_string);
  open_library(L, LUA_MATHLIBNAME, luaopen_math);
  remove_global(L, "dofile");
  remove_global(L, "loadfile");
  remove_global(L, "load");
  remove_global(L, "collectgarbage");
  remove_global(L, "warn");
  remove_global(L, "setmetatable");
  lua_pushcfunction(L, script_print);
  lua_setglobal(L, "print");
  lua_getglobal(L, LUA_STRLIBNAME);
  static const char *removed[] = {"byte", "char", "dump", "format", "lower", "reverse",
                                  "sub", "upper", "pack", "packsize", "unpack", NULL};
  for (const char **name = removed; *name != NULL; name++) {
    lua_pushnil(L);
    lua_setfield(L, -2, *name);
  }
  lua_getfield(L, -1, "rep");
  lua_pushcclosure(L, bounded_repeat, 1);
  lua_setfield(L, -2, "rep");
  lua_pop(L, 1);
  lua_getglobal(L, LUA_MATHLIBNAME);
  lua_pushnil(L);
  lua_setfield(L, -2, "max");
  lua_pushnil(L);
  lua_setfield(L, -2, "min");
  lua_pop(L, 1);
  if (get_state(L)->property_reader != NULL) {
    add_metatable(L, WORLD_METATABLE, world_index);
    add_metatable(L, HANDLE_METATABLE, handle_index);
    add_metatable(L, PROPERTY_METATABLE, property_index);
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

int tinymire_lua_set_property_reader(tinymire_lua *state,
    tinymire_lua_property_reader reader, void *userdata) {
  if (state == NULL || state->ran || reader == NULL) return TINYMIRE_LUA_INVALID;
  state->property_reader = reader;
  state->property_userdata = userdata;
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
