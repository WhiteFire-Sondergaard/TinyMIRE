---@meta _

-- Editor definitions only. TinyMIRE supplies the globals; this file must not be
-- loaded or executed by a script.

---Wait for a line from the invoking connection, preserving accepted whitespace.
---Only available to a Lua exit invocation with a live connection.
---An exact `@q` line aborts the invocation rather than returning.
---@return string line Input without its line terminator.
function read() end

---@alias TinyMIRE.PropertyType
---| '"STRING"'
---| '"INTEGER"'
---| '"FLOAT"'
---| '"BOOLEAN"'
---| '"REFERENCE"'
---| '"ARRAY"'
---| '"DICTIONARY"'

---@alias TinyMIRE.ObjectType
---| '"ROOM"'
---| '"PERSONA"'
---| '"EXIT"'
---| '"THING"'
---| '"SCRIPT"'
---| '"GROUP"'

---@alias TinyMIRE.ContextStatus
---| '"available"'
---| '"notApplicable"'
---| '"unavailable"'
---| '"withheld"'

---@alias TinyMIRE.ContextPath
---| '"origin"'
---| '"origin.kind"'
---| '"origin.chain"'
---| '"invocation"'
---| '"invocation.kind"'
---| '"invocation.trigger"'
---| '"invocation.trigger.id"'
---| '"invocation.trigger.object"'
---| '"invocation.caller"'
---| '"invocation.caller.id"'
---| '"invocation.caller.object"'
---| '"initiator"'
---| '"initiator.id"'
---| '"initiator.object"'
---| '"location"'
---| '"location.id"'
---| '"location.object"'
---| '"script"'
---| '"script.id"'
---| '"script.object"'
---| '"script.revisionId"'
---| '"script.owner"'
---| '"script.owner.id"'
---| '"script.owner.object"'
---| '"authority"'
---| '"authority.principal"'
---| '"authority.principal.id"'
---| '"authority.principal.object"'
---| '"authority.mode"'
---| '"process"'
---| '"process.id"'
---| '"event"'
---| '"command"'
---| '"command.line"'
---| '"command.name"'
---| '"command.arguments"'
---| '"command.truncated"'
---| '"command.rejected"'

---A world-object handle. Possessing it does not grant authority.
---@class TinyMIRE.Object
---@field id string Canonical UUID.
local Object = {}

---Read the actual object name, subject to identity permission.
---@return string name
function Object:name() end

---Read the object type, subject to identity permission.
---@return TinyMIRE.ObjectType type
function Object:type() end

---Read the display dbref of a valid non-USER object.
---@return integer dbref
function Object:dbref() end

---Read the owner; USER owners are withheld and return nil.
---@return TinyMIRE.Object? owner
function Object:owner() end

---Read the current location, subject to relationship and hiding rules.
---@return TinyMIRE.Object? location
function Object:location() end

---Read direct contents except rooms and exits, ordered by movement order.
---Requires relationship access and fails if the result exceeds the limit.
---@return TinyMIRE.Object[] contents
function Object:contents() end

---Read direct exits in movement order, subject to relationship permission.
---@return TinyMIRE.Object[] exits
function Object:exits() end

---Read the object's flag names, subject to flag-read permission.
---@return string[] flags
function Object:flags() end

---Read ordered exit destinations as object handles or the string "HOME".
---Returns an empty array for an unlinked or non-exit object.
---@return (TinyMIRE.Object|"HOME")[] destinations
function Object:destinations() end

---Read a persona or thing's home; nil for other types or a withheld USER.
---@return TinyMIRE.Object? home
function Object:home() end

---Read a room's drop-to; nil if absent, inapplicable, or a withheld USER.
---@return TinyMIRE.Object? destination
function Object:drop_to() end

---Format an object according to identity, flag and link permissions.
---@return string display
function Object:unparse() end

---Read a native property value using the script owner's current permissions.
---Returns the supplied default, or nil, when absent. Access denial raises an error.
---@param path string Property path, at most 64 KiB of UTF-8.
---@param default? any
---@return any value
function Object:prop_read(path, default) end

---Find the first readable property on this object or an ancestor room.
---Returns nil, nil when no readable value exists; other failures raise an error.
---@param path string Property path, at most 64 KiB of UTF-8.
---@return any value
---@return TinyMIRE.Object? source
function Object:prop_env(path) end

---Whether the script owner may read this path, even if it has no value.
---Returns false for denied or unavailable targets; other failures raise an error.
---@param path string Property path, at most 64 KiB of UTF-8.
---@return boolean allowed
function Object:prop_can_read(path) end

---Whether this path has a value. A directory without a value does not exist for this operation.
---Raises an error when access is denied.
---@param path string Property path, at most 64 KiB of UTF-8.
---@return boolean exists
function Object:prop_exists(path) end

---Return the type of the value at this path, or nil if absent.
---Raises an error when access is denied.
---@param path string Property path, at most 64 KiB of UTF-8.
---@return TinyMIRE.PropertyType? type
function Object:prop_type(path) end

---Whether this path has a readable descendant. The root is "/" or "".
---Raises an error if the requested directory is inaccessible.
---@param path string Directory path, at most 64 KiB of UTF-8.
---@return boolean is_directory
function Object:prop_is_dir(path) end

---Find readable values and implicit directories using a full-path wildcard pattern.
---A final ** matches descendants recursively. Results are full paths.
---@param pattern string Property wildcard pattern.
---@return string[] paths
function Object:prop_find(pattern) end

---List readable immediate children, including implicit directories, as full paths.
---The optional wildcard pattern matches child names only; the root is "/" or "".
---@param path string Directory path, at most 64 KiB of UTF-8.
---@param pattern? string Child-name wildcard; defaults to "*".
---@return string[] paths
function Object:prop_list_dir(path, pattern) end

---Whether the script owner may write the path. This does not check descendants.
---Returns false for denied or unavailable targets; other failures raise an error.
---@param path string Property path, at most 64 KiB of UTF-8.
---@return boolean allowed
function Object:prop_can_write(path) end

---Write a native Lua property value using the script owner's current permissions.
---Use world:array() or world:dictionary() for empty tables, including nested tables.
---@param path string Property path, at most 64 KiB of UTF-8.
---@param value string|number|boolean|TinyMIRE.Object|table
function Object:prop_write(path, value) end

---Remove only the value at this path, leaving descendants.
---@param path string Property path, at most 64 KiB of UTF-8.
function Object:prop_delete(path) end

---Atomically remove this value and descendants if every affected path is writable.
---@param path string Property path, at most 64 KiB of UTF-8.
function Object:prop_delete_tree(path) end

---Atomically add delta (default 1), creating a missing property with that value.
---Requires read and write permission; rejects incompatible types and overflow.
---@param path string Property path, at most 64 KiB of UTF-8.
---@param delta? number
---@return number value New value.
function Object:prop_increment(path, delta) end

---Atomically append the elements of an array, creating a missing array.
---Requires read and write permission; returns the new array length.
---@param path string Property path, at most 64 KiB of UTF-8.
---@param values table Dense array; use world:array() for an empty array.
---@return integer length
function Object:prop_array_append(path, values) end

---@class TinyMIRE.PropertyTransferOptions
---@field pattern? boolean Treat the source as a full-path wildcard pattern.

---Atomically copy property values, returning the number copied.
---By default the source is one literal value and the destination is this object.
---@param source_path string Literal property path or wildcard pattern.
---@param destination_path string Literal destination path or directory for a pattern.
---@param destination_object? TinyMIRE.Object
---@param options? TinyMIRE.PropertyTransferOptions
---@return integer count
function Object:prop_copy(source_path, destination_path, destination_object, options) end

---Atomically move property values, returning the number moved.
---By default the source is one literal value and the destination is this object.
---@param source_path string Literal property path or wildcard pattern.
---@param destination_path string Literal destination path or directory for a pattern.
---@param destination_object? TinyMIRE.Object
---@param options? TinyMIRE.PropertyTransferOptions
---@return integer count
function Object:prop_move(source_path, destination_path, destination_object, options) end

---@alias TinyMIRE.PronounType
---| '"s"' | '"subjective"'
---| '"o"' | '"objective"'
---| '"p"' | '"possessive"'
---| '"a"' | '"absolute_possessive"'
---| '"r"' | '"reflexive"'

---Resolve a pronoun; an uppercase initial capitalizes the result.
---@param pronoun_type TinyMIRE.PronounType|string
---@return string value
function Object:pronoun(pronoun_type) end

---Substitute pronoun codes, %n/%N for the actual object name, and %%.
---@param text string Text, at most 64 KiB of UTF-8.
---@return string result
function Object:pronoun_sub(text) end

---A world-object reference captured in the invocation snapshot.
---@class TinyMIRE.ObjectReference
---@field id string Canonical UUID; compare IDs rather than handle identity.
---@field object TinyMIRE.Object Immutable handle; grants no authority.

---@class TinyMIRE.ScriptReference: TinyMIRE.ObjectReference
---@field revisionId string UUID of the pinned published revision.
---@field owner TinyMIRE.ObjectReference Script owner at invocation.

---@class TinyMIRE.Origin
---@field kind "command" The root origin for a command invocation.
---@field chain nil Causal chains are not implemented.

---@class TinyMIRE.Invocation
---@field kind? "exit" The immediate invocation kind, when known.
---@field trigger? TinyMIRE.ObjectReference Triggering exit, if applicable.
---@field caller nil Not applicable to the current exit invocation.

---@class TinyMIRE.Authority
---@field principal TinyMIRE.ObjectReference The selected script or exit owner.
---@field mode "scriptOwner"|"exitOwner"

---@class TinyMIRE.Process
---@field id string Execution UUID, not a world object.

---@class TinyMIRE.Command
---@field line? string Accepted Telnet line before parsing; unavailable if truncated or rejected.
---@field name? string Matched entered exit name or alias; unavailable for rewritten shorthand.
---@field arguments? string Text after one separator; unavailable if truncated or rejected.
---@field truncated boolean Whether the input was truncated.
---@field rejected boolean Whether the input reader rejected characters.

---Read-only server invocation snapshot. Groups or fields may be nil when absent.
---@class TinyMIRE.Context
---@field origin? TinyMIRE.Origin
---@field invocation? TinyMIRE.Invocation
---@field initiator TinyMIRE.ObjectReference
---@field location? TinyMIRE.ObjectReference
---@field script TinyMIRE.ScriptReference
---@field authority TinyMIRE.Authority
---@field process TinyMIRE.Process
---@field event nil Not applicable to the current exit invocation.
---@field command? TinyMIRE.Command
context = {}

---Explain whether a known context path is available; unknown paths raise an error.
---A present empty string or false is available. Statuses are snapshot values.
---@param path TinyMIRE.ContextPath
---@return TinyMIRE.ContextStatus status
function context:status(path) end

---The world API uses canonical UUIDs, not dbrefs.
---@class TinyMIRE.World
---@field null userdata Sentinel for JSON null inside collections.
world = {}

---Create an object handle. Access is checked on each property operation.
---@param id string Canonical UUID of a world object.
---@return TinyMIRE.Object object
function world:object(id) end

---Tag a dense array table, or create an empty array.
---@param value? table
---@return table
function world:array(value) end

---Tag a string-keyed dictionary table, or create an empty dictionary.
---@param value? table
---@return table
function world:dictionary(value) end

---Match using the invoking persona's context; the result grants no authority.
---Non-exits allow word-boundary prefixes preserving punctuation; exits need exact names or aliases.
---@param name string Object selector.
---@param origin? string Optional controlled origin object's canonical UUID.
---@return TinyMIRE.Object? object Handle, or nil if not found or ambiguous.
---@return "notFound"|"ambiguous"|nil reason
function world:match(name, origin) end

---Match only the requested types, before applying precedence or ambiguity rules.
---Uses the same scope, word-boundary prefixes, and exact exit aliases as world:match.
---Wrong-type references return nil, "notFound"; invalid type lists raise an error.
---@param name string Object selector.
---@param types TinyMIRE.ObjectType[] Nonempty dense array of allowed types.
---@param origin? string Optional controlled origin object's canonical UUID.
---@return TinyMIRE.Object? object Handle, or nil if not found or ambiguous.
---@return "notFound"|"ambiguous"|nil reason
function world:match_filtered(name, types, origin) end
