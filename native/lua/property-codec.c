#include "property-codec.h"

#include <math.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>

#include "lauxlib.h"

#define HANDLE_METATABLE "tinymire.handle"
#define ARRAY_METATABLE "tinymire.property.array"
#define DICT_METATABLE "tinymire.property.dictionary"
#define UUID_LENGTH 36
#define MAX_DEPTH 64

void tinymire_pattern_step(lua_State *L, size_t cost);
static char null_key;

static int valid_uuid(const char *s, size_t n) {
  if (n != UUID_LENGTH) return 0;
  for (size_t i = 0; i < n; i++) {
    char c = s[i];
    if (i == 8 || i == 13 || i == 18 || i == 23) {
      if (c != '-') return 0;
    } else if (!((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') ||
                 (c >= 'A' && c <= 'F'))) return 0;
  }
  return 1;
}

static void push_handle(lua_State *L, const char *s) {
  char *uuid = lua_newuserdatauv(L, UUID_LENGTH, 0);
  for (size_t i = 0; i < UUID_LENGTH; i++)
    uuid[i] = s[i] >= 'A' && s[i] <= 'F' ? (char)(s[i] + 'a' - 'A') : s[i];
  luaL_setmetatable(L, HANDLE_METATABLE);
}

void tinymire_property_null(lua_State *L) {
  lua_pushlightuserdata(L, &null_key);
}

void tinymire_property_new_array(lua_State *L) {
  lua_newtable(L);
  luaL_getmetatable(L, ARRAY_METATABLE);
  lua_setmetatable(L, -2);
}

static int table_tag(lua_State *L, int index) {
  if (!lua_getmetatable(L, index)) return 0;
  luaL_getmetatable(L, ARRAY_METATABLE);
  int array = lua_rawequal(L, -1, -2);
  lua_pop(L, 1);
  luaL_getmetatable(L, DICT_METATABLE);
  int dict = lua_rawequal(L, -1, -2);
  lua_pop(L, 2);
  return array ? 1 : dict ? 2 : -1;
}

static int tag_table(lua_State *L, const char *metatable, int tag) {
  luaL_checkudata(L, 1, "tinymire.world");
  if (lua_isnoneornil(L, 2)) lua_newtable(L);
  else {
    luaL_checktype(L, 2, LUA_TTABLE);
    int current = table_tag(L, 2);
    luaL_argcheck(L, current == 0 || current == tag, 2, "table has a different type");
    lua_pushvalue(L, 2);
  }
  luaL_getmetatable(L, metatable);
  lua_setmetatable(L, -2);
  return 1;
}

int tinymire_property_array(lua_State *L) { return tag_table(L, ARRAY_METATABLE, 1); }
int tinymire_property_dictionary(lua_State *L) { return tag_table(L, DICT_METATABLE, 2); }

void tinymire_property_codec_init(lua_State *L) {
  const char *names[] = {ARRAY_METATABLE, DICT_METATABLE};
  for (size_t i = 0; i < 2; i++) {
    luaL_newmetatable(L, names[i]);
    lua_pushliteral(L, "protected");
    lua_setfield(L, -2, "__metatable");
    lua_pop(L, 1);
  }
}

typedef struct {
  lua_State *L;
  const char *cursor;
  const char *end;
} Parser;

static void invalid(lua_State *L) {
  luaL_error(L, "Invalid or unsupported property value.");
}

static void whitespace(Parser *p) {
  while (p->cursor < p->end && (*p->cursor == ' ' || *p->cursor == '\n' ||
         *p->cursor == '\r' || *p->cursor == '\t')) p->cursor++;
}

static unsigned hex4(Parser *p) {
  unsigned value = 0;
  for (int i = 0; i < 4; i++) {
    if (p->cursor == p->end) invalid(p->L);
    char c = *p->cursor++;
    unsigned digit = c >= '0' && c <= '9' ? (unsigned)(c - '0') :
                     c >= 'a' && c <= 'f' ? (unsigned)(c - 'a' + 10) :
                     c >= 'A' && c <= 'F' ? (unsigned)(c - 'A' + 10) : 16;
    if (digit == 16) invalid(p->L);
    value = value * 16 + digit;
  }
  return value;
}

static void add_codepoint(luaL_Buffer *b, unsigned c) {
  if (c <= 0x7f) luaL_addchar(b, (char)c);
  else if (c <= 0x7ff) {
    luaL_addchar(b, (char)(0xc0 | (c >> 6)));
    luaL_addchar(b, (char)(0x80 | (c & 0x3f)));
  } else if (c <= 0xffff) {
    luaL_addchar(b, (char)(0xe0 | (c >> 12)));
    luaL_addchar(b, (char)(0x80 | ((c >> 6) & 0x3f)));
    luaL_addchar(b, (char)(0x80 | (c & 0x3f)));
  } else {
    luaL_addchar(b, (char)(0xf0 | (c >> 18)));
    luaL_addchar(b, (char)(0x80 | ((c >> 12) & 0x3f)));
    luaL_addchar(b, (char)(0x80 | ((c >> 6) & 0x3f)));
    luaL_addchar(b, (char)(0x80 | (c & 0x3f)));
  }
}

static void parse_string(Parser *p, int reference) {
  if (p->cursor == p->end || *p->cursor++ != '"') invalid(p->L);
  luaL_Buffer b;
  luaL_buffinit(p->L, &b);
  while (p->cursor < p->end && *p->cursor != '"') {
    unsigned char c = (unsigned char)*p->cursor++;
    if (c < 0x20) invalid(p->L);
    if (c != '\\') {
      luaL_addchar(&b, (char)c);
      continue;
    }
    if (p->cursor == p->end) invalid(p->L);
    c = (unsigned char)*p->cursor++;
    switch (c) {
      case '"': case '\\': case '/': luaL_addchar(&b, (char)c); break;
      case 'b': luaL_addchar(&b, '\b'); break;
      case 'f': luaL_addchar(&b, '\f'); break;
      case 'n': luaL_addchar(&b, '\n'); break;
      case 'r': luaL_addchar(&b, '\r'); break;
      case 't': luaL_addchar(&b, '\t'); break;
      case 'u': {
        unsigned cp = hex4(p);
        if (cp >= 0xd800 && cp <= 0xdbff) {
          if (p->end - p->cursor < 2 || p->cursor[0] != '\\' || p->cursor[1] != 'u') invalid(p->L);
          p->cursor += 2;
          unsigned low = hex4(p);
          if (low < 0xdc00 || low > 0xdfff) invalid(p->L);
          cp = 0x10000 + ((cp - 0xd800) << 10) + low - 0xdc00;
        } else if (cp >= 0xdc00 && cp <= 0xdfff) invalid(p->L);
        add_codepoint(&b, cp);
        break;
      }
      default: invalid(p->L);
    }
  }
  if (p->cursor == p->end) invalid(p->L);
  p->cursor++;
  luaL_pushresult(&b);
  size_t length;
  const char *value = lua_tolstring(p->L, -1, &length);
  if (reference && length == UUID_LENGTH + 1 && value[0] == '#' && valid_uuid(value + 1, UUID_LENGTH)) {
    push_handle(p->L, value + 1);
    lua_remove(p->L, -2);
  }
}

static void parse_value(Parser *p, int depth) {
  lua_State *L = p->L;
  if (depth > MAX_DEPTH || !lua_checkstack(L, 8)) invalid(L);
  tinymire_pattern_step(L, 1);
  whitespace(p);
  if (p->cursor == p->end) invalid(L);
  char c = *p->cursor;
  if (c == '"') { parse_string(p, 1); return; }
  if (c == '[' || c == '{') {
    int array = c == '[';
    p->cursor++;
    lua_newtable(L);
    luaL_getmetatable(L, array ? ARRAY_METATABLE : DICT_METATABLE);
    lua_setmetatable(L, -2);
    whitespace(p);
    char close = array ? ']' : '}';
    if (p->cursor < p->end && *p->cursor == close) { p->cursor++; return; }
    lua_Integer index = 1;
    for (;;) {
      whitespace(p);
      if (!array) {
        parse_string(p, 0);
        whitespace(p);
        if (p->cursor == p->end || *p->cursor++ != ':') invalid(L);
      }
      parse_value(p, depth + 1);
      if (array) lua_rawseti(L, -2, index++);
      else lua_rawset(L, -3);
      whitespace(p);
      if (p->cursor == p->end) invalid(L);
      char separator = *p->cursor++;
      if (separator == close) return;
      if (separator != ',') invalid(L);
    }
  }
  if (p->end - p->cursor >= 4 && memcmp(p->cursor, "null", 4) == 0) {
    p->cursor += 4; tinymire_property_null(L); return;
  }
  if (p->end - p->cursor >= 4 && memcmp(p->cursor, "true", 4) == 0) {
    p->cursor += 4; lua_pushboolean(L, 1); return;
  }
  if (p->end - p->cursor >= 5 && memcmp(p->cursor, "false", 5) == 0) {
    p->cursor += 5; lua_pushboolean(L, 0); return;
  }
  const char *start = p->cursor;
  while (p->cursor < p->end && strchr("-+0123456789.eE", *p->cursor) != NULL) p->cursor++;
  size_t length = (size_t)(p->cursor - start);
  if (length == 0 || length > 128) invalid(L);
  lua_pushlstring(L, start, length);
  const char *number = lua_tostring(L, -1);
  int integer = strpbrk(number, ".eE") == NULL;
  if (lua_stringtonumber(L, number) != length + 1 ||
      (integer && !lua_isinteger(L, -1)) || !isfinite(lua_tonumber(L, -1))) invalid(L);
  lua_remove(L, -2);
}

void tinymire_property_push(lua_State *L, const char *type, size_t type_length,
                            const char *value, size_t value_length) {
  if (type_length == 6 && memcmp(type, "STRING", 6) == 0) {
    lua_pushlstring(L, value, value_length);
  } else if (type_length == 9 && memcmp(type, "REFERENCE", 9) == 0) {
    if (!valid_uuid(value, value_length)) invalid(L);
    push_handle(L, value);
  } else if ((type_length == 5 && memcmp(type, "ARRAY", 5) == 0) ||
             (type_length == 10 && memcmp(type, "DICTIONARY", 10) == 0)) {
    tinymire_pattern_step(L, value_length);
    Parser parser = {L, value, value + value_length};
    parse_value(&parser, 0);
    whitespace(&parser);
    if (parser.cursor != parser.end || !lua_istable(L, -1) ||
        table_tag(L, -1) != (type_length == 5 ? 1 : 2)) invalid(L);
  } else if (type_length == 7 && memcmp(type, "BOOLEAN", 7) == 0) {
    if (value_length == 4 && memcmp(value, "true", 4) == 0) lua_pushboolean(L, 1);
    else if (value_length == 5 && memcmp(value, "false", 5) == 0) lua_pushboolean(L, 0);
    else invalid(L);
  } else if ((type_length == 7 && memcmp(type, "INTEGER", 7) == 0) ||
             (type_length == 5 && memcmp(type, "FLOAT", 5) == 0)) {
    lua_pushlstring(L, value, value_length);
    const char *number = lua_tostring(L, -1);
    if (lua_stringtonumber(L, number) != value_length + 1 ||
        (type_length == 7 && !lua_isinteger(L, -1)) || !isfinite(lua_tonumber(L, -1))) invalid(L);
    if (type_length == 5 && lua_isinteger(L, -1)) {
      lua_Number n = lua_tonumber(L, -1);
      lua_pop(L, 1);
      lua_pushnumber(L, n);
    }
    lua_remove(L, -2);
  } else invalid(L);
}

typedef struct {
  lua_State *L;
  int chunks;
  lua_Integer count;
} Encoder;

static void chunk(Encoder *e, const char *s, size_t n) {
  tinymire_pattern_step(e->L, n + 1);
  lua_pushlstring(e->L, s, n);
  lua_rawseti(e->L, e->chunks, ++e->count);
}

static void quoted(Encoder *e, const char *s, size_t n) {
  static const char hex[] = "0123456789abcdef";
  tinymire_pattern_step(e->L, n);
  chunk(e, "\"", 1);
  size_t start = 0;
  for (size_t i = 0; i < n; i++) {
    unsigned char c = (unsigned char)s[i];
    if (c < 0x20 || c == '"' || c == '\\') {
      if (i > start) chunk(e, s + start, i - start);
      if (c == '"' || c == '\\') {
        char escape[] = {'\\', (char)c};
        chunk(e, escape, 2);
      } else {
        char escape[] = {'\\', 'u', '0', '0', hex[c >> 4], hex[c & 15]};
        chunk(e, escape, 6);
      }
      start = i + 1;
    }
  }
  if (n > start) chunk(e, s + start, n - start);
  chunk(e, "\"", 1);
}

static int collection_type(lua_State *L, int index) {
  int tag = table_tag(L, index);
  if (tag < 0) invalid(L);
  size_t count = 0, max = 0;
  int keys = 0;
  index = lua_absindex(L, index);
  lua_pushnil(L);
  while (lua_next(L, index) != 0) {
    tinymire_pattern_step(L, 1);
    if (lua_isinteger(L, -2) && lua_tointeger(L, -2) > 0) {
      lua_Integer n = lua_tointeger(L, -2);
      if ((uint64_t)n > SIZE_MAX) invalid(L);
      if ((size_t)n > max) max = (size_t)n;
      keys |= 1;
    } else if (lua_type(L, -2) == LUA_TSTRING) keys |= 2;
    else invalid(L);
    count++;
    lua_pop(L, 1);
  }
  if (keys == 3 || (keys == 1 && max != count)) invalid(L);
  int inferred = keys == 1 ? 1 : keys == 2 ? 2 : 0;
  if (tag && inferred && tag != inferred) invalid(L);
  if (!tag && !inferred) luaL_error(L, "Empty collection needs an array or dictionary tag.");
  return tag ? tag : inferred;
}

static void encode_json(Encoder *e, int index, int depth) {
  lua_State *L = e->L;
  if (depth > MAX_DEPTH || !lua_checkstack(L, 8)) invalid(L);
  index = lua_absindex(L, index);
  switch (lua_type(L, index)) {
    case LUA_TBOOLEAN: chunk(e, lua_toboolean(L, index) ? "true" : "false",
                            lua_toboolean(L, index) ? 4 : 5); return;
    case LUA_TNUMBER: {
      if (!isfinite(lua_tonumber(L, index))) invalid(L);
      lua_pushvalue(L, index);
      size_t length;
      const char *number = lua_tolstring(L, -1, &length);
      chunk(e, number, length);
      lua_pop(L, 1);
      return;
    }
    case LUA_TSTRING: {
      size_t length;
      const char *value = lua_tolstring(L, index, &length);
      quoted(e, value, length);
      return;
    }
    case LUA_TLIGHTUSERDATA:
      if (lua_touserdata(L, index) != &null_key) invalid(L);
      chunk(e, "null", 4);
      return;
    case LUA_TUSERDATA: {
      char *uuid = luaL_testudata(L, index, HANDLE_METATABLE);
      if (uuid == NULL) invalid(L);
      char reference[UUID_LENGTH + 1];
      reference[0] = '#';
      memcpy(reference + 1, uuid, UUID_LENGTH);
      quoted(e, reference, sizeof(reference));
      return;
    }
    case LUA_TTABLE: {
      int array = collection_type(L, index) == 1;
      chunk(e, array ? "[" : "{", 1);
      int first = 1;
      if (array) {
        size_t length = lua_rawlen(L, index);
        for (size_t i = 1; i <= length; i++) {
          if (!first) chunk(e, ",", 1);
          first = 0;
          lua_rawgeti(L, index, (lua_Integer)i);
          encode_json(e, -1, depth + 1);
          lua_pop(L, 1);
        }
      } else {
        lua_pushnil(L);
        while (lua_next(L, index) != 0) {
          if (!first) chunk(e, ",", 1);
          first = 0;
          size_t length;
          const char *key = lua_tolstring(L, -2, &length);
          quoted(e, key, length);
          chunk(e, ":", 1);
          encode_json(e, -1, depth + 1);
          lua_pop(L, 1);
        }
      }
      chunk(e, array ? "]" : "}", 1);
      return;
    }
    default: invalid(L);
  }
}

const char *tinymire_property_encode(lua_State *L, int index, const char **type, size_t *length) {
  index = lua_absindex(L, index);
  switch (lua_type(L, index)) {
    case LUA_TSTRING: *type = "STRING"; lua_pushvalue(L, index); break;
    case LUA_TBOOLEAN: *type = "BOOLEAN"; lua_pushstring(L, lua_toboolean(L, index) ? "true" : "false"); break;
    case LUA_TNUMBER:
      if (!isfinite(lua_tonumber(L, index))) invalid(L);
      *type = lua_isinteger(L, index) ? "INTEGER" : "FLOAT";
      lua_pushvalue(L, index);
      lua_tolstring(L, -1, NULL);
      break;
    case LUA_TUSERDATA: {
      char *uuid = luaL_testudata(L, index, HANDLE_METATABLE);
      if (uuid == NULL) invalid(L);
      *type = "REFERENCE";
      char reference[UUID_LENGTH + 1];
      reference[0] = '#';
      memcpy(reference + 1, uuid, UUID_LENGTH);
      lua_pushlstring(L, reference, sizeof(reference));
      break;
    }
    case LUA_TTABLE: {
      *type = collection_type(L, index) == 1 ? "ARRAY" : "DICTIONARY";
      lua_newtable(L);
      Encoder e = {L, lua_absindex(L, -1), 0};
      encode_json(&e, index, 0);
      luaL_Buffer buffer;
      luaL_buffinit(L, &buffer);
      for (lua_Integer i = 1; i <= e.count; i++) {
        lua_rawgeti(L, e.chunks, i);
        luaL_addvalue(&buffer);
      }
      luaL_pushresult(&buffer);
      lua_remove(L, e.chunks);
      break;
    }
    default: invalid(L);
  }
  return lua_tolstring(L, -1, length);
}
