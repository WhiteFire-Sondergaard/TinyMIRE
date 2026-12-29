-- @version 0.2.0
---@module cmd-lsedit

---@class LSEdit.Deps
---@field cmdparse cmdparse
---@field lineedit lineedit
---@field proplist proplist
---@field context TinyMIRE.Context
---@field read? fun(): string

local lsedit = {
    _VERSION = "0.2.0",
    _VERSION_NUM = 200,
}

---@type CommandSchema
local COMMAND_SCHEMA = {
    name = "lsedit",
    summary = "Edit a string list property on an object using the interactive line editor.",
    mode = "muck_split",
    allow_interleaved_options = true,
    args = {
        { name = "object", type = "object", required = true, description = "Target object name, #dbref, or #uuid." },
        { name = "propname", type = "string", required = true, description = "Property path to edit." },
    },
    options = {
        legacy = {
            type = "flag",
            default = false,
            description = "Save using legacy numbered list properties instead of a native ARRAY.",
        },
        migrate = {
            type = "flag",
            default = true,
            description = "Remove legacy numbered properties after writing a native ARRAY.",
        },
        remove_empty = {
            type = "flag",
            default = false,
            description = "Delete the property instead of storing an empty list when 0 lines remain.",
        },
        help = {
            type = "flag",
            default = false,
            description = "Display command usage and options.",
        },
    },
}

---Trims leading and trailing ASCII/Lua whitespace from a string.
---@param s? string
---@return string
local function trim(s)
    if not s or s == "" then
        return ""
    end
    return (s:match("^%s*(.-)%s*$"))
end

---Executes the `lsedit` command given the raw command argument string.
---@param arg_line? string Raw arguments after the command name (e.g. `"#legacy here = desc"` or `"me = notes"`)
---@param deps? LSEdit.Deps Optional dependency injection for testing
---@return boolean ok True if the command completed without error
function lsedit.run_command(arg_line, deps)
    deps = deps or {}
    local cp = deps.cmdparse or require("lib-cmdparse")
    local le = deps.lineedit or require("lib-lineedit")
    local pl = deps.proplist or require("lib-proplist")
    local reader = deps.read or read

    local parsed, parse_err = cp.parse(arg_line or "", COMMAND_SCHEMA)
    if not parsed then
        print("< lsedit: " .. tostring(parse_err) .. " >")
        return false
    end

    if parsed.options.help then
        print(cp.format_help(COMMAND_SCHEMA, "lsedit"))
        return true
    end

    ---@type TinyMIRE.Object
    local target_obj = parsed.args[1]
    local prop_path = trim(parsed.args[2])

    local can_ok, perm_err = pl.can_edit(target_obj, prop_path)
    if not can_ok then
        print("< lsedit: " .. tostring(perm_err) .. " >")
        return false
    end

    local existing_lines, read_info_or_err = pl.read(target_obj, prop_path)
    if not existing_lines then
        print("< lsedit: " .. tostring(read_info_or_err) .. " >")
        return false
    end

    ---@type PropList.ReadInfo
    local read_info = read_info_or_err
    if read_info.legacy and not parsed.options.legacy and parsed.options.migrate then
        print(string.format(
            "< lsedit: Reading legacy list (%s); will migrate to native ARRAY on save. >",
            read_info.format
        ))
    elseif read_info.format == "none" then
        print(string.format("< lsedit: Starting new list at '%s'. >", prop_path))
    end

    local session = le.new({
        lines = existing_lines,
        emit = print,
        read = reader,
    })

    local final_lines, exit_cmd = session:run()

    if exit_cmd == "abort" then
        print("< lsedit: Changes discarded; property not modified. >")
        return true
    end

    local write_opts = {
        remove_empty = parsed.options.remove_empty,
    }

    local saved, save_err
    if parsed.options.legacy then
        saved, save_err = pl.write_legacy(target_obj, prop_path, final_lines, write_opts)
    else
        write_opts.migrate = parsed.options.migrate
        saved, save_err = pl.write(target_obj, prop_path, final_lines, write_opts)
    end

    if not saved then
        print("< lsedit: Save failed — " .. tostring(save_err) .. " >")
        return false
    end

    local mode_label = parsed.options.legacy and "legacy numbered list" or "ARRAY"
    print(string.format("< lsedit: Saved %d line(s) to '%s' as %s. >", #final_lines, prop_path, mode_label))
    return true
end

-- TinyMIRE script entry point when invoked directly as a command script
if context and context.command then
    lsedit.run_command(context.command.arguments)
end

return lsedit
