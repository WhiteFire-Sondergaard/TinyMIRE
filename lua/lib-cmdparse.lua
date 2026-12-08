---@meta cmdparse

---Command line argument and `#option` parser for MUCK/MIRE environments.
---Supports `#flag`, `#!flag` negation, `#option=value`, shortest non-ambiguous
---prefix matching, `#dbref` and `#uuid` reference protection, quote-aware
---tokenization, and MUCK-style `lhs=rhs` argument splitting.
---@version 1.0.0
---@class cmdparse
---@field _VERSION string Semantic version string (e.g. `"1.0.0"`)
---@field _VERSION_NUM integer Numeric version encoded as `major * 10000 + minor * 100 + patch`
local cmdparse = {
    _VERSION = "1.0.0",
    _VERSION_NUM = 10000,
}

---@alias ParseMode
---| "standard"   # Splits remaining arguments into positional tokens (`args[1]`, `args[2]`, ...)
---| "muck_split" # Splits remaining arguments around the first unquoted `=` into `args[1]` and `args[2]`

---@alias OptionType
---| "flag"    # Boolean switch toggled via `#opt` (true) or `#!opt` (false)
---| "string"  # String value passed via `#opt=value` or `#opt="quoted value"`
---| "integer" # Whole number value passed via `#opt=123` (coerced to Lua `integer`)

---@class OptionDef
---@field type OptionType Expected value type for the option
---@field default? boolean|string|integer Default value if omitted (defaults to `false` for `"flag"` types)
---@field description? string Optional description for help text generation

---@class CommandSchema
---@field mode? ParseMode Positional argument parsing mode (defaults to `"standard"`)
---@field split_rhs_commas? boolean In `"muck_split"` mode, also splits `args[2]` by commas into `args.list`
---@field allow_interleaved_options? boolean If true, `#options` may appear after positional arguments (defaults to `false`)
---@field options? table<string, OptionDef> Map of canonical lowercase option names to their definitions

---@class ParseArgs : string[]
---@field list? string[] Comma-separated items from `args[2]` when `split_rhs_commas` is enabled

---@class ParseResult
---@field options table<string, any> Resolved option values keyed by canonical option name
---@field args ParseArgs Parsed positional arguments
---@field raw_remainder string Unparsed positional portion of the input string

---@class Token
---@field text string Unescaped token text
---@field quoted boolean Whether any part of this token was enclosed in double quotes
---@field raw string Raw slice of the token preserving quote boundaries for unquoted `=` detection

---Pattern matching `#<digits>` dbrefs (e.g. `#1234`)
local DBREF_PATTERN = "^#%d+$"

---Pattern matching `#`-prefixed 8-4-4-4-12 UUIDs (e.g. `#01a22da2-64cf-7f0a-a593-4c2b9b748f88`)
local UUID_PATTERN = "^#"
    .. ("%x"):rep(8) .. "%-"
    .. ("%x"):rep(4) .. "%-"
    .. ("%x"):rep(4) .. "%-"
    .. ("%x"):rep(4) .. "%-"
    .. ("%x"):rep(12) .. "$"

---Checks whether a token is a MUCK object reference (`#dbref` or `#uuid`)
---rather than a `#option` flag.
---@param str string Token text to inspect
---@return boolean is_ref True if `str` matches `#<digits>` or `#<uuid>`
function cmdparse.is_reference(str)
    if str:match(DBREF_PATTERN) ~= nil then
        return true
    end
    if str:lower():match(UUID_PATTERN) ~= nil then
        return true
    end
    return false
end

---@class Token
---@field text string Unescaped token text
---@field quoted boolean Whether any part of this token was enclosed in double quotes
---@field starts_quoted boolean Whether the token began with an opening double quote
---@field raw string Raw slice of the token preserving quote boundaries for unquoted `=` detection

---Tokenizes a raw command argument string while respecting double quotes and backslash escapes.
---Tracks whether characters were quoted so unquoted `=` delimiters can be distinguished
---from quoted `=` literals.
---@param input string Raw argument string
---@return Token[]? tokens List of parsed tokens, or `nil` on syntax error
---@return string? err Error message if quotes are unclosed
local function tokenize(input)
    local tokens = {}
    local cur = {}
    local raw_cur = {}
    local in_quote = false
    local had_quotes = false
    local starts_quoted = false
    local i = 1
    local len = #input

    while i <= len do
        local c = input:sub(i, i)
        if in_quote then
            if c == "\\" and i < len then
                local next_c = input:sub(i + 1, i + 1)
                table.insert(cur, next_c)
                table.insert(raw_cur, "\0")
                i = i + 2
            elseif c == '"' then
                in_quote = false
                i = i + 1
            else
                table.insert(cur, c)
                table.insert(raw_cur, c == "=" and "\0" or c)
                i = i + 1
            end
        else
            if c == '"' then
                if #cur == 0 and not had_quotes then
                    starts_quoted = true
                end
                in_quote = true
                had_quotes = true
                i = i + 1
            elseif c:match("%s") then
                if #cur > 0 or had_quotes then
                    table.insert(tokens, {
                        text = table.concat(cur),
                        quoted = had_quotes,
                        starts_quoted = starts_quoted,
                        raw = table.concat(raw_cur),
                    })
                    cur = {}
                    raw_cur = {}
                    had_quotes = false
                    starts_quoted = false
                end
                i = i + 1
            else
                table.insert(cur, c)
                table.insert(raw_cur, c)
                i = i + 1
            end
        end
    end

    if in_quote then
        return nil, "Unclosed quotation mark in command."
    end

    if #cur > 0 or had_quotes then
        table.insert(tokens, {
            text = table.concat(cur),
            quoted = had_quotes,
            starts_quoted = starts_quoted,
            raw = table.concat(raw_cur),
        })
    end

    return tokens
end


---Resolves an option prefix against the schema using exact-match priority
---followed by shortest non-ambiguous prefix matching.
---@param prefix string Lowercase option prefix (without `#` or `!`)
---@param schema_options? table<string, OptionDef> Defined schema options
---@return string? canonical_name Resolved option name, or `nil` on error
---@return OptionDef|string def_or_err Option definition on success, or error message on failure
local function resolve_option(prefix, schema_options)
    if not schema_options then
        return nil, "Unknown option: #" .. prefix
    end

    -- Exact match always takes precedence (e.g. `#set` vs `#settings`)
    if schema_options[prefix] then
        return prefix, schema_options[prefix]
    end

    local matches = {}
    for name, _ in pairs(schema_options) do
        if name:sub(1, #prefix) == prefix then
            table.insert(matches, name)
        end
    end

    if #matches == 0 then
        return nil, "Unknown option: #" .. prefix
    elseif #matches > 1 then
        table.sort(matches)
        for idx, m in ipairs(matches) do
            matches[idx] = "#" .. m
        end
        return nil, string.format("Ambiguous option '#%s' (could match: %s)", prefix, table.concat(matches, ", "))
    end

    local resolved = matches[1]
    return resolved, schema_options[resolved]
end

---Splits a string on the first `=` character.
---@param str string Input string
---@return string lhs Substring before `=` (or entire string if `=` is absent)
---@return string? rhs Substring after `=`, or `nil` if `=` is absent
local function split_first_eq(str)
    local eq_pos = str:find("=", 1, true)
    if not eq_pos then
        return str, nil
    end
    return str:sub(1, eq_pos - 1), str:sub(eq_pos + 1)
end

---Resolves a selector string to a TinyMIRE.Object handle via `world:match` / `world:match_filtered`.
---@param selector string Object name, `#dbref`, or `#uuid`
---@param types? TinyMIRE.ObjectType[] Optional allowed object types
---@param origin? string Optional origin object UUID
---@param custom_matcher? fun(sel: string, types?: TinyMIRE.ObjectType[], origin?: string): any, string?
---@return any? obj
---@return string? err
local function resolve_object_value(selector, types, origin, custom_matcher)
    local trimmed = selector:match("^%s*(.-)%s*$")
    if trimmed == "" then
        return nil, "Object name cannot be empty."
    end

    local obj, reason
    if custom_matcher then
        obj, reason = custom_matcher(trimmed, types, origin)
    elseif world then
        if types and #types > 0 then
            obj, reason = world:match_filtered(trimmed, types, origin)
        else
            obj, reason = world:match(trimmed, origin)
        end
    else
        return nil, "Object matching is unavailable in this environment."
    end

    if not obj then
        if reason == "ambiguous" then
            return nil, string.format("I don't know which '%s' you mean.", trimmed)
        end
        return nil, string.format("I couldn't find '%s'.", trimmed)
    end
    return obj, nil
end

---Validates and coerces a raw string option value according to its schema type.
---@param opt_name string Canonical option name (used in error messages)
---@param opt_def OptionDef Option definition
---@param raw_val string Raw string value after `=`
---@return any? value Coerced value, or `nil` on validation error
---@return string? err Error message if validation failed
local function coerce_value(opt_name, opt_def, raw_val, custom_matcher)
    if opt_def.type == "string" then
        return raw_val
    elseif opt_def.type == "integer" then
        if not raw_val:match("^[+-]?%d+$") then
            return nil, string.format("Option #%s expects an integer value, got '%s'.", opt_name, raw_val)
        end
        return math.tointeger(raw_val) or tonumber(raw_val)
    elseif opt_def.type == "object" then
        return resolve_object_value(raw_val, opt_def.types, opt_def.origin, custom_matcher)
    end
    return raw_val
end

---Splits positional tokens on the first unquoted `=` while preserving spaces and quotes.
---@param tokens Token[] Positional tokens
---@return string lhs Left-hand side trimmed of outer whitespace
---@return string? rhs Right-hand side trimmed of outer whitespace, or `nil` if no unquoted `=` exists
local function split_positional_muck_eq(tokens)
    local lhs_parts = {}
    local rhs_parts = {}
    local found_eq = false

    for _, tok in ipairs(tokens) do
        if not found_eq then
            local eq_pos = tok.raw:find("=", 1, true)
            if eq_pos then
                found_eq = true
                local before = tok.text:sub(1, eq_pos - 1)
                local after = tok.text:sub(eq_pos + 1)
                if before ~= "" then
                    table.insert(lhs_parts, before)
                end
                if after ~= "" then
                    table.insert(rhs_parts, after)
                end
            else
                table.insert(lhs_parts, tok.text)
            end
        else
            table.insert(rhs_parts, tok.text)
        end
    end

    local lhs = table.concat(lhs_parts, " "):match("^%s*(.-)%s*$")
    if not found_eq then
        return lhs, nil
    end

    local rhs = table.concat(rhs_parts, " "):match("^%s*(.-)%s*$")
    return lhs, rhs
end

---Parses a MUCK command argument string against a declarative schema.
---@param input string Raw argument string (everything after the command name)
---@param schema? CommandSchema Schema rules for options and positional arguments
---@return ParseResult? result Parsed options and arguments, or `nil` on error
---@return string? err Human-readable error message if parsing failed
function cmdparse.parse(input, schema)
    schema = schema or {}

    local tokens, err = tokenize(input or "")
    if not tokens then
        return nil, err
    end

    ---@type ParseResult
    local result = {
        options = {},
        args = {},
        raw_remainder = "",
    }

    -- Populate option defaults
    if schema.options then
        for name, def in pairs(schema.options) do
            if def.default ~= nil then
                result.options[name] = def.default
            elseif def.type == "flag" then
                result.options[name] = false
            end
        end
    end

    ---@type Token[]
    local positional = {}
    local parsing_options = true

    for _, tok in ipairs(tokens) do
        local text = tok.text

        if parsing_options and not tok.starts_quoted and text:sub(1, 1) == "#" and not cmdparse.is_reference(text) then
            local body = text:sub(2)
            local negated = false

            if body:sub(1, 1) == "!" then
                negated = true
                body = body:sub(2)
            end

            if body == "" then
                return nil, "Empty option '#' or '#!' is not valid."
            end

            local raw_opt, raw_val = split_first_eq(body)
            if raw_opt == "" then
                return nil, "Missing option name before '='."
            end

            local opt_name, opt_def = resolve_option(raw_opt:lower(), schema.options)
            if not opt_name then
                return nil, opt_def --[[@as string]]
            end
            ---@cast opt_def OptionDef

            if opt_def.type == "flag" then
                if raw_val ~= nil then
                    return nil, string.format("Flag #%s does not take a value.", opt_name)
                end
                result.options[opt_name] = not negated
            else
                if negated then
                    return nil, string.format("Option #%s cannot be negated with '#!'.", opt_name)
                end
                if raw_val == nil or raw_val == "" then
                    return nil, string.format("Option #%s requires a value (e.g. #%s=value).", opt_name, opt_name)
                end
                local coerced, coerce_err = coerce_value(opt_name, opt_def, raw_val)
                if coerce_err then
                    return nil, coerce_err
                end
                result.options[opt_name] = coerced
            end
        else
            if not schema.allow_interleaved_options then
                parsing_options = false
            end
            table.insert(positional, tok)
        end
    end

    -- Build raw_remainder from positional tokens
    local pos_texts = {}
    for _, t in ipairs(positional) do
        table.insert(pos_texts, t.text)
    end
    result.raw_remainder = table.concat(pos_texts, " ")

    if schema.mode == "muck_split" then
        local lhs, rhs = split_positional_muck_eq(positional)
        result.args[1] = lhs
        if rhs ~= nil then
            result.args[2] = rhs
            if schema.split_rhs_commas then
                local list = {}
                for item in rhs:gmatch("[^,]+") do
                    local trimmed = item:match("^%s*(.-)%s*$")
                    if trimmed ~= "" then
                        table.insert(list, trimmed)
                    end
                end
                result.args.list = list
            end
        end
    else
        for idx, t in ipairs(positional) do
            result.args[idx] = t.text
        end
    end

    return result
end

---Computes the shortest unambiguous prefix for each option name in a schema.
---@param schema_options? table<string, OptionDef>
---@return table<string, string> prefixes Map of canonical option name -> shortest unique prefix
local function compute_unique_prefixes(schema_options)
    local prefixes = {}
    if not schema_options then
        return prefixes
    end

    local names = {}
    for name in pairs(schema_options) do
        table.insert(names, name)
    end

    for _, name in ipairs(names) do
        local shortest = name
        for len = 1, #name do
            local candidate = name:sub(1, len)
            local conflict = false
            for _, other in ipairs(names) do
                if other ~= name and other:sub(1, len) == candidate then
                    conflict = true
                    break
                end
            end
            if not conflict then
                shortest = candidate
                break
            end
        end
        prefixes[name] = shortest
    end

    if schema.args then
        for idx, arg_def in ipairs(schema.args) do
            local raw_arg = result.args[idx]
            local is_req = (arg_def.required ~= false)
            if raw_arg == nil or raw_arg == "" then
                if is_req then
                    return nil, string.format("Missing required argument <%s>.", arg_def.name)
                end
            else
                if arg_def.type == "integer" then
                    if not raw_arg:match("^[+-]?%d+$") then
                        return nil, string.format("Argument <%s> expects an integer, got '%s'.", arg_def.name, raw_arg)
                    end
                    result.args[idx] = math.tointeger(raw_arg) or tonumber(raw_arg)
                elseif arg_def.type == "object" then
                    local obj, match_err = resolve_object_value(raw_arg, arg_def.types, arg_def.origin, schema.matcher)
                    if not obj then
                        return nil, match_err
                    end
                    result.args[idx] = obj
                end
            end
        end
    end

    return prefixes
end

---Formats a canonical option name with brackets around its optional suffix.
---Example: name="recipients", prefix="re" -> "re[cipients]"
---@param name string
---@param prefix string
---@return string
local function format_option_label(name, prefix)
    if #prefix >= #name then
        return name
    end
    return string.format("%s[%s]", prefix, name:sub(#prefix + 1))
end

---Generates MUCK-formatted usage and option documentation from a CommandSchema.
---@param schema CommandSchema Command schema to document
---@param cmd_name? string Optional command name override (falls back to `schema.name` or `"command"`)
---@return string help_text Formatted multi-line help string ready to send to the user
function cmdparse.format_help(schema, cmd_name)
    schema = schema or {}
    local name = cmd_name or schema.name or "command"
    local lines = {}

    -- 1. Build Usage line
    local usage_parts = { name }

    if schema.options and next(schema.options) ~= nil then
        table.insert(usage_parts, "[#options]")
    end

    if schema.args and #schema.args > 0 then
        local formatted_args = {}
        for _, arg in ipairs(schema.args) do
            local is_req = arg.required ~= false
            local label = is_req and ("<" .. arg.name .. ">") or ("[" .. arg.name .. "]")
            table.insert(formatted_args, label)
        end

        if schema.mode == "muck_split" and #formatted_args >= 2 then
            local lhs = formatted_args[1]
            local rhs = table.concat(formatted_args, " ", 2)
            table.insert(usage_parts, string.format("%s = %s", lhs, rhs))
        else
            table.insert(usage_parts, table.concat(formatted_args, " "))
        end
    elseif schema.mode == "muck_split" then
        table.insert(usage_parts, "<target> = <value>")
    end

    table.insert(lines, "Usage: " .. table.concat(usage_parts, " "))

    if schema.summary and schema.summary ~= "" then
        table.insert(lines, schema.summary)
    end

    -- 2. Positional Argument descriptions (if any have descriptions)
    if schema.args then
        local arg_lines = {}
        for _, arg in ipairs(schema.args) do
            if arg.description and arg.description ~= "" then
                table.insert(arg_lines, string.format("  %-18s %s", arg.name, arg.description))
            end
        end
        if #arg_lines > 0 then
            table.insert(lines, "Arguments:")
            for _, l in ipairs(arg_lines) do
                table.insert(lines, l)
            end
        end
    end

    -- 3. Options table with shortest unambiguous prefixes
    if schema.options and next(schema.options) ~= nil then
        local sorted_names = {}
        for opt_name in pairs(schema.options) do
            table.insert(sorted_names, opt_name)
        end
        table.sort(sorted_names)

        local prefixes = compute_unique_prefixes(schema.options)
        local entries = {}
        local max_width = 0

        for _, opt_name in ipairs(sorted_names) do
            local def = schema.options[opt_name]
            local labeled = format_option_label(opt_name, prefixes[opt_name])
            local signature

            if def.type == "flag" then
                if def.default == true then
                    signature = "#" .. labeled .. " / #!" .. prefixes[opt_name]
                else
                    signature = "#" .. labeled
                end
            else
                local placeholder = def.placeholder
                    or (def.type == "integer" and "<num>"
                        or (def.type == "object" and "<object>" or "<val>"))
                signature = string.format("#%s=%s", labeled, placeholder)
            end

            if #signature > max_width then
                max_width = #signature
            end

            table.insert(entries, {
                signature = signature,
                def = def,
            })
        end

        table.insert(lines, "Options:")
        local pad_width = math.max(max_width + 2, 18)

        for _, entry in ipairs(entries) do
            local def = entry.def
            local desc = def.description or ""
            local meta = {}

            if def.type == "flag" and def.default == true then
                table.insert(meta, "default: on")
            elseif def.type ~= "flag" and def.default ~= nil then
                table.insert(meta, "default: " .. tostring(def.default))
            end

            if #meta > 0 then
                local suffix = "(" .. table.concat(meta, ", ") .. ")"
                desc = desc ~= "" and (desc .. " " .. suffix) or suffix
            end

            local fmt = "  %-" .. tostring(pad_width) .. "s %s"
            table.insert(lines, string.format(fmt, entry.signature, desc))
        end
    end

    return table.concat(lines, "\n")
end

return cmdparse
