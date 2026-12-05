#ifndef TINYMIRE_PROPERTY_CODEC_H
#define TINYMIRE_PROPERTY_CODEC_H

#include "lua.h"
#include <stddef.h>

void tinymire_property_codec_init(lua_State *L);
void tinymire_property_push(lua_State *L, const char *type, size_t type_length,
                            const char *value, size_t value_length);
const char *tinymire_property_encode(lua_State *L, int index, const char **type, size_t *length);
int tinymire_property_array(lua_State *L);
int tinymire_property_dictionary(lua_State *L);
void tinymire_property_null(lua_State *L);
void tinymire_property_new_array(lua_State *L);

#endif
