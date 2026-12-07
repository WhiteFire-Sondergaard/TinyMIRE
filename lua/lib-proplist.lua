---@meta
---Multi-format property list reader/writer for TinyMIRE.
---Supports native TinyMIRE `ARRAY` properties as well as legacy FuzzBall/MUCK
---numbered property list conventions (`list#` / `list/#` counts with `list#/1`,
---`list/1`, or `list1` elements). Conversion is not atomic; see the Lua guide
---for sparse-list detection and migration limitations.
---@version 1.1.0
---@class proplist
---@field _VERSION string Semantic version string (e.g. `"1.0.0"`)
---@field _VERSION_NUM integer Numeric version encoded as `major * 10000 + minor * 100 + patch`
local proplist = {
    _VERSION = "1.1.0",
    _VERSION_NUM = 10100,
}

---@alias PropList.Format
---| '"array"'         # Native TinyMIRE ARRAY at `path`
---| '"counted_slash"' # Explicit count (`path#` or `path/#`) with `path#/1..N` or `path/1..N`
---| '"counted_flat"'  # Explicit count (`path#` or `path/#`) with `path1..N`
---| '"slash"'         # Uncounted sequential `path#/1..N` or `path/1..N`
---| '"flat"'          # Uncounted sequential `path1..N`
---| '"none"'          # No existing list found

---@class PropList.ReadInfo
---@field format PropList.Format Detected storage format
---@field legacy boolean True if data came from legacy numbered properties
---@field count_path? string Path holding the explicit line count (`path#` or `path/#`), if present
---@field elem_prefix? string Prefix used for legacy elements (`path#/`, `path/`, or `path`), if legacy

---@class PropList.ReadOptions
---@field strict_strings? boolean Reject non-string elements in native `ARRAY` properties (defaults to `true`)
---@field max_lines? integer Safety cap on scanned legacy lines (defaults to `10000`)

---@class PropList.WriteOptions
---@field migrate? boolean Remove the detected legacy list after writing `ARRAY` (defaults to `true`)
---@field remove_empty? boolean Delete `path` instead of writing an empty `ARRAY` when `#lines == 0` (defaults to `false`)
---@field max_scan? integer Upper bound when scanning legacy numbered properties to clean up (defaults to `10000`)

---Normalizes a property path by trimming leading and trailing slashes.
---@param path string
---@return string
local function normalize_path(path)
    return (path:gsub("^/+", ""):gsub("/+$", ""))
end

---Reads an integer count from `count_path` if it holds an `INTEGER` or integer `STRING`.
---@param obj TinyMIRE.Object
---@param count_path string
---@return integer? count
local function read_count_prop(obj, count_path)
    local ptype = obj:prop_type(count_path)
    if ptype == "INTEGER" then
        local val = obj:prop_read(count_path)
        if type(val) == "number" and val >= 0 and math.floor(val) == val then
            return math.floor(val)
        end
    elseif ptype == "STRING" then
        local val = obj:prop_read(count_path)
        if type(val) == "string" and val:match("^%s*%d+%s*$") then
            return math.floor(tonumber(val))
        end
    end
    return nil
end

---Coerces a single legacy property value into a string line.
---@param obj TinyMIRE.Object
---@param elem_path string
---@return string? line
---@return string? err
local function read_legacy_element(obj, elem_path)
    local ptype = obj:prop_type(elem_path)
    if ptype == nil then
        return "", nil
    end
    if ptype == "ARRAY" or ptype == "DICTIONARY" then
        return nil, string.format("Property '%s' has structured type %s; cannot read as text line.", elem_path, ptype)
    end
    local val = obj:prop_read(elem_path)
    if val == nil or val == world.null then
        return "", nil
    end
    if ptype == "REFERENCE" and (type(val) == "table" or type(val) == "userdata") and val.id then
        return "#" .. val.id, nil
    end
    return tostring(val), nil
end

---Detects one legacy list, retaining the line-1 and format precedence.
---@param obj TinyMIRE.Object
---@param norm string
---@param max_lines integer
---@return table? detected
---@return string? err
local function detect_legacy(obj, norm, max_lines)
    if type(max_lines) ~= "number" or max_lines < 0 or max_lines == math.huge
            or math.floor(max_lines) ~= max_lines then
        return nil, "Maximum line limit must be a non-negative integer."
    end
    local hash_path = norm .. "#"
    local slash_hash_path = norm .. "/#"
    local count = read_count_prop(obj, hash_path)
    local count_path = count ~= nil and hash_path or nil
    if count == nil then
        count = read_count_prop(obj, slash_hash_path)
        count_path = count ~= nil and slash_hash_path or nil
    end
    if count ~= nil and count > max_lines then
        return nil, string.format("Property list '%s' exceeds maximum line limit (%s > %s).",
            norm, tostring(count), tostring(max_lines))
    end

    local candidates = {
        { prefix = norm .. "#/", counted_fmt = "counted_slash", uncounted_fmt = "slash" },
        { prefix = norm .. "/",  counted_fmt = "counted_slash", uncounted_fmt = "slash" },
        { prefix = norm,         counted_fmt = "counted_flat",  uncounted_fmt = "flat" },
    }
    local chosen
    for _, cand in ipairs(candidates) do
        if obj:prop_exists(cand.prefix .. "1") then
            chosen = cand
            break
        end
    end
    if not chosen and count ~= nil then
        for _, cand in ipairs(candidates) do
            for i = 2, count do
                if obj:prop_exists(cand.prefix .. tostring(i)) then
                    chosen = cand
                    break
                end
            end
            if chosen then break end
        end
        chosen = chosen or (count_path == slash_hash_path and candidates[2] or candidates[1])
    end
    if not chosen then return nil, nil end
    return {
        count = count,
        count_path = count_path,
        prefix = chosen.prefix,
        format = count ~= nil and chosen.counted_fmt or chosen.uncounted_fmt,
    }, nil
end

---Checks whether `obj` has readable and writable access needed to edit `path`.
---@param obj TinyMIRE.Object
---@param path string
---@return boolean ok
---@return string? err
function proplist.can_edit(obj, path)
    local norm = normalize_path(path)
    if norm == "" then
        return false, "Property path cannot be empty."
    end
    if not obj:prop_can_read(norm) then
        return false, string.format("Read access denied for '%s'.", norm)
    end
    if not obj:prop_can_write(norm) then
        return false, string.format("Write access denied for '%s' (read-only).", norm)
    end
    return true, nil
end

---Reads a property list from `obj` at `path`, auto-detecting native `ARRAY`
---or legacy numbered list formats (`list#`, `list/#`, `list#/1..N`, `list/1..N`, `list1..N`).
---@param obj TinyMIRE.Object
---@param path string
---@param opts? PropList.ReadOptions
---@return string[]? lines
---@return PropList.ReadInfo|string info_or_err
function proplist.read(obj, path, opts)
    opts = opts or {}
    local strict_strings = (opts.strict_strings == nil) and true or opts.strict_strings
    local max_lines = opts.max_lines or 10000

    local norm = normalize_path(path)
    if norm == "" then
        return nil, "Property path cannot be empty."
    end

    if not obj:prop_can_read(norm) then
        return nil, string.format("Permission denied reading '%s'.", norm)
    end

    -- 1. Native TinyMIRE ARRAY property
    local root_type = obj:prop_type(norm)
    if root_type == "ARRAY" then
        local raw = obj:prop_read(norm)
        if type(raw) ~= "table" then
            return nil, string.format("Property '%s' returned invalid ARRAY value.", norm)
        end
        local lines = {}
        for i = 1, #raw do
            local item = raw[i]
            if strict_strings and type(item) ~= "string" then
                return nil, string.format(
                    "Property '%s' contains non-string element at index %d (%s); cannot edit as text list.",
                    norm, i, type(item)
                )
            end
            lines[i] = item
        end
        return lines, { format = "array", legacy = false }
    elseif root_type ~= nil then
        return nil, string.format(
            "Property '%s' already exists with type %s (expected ARRAY or numbered list).",
            norm, root_type
        )
    end
    
    local detected, detect_err = detect_legacy(obj, norm, max_lines)
    if detect_err then return nil, detect_err end
    if detected then
        local lines = {}
        local i = 1
        while true do
            if detected.count ~= nil then
                if i > detected.count then
                    break
                end
            else
                if not obj:prop_exists(detected.prefix .. tostring(i)) then
                    break
                end
                if i > max_lines then
                    return nil, string.format("Property list '%s' exceeds maximum line limit (%d).", norm, max_lines)
                end
            end

            local line, err = read_legacy_element(obj, detected.prefix .. tostring(i))
            if not line then
                return nil, err
            end
            lines[i] = line
            i = i + 1
        end

        return lines, {
            format = detected.format,
            legacy = true,
            count_path = detected.count_path,
            elem_prefix = detected.prefix,
        }
    end

    -- 5. Nothing found yet -> empty new list
    return {}, { format = "none", legacy = false }
end

---Checks whether any list (native `ARRAY` or legacy numbered) exists at `path`.
---@param obj TinyMIRE.Object
---@param path string
---@return boolean exists
function proplist.exists(obj, path)
    local norm = normalize_path(path)
    if norm == "" or not obj:prop_can_read(norm) then
        return false
    end
    if obj:prop_type(norm) == "ARRAY" then
        return true
    end
    if read_count_prop(obj, norm .. "#") ~= nil or read_count_prop(obj, norm .. "/#") ~= nil then
        return true
    end
    return obj:prop_exists(norm .. "#/1") or obj:prop_exists(norm .. "/1") or obj:prop_exists(norm .. "1")
end

---Collects and checks the detected legacy list before any mutations.
---@param obj TinyMIRE.Object
---@param norm string
---@param max_scan integer
---@return string[]? paths
---@return string? err
local function legacy_cleanup_paths(obj, norm, max_scan)
    local detected, err = detect_legacy(obj, norm, max_scan)
    if err then return nil, err end
    local paths = {}
    if not detected then return paths, nil end
    local limit = detected.count or max_scan
    local reached_limit = true
    for i = 1, limit do
        local path = detected.prefix .. tostring(i)
        if obj:prop_exists(path) then
            if not obj:prop_can_write(path) then
                return nil, string.format("Permission denied deleting '%s'.", path)
            end
            paths[#paths + 1] = path
        elseif detected.count == nil then
            reached_limit = false
            break
        end
    end
    if detected.count == nil and reached_limit and obj:prop_exists(detected.prefix .. tostring(max_scan + 1)) then
        return nil, string.format("Property list '%s' exceeds maximum line limit (%d).", norm, max_scan)
    end
    if detected.count_path then
        if not obj:prop_can_write(detected.count_path) then
            return nil, string.format("Permission denied deleting '%s'.", detected.count_path)
        end
        paths[#paths + 1] = detected.count_path
    end
    return paths, nil
end

---Writes `lines` as a native TinyMIRE `ARRAY` at `path`, optionally migrating
---(cleaning up) any legacy numbered list properties afterward.
---@param obj TinyMIRE.Object
---@param path string
---@param lines string[]
---@param opts? PropList.WriteOptions
---@return boolean ok
---@return string? err
function proplist.write(obj, path, lines, opts)
    opts = opts or {}
    local migrate = (opts.migrate == nil) and true or opts.migrate
    local remove_empty = opts.remove_empty or false
    local max_scan = opts.max_scan or 10000

    local norm = normalize_path(path)
    if norm == "" then
        return false, "Property path cannot be empty."
    end
    if not obj:prop_can_write(norm) then
        return false, string.format("Permission denied writing '%s'.", norm)
    end

    local cleanup = {}
    if migrate and obj:prop_type(norm) ~= "ARRAY" then
        local err
        cleanup, err = legacy_cleanup_paths(obj, norm, max_scan)
        if not cleanup then return false, err end
    end

    local out = {}
    for i = 1, #lines do
        out[i] = tostring(lines[i])
    end

    if #out == 0 and remove_empty then
        if obj:prop_exists(norm) then
            obj:prop_delete(norm)
        end
    else
        obj:prop_write(norm, world:array(out))
    end

    for _, old_path in ipairs(cleanup) do
        obj:prop_delete(old_path)
    end

    return true, nil
end

---Writes `lines` in the last-generation legacy FuzzBall format (`path#` = count,
---`path#/1..N` = lines) for compatibility with MPI/scripts that manually walk numbered props.
---Removes a native `ARRAY` at `path` and the detected legacy list.
---@param obj TinyMIRE.Object
---@param path string
---@param lines string[]
---@param opts? { remove_empty?: boolean, max_scan?: integer }
---@return boolean ok
---@return string? err
function proplist.write_legacy(obj, path, lines, opts)
    opts = opts or {}
    local remove_empty = opts.remove_empty or false
    local max_scan = opts.max_scan or 10000

    local norm = normalize_path(path)
    if norm == "" then
        return false, "Property path cannot be empty."
    end

    local count_path = norm .. "#"
    local elem_prefix = norm .. "#/"

    if not obj:prop_can_write(count_path) then
        return false, string.format("Permission denied writing '%s'.", count_path)
    end

    local count = #lines
    for i = 1, count do
        local ep = elem_prefix .. tostring(i)
        if not obj:prop_can_write(ep) then
            return false, string.format("Permission denied writing '%s'.", ep)
        end
    end

    local root_type = obj:prop_type(norm)
    if root_type ~= nil and root_type ~= "ARRAY" then
        return false, string.format("Property '%s' already exists with type %s (expected ARRAY or numbered list).",
            norm, root_type)
    end
    if root_type and not obj:prop_can_write(norm) then
        return false, string.format("Permission denied deleting '%s'.", norm)
    end
    local cleanup = {}
    if not root_type then
        local err
        cleanup, err = legacy_cleanup_paths(obj, norm, max_scan)
        if not cleanup then return false, err end
    end
    local keep = {}

    if count == 0 and remove_empty then
        if obj:prop_exists(count_path) then
            obj:prop_delete(count_path)
        end
    else
        obj:prop_write(count_path, count)
        keep[count_path] = true
        for i = 1, count do
            local ep = elem_prefix .. tostring(i)
            obj:prop_write(ep, tostring(lines[i]))
            keep[ep] = true
        end
    end

    if root_type then
        obj:prop_delete(norm)
    end
    for _, old_path in ipairs(cleanup) do
        if not keep[old_path] and old_path ~= count_path then
            obj:prop_delete(old_path)
        end
    end

    return true, nil
end

---Deletes the value at `path` and the detected legacy list.
---@param obj TinyMIRE.Object
---@param path string
---@param max_scan? integer
---@return boolean ok
---@return string? err
function proplist.delete(obj, path, max_scan)
    local norm = normalize_path(path)
    if norm == "" then
        return false, "Property path cannot be empty."
    end
    if not obj:prop_can_write(norm) then
        return false, string.format("Permission denied deleting '%s'.", norm)
    end
    local cleanup = {}
    if obj:prop_type(norm) ~= "ARRAY" then
        local err
        cleanup, err = legacy_cleanup_paths(obj, norm, max_scan or 10000)
        if not cleanup then return false, err end
    end
    if obj:prop_exists(norm) then
        obj:prop_delete(norm)
    end
    for _, old_path in ipairs(cleanup) do
        obj:prop_delete(old_path)
    end
    return true, nil
end

return proplist
