# Lua scripting

This guide describes the Lua API currently available to TinyMIRE scripters and
world administrators. Lua 5.5.1 is an opt-in language alongside JavaScript.
For runtime research, embedding details, and unfinished development work, see
[Lua development and runtime evaluation](../lua.md).

Scripts normally run with their owner's authority, not the invoking persona's.
Exit-owner and invoker execution require separate approvals; see
[`@program`](../builtin-commands.md#program) and
[capabilities and property grants](capabilities.md). Wizard authority is
available only in invoker mode, subject to the
[wizard execution rules](../security.md#invoker-authority-and-wizard-execution).
Object handles identify objects but do not grant permission to use them.

## Creating and running scripts

An administrator must first enable Lua as described in
[usage](../usage.md#enable-experimental-lua). An active persona can then invoke
a published Lua revision through a single-script room exit:

```text
@program #create demo=LUA
@program #edit demo
print("Hello from Lua!")
.end
@program #publish demo
@open run=demo
go run
```

Changing the draft language does not publish it. The published revision's
language and source are pinned at invocation. If Lua is disabled, a Lua
destination is unavailable; it never falls back to JavaScript. Set the language
before opening the editor: an editor already open on the draft retains its
original language and can overwrite a later language change when saved.

Both `@program #publish` and `#publish-delegated` compile the saved Lua draft
without executing it and reject syntax errors before creating a revision.
They require Lua to be enabled. Compilation does not load imports or check
runtime behavior. See the [command reference](../builtin-commands.md#program)
for editing, revision labels, publishing, and restoring drafts.

## Interactive input

`read()` returns the next line from the connection that invoked the exit,
without its line terminator. It preserves accepted whitespace, including an
empty line. While waiting, input on that connection goes to the script rather
than command or editor dispatch; other connections, even for the same persona,
remain independent. Truncated lines and lines containing unsupported characters
are rejected with a message and the read continues. Telnet processing still
applies, including tab expansion.

An exact `@q` line aborts the entire invocation, even inside `pcall`; it is not
returned to the script. Disconnect also ends the invocation. Input is available
only for the current authorized Lua exit invocation with a live connection;
other invocation paths cannot read. For example:

```lua
print("Enter a name, or @q to quit:")
local name = read()
print("You entered: " .. name)
```

Output accumulated before each `read()` is sent to the invoking connection
before waiting, so it remains visible if the script later fails or is aborted.
Output after the last read is delivered only on successful completion. The
16 KiB output limit applies to the whole invocation, including delivered
prompts. The execution deadline pauses while waiting for input, but the
execution retains its admission slot; there is currently no input idle
timeout. Disconnect or server shutdown releases a waiting read.

## Errors

An uncaught Lua error is sent to the invoking connection with its message and
Lua stack trace, including frames in loaded libraries. Compilation errors and
some allocation failures have no available stack; Lua tail-call optimization
can also omit frames.
Resource-limit failures include a trace when one can be captured. Messages
are limited to 64 KiB and the combined report to 128 KiB; truncation is
explicitly marked. Scalar non-string errors are shown as values; other error
objects are identified by type. Line endings are normalized and control
characters stripped. The failure is also logged to stderr. Undelivered script
output is discarded; prompts already delivered by `read()` remain visible.

Catchable errors can be handled with `pcall`. Recorded resource-limit failures
and an exact `@q` response cannot be turned into successful execution by
catching them. The current error-reporting policy is for development and may
change; it is not a promise of a permanent logging or disclosure interface.

## Libraries

See the separate [Lua standard-library status](../lua-library-status.md)
inventory for function-by-function availability and modifications.

`require("script-uuid")` loads the current published Lua revision of an
enabled script object. Use the script's full canonical UUID, without `#`;
hexadecimal case is ignored. `require("$parser")` looks up `lib/parser` in
registrations on the top-level script, its owner, then the configured global
environment if its registration policy is approved. Nested imports use that
same context, not the nested library's registrations or the invoking persona's
environment. A selected invalid or missing reference fails without falling
through. Bare names, dbrefs, version labels, filesystem paths, `package`, and
Lua's normal searchers are unsupported.

In script-owner or exit-owner mode, the library must have the same owner UUID
as the effective principal, including group owners, or have the public
`script.approved_library` object policy. Invoker mode requires both
`script.approved_library` and `script.invoker_allowed` policies for every
library, including same-owner and nested libraries. A wizard execution also
requires every library to be wizard-owned and have W set.
The same principal is used for nested imports; an approved library
cannot bring in its owner's other unapproved libraries. Code in a library
runs with the top-level script's authority and shares its `world`, `context`,
output and execution limits.

For example, create a Lua script, paste
[lib-cmdparse.lua](../../lua/lib-cmdparse.lua) into its editor, and publish it:

```text
@program #create cmdparse=LUA
@program #edit cmdparse
<paste the library source>
.end
@program #publish cmdparse
examine cmdparse
```

The unnamed publication uses the matching `---@version` and `_VERSION` values
in the library header as its revision label. See
[`@program`](../builtin-commands.md#program) for the detection rules.

Use the **script object's UUID** shown by `examine`, not the published
revision UUID, in the calling script:

```lua
local cmdparse = require("01234567-89ab-cdef-0123-456789abcdef")
local parsed, err = cmdparse.parse(context.command.arguments, {
    options = { verbose = { type = "flag" } }
})
```

Alternatively, register it on the calling script or its owner as `lib/cmdparse`
and use `require("$cmdparse")`. Registration lookup alone does not approve the
library. Aliases resolving to the same UUID share the execution's module cache.

For a differently owned library, a grant manager may authorize a persona to
approve a specific script (or use a broader supported scope), after which
that persona can mark it:

```text
@capability #grant <approver>=script.approve_library object:<library>
@capability #objectgrant <library>=script.approved_library *
@capability #objectrevoke <library>=script.approved_library *
```

Grant managers and unquelled WIZARDs can also manage the approval directly.
Approval applies to the script object, not a particular revision: future
publications do not clear it, but ownership transfer does. Approve only scripts
whose future writers are trusted to run code with importing scripts' authority.
For invoker-mode use, also grant `script.invoker_allowed` to the library; see
[invoker mode](capabilities.md#invoker-mode-and-wizard-authority).

Each execution has its own module cache. The first successful `require` of
each UUID resolves and initializes its then-current published revision; later
imports in that execution return the same value without reloading it.
Revisions are not snapshotted as a whole graph at invocation. A later
execution resolves again, so publication, disabling, ownership changes, or
approval revocation affect its first import. Approval and wizard eligibility
are rechecked on world operations, interactive input, and successful
completion, including for previously imported libraries. Revocation does not
unload code already imported, but an observed loss of required approval
prevents further authorized operations. A module returning `nil` yields `true`; other first return
values, including `false`, are cached. The canonical UUID is passed as the
module chunk's first argument. Cycles, invalid UUIDs, unavailable libraries,
syntax and runtime errors raise catchable Lua errors; failed loads are not
cached. A library source is limited to 1 MiB of UTF-8. Compilation is not
fully metered. Database and callback failures raise an error rather than
returning a missing module.

## Editor completion

The [LuaCATS definition file](../../lua/tinymire.d.lua) describes the current
`world` and `context` APIs for Lua Language Server and compatible editors.
Add its directory to `Lua.workspace.library` in the editor's settings; for
example, in VS Code:

```json
{
  "Lua.workspace.library": ["/path/to/TinyMIRE/lua"]
}
```

Use the actual absolute path to this checkout, or copy the definition file
into your Lua editing workspace. It is metadata for the editor, not runtime
code: do not `require` or execute it. The server supplies the globals itself.
The definitions describe read-only userdata, although editor type checking
does not enforce all of the runtime's immutability or library restrictions.

## World objects and matching

The world API uses object handles, which can be constructed from canonical UUID
strings or obtained by matching:

```lua
local object = world:object("01234567-89ab-cdef-0123-456789abcdef")
local matched, reason = world:match("$example")
local value = object:prop_read("/example", "not set")
print(value)
if object:prop_can_read("/example") and object:prop_exists("/example") then
  print(object:prop_type("/example"))
end
object:prop_write("/example", "hello")
```

`world:match(text)` uses the invoking persona's object-selection context and
returns an object handle, or `nil, "notFound"` / `nil, "ambiguous"`. Invalid
registrations and lookup failures raise an error. It identifies an object
without granting any permission on it. Local non-exits accept case-insensitive
prefixes of the remaining name at word boundaries, retaining punctuation and
spaces (for example, `2020.m` matches `muf-test-2020.muf`). Exact names take
precedence; exits require a complete name or alias. See
[object selection](../usage.md#build-run-and-connect) for the shared matching rules.
Lua library imports use their separate top-level-script registration context
instead. An optional second argument is the canonical UUID of an origin whose
`/_reg` properties the script principal may read; matching then uses that
object's own context. Registered-name lookup using the default invoker also
requires permission to read that invoker's `/_reg`. Global `*persona` lookup
uses the selected principal's privileges, which are the invoker's only in
invoker mode.

`world:match_filtered(text, types[, originUuid])` uses the same selector and
permissions, but considers only the requested object types. `types` is a
nonempty dense array of uppercase names: `ROOM`, `PERSONA`, `EXIT`, `THING`,
`SCRIPT`, or `GROUP`. For example:

```lua
local script, reason = world:match_filtered(context.command.arguments, {"SCRIPT"})
local target = world:match_filtered("box", {"THING", "SCRIPT"})
```

Filtering happens before exact-name precedence and ambiguity checks, not after
selecting an object. An exact name of an excluded type cannot hide an eligible
partial match. Explicit references (`me`, `here`, `#...`, `$...`, `*name`) that
resolve to an excluded type return `nil, "notFound"`; a registration does not
fall through to another source on a type mismatch. Invalid, empty, sparse, or
non-string type lists raise an error; duplicate types are harmless. A filter
does not broaden lookup scope or grant authority, and `USER` is not selectable.
`world:match` uses the same result format without a type filter.

Handles are protected userdata; their `id` is a canonical UUID string.
Possessing one does not grant access. Compare IDs rather than handle identity;
use `matched.id` when a UUID string is needed.

### Object information

Object handles have read-only methods:

| Method | Result |
| --- | --- |
| `object:name()`, `object:type()` | Actual name and uppercase object type, with identity permission. |
| `object:dbref()` | Integer display dbref for a valid non-USER object. |
| `object:owner()` | Owner handle, or `nil` for a USER owner or no owner. |
| `object:location()` | Location handle, or `nil` if absent or a USER. |
| `object:contents()`, `object:exits()` | Direct non-USER contents (excluding rooms and exits), or direct exits, as arrays of handles. |
| `object:flags()` | Array of uppercase flag names. |
| `object:destinations()` | Ordered array of destination handles and the literal `"HOME"`; empty for an unlinked or non-exit object. |
| `object:home()`, `object:drop_to()` | Home or drop-to handle, or `nil` if absent, inapplicable, or a USER. |
| `object:unparse()` | Name and, when permitted, `(#dbref<type><flags>)`; without identity access, `#dbref` alone. |

These are live reads using the effective principal's current permissions.
Locality is relative to the script object in script-owner mode, the exit in
exit-owner mode, or the invoker in invoker mode. Controllers and eligible
unquelled WIZARDs can read their controlled objects. Additional identity, relationship,
and flag grants are separate; an object's non-USER owner and dbref are
readable without those grants. Related USER objects are never returned.
Access denial, including a missing target, raises `Object access denied.`
An allowed contents or exit listing omits DARK things and exits invisible to
the effective principal, but does not otherwise filter by identity permission.

Local room contents and exits and local objects' locations are readable by
default. Hidden containers and DARK rooms restrict contents and locations;
control or a relationship grant on the container bypasses hiding. Controlling
an object also bypasses hiding for its own location. These rules and the
identity exceptions for controlled links are summarized in the
[visibility matrix](../security.md#object-information-visibility).
DARK things and exits restrict identity and listings to their owner (including
the owner of an owning group) or an eligible unquelled wizard. Explicit grants
do not bypass this restriction. DARK is not a privacy screen.

Contents and exits use descending location order, then UUID; destinations use
link order. Collections are tagged array tables, including when empty.
Each query returns at most 4,096 entries and at most 256 KiB of UTF-8 encoded
data; exceeding either limit raises an error instead of returning a partial
result. Separate calls are not a single world snapshot.

## Properties

`object:prop_read(path, default)` returns the native value or the supplied
default when absent (otherwise `nil`). An empty string, zero or false is
present. Reads and mutations check the selected principal's current authority
and grants to the script. The invoker is the principal only in invoker mode.
Approved libraries use the top-level script's grants. Denials raise a catchable
`Property access denied.` error.
An invoker-scoped grant applies only to the invoking persona object and its
specified property paths. Configured property type defaults also apply; they
can match the top-level script or its effective principal as recipient. See
[capabilities and property grants](capabilities.md) for managing these permissions.

`object:prop_env(path)` searches the starting object, then ancestor rooms in
location order, skipping intermediate non-room containers. It returns the first
property allowed by the envprop gate as a native value and source object
handle, or `nil, nil` when none qualifies. Rejected candidates are skipped; invalid
paths and database failures raise errors. Empty strings, zero and false count
as values. The gate uses the effective execution principal, not the starting
object or a caller-selected identity. It is independent of ordinary property
read grants, including grants to scripts; an envprop result does not authorize
`prop_read`. The same gate is used by inherited MPI description reads, with
language-specific traversal and conversion. See
[envprop gate rules](capabilities.md#environment-property-gate-rules).
The lookup checks up to 256 objects in the location chain; cycles and longer
chains raise errors. A source handle does not grant further access.

### Property lists

The experimental [lib-proplist.lua](../../lua/lib-proplist.lua) library can be
published and required like the parser above; it is not automatically installed.
It reads native ARRAY properties and several legacy numbered-property formats
described in [legacy property lists](../design.md#legacy-property-lists).
`proplist.read(object, path)` returns a Lua list and format information, or
`nil` and an error string. `proplist.write(object, path, lines)` writes an
ARRAY and removes the detected legacy list by default; `{migrate = false}`
leaves it in place. `write_legacy` writes the newer `path#` count and
`path#/1`, `path#/2`, ... elements instead. `exists`, `can_edit`, and `delete`
are also available. Property API errors can still raise Lua errors.

The reader prefers an ARRAY at `path`, then the `path#` count over `path/#`,
and chooses the first existing line 1 in `path#/1`, `path/1`, `path1` order.
If line 1 is missing in all formats and a count exists, it looks through the
counted range in the same format order. If every line is missing, it uses the
prefix corresponding to the chosen count. Counted missing lines become empty
strings, including leading and trailing gaps; without a count, reading stops
at the first gap. Legacy reads default to a 10,000-line limit. A non-ARRAY
value at `path` prevents list reading.

Cleanup removes only the detected prefix and chosen count, including sparse
lines within the count. Other formats, other counts, and lines beyond the count
remain; flat names can still overlap unrelated properties. If an ARRAY already
exists at `path`, it is the detected list and legacy properties are not cleaned
up. Uncounted cleanup stops at the first gap. Cleanup is bounded by `max_scan` (default 10,000);
exceeding it or lacking permission to delete a detected property returns an
error before writes begin. `write_legacy` writes its target names even if they
overlap another format. Inspect ambiguous data before conversion.

**Migration is not atomic.** Permission checks and subsequent mutations are
separate, and individual writes and deletions commit separately; errors,
cancellation, or concurrent edits can leave partial changes. Verify the result
and remaining properties afterward. A native ARRAY avoids the multi-property
representation, but ordinary read-modify-write is not an atomic update.

### Values and collections

Property strings, 64-bit integers, finite floats and booleans become Lua
strings, integers, floats and booleans; references become object handles.
Arrays and dictionaries become tagged Lua tables, including nested and empty
collections. JSON null becomes the sentinel `world.null`. A JSON string
consisting of `#` followed by a canonical UUID becomes an object handle;
that string format is reserved for references in JSON values. Dictionary keys
remain strings. Handles, including dangling references, do not imply access.

`object:prop_write(path, value)` infers scalar types and object references.
Dense positive-integer-keyed tables are arrays and string-keyed tables are
dictionaries. Empty tables must be tagged using `world:array()` or
`world:dictionary()`, including when nested; these functions can also tag an
existing table. Tables returned by `prop_read` retain their tags. Mixed-key,
sparse, cyclic or otherwise unsupported tables, nil, non-finite numbers and
top-level `world.null` are rejected. JSON nesting is limited to 64 levels;
integer JSON numbers outside the signed 64-bit range and numeric literals over
128 bytes are rejected on read.
JSON decimals are represented as Lua floating-point numbers and may round.
Only valid UTF-8 can be stored in PostgreSQL text and JSON.
Writing a top-level reference requires its target to exist; reading a
previously stored dangling reference still returns its handle.

### Writes and deletions

`object:prop_can_write(path)` checks current permission for that path, not its
descendants; it returns false for denied or unavailable targets and raises an
error for other failures. `object:prop_delete(path)` removes only the value, while
`object:prop_delete_tree(path)` removes the value and descendants atomically;
the latter fails if any affected path is not writable. Missing values are
allowed for both deletions. Each write or deletion commits independently, so
later script errors or cancellation do not undo earlier successful operations.
There are no messaging or cross-language calls.

### Atomic updates

`object:prop_increment(path, delta)` atomically adds a numeric delta (default
integer `1`) and returns the new number. A missing property is created with
the delta's type and value. INTEGER properties accept only integer deltas and
reject signed 64-bit overflow; FLOAT properties accept either numeric type,
using floating-point arithmetic, which can round large integers. Non-numeric
properties, non-finite deltas and non-finite results are rejected.

`object:prop_array_append(path, values)` atomically appends the elements of a
dense array and returns the new length. A missing property becomes an array,
even for an empty batch; an existing non-array is rejected. Append a nested
array by placing it inside the batch. The usual collection conversion rules
apply, including tagging an empty batch with `world:array()`. The resulting
JSON text must not exceed 8 MiB.

Both operations require current read and write permission. Each commits
independently; validation and authorization failures leave the property
unchanged. Concurrent property mutations are coordinated so updates do not
overwrite one another. Cancellation, a lost database response, or a Lua
resource error may occur after the update commits.

### Copying and moving properties

`object:prop_copy(source_path, destination_path, destination_object, options)`
and `object:prop_move(...)` atomically transfer property values and return the
number transferred. The destination object defaults to the source object.
By default the source is one literal path, even if it contains wildcard
characters; the destination is the exact new path. A missing source raises an
error. Children are not implicitly transferred or deleted.

Set `options` to `{pattern=true}` to select values using the `prop_find`
wildcard syntax. Pass `nil` for the destination object to use the source object:

```lua
object:prop_copy("/old/**", "/new", nil, {pattern=true})
```

In pattern mode, the destination is a directory and matched values retain
their path relative to the components preceding the first wildcard component.
Thus `/old/a/b` maps to `/new/a/b`; `/old/**` matches descendants, not the
value at `/old`. A trailing slash selects immediate children. If the pattern
contains no wildcard component, the prefix is the source's parent directory.
The destination directory may be `"/"` or `""` for the root. Implicit
directories are not values and are not transferred. No matches returns `0`.
Unreadable sources are filtered as in `prop_find`.

Copy requires source read and destination write permission; move also requires
source write permission. Existing destination values, duplicate destination
paths, or overlapping selected source and destination values on the same
object cause the whole operation to fail. Path identity is case-insensitive.
Existing descendants that are not themselves destination values are preserved.
A dangling top-level reference cannot be newly assigned, so its transfer fails;
embedded JSON references retain their existing behavior.

Transfers use the `prop_find` pattern and visible-tree limits. Each operation
also limits source and destination path bytes to 256 KiB apiece, and the total
logical value bytes to 8 MiB: UTF-8 bytes for strings and JSON text, 16 bytes
for references, one for booleans, and eight for numbers. Exceeding a limit
raises an error rather than performing a partial transfer. Each call commits
independently; cancellation, a lost database response, or a Lua resource
error may occur after commit.

Property paths are limited to 64 KiB of UTF-8; a property result larger than
the 8 MiB Lua memory ceiling is rejected. JSON conversion also consumes the
Lua work budget.

## Pronouns

`object:pronoun(type)` resolves `subjective` (`s`), `objective` (`o`),
`possessive` (`p`), `absolute_possessive` (`a`), or `reflexive` (`r`).
`absolute possessive` and `absolute-possessive` are also accepted. Type names
are case-insensitive; an uppercase initial capitalizes the first character
of the result. Unknown types raise an error.

The object's `/%s`, `/%o`, `/%p`, `/%a`, and `/%r` STRING properties override
individual forms, including when the value is empty. Otherwise, the service
matches the object's `gender` STRING; if absent or blank, it uses `sex`.
Matching trims whitespace and compares the complete value case-insensitively.
An unrecognized nonblank gender uses the fallback rather than consulting sex.
Relevant non-STRING properties raise an error. The overrides and defaults are
read through a narrow service exception, not ordinary property-read authority;
see [security](../security.md#property-access).

`object:pronoun_sub(text)` substitutes `%s`, `%o`, `%p`, `%a`, `%r`, and
their uppercase variants. `%n` and `%N` use the actual object name (the
uppercase form capitalizes its initial) and require identity permission;
`/%n` is never consulted. `%%`
produces `%`, and unknown codes and a trailing `%` remain unchanged. Inserted
values are not substituted recursively. One call observes a single coordinated
snapshot; separate calls observe subsequent edits.

The configured global environment's `/_pronoun_defaults` is an ARRAY of
strings, each containing comma-separated aliases, `::`, and five comma-separated
forms in subjective, objective, possessive, absolute possessive, reflexive order.
The reserved `*` alias must appear alone in exactly one entry and supplies the
fallback for missing or unrecognized values. For example:

```text
male,m,man,boy,boi,masculine,masc,stallion,buck,bull,todd,tod::he,him,his,his,himself
female,f,woman,girl,feminine,fem,femme,mare,doe,cow,vixen::she,her,her,hers,herself
neuter,neutral,n,it,thing,object,inanimate,none::it,it,its,its,itself
herm,hermaphrodite,shi,hir,shi/hir::shi,hir,hir,hirs,hirself
they,nonbinary,non-binary,nb,enby,both,androgynous,androgyne,genderqueer,fluid,genderfluid,agender,bigender,pangender,intersex,either,other,unspecified::they,them,their,theirs,themself
plural,they/them (plural),they/them,group,swarm,hive,collective::they,them,their,theirs,themselves
spivak,e,ey,e/em,ey/em::ey,em,eir,eirs,emself
xe,xem,xe/xem,ze,zir,ze/zir::xe,xem,xyr,xyrs,xemself
ze/hir,sie::ze,hir,hir,hirs,hirself
fae,faer,fae/faer::fae,faer,faer,faers,faerself
thon,thons::thon,thon,thons,thons,thonself
*::they,them,their,theirs,themself
```

New worlds are seeded with these entries. If the property is absent, the
same built-in defaults are used for existing worlds. A present property
replaces them entirely. A non-array, non-string entry, duplicate alias,
missing fallback, empty alias/form, or wrong number of forms raises an error.
Aliases and forms cannot contain the delimiters; surrounding whitespace is
trimmed. Changes take effect on the next call. Existing worlds can install
these defaults using the [data operation](../usage.md#installing-pronoun-defaults).

The defaults JSON text and each input, result, relevant STRING property, and
object name are limited to 64 KiB of UTF-8; the array is limited to 512
entries. Exceeding a limit raises an error. Lua input and output also consume
the normal work budget.

## Property metadata and directories

`object:prop_can_read(path)` checks current read permission, including for a
missing value. It returns `false` for denied or unavailable targets and raises
an error for other failures. `object:prop_exists(path)` tests for a value, not
an implicit directory, and `object:prop_type(path)` returns its type or `nil`
when absent. Both raise an error on denial. These metadata operations do not
fetch the property value and do not grant permission to a subsequent read.
They use the same path normalization and authorization as `:prop_read()`.

`object:prop_is_dir(path)` returns whether a path has at least one readable
descendant, even if it has no value. `"/"` or `""` selects the root; it is a
directory when there is at least one readable property. A denied directory
raises an error, and inaccessible descendants do not make a directory visible.

`object:prop_list_dir(path, pattern)` returns an array of full paths for the
directory's immediate readable children, including implicit directories.
The optional pattern defaults to `*` and matches the child name, not the full
path. `object:prop_find(pattern)` returns full paths for readable values and
implicit directories matching a full-path pattern. Both use the same
case-insensitive wildcard syntax as [examine](../builtin-commands.md#examine),
including a final `**` for recursive `prop_find` searches. In
`prop_list_dir`, `**` is a child-name wildcard, not recursion. Results have
no trailing directory marker, are ordered by case-folded tree components, and
use the tree's retained spelling. Empty results are tagged array tables.
Listings filter inaccessible paths; a directly requested inaccessible
directory raises an error. Permission checks use the effective principal and
grants to the script, and each call observes current permissions.

For these experimental searches, patterns are limited to 512 UTF-16 code
units total and 128 per component, with at most 128 path components. The
visible tree is limited to 4,096 stored values and 256 KiB of UTF-8 paths;
the same limits apply to result paths. These bounds cover the whole object
for both listing and finding, even when a pattern matches only part of it.
Wildcard matching also has a work limit; exceeding any limit raises an error
instead of returning a partial result. Inaccessible values are excluded from
these counts.

## Invocation context

The global `context` is a read-only view of the server's invocation snapshot.
For the currently supported script exit:

```lua
print(context.origin.kind)                 -- command
print(context.invocation.kind)             -- exit
print(context.initiator.id)               -- persona UUID
print(context.invocation.trigger.id)      -- exit UUID
print(context.script.id, context.script.revisionId)
print(context.authority.principal.id)     -- effective principal's UUID
print(context.command.line, context.command.name)
print(context.command.arguments)           -- text after the exit name
print(context:status("command.arguments")) -- available
```

| Field | Meaning |
| --- | --- |
| `origin.kind` | `"command"` when invoked through the command dispatcher. |
| `origin.chain` | Unavailable: causal chains are not implemented. |
| `invocation.kind` | `"exit"` for the supported exit path. |
| `invocation.trigger` | The triggering exit. |
| `invocation.caller` | Not applicable to a direct exit invocation. |
| `initiator` | The invoking persona. |
| `location` | The invoking persona's location captured when execution starts; withheld if hidden from the principal. |
| `script` | The script object; `script.revisionId` is the pinned revision UUID and `script.owner` is its owner at invocation. |
| `authority.principal`, `authority.mode` | The selected principal and `"scriptOwner"`, `"exitOwner"`, or `"invoker"`. Property operations check current principal permissions and applicable script grants. |
| `process.id` | The generated execution UUID, not a world object. |
| `event` | Not applicable to the currently supported exit invocation. |
| `command.line` | The full accepted Telnet input line, before command parsing, without its line terminator. It is unavailable if input was truncated or rejected. Telnet processing can transform input, for example by expanding tabs. |
| `command.name` | The entered exit name or alias used for matching, preserving its case. For `go north`, this is `north`, not `go`. Unavailable when `:` or `"` shorthand was rewritten to `pose` or `say` before matching. |
| `command.arguments` | Text after the matched name and one separating space, preserving additional leading and trailing spaces; `""` when no suffix remains. Unavailable if the input was truncated or rejected. |
| `command.truncated`, `command.rejected` | Booleans reporting the input reader's truncation and rejected-character flags. |

Object-valued fields expose `.id`, a canonical UUID string, and `.object`, a
Lua handle usable with the existing `:prop_read()` API. The ID is the stable
way to compare identities; handles made by separate accesses need not compare
equal. A handle does not grant authority. The context and its nested values
are protected userdata, but Lua code can reassign its own `context` global;
that does not alter server-held identities or authorization.

An absent value is `nil`. `context:status("field.path")` returns `available`,
`notApplicable`, `unavailable`, or `withheld`. Unknown fields and status
paths raise an error.
Known nested paths can be checked even when their parent is `nil`. A group is
available if any of its fields are available; otherwise its status reflects
its unavailable fields, with `withheld` taking precedence over `unavailable`
and then `notApplicable`. The current exit API does not produce `withheld`,
but reserves it for future disclosure rules. Values and statuses are
snapshots; a present `false` or empty string is not an absent value.

Only command dispatch supplies the full command line. Other invocation paths
without command input report command information and origin as unavailable
rather than inventing it. Exit matching and argument eligibility are described
in the [command reference](../builtin-commands.md#go). For shorthand rewritten
to `pose` or `say`, arguments follow the rewritten matching text, while
`command.line` retains the entered line.

## Output and execution limits

`print` captures tab-separated values and a newline; output is sent
only to the invoking connection with control characters stripped. Output is
limited to 16 KiB; undelivered output is discarded on failure. There is no
Lua stderr API. Lua shares the configured admission and wall deadline with
JavaScript. Its provisional independent limits are 8 MiB of Lua allocations
and 500,000 work units. Property calls, instructions, pattern matching, and
selected string and table operations consume the work budget.

The library set includes base and math, the Lua table library, and the string
library except `string.dump`. `utf8`, `coroutine`, `setmetatable`, file and
dynamic loading, `collectgarbage`, and `warn` remain unavailable. See
[Lua standard-library status](../lua-library-status.md) for the full inventory.

String transformations and formatting charge input and result sizes; `byte`
and `sub` charge their results rather than the whole input. Table operations
charge for affected ranges, allocation sizes, and sort comparisons. An
operation may exhaust the budget even when stock Lua would otherwise succeed.
Compilation is memory-limited and shares the execution admission slots and
wall deadline, but is not fully work-metered.

Cancellation and timeouts may return before a blocked host call or native work
finishes; the execution's capacity slot remains occupied until cleanup
finishes. Lua's memory ceiling does not cover all server allocations. See
[Lua development](../lua.md#current-implementation) for the implementation
details and remaining limits.
