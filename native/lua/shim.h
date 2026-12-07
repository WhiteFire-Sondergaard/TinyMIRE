#ifndef TINYMIRE_LUA_SHIM_H
#define TINYMIRE_LUA_SHIM_H

#include <stddef.h>
#include <stdint.h>

#if defined(__GNUC__)
#define TINYMIRE_LUA_API __attribute__((visibility("default")))
#else
#define TINYMIRE_LUA_API
#endif

typedef struct tinymire_lua tinymire_lua;

enum tinymire_lua_status {
  TINYMIRE_LUA_OK = 0,
  TINYMIRE_LUA_ERROR = 1,
  TINYMIRE_LUA_MEMORY = 2,
  TINYMIRE_LUA_BUDGET = 3,
  TINYMIRE_LUA_CANCELLED = 4,
  TINYMIRE_LUA_OUTPUT_LIMIT = 5,
  TINYMIRE_LUA_INVALID = 6
};

enum tinymire_lua_property_status {
  TINYMIRE_PROPERTY_FOUND = 0,
  TINYMIRE_PROPERTY_MISSING = 1,
  TINYMIRE_PROPERTY_DENIED = 2,
  TINYMIRE_PROPERTY_FAILED = 3,
  TINYMIRE_PROPERTY_LIMIT = 4,
  TINYMIRE_PROPERTY_INVALID = 5,
  TINYMIRE_PROPERTY_CONFLICT = 6
};

struct tinymire_lua_property {
  const char *type;
  size_t type_length;
  const char *value;
  size_t value_length;
};

struct tinymire_lua_environment_property {
  struct tinymire_lua_property property;
  const char *source;
  size_t source_length;
};

enum tinymire_lua_module_status {
  TINYMIRE_MODULE_FOUND = 0,
  TINYMIRE_MODULE_UNAVAILABLE = 1,
  TINYMIRE_MODULE_FAILED = 2
};

struct tinymire_lua_module {
  const char *source;
  size_t source_length;
};

struct tinymire_lua_input {
  const char *text;
  size_t length;
};

enum tinymire_context_type {
  TINYMIRE_CONTEXT_STRING = 0,
  TINYMIRE_CONTEXT_HANDLE = 1,
  TINYMIRE_CONTEXT_BOOLEAN = 2
};

enum tinymire_context_status {
  TINYMIRE_CONTEXT_AVAILABLE = 0,
  TINYMIRE_CONTEXT_NOT_APPLICABLE = 1,
  TINYMIRE_CONTEXT_UNAVAILABLE = 2,
  TINYMIRE_CONTEXT_WITHHELD = 3
};

struct tinymire_context_field {
  const char *path;
  const char *value;
  size_t value_length;
  int type;
  int status;
};

/*
 * Result spans must remain valid until the next callback or state close.
 * The callback must not throw, longjmp, or call Lua. Its arguments are
 * borrowed byte spans and must not be retained after it returns.
 */
/* metadata_only requests the type without fetching the property's value. */
typedef int (*tinymire_lua_property_reader)(void *userdata, int metadata_only,
    const char *uuid, size_t uuid_length, const char *path, size_t path_length,
    struct tinymire_lua_property *result);

enum tinymire_lua_object_operation {
  TINYMIRE_OBJECT_NAME, TINYMIRE_OBJECT_TYPE, TINYMIRE_OBJECT_DBREF,
  TINYMIRE_OBJECT_OWNER, TINYMIRE_OBJECT_LOCATION, TINYMIRE_OBJECT_CONTENTS,
  TINYMIRE_OBJECT_EXITS, TINYMIRE_OBJECT_FLAGS, TINYMIRE_OBJECT_DESTINATIONS,
  TINYMIRE_OBJECT_HOME, TINYMIRE_OBJECT_DROP_TO, TINYMIRE_OBJECT_UNPARSE
};

typedef int (*tinymire_lua_object_reader)(void *userdata, int operation,
    const char *uuid, size_t uuid_length, const char *reserved, size_t reserved_length,
    struct tinymire_lua_property *result);

typedef int (*tinymire_lua_environment_reader)(void *userdata, int reserved,
    const char *uuid, size_t uuid_length, const char *path, size_t path_length,
    struct tinymire_lua_environment_property *result);

enum tinymire_lua_property_operation {
  TINYMIRE_PROPERTY_CAN_WRITE = 0,
  TINYMIRE_PROPERTY_WRITE = 1,
  TINYMIRE_PROPERTY_DELETE = 2,
  TINYMIRE_PROPERTY_DELETE_TREE = 3
};

typedef int (*tinymire_lua_property_writer)(void *userdata, int operation,
    const char *uuid, size_t uuid_length, const char *path, size_t path_length,
    const char *type, size_t type_length, const char *value, size_t value_length);

enum tinymire_lua_atomic_operation {
  TINYMIRE_ATOMIC_INCREMENT = 0,
  TINYMIRE_ATOMIC_ARRAY_APPEND = 1
};

typedef int (*tinymire_lua_property_atomic)(void *userdata, int operation,
    const char *uuid, size_t uuid_length, const char *path, size_t path_length,
    const char *type, size_t type_length, const char *value, size_t value_length,
    struct tinymire_lua_property *result);

typedef int (*tinymire_lua_property_transfer)(void *userdata, int move, int pattern,
    const char *source, size_t source_length, const char *destination, size_t destination_length,
    const char *source_path, size_t source_path_length,
    const char *destination_path, size_t destination_path_length, int64_t *count);

enum tinymire_lua_directory_operation {
  TINYMIRE_DIRECTORY_IS_DIR = 0,
  TINYMIRE_DIRECTORY_FIND = 1,
  TINYMIRE_DIRECTORY_LIST = 2
};

/* Find/list results are big-endian 32-bit lengths followed by UTF-8 paths. */
typedef int (*tinymire_lua_property_directory)(void *userdata, int operation,
    const char *uuid, size_t uuid_length, const char *path, size_t path_length,
    const char *pattern, size_t pattern_length, struct tinymire_lua_module *result);

typedef int (*tinymire_lua_pronoun)(void *userdata, int substitution,
    const char *uuid, size_t uuid_length, const char *input, size_t input_length,
    struct tinymire_lua_module *result);

typedef int (*tinymire_lua_module_reader)(void *userdata,
    const char *uuid, size_t uuid_length, struct tinymire_lua_module *result);

enum tinymire_lua_match_type {
  TINYMIRE_MATCH_ROOM = 1,
  TINYMIRE_MATCH_PERSONA = 2,
  TINYMIRE_MATCH_EXIT = 4,
  TINYMIRE_MATCH_THING = 8,
  TINYMIRE_MATCH_SCRIPT = 16,
  TINYMIRE_MATCH_GROUP = 32
};

/* A zero type mask is unfiltered. Writes 36 UUID bytes on success.
 * Returns 0 found, 1 not found, 2 ambiguous, 3 failure, 4 denied. */
typedef int (*tinymire_lua_matcher)(void *userdata, int library,
    const char *name, size_t name_length, const char *origin, size_t origin_length,
    int types, char *uuid);

/* Return 0 for input, 1 for cancellation, or 2 for an input failure. */
typedef int (*tinymire_lua_input_reader)(void *userdata,
    const char *output, size_t output_length, struct tinymire_lua_input *result);

/*
 * Create, run or compile, read results and close on the same thread. A state
 * runs or compiles at most once. Only cancel is thread-safe; the caller must
 * keep the state alive until all concurrent cancel calls have returned. Output and message
 * are byte spans, not NUL-terminated strings, valid until close. The input
 * callback receives output accumulated since the previous read; output() only
 * returns the undelivered remainder. On failure, discard that remainder.
 */
TINYMIRE_LUA_API int tinymire_lua_create(size_t memory_limit, size_t work_budget,
                                         tinymire_lua **result);
TINYMIRE_LUA_API int tinymire_lua_set_property_reader_v2(tinymire_lua *state,
    tinymire_lua_property_reader reader, void *userdata);
TINYMIRE_LUA_API int tinymire_lua_set_object_reader(tinymire_lua *state,
    tinymire_lua_object_reader reader, void *userdata);
TINYMIRE_LUA_API int tinymire_lua_set_environment_reader(tinymire_lua *state,
    tinymire_lua_environment_reader reader, void *userdata);
TINYMIRE_LUA_API int tinymire_lua_set_property_writer(tinymire_lua *state,
    tinymire_lua_property_writer writer, void *userdata);
TINYMIRE_LUA_API int tinymire_lua_set_property_atomic(tinymire_lua *state,
    tinymire_lua_property_atomic atomic, void *userdata);
TINYMIRE_LUA_API int tinymire_lua_set_property_transfer(tinymire_lua *state,
    tinymire_lua_property_transfer transfer, void *userdata);
TINYMIRE_LUA_API int tinymire_lua_set_property_directory(tinymire_lua *state,
    tinymire_lua_property_directory directory, void *userdata);
TINYMIRE_LUA_API int tinymire_lua_set_pronoun(tinymire_lua *state,
    tinymire_lua_pronoun pronoun, void *userdata);
TINYMIRE_LUA_API int tinymire_lua_set_module_reader(tinymire_lua *state,
    tinymire_lua_module_reader reader, void *userdata);
TINYMIRE_LUA_API int tinymire_lua_set_matcher_v3(tinymire_lua *state,
    tinymire_lua_matcher matcher, void *userdata);
TINYMIRE_LUA_API int tinymire_lua_set_input_reader(tinymire_lua *state,
    tinymire_lua_input_reader reader, void *userdata);
/* Fields and their strings are borrowed and must remain valid until state close. */
TINYMIRE_LUA_API int tinymire_lua_set_context(tinymire_lua *state,
    const struct tinymire_context_field *fields, size_t count);
TINYMIRE_LUA_API int tinymire_lua_run(tinymire_lua *state, const char *source, size_t length);
TINYMIRE_LUA_API int tinymire_lua_run_v2(tinymire_lua *state, const char *source, size_t length);
TINYMIRE_LUA_API int tinymire_lua_compile(tinymire_lua *state, const char *source, size_t length);
TINYMIRE_LUA_API void tinymire_lua_cancel(tinymire_lua *state);
TINYMIRE_LUA_API const char *tinymire_lua_output(const tinymire_lua *state, size_t *length);
TINYMIRE_LUA_API const char *tinymire_lua_message(const tinymire_lua *state, size_t *length);
TINYMIRE_LUA_API void tinymire_lua_close(tinymire_lua *state);

#endif
