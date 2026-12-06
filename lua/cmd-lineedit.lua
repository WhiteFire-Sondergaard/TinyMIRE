---@meta
---MUFedit-compatible interactive line editor library for TinyMIRE.
---Operates on a standard 1-indexed Lua array of strings (`string[]`), keeping
---storage format decisions (MIRE ARRAY properties vs. legacy numbered lists)
---in the calling script.
---
---Commands starting with `.` invoke editor actions; all other lines insert at
---the current cursor position. Lines starting with `..` strip the first dot
---and insert as literal text. Lines starting with `."` or `.:` dispatch to
---optional say/pose callbacks (or registered `"` / `:` commands).
---@version 1.0.0
---@class lineedit
---@field _VERSION string Semantic version string (e.g. `"1.0.0"`)
---@field _VERSION_NUM integer Numeric version encoded as `major * 10000 + minor * 100 + patch`
local lineedit = {
    _VERSION = "1.0.0",
    _VERSION_NUM = 10000,
}

---@alias LineEdit.ExitReason "end" | "abort" | string

---@class LineEdit.CommandContext
---@field raw_args string Raw text following the command name
---@field st integer? Parsed start line (if a range was provided)
---@field en integer? Parsed end line (if a range was provided)
---@field arg string? Text following `=` (if `=` was present)

---@alias LineEdit.CommandHandler fun(session: LineEdit.Session, ctx: LineEdit.CommandContext): boolean?

---@class LineEdit.CommandSpec
---@field handler LineEdit.CommandHandler Function executed when the dot-command runs. Return true to exit the editor.
---@field usage? string Short usage signature for `.h` help output (e.g. `"[st [en]]"`)
---@field description? string One-line help description for `.h` output

---@class LineEdit.Options
---@field lines? string[] Initial 1-indexed array of lines to edit (copied on init)
---@field cursor? integer Initial insertion line (`1` to `#lines + 1`, defaults to `#lines + 1` or `1` when empty)
---@field emit? fun(text: string) Output callback (defaults to `print`)
---@field read? fun(): string Blocking line reader (defaults to global `read` in TinyMIRE)
---@field show_header? boolean Whether `run()` prints the entry banner automatically (defaults to `true`)
---@field commands? table<string, LineEdit.CommandSpec|LineEdit.CommandHandler> Custom dot-commands (e.g. `save`)
---@field on_say? fun(session: LineEdit.Session, text: string) Optional hook for `."<text>` lines
---@field on_pose? fun(session: LineEdit.Session, text: string) Optional hook for `.:<text>` lines

---@class LineEdit.Session
---@field lines string[] Mutable working list of lines
---@field original_lines string[] Snapshot of initial lines for `.abort`
---@field cursor integer Current insertion index (`1` to `#lines + 1`)
---@field emit fun(text: string) Output sink
---@field read fun(): string Line input source
---@field show_header boolean Whether `run()` displays the entry header
---@field commands table<string, LineEdit.CommandSpec> Registered custom commands
---@field on_say? fun(session: LineEdit.Session, text: string) Optional `."` handler
---@field on_pose? fun(session: LineEdit.Session, text: string) Optional `.:` handler
---@field done boolean True once `.end`, `.abort`, or an exiting custom command finishes
---@field exit_cmd? LineEdit.ExitReason Command name that terminated the session
local Session = {}
Session.__index = Session

---Creates a shallow copy of a 1-indexed string array.
---@param src? string[]
---@return string[]
local function clone_lines(src)
    local out = {}
    if src then
        for i = 1, #src do
            out[i] = tostring(src[i])
        end
    end
    return out
end

---Evaluates a single MUFedit line reference (`^`, `$`, `.`, `12`, `.+2`, `$-3`, `+3`).
---@param token string
---@param cursor integer
---@param line_count integer
---@param allow_append boolean True when `#line_count + 1` is valid (e.g. `.i`, `.copy`, `.move`)
---@return integer? line_num
---@return string? err
local function eval_line_ref(token, cursor, line_count, allow_append)
    token = token:match("^%s*(.-)%s*$")
    if token == "" then
        return nil, "Missing line number."
    end

    local max_line = allow_append and (line_count + 1) or line_count
    if max_line < 1 then
        return nil, "Buffer is empty."
    end

    -- Relative shorthand `+N` or `-N` implies `.+N` / `.-N`
    if token:match("^[%+%-]%d+$") then
        token = "." .. token
    end

    local base_sym, offset_str = token:match("^([%^%$%.])([%+%-]%d+)$")
    local base
    if base_sym then
        if base_sym == "^" then
            base = 1
        elseif base_sym == "$" then
            base = math.max(1, line_count)
        else
            base = cursor
        end
        base = base + tonumber(offset_str)
    elseif token == "^" then
        base = 1
    elseif token == "$" then
        base = allow_append and (line_count + 1) or line_count
    elseif token == "." then
        base = cursor
    elseif token:match("^%d+$") then
        base = tonumber(token)
    else
        return nil, "Invalid line reference: " .. token
    end

    base = math.min(base, max_line)

    if base < 1 or base > max_line then
        return nil, string.format("Line %d out of range (1..%d).", base, max_line)
    end
    return base, nil
end

---Parses `[st [en]]` range arguments according to command defaults.
---@param lhs string
---@param cursor integer
---@param line_count integer
---@param empty_mode "all"|"current"|"none"
---@return integer? st
---@return integer? en
---@return string? err
local function parse_range(lhs, cursor, line_count, empty_mode)
    local parts = {}
    for word in lhs:gmatch("%S+") do
        table.insert(parts, word)
    end

    if #parts == 0 then
        if empty_mode == "none" then
            return nil, nil, nil
        end
        if line_count == 0 then
            return nil, nil, "Buffer is empty."
        end
        if empty_mode == "all" then
            return 1, line_count, nil
        end
        local clamped = math.min(cursor, line_count)
        return clamped, clamped, nil
    end

    if #parts > 2 then
        return nil, nil, "Too many line arguments."
    end

    local st, err1 = eval_line_ref(parts[1], cursor, line_count, false)
    if not st then
        return nil, nil, err1
    end

    local en = st
    if parts[2] then
        local err2
        en, err2 = eval_line_ref(parts[2], cursor, line_count, false)
        if not en then
            return nil, nil, err2
        end
    end

    if st > en then
        return nil, nil, string.format("Start line (%d) cannot exceed end line (%d).", st, en)
    end
    return st, en, nil
end

---Splits `.cmd [lhs][=rhs]` into normalized lowercase command, LHS, and optional RHS.
---@param raw_line string
---@return string cmd
---@return string lhs
---@return string? rhs
local function split_dot_command(raw_line)
    local body = raw_line:sub(2)
    local cmd, rest = body:match("^(%S+)%s*(.*)$")
    if not cmd then
        return "", "", nil
    end
    cmd = cmd:lower()
    local eq_pos = rest:find("=", 1, true)
    if eq_pos then
        return cmd, rest:sub(1, eq_pos - 1), rest:sub(eq_pos + 1)
    end
    return cmd, rest, nil
end

---Word-wraps an array of lines to `width` columns.
---Blank lines and lines starting with leading whitespace start a new paragraph,
---preserving the leading spaces on the first line of that paragraph.
---@param lines string[]
---@param width integer
---@return string[]
local function wrap_paragraphs(lines, width)
    local result = {}
    local para_indent = ""
    local para_words = {}

    local function flush_paragraph()
        if #para_words == 0 then
            return
        end
        local current = para_indent .. para_words[1]
        for i = 2, #para_words do
            local w = para_words[i]
            if #current + 1 + #w <= width then
                current = current .. " " .. w
            else
                table.insert(result, current)
                current = w
            end
        end
        table.insert(result, current)
        para_indent = ""
        para_words = {}
    end

    for _, line in ipairs(lines) do
        if not line:match("%S") then
            -- Blank line: end current paragraph and keep the blank break
            flush_paragraph()
            table.insert(result, "")
        else
            local leading_ws = line:match("^(%s+)")
            if leading_ws then
                -- Leading whitespace starts a new paragraph and preserves its indent
                flush_paragraph()
                para_indent = leading_ws
            end
            for word in line:gmatch("%S+") do
                table.insert(para_words, word)
            end
        end
    end
    flush_paragraph()

    if #result == 0 then
        table.insert(result, "")
    end
    return result
end


---Creates a new interactive line editor session.
---@param opts? LineEdit.Options
---@return LineEdit.Session
function lineedit.new(opts)
    opts = opts or {}
    local lines = clone_lines(opts.lines)
    local default_cursor = (#lines == 0) and 1 or (#lines + 1)
    local cursor = opts.cursor or default_cursor
    if cursor < 1 then
        cursor = 1
    elseif cursor > #lines + 1 then
        cursor = #lines + 1
    end

    local self = setmetatable({
        lines = lines,
        original_lines = clone_lines(lines),
        cursor = cursor,
        emit = opts.emit or print,
        read = opts.read or read,
        show_header = (opts.show_header == nil) and true or opts.show_header,
        commands = {},
        on_say = opts.on_say,
        on_pose = opts.on_pose,
        done = false,
        exit_cmd = nil,
    }, Session)

    if opts.commands then
        for name, spec in pairs(opts.commands) do
            self:register_command(name, spec)
        end
    end

    return self
end

---Registers a custom dot-command (such as `"save"`) on the session.
---@param name string Command name without leading `.`
---@param spec LineEdit.CommandSpec|LineEdit.CommandHandler
function Session:register_command(name, spec)
    local key = name:gsub("^%.", ""):lower()
    if type(spec) == "function" then
        self.commands[key] = { handler = spec }
    else
        self.commands[key] = spec
    end
end

---Prints the standard MUFedit entry header.
function Session:show_banner()
    self.emit("< Entering editor. Type .h for help, .end to finish, .abort or @q to cancel. >")
    self.emit(string.format("< Insert at line %d >", self.cursor))
end

---Displays the MUFedit help screen plus any registered custom commands.
---Displays the MUFedit help screen plus any registered custom commands.
---Displays the MUFedit help screen plus any registered custom commands.
function Session:show_help()
    local quote_prefix = "." .. '"'
    local pose_prefix = ".:"
    local help_lines = {
        "          MUFedit Help Screen.  Arguments in [] are optional.",
        "    Any line not starting with a '.' is inserted at the current line.",
        "Lines starting with '..', '" .. quote_prefix .. "', or '" .. pose_prefix .. "' are handled as escaped/hooked lines.",
        "-------  st = start line   en = end line   de = destination line  -------",
        " .end                    Exits the editor with the changes intact.",
        " .abort                  Aborts the edit.",
        " .h                      Displays this help screen.",
        " .i [st]                 Changes the current line for insertion.",
        " .l [st [en]]            Lists the line(s) given. (if none, lists all.)",
        " .p [st [en]]            Like .l, except that it prints line numbers too.",
        " .del [st [en]]          Deletes the given lines, or the current one.",
        " .copy [st [en]]=de      Copies the given range of lines to the dest.",
        " .move [st [en]]=de      Moves the given range of lines to the dest.",
        " .find [st]=text         Searches for the given text starting at line start.",
        " .repl [st [en]]=/old/new  Replaces old text with new in the given lines.",
        " .join [st [en]]         Joins together the lines given in the range.",
        " .split [st]=text        Splits given line into 2 lines.  Splits after text",
        " .left [st [en]]         Aligns all the text to the left side of the screen.",
        " .center [st [en]]=cols  Centers the given lines for cols screenwidth.",
        " .right [st [en]]=col    Right justifies to column col.",
        " .indent [st [en]]=cols  Indents or undents text by cols characters",
        " .format [st [en]]=cols  Formats text nicely to cols columns."
        -- ... [truncated standard editor command list (.i, .l, .p, .del, .copy, .move, .find, .repl, .join, .split, .left, .center, .right, .indent, .format)] ...
    }

    -- Dynamically appends sorted custom commands and footer reference examples
    local custom_names = {}
    for name in pairs(self.commands) do table.insert(custom_names, name) end
    table.sort(custom_names)

    if #custom_names > 0 then
        table.insert(help_lines, "------------------------  Application Commands  ------------------------")
        for _, name in ipairs(custom_names) do
            local spec = self.commands[name]
            local sig = "." .. name .. (spec.usage and (" " .. spec.usage) or "")
            table.insert(help_lines, string.format(" %-23s %s", sig, spec.description or "Custom editor command."))
        end
    end

    table.insert(help_lines, "---- Example line refs:  $ = last line, . = curr line, ^ = first line. ----")
    table.insert(help_lines, "Note: Entering '@q' on its own line aborts the script immediately.")

    for _, line in ipairs(help_lines) do self.emit(line) end
end

---Lists lines `st..en` with or without line numbers.
function Session:list_range(st, en, numbered)
    local count = en - st + 1
    self.emit(string.format("< listed %d line%s starting at line %d >", count, count == 1 and "" or "s", st))
    for i = st, en do
        if numbered then
            self.emit(string.format("%3d: %s", i, self.lines[i]))
        else
            self.emit(self.lines[i])
        end
    end
end

---Processes a single input line from the user, handling insertions, hooks, custom commands, and built-in editor commands (end, abort, help, list, delete, copy, move, find, and replace).
---Sends the MUFedit help screen, range-listing utilities, paragraph formatting logic, and the `EditorSession:step()` method handling all 17 built-in MUFedit commands (such as `.end`, `.abort`, `.h`, `.i`, `.l`, `.p`, `.del`, `.copy`, and `.move`) can be found in the implementation details. Refer to the source files for the full method definitions.

---Processes a single input line from the user.
---@param raw_line string Input line without trailing newline
---@return boolean done True if the editor session has finished (`.end`, `.abort`, or custom exit)
function Session:step(raw_line)
    if self.done then
        return true
    end

    -- Non-dot lines and escaped dot lines (`..`, `."`, `.:`) insert into buffer
    local first = raw_line:sub(1, 1)
    if first ~= "." then
        table.insert(self.lines, self.cursor, raw_line)
        self.cursor = self.cursor + 1
        return false
    end

    local second = raw_line:sub(2, 2)
    if second == "." then
        table.insert(self.lines, self.cursor, raw_line:sub(2))
        self.cursor = self.cursor + 1
        return false
    elseif second == '"' or second == ":" then
        local payload = raw_line:sub(3)
        local custom = self.commands[second]
        if custom then
            local should_exit = custom.handler(self, { raw_args = payload, arg = payload })
            if should_exit then
                self.done = true
                self.exit_cmd = second
            end
            return self.done
        elseif second == '"' and self.on_say then
            self.on_say(self, payload)
        elseif second == ":" and self.on_pose then
            self.on_pose(self, payload)
        else
            self.emit(string.format("< '%s' is not enabled in this editor. >", "." .. second))
        end
        return false
    end

    local cmd, lhs, rhs = split_dot_command(raw_line)
    if cmd == "" then
        self.emit("< Empty editor command. Type .h for help. >")
        return false
    end

    -- 1. Check user-registered custom commands first
    local custom = self.commands[cmd]
    if custom then
        local st, en
        if lhs:match("%S") then
            local err
            st, en, err = parse_range(lhs, self.cursor, #self.lines, "none")
            if err then
                self.emit("< " .. err .. " >")
                return false
            end
        end
        local should_exit = custom.handler(self, {
            raw_args = raw_line:sub(#cmd + 2):match("^%s*(.*)$"),
            st = st,
            en = en,
            arg = rhs,
        })
        if should_exit then
            self.done = true
            self.exit_cmd = cmd
        end
        return self.done
    end

    -- 2. Built-in MUFedit commands (end, abort, h, i, l, p, del, copy, move, etc.)
    if cmd == "end" then
        self.done = true
        self.exit_cmd = "end"
        self.emit("< Editor exited. >")
        return true

    elseif cmd == "abort" then
        self.lines = {}
        for i, v in ipairs(self.original_lines) do
            self.lines[i] = v
        end
        self.done = true
        self.exit_cmd = "abort"
        self.emit("< Edit aborted. >")
        return true

    elseif cmd == "h" or cmd == "help" then
        self:show_help()

    elseif cmd == "i" then
        if not lhs:match("%S") then
            self.emit(string.format("< Insert at line %d >", self.cursor))
            return false
        end
        local target, err = eval_line_ref(lhs, self.cursor, #self.lines, true)
        if not target then
            self.emit("< " .. err .. " >")
            return false
        end
        self.cursor = target
        self.emit(string.format("< Insert at line %d >", self.cursor))

    elseif cmd == "l" or cmd == "p" then
        local st, en, err = parse_range(lhs, self.cursor, #self.lines, "all")
        if err then
            self.emit("< " .. err .. " >")
            return false
        end
        self:list_range(st, en, cmd == "p")

    elseif cmd == "del" then
        local st, en, err = parse_range(lhs, self.cursor, #self.lines, "current")
        if err then
            self.emit("< " .. err .. " >")
            return false
        end
        local count = en - st + 1
        for _ = 1, count do
            table.remove(self.lines, st)
        end
        if self.cursor > st then
            self.cursor = math.max(st, self.cursor - count)
        end
        if self.cursor > #self.lines + 1 then
            self.cursor = #self.lines + 1
        end
        self.emit(string.format("< Deleted %d line(s). Insert at line %d >", count, self.cursor))

    elseif cmd == "copy" or cmd == "move" then
        if not rhs or not rhs:match("%S") then
            self.emit(string.format("< Usage: .%s [st [en]]=de >", cmd))
            return false
        end
        local st, en, err = parse_range(lhs, self.cursor, #self.lines, "current")
        if err then
            self.emit("< " .. err .. " >")
            return false
        end
        local dest, derr = eval_line_ref(rhs, self.cursor, #self.lines, true)
        if not dest then
            self.emit("< " .. derr .. " >")
            return false
        end
        if cmd == "move" and dest >= st and dest <= en + 1 then
            self.emit("< Destination is inside the source range; nothing moved. >")
            return false
        end

        local slice = {}
        for i = st, en do
            table.insert(slice, self.lines[i])
        end

        if cmd == "copy" then
            for idx, text in ipairs(slice) do
                table.insert(self.lines, dest + idx - 1, text)
            end
            self.emit(string.format("< Copied %d line(s) to line %d. >", #slice, dest))
        else
            local count = en - st + 1
            for _ = 1, count do
                table.remove(self.lines, st)
            end
            local insert_at = (dest > en) and (dest - count) or dest
            for idx, text in ipairs(slice) do
                table.insert(self.lines, insert_at + idx - 1, text)
            end
            self.emit(string.format("< Moved %d line(s) to line %d. >", count, insert_at))
        end

    elseif cmd == "find" then
        if not rhs or rhs == "" then
            self.emit("< Usage: .find [st]=text >")
            return false
        end
        if #self.lines == 0 then
            self.emit("< Buffer is empty. >")
            return false
        end
        local start_line = 1
        if lhs:match("%S") then
            local err
            start_line, err = eval_line_ref(lhs, self.cursor, #self.lines, false)
            if not start_line then
                self.emit("< " .. err .. " >")
                return false
            end
        end
        local needle = rhs:lower()
        for i = start_line, #self.lines do
            if self.lines[i]:lower():find(needle, 1, true) then
                self.cursor = i
                self.emit(string.format("%3d: %s", i, self.lines[i]))
                return false
            end
        end
        self.emit("< Text not found. >")

    elseif cmd == "repl" then
        if not rhs or #rhs < 2 then
            self.emit("< Usage: .repl [st [en]]=/old/new >")
            return false
        end
        local st, en, err = parse_range(lhs, self.cursor, #self.lines, "current")
        if err then
            self.emit("< " .. err .. " >")
            return false
        end
        local delim = rhs:sub(1, 1)
        local second_delim = rhs:find(delim, 2, true)
        if not second_delim then
            self.emit("< Usage: .repl [st [en]]=/old/new >")
            return false
        end
        local old_str = rhs:sub(2, second_delim - 1)
        if old_str == "" then
            self.emit("< Search pattern cannot be empty. >")
            return false
        end
        local new_str = rhs:sub(second_delim + 1)
        if new_str:sub(-1) == delim then
            new_str = new_str:sub(1, -2)
        end

        local changed_lines = 0
        for i = st, en do
            local line = self.lines[i]
            local out = {}
            local pos = 1
            local replaced = false
            while true do
                local s, e = line:find(old_str, pos, true)
                if not s then
                    table.insert(out, line:sub(pos))
                    break
                end
                table.insert(out, line:sub(pos, s - 1))
                table.insert(out, new_str)
                pos = e + 1
                replaced = true
            end
            if replaced then
                self.lines[i] = table.concat(out)
                changed_lines = changed_lines + 1
            end
        end
        self.emit(string.format("< Replaced text on %d line(s). >", changed_lines))

    elseif cmd == "join" then
        local st, en, err = parse_range(lhs, self.cursor, #self.lines, "current")
        if err then
            self.emit("< " .. err .. " >")
            return false
        end
        if st == en then
            if st < #self.lines then
                en = st + 1
            else
                self.emit("< Nothing to join. >")
                return false
            end
        end
        local joined = {}
        for i = st, en do
            table.insert(joined, self.lines[i])
        end
        self.lines[st] = table.concat(joined, " ")
        for _ = st + 1, en do
            table.remove(self.lines, st + 1)
        end
        self.cursor = st + 1
        self.emit(string.format("< Joined %d line(s) into line %d. >", en - st + 1, st))

    elseif cmd == "split" then
        if not rhs or rhs == "" then
            self.emit("< Usage: .split [st]=text >")
            return false
        end
        local st, _, err = parse_range(lhs, self.cursor, #self.lines, "current")
        if err then
            self.emit("< " .. err .. " >")
            return false
        end
        local line = self.lines[st]
        local _, e = line:find(rhs, 1, true)
        if not e then
            self.emit("< Split text not found on line. >")
            return false
        end
        self.lines[st] = line:sub(1, e)
        table.insert(self.lines, st + 1, line:sub(e + 1))
        self.cursor = st + 2
        self.emit(string.format("< Split line %d into 2 lines. >", st))

    elseif cmd == "left" then
        local st, en, err = parse_range(lhs, self.cursor, #self.lines, "all")
        if err then
            self.emit("< " .. err .. " >")
            return false
        end
        for i = st, en do
            self.lines[i] = self.lines[i]:gsub("^%s+", "")
        end
        self.emit(string.format("< Left-aligned %d line(s). >", en - st + 1))

    elseif cmd == "center" or cmd == "right" then
        local cols = tonumber(rhs)
        if not cols or cols < 1 then
            self.emit(string.format("< Usage: .%s [st [en]]=cols >", cmd))
            return false
        end
        cols = math.floor(cols)
        local st, en, err = parse_range(lhs, self.cursor, #self.lines, "all")
        if err then
            self.emit("< " .. err .. " >")
            return false
        end
        for i = st, en do
            local trimmed = self.lines[i]:match("^%s*(.-)%s*$")
            local pad = cols - #trimmed
            if pad > 0 then
                if cmd == "center" then
                    pad = math.floor(pad / 2)
                end
                self.lines[i] = string.rep(" ", pad) .. trimmed
            else
                self.lines[i] = trimmed
            end
        end
        self.emit(string.format("< %s-aligned %d line(s) to %d cols. >",
            cmd == "center" and "Center" or "Right", en - st + 1, cols))

    elseif cmd == "indent" then
        local delta = tonumber(rhs)
        if not delta or delta == 0 then
            self.emit("< Usage: .indent [st [en]]=cols >")
            return false
        end
        delta = math.floor(delta)
        local st, en, err = parse_range(lhs, self.cursor, #self.lines, "all")
        if err then
            self.emit("< " .. err .. " >")
            return false
        end
        for i = st, en do
            if delta > 0 then
                self.lines[i] = string.rep(" ", delta) .. self.lines[i]
            else
                local remove = math.min(-delta, #(self.lines[i]:match("^ *") or ""))
                self.lines[i] = self.lines[i]:sub(remove + 1)
            end
        end
        self.emit(string.format("< Indented %d line(s) by %d. >", en - st + 1, delta))

    elseif cmd == "format" then
        local cols = tonumber(rhs) or 78
        if cols < 1 then
            self.emit("< Column width must be at least 1. >")
            return false
        end
        cols = math.floor(cols)
        local st, en, err = parse_range(lhs, self.cursor, #self.lines, "all")
        if err then
            self.emit("< " .. err .. " >")
            return false
        end
        local slice = {}
        for i = st, en do
            table.insert(slice, self.lines[i])
        end
        local wrapped = wrap_paragraphs(slice, cols)
        for _ = st, en do
            table.remove(self.lines, st)
        end
        for idx, text in ipairs(wrapped) do
            table.insert(self.lines, st + idx - 1, text)
        end
        self.cursor = st + #wrapped
        self.emit(string.format("< Formatted %d line(s) to %d cols (%d resulting line(s)). >",
            en - st + 1, cols, #wrapped))

    else
        self.emit(string.format("< Unknown command '.%s'. Type .h for help. >", cmd))
    end

    return false
end

---Runs the blocking interactive editor loop until `.end`, `.abort`, or an exiting custom command.
---@param reader? fun(): string Optional override for `self.read` (e.g. `io.read` in CLI tests)
---@return string[] lines
---@return LineEdit.ExitReason exit_cmd
function Session:run(reader)
    local read_fn = reader or self.read
    if self.show_header then
        self:show_banner()
    end
    while not self.done do
        local line = read_fn()
        if line == nil then
            self.done = true
            self.exit_cmd = "abort"
            break
        end
        self:step(line)
    end
    return self.lines, self.exit_cmd or "end"
end

return lineedit

