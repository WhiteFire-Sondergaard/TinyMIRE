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

---A read-only property. Both fields are strings; arrays and dictionaries are JSON text.
---@class TinyMIRE.Property
---@field type TinyMIRE.PropertyType
---@field value string

---A read-only world-object handle. Possessing it does not grant authority.
---@class TinyMIRE.Object
local Object = {}

---Read a property using the script owner's current permissions.
---Returns nil when absent and raises an error when access is denied.
---@param path string Property path, at most 64 KiB of UTF-8.
---@return TinyMIRE.Property? property
function Object:property(path) end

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

---A world-object reference captured in the invocation snapshot.
---@class TinyMIRE.ObjectReference
---@field id string Canonical UUID; compare IDs rather than handle identity.
---@field object TinyMIRE.Object Read-only handle; grants no authority.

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
---@field principal TinyMIRE.ObjectReference The script owner.
---@field mode "scriptOwner"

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
world = {}

---Create a read-only object handle. Access is checked when reading a property.
---@param id string Canonical UUID of a world object.
---@return TinyMIRE.Object object
function world:object(id) end

---Match using the invoking persona's context; the result grants no authority.
---@param name string Object selector.
---@param origin? string Optional controlled origin object's canonical UUID.
---@return string? id Canonical UUID, or nil if not found or ambiguous.
---@return "notFound"|"ambiguous"|nil reason
function world:match(name, origin) end
