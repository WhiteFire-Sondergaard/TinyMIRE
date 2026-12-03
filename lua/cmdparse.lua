---@meta cmdparse

---Command line argument and `#option` parser for MUCK/MIRE environments.
---Supports `#flag`, `#!flag` negation, `#option=value`, shortest non-ambiguous
---prefix matching, `#dbref` and `#uuid` reference protection, quote-aware
---tokenization, and MUCK-style `lhs=rhs` argument splitting.
---@class cmdparse
local cmdparse = {}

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
    local i = 1
    local len = #input

    while i <= len do
        local c = input:sub(i, i)
        if in_quote then
            if c == "\\" and i < len then
                local next_c = input:sub(i + 1, i + 1)
                table.insert(cur, next_c)
                table.insert(raw_cur, "\0") -- placeholder so quoted '=' isn't treated as unquoted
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
                in_quote = true
                had_quotes = true
                i = i + 1
            elseif c:match("%s") then
                if #cur > 0 or had_quotes then
                    table.insert(tokens, {
                        text = table.concat(cur),
                        quoted = had_quotes,
                        raw = table.concat(raw_cur),
                    })
                    cur = {}
                    raw_cur = {}
                    had_quotes = false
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

---Validates and coerces a raw string option value according to its schema type.
---@param opt_name string Canonical option name (used in error messages)
---@param opt_def OptionDef Option definition
---@param raw_val string Raw string value after `=`
---@return any? value Coerced value, or `nil` on validation error
---@return string? err Error message if validation failed
local function coerce_value(opt_name, opt_def, raw_val)
    if opt_def.type == "string" then
        return raw_val
    elseif opt_def.type == "integer" then
        if not raw_val:match("^[+-]?%d+$") then
            return nil, string.format("Option #%s expects an integer value, got '%s'.", opt_name, raw_val)
        end
        return math.tointeger(raw_val) or tonumber(raw_val)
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

        if parsing_options and not tok.quoted and text:sub(1, 1) == "#" and not cmdparse.is_reference(text) then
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

return cmdparse
