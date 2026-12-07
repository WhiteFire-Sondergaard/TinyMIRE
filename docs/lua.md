# Lua: experimental API and runtime evaluation

**Status:** A restricted, opt-in Lua 5.5.1 runtime is integrated alongside
[GraalJS](javascript.md). The language-neutral API and authority requirements
are in [extensions](extensions.md). The research below includes earlier
standalone probes, which must not be confused with server measurements.

## Current experimental API

Enable the native library as described in [usage](usage.md#enable-experimental-lua).
Rebuild the library after updating TinyMIRE so that it includes the current
context and library adapters.
An active persona can then invoke a published Lua revision through a
single-script room exit:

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
runtime behavior; direct SQL publication does not perform this check.

### Interactive input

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

### Development error reporting

For development, an uncaught Lua error is sent to the invoking connection
with its message and Lua stack trace, including frames in loaded libraries.
Compilation errors and some allocation failures have no available stack; Lua
tail-call optimization can also omit frames.
Resource-limit failures include a trace when one can be captured. Messages
are limited to 64 KiB and the combined report to 128 KiB; truncation is
explicitly marked. Scalar non-string errors are shown as values; other error
objects are identified by type. Line endings are normalized and control
characters stripped. The failure is also logged to stderr. Undelivered script
output is still discarded; prompts already delivered by `read()` remain visible.

This is a development-time policy. When logging is designed and implemented,
decide what error details and traces should be shown to callers and written
to logs, taking into account possible disclosure of script and world data.
Rebuild the native Lua shim to enable these reports; an older shim is rejected
when Lua is configured.

### Libraries

See the separate [Lua standard-library status](lua-library-status.md) inventory
for function-by-function availability and shim modifications.

`require("script-uuid")` loads the current published Lua revision of an
enabled script object. Use the script's full canonical UUID, without `#`;
hexadecimal case is ignored. `require("$parser")` looks up `lib/parser` in
registrations on the top-level script, its owner, then the configured global
environment if its registration policy is approved. Nested imports use that same context, not the nested library's
registrations or the invoking persona's environment. A selected invalid or
missing reference fails without falling through. Bare names, dbrefs, version
labels, filesystem paths, `package`, and Lua's normal searchers are unsupported.

The library must have the same owner UUID as the effective principal, including
group owners, or have the public `script.approved_library` object policy.
The same principal is used for nested imports; an approved library
cannot bring in its owner's other unapproved libraries. Code in a library
runs with the top-level script's authority and shares its `world`, `context`,
output and execution limits.

For example, create a Lua script, paste [lib-cmdparse.lua](../lua/lib-cmdparse.lua)
into its editor, and publish it:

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
[`@program`](builtin-commands.md#program) for the detection rules.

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
publications and ownership changes do not clear it. Approve only scripts whose
future writers are trusted to run code with importing scripts' authority.

Each execution has its own module cache. The first successful `require` of
each UUID resolves and initializes its then-current published revision; later
imports in that execution return the same value without rechecking approval.
Revisions are not snapshotted as a whole graph at invocation. A later
execution resolves again, so publication, disabling, ownership changes, or
approval revocation affect its first import. Revocation does not unload code
already imported. A module returning `nil` yields `true`; other first return
values, including `false`, are cached. The canonical UUID is passed as the
module chunk's first argument. Cycles, invalid UUIDs, unavailable libraries,
syntax and runtime errors raise catchable Lua errors; failed loads are not
cached. A library source is limited to 1 MiB of UTF-8. Compilation is not
fully metered. Database and callback failures raise an error rather than
returning a missing module.

### Editor completion

The [LuaCATS definition file](../lua/tinymire.d.lua) describes the current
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
Keep the definitions in sync when the implemented API changes.

The world API uses canonical UUID strings for handles:

```lua
local object = world:object("01234567-89ab-cdef-0123-456789abcdef")
local id, reason = world:match("$example")
local value = object:prop_read("/example", "not set")
print(value)
if object:prop_can_read("/example") and object:prop_exists("/example") then
  print(object:prop_type("/example"))
end
object:prop_write("/example", "hello")
```

`world:match(text)` uses the invoking persona's object-selection context and
returns a UUID, or `nil, "notFound"` / `nil, "ambiguous"`. Invalid
registrations and lookup failures raise an error. It identifies an object
without granting any permission on it. Local non-exits accept case-insensitive
prefixes of the remaining name at word boundaries, retaining punctuation and
spaces (for example, `2020.m` matches `muf-test-2020.muf`). Exact names take
precedence; exits require a complete name or alias. See
[object selection](usage.md#build-run-and-connect) for the shared matching rules.
Lua library imports use their separate
top-level-script registration context instead. An optional second argument is
the canonical UUID of an origin whose `/_reg` properties the script principal
may read; matching then uses that object's own context. Registered-name lookup
using the default invoker also requires permission to read that invoker's
`/_reg`. Global `*persona` lookup uses the script principal's privileges, not
the invoker's.

`world:match_filtered(text, types[, originUuid])` uses the same selector and
permissions, but considers only the requested object types. `types` is a
nonempty dense array of uppercase names: `ROOM`, `PERSONA`, `EXIT`, `THING`,
`SCRIPT`, or `GROUP`. For example:

```lua
local id, reason = world:match_filtered(context.command.arguments, {"SCRIPT"})
local target = world:match_filtered("box", {"THING", "SCRIPT"})
```

Filtering happens before exact-name precedence and ambiguity checks, not after
selecting an object. An exact name of an excluded type cannot hide an eligible
partial match. Explicit references (`me`, `here`, `#...`, `$...`, `*name`) that
resolve to an excluded type return `nil, "notFound"`; a registration does not
fall through to another source on a type mismatch. Invalid, empty, sparse, or
non-string type lists raise an error; duplicate types are harmless. A filter
does not broaden lookup scope or grant authority, and `USER` is not selectable.
`world:match` remains unchanged.

Handles are protected userdata; their `id` is a canonical UUID string.
Possessing one does not grant access. `object:prop_read(path, default)` returns
the native value or the supplied default when absent (otherwise `nil`). An
empty string, zero or false is present. Reads and mutations check the selected principal's current authority and
grants to the script, not the invoker's general authority.
Approved libraries use the top-level script's grants. Denials raise a catchable
`Property access denied.` error. The old `:property()` method is removed.
An invoker-scoped grant applies only to the invoking persona object and its
specified property paths. Configured property type defaults also apply; they
can match the top-level script or its effective principal as recipient.

`object:prop_env(path)` searches the starting object, then ancestor rooms in
location order, skipping intermediate non-room containers. It returns the first
readable property's native value and its source object handle, or `nil, nil`
when no readable value exists. Inaccessible candidates are skipped; invalid
paths and database failures raise errors. Empty strings, zero and false count
as values. The lookup uses the effective principal's current permissions and grants
to the script, not the invoker's authority. It checks up to 256 objects in the
location chain; cycles and longer
chains raise errors. A source handle does not grant further access.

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

`object:prop_can_write(path)` checks current permission for that path, not its
descendants; it returns false for denied or unavailable targets and raises an
error for other failures. `object:prop_delete(path)` removes only the value, while
`object:prop_delete_tree(path)` removes the value and descendants atomically;
the latter fails if any affected path is not writable. Missing values are
allowed for both deletions. Each write or deletion commits independently, so
later script errors or cancellation do not undo earlier successful operations.
There are no messaging or cross-language calls.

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
The database copies typed values directly, without Lua conversion. A dangling
top-level reference cannot be newly assigned, so its transfer fails; embedded
JSON references retain their existing behavior.

Transfers use the `prop_find` pattern and visible-tree limits. Each operation
also limits source and destination path bytes to 256 KiB apiece, and the total
logical value bytes to 8 MiB: UTF-8 bytes for strings and JSON text, 16 bytes
for references, one for booleans, and eight for numbers. Exceeding a limit
raises an error rather than performing a partial transfer. Each call commits
independently; cancellation, a lost database response, or a Lua resource
error may occur after commit.

Property paths are limited to 64 KiB of UTF-8; a property result larger than
the 8 MiB state ceiling is rejected. JSON conversion also consumes the Lua
work budget. Java/JDBC allocations are not included in the state ceiling.

### Pronouns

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
see [security](security.md#property-access).

`object:pronoun_sub(text)` substitutes `%s`, `%o`, `%p`, `%a`, `%r`, and
their uppercase variants. `%n` and `%N` use the actual object name (the
uppercase form capitalizes its initial); `/%n` is never consulted. `%%`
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
these defaults using the [data operation](usage.md#installing-pronoun-defaults).

The defaults JSON text and each input, result, relevant STRING property, and
object name are limited to 64 KiB of UTF-8; the array is limited to 512
entries. Exceeding a limit raises an error. Lua input and output also consume
the normal work budget.

### Property metadata and directories

`object:prop_can_read(path)` checks current read permission, including for a
missing value. It returns `false` for denied or unavailable targets and raises
an error for other failures. `object:prop_exists(path)` tests for a value, not
an implicit directory, and `object:prop_type(path)` returns its type or `nil`
when absent. Both raise an error on denial. These metadata operations do not
fetch the property value and do not grant permission to a subsequent read.
They use the same path normalization and authorization as `:prop_read()`.
Rebuild the Lua native shim when updating to this API: its property callback
ABI changed, and an older shim is rejected at load time.

`object:prop_is_dir(path)` returns whether a path has at least one readable
descendant, even if it has no value. `"/"` or `""` selects the root; it is a
directory when there is at least one readable property. A denied directory
raises an error, and inaccessible descendants do not make a directory visible.

`object:prop_list_dir(path, pattern)` returns an array of full paths for the
directory's immediate readable children, including implicit directories.
The optional pattern defaults to `*` and matches the child name, not the full
path. `object:prop_find(pattern)` returns full paths for readable values and
implicit directories matching a full-path pattern. Both use the same
case-insensitive wildcard syntax as [examine](builtin-commands.md#examine),
including a final `**` for recursive `prop_find` searches. In
`prop_list_dir`, `**` is a child-name wildcard, not recursion. Results have
no trailing directory marker, are ordered by case-folded tree components, and
use the tree's retained spelling. Empty results are tagged array tables.
Listings filter inaccessible paths; a directly requested inaccessible
directory raises an error. Permission checks use the effective principal and grants to
the script, and each call observes current permissions.

For these experimental searches, patterns are limited to 512 UTF-16 code
units total and 128 per component, with at most 128 path components. The
visible tree is limited to 4,096 stored values and 256 KiB of UTF-8 paths;
the same limits apply to result paths. These bounds cover the whole object
for both listing and finding, even when a pattern matches only part of it.
Wildcard matching also has a work limit; exceeding any limit raises an error
instead of returning a partial result. Inaccessible values are excluded from
these counts. The tree and database allocations are outside the Lua state
memory ceiling. `prop_is_dir` does not materialize the tree.

### Invocation context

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
| `location` | The invoking persona's location captured when the execution starts. |
| `script` | The script object; `script.revisionId` is the pinned revision UUID and `script.owner` is its owner at invocation. |
| `authority.principal`, `authority.mode` | The selected principal and `"scriptOwner"` or `"exitOwner"`. Property operations check current principal permissions and applicable script grants. |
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

Only command dispatch supplies the full command line. Internal test calls that
invoke movement without command input report command information and origin as
unavailable rather than inventing it. Exit matching and argument eligibility
are described in the [command reference](builtin-commands.md#go). For
shorthand rewritten to `pose` or `say`, arguments follow the rewritten
matching text, while `command.line` retains the entered line.

`print` captures tab-separated values and a newline; output is sent
only to the invoking connection with control characters stripped. Output is
limited to 16 KiB; undelivered output is discarded on failure. There is no
Lua stderr API. Lua shares the configured admission and wall deadline with
JavaScript. Its provisional independent limits are 8 MiB of Lua allocations
and 500,000 work units, charged in 1,000-instruction hook intervals, patched
matcher steps, property calls, and selected string and table operations.
These units are not calibrated to JavaScript's CPU limit.

The library set includes base and math, the Lua table library, and the string
library except `string.dump`. Math functions, including `math.min` and
`math.max`, are the unwrapped upstream functions and are not separately
budgeted by the shim. Dumping functions is withheld pending review of bytecode
disclosure from libraries. `utf8`, `coroutine`, `setmetatable`, file and
dynamic loading, `collectgarbage`, and `warn` remain unavailable. Removing
`setmetatable` also prevents guest weak tables while the upstream
emergency-collection bug is unresolved.

String transformations and formatting charge input and result sizes; `byte`
and `sub` charge their results rather than the whole input. Table operations
charge for affected ranges, allocation sizes, and sort comparisons. These
are conservative approximations: an operation may exhaust the budget even
when the corresponding Lua operation would otherwise succeed. Some native
work occurs before it can be charged or interrupted.

The intended work budget need not account for every native operation
precisely. A native function may be allowed to exceed the budget by a modest
amount, provided its worst-case work and cancellation behavior are evaluated
to avoid excessively long executions. Administrative logging of long-running
script executions is a future goal; it is not implemented.

Publication compilation uses the same admission slots, wall deadline, and
8 MiB Lua allocation limit as execution. It holds the publication transaction's
locks while waiting for the result. A timeout rejects publication, but cannot
immediately interrupt native compilation; the slot remains occupied until
cleanup finishes.

The budget does not meter compilation, every VM/allocator operation or every
host operation. Cancellation cannot immediately interrupt a blocked host
call or unmetered native work; the capacity slot stays occupied until
execution and cleanup finish. Native faults affect the JVM. Lua's remaining
upstream bugs, including emergency collection and error formatting, have not
been comprehensively evaluated. Limits are experimental, not a hard process
boundary.

## Assessment

Lua is a plausible first language. Native Lua is designed as a small embeddable
library and its method-call syntax can support an object-oriented world API.
But the language does not by itself provide the execution boundary, resource
accounting or Java integration that TinyMIRE needs. Its pattern matching is
less expressive than JavaScript regular expressions, **not guaranteed
linear-time**. A Lua switch should be decided against an actual embedding,
not the language name alone.

Native Lua in a supervised worker, an in-process JNI binding such as
LuaJava, and the existing GraalJS Community isolate are plausible comparison
candidates. A native worker adds a protocol and platform packaging, much like
the QuickJS option. JNI or the Java foreign-function API could avoid a
separate protocol, but would put native execution in the server process and
need separate review. The in-process FFM approach is now connected to the
experimental server runtime.

## Patterns and regular expressions

Lua's [patterns](https://www.lua.org/manual/5.4/manual.html#6.4.1) are
smaller than full regular expressions. They support, among other things,
character classes, repetition and captures, but not general regex alternation.
Lua's own [pattern guidance](https://www.lua.org/pil/20.4.html), written for
Lua 5.0, describes an unanchored failing search that takes quadratic time.
The Lua 5.4 experiment below confirms that the risk remains for that example.
Some other patterns can have different costs. Limiting input length helps but
does not make arbitrary patterns constant-time or make native calls preemptible.
Plain-text search via `string.find`'s plain option avoids pattern processing
when pattern semantics are not needed.

JavaScript regular expressions can also be expensive on certain engines and
patterns. Do not assume every engine backtracks on every expression:
[TRegex's upstream description](https://github.com/oracle/graal/blob/master/regex/README.md)
describes automaton-based matching for many cases and a backtracking fallback
for others. This is general upstream information, not a test of every pattern
in TinyMIRE's pinned GraalJS version. A subsequent targeted probe observed
CPU-limit cancellation of one expensive backreference pattern; see the
[JavaScript evaluation](javascript.md#targeted-regex-cancellation-probe).

An optional future server-provided matcher such as
[RE2/J](https://github.com/google/re2j) could offer linear-time matching for
its supported syntax in either language, subject to input, pattern, result
and aggregate limits. It does not support all JavaScript regex features, does
not remove an engine's built-in matcher, and has not been selected, installed,
or license-reviewed as a distribution dependency here.

## Local native Lua probes

On this machine, a disposable C harness used the installed Ubuntu x86-64
`liblua5.4-0` 5.4.8-1build1 with glibc 2.43. It created Lua states directly
in a standalone process, not in TinyMIRE and not via JNI or Java. It used the
standard libraries for fixed synthetic scripts; this was **not a sandbox**.
All experiments were run with external timeouts and used no database or world
data. The scratch harness is not part of the repository. Timings are
exploratory observations, not a benchmark suite.

| Probe | Observation |
|---|---|
| 1,000 fresh states, open standard libraries, compile and run `assert(6 * 7 == 42)`, then close | 48.5-52.9 ms in three process runs. This is a batch in an already running native process, not cold process or Java startup. |
| Ten separately compiled 200,000-iteration integer/modulo loops, count hook every 1,000 instructions | 55.0-59.7 ms in three runs, checking the result each time. This is not the identical workload or environment of the prior JavaScript experiments. |
| Counting allocator capped at 2 MiB; retain successive 100,000-byte strings | The tested allocation loop failed with Lua's `not enough memory` error; the allocator recorded a 2,023,037-byte peak. This is allocator-requested Lua memory, not process RSS or a total host-memory limit. |
| Count hook every 1,000 instructions, raising a Lua error on invocation | A simple infinite Lua loop returned `instruction budget` on the first hook. |
| Same hook, with the inner infinite loop repeatedly wrapped in `pcall` | The process had to be terminated by the five-second external timeout. In this example the script caught the hook error repeatedly; an ordinary catchable error alone was not a terminal budget. |
| After the first 1,000-instruction hook, change the hook interval to one instruction and raise on every hook | Separate repeated-`pcall`, nested-`pcall` and repeated-`xpcall` probes all returned an `instruction budget` error to the host before the two-second external timeout. They invoked the hook two, three and two times respectively. |

The last result supports retrying a terminal hook error on every instruction
after a budget is exhausted: nested protected calls need not by themselves
defeat that approach. It is not proof of terminal cancellation for every
script. Hooks are associated with Lua threads, so coroutine creation and
resumption need explicit accounting and tests. The guest must not be able to
disable or replace the hook. Cleanup and error handlers, already executing C
library functions, Java callbacks and blocked host operations also need
separate investigation and limits.

For the pattern probe, the harness prepared a string of `a` characters, then
timed compilation and execution of
`string.find(subject, "(.-)%$")`, asserting that there was no match. A
count hook set to every 1,000 instructions recorded **zero** hook calls during
each measured execution:

| Subject bytes | Elapsed time |
|---:|---:|
| 4,000 | 134 ms |
| 8,000 | 536 ms |
| 16,000 | 2,031 ms |
| 32,000 | 8,069 ms |

Each row is one observation in one run. The rough fourfold increase when
doubling input is consistent with the documented quadratic example, not a
universal complexity bound. The native pattern operation runs inside a C
library function, so the Lua instruction count did not meter its work.
The [Lua debug API](https://www.lua.org/manual/5.4/manual.html#lua_sethook)
describes count events while executing Lua functions. Wall-clock or process
supervision, or a separately bounded implementation of pattern operations,
is still necessary. This probe does not establish how LuaJ, Luau, or any
other implementation behaves.

### Patched Lua 5.5.1 probe

The standalone experiment under [`native/lua/`](../native/lua/) downloads the exact Lua 5.5.1
source archive and verifies the SHA-256 published by Lua before applying
[`pattern-budget.patch`](../native/lua/pattern-budget.patch). Run
`make -C native/lua test` on Linux with a C
compiler, make, curl, sha256sum, patch, tar and timeout installed. It builds
under `target/lua-probe/`; it does not connect to a world or Java. The Lua
source's MIT notice is reproduced in [`LUA-LICENSE`](../native/lua/LUA-LICENSE). The probe opens
all standard libraries and runs fixed test programs: it is **not a sandbox**
and must not be used to execute arbitrary scripts.

The patch changes `lstrlib.c` and `lgc.c`. In `lstrlib.c` it charges a shared
counter for VM hooks and selected matcher work,
including pattern scans, backtracking, balanced matches, character classes,
capture comparisons and plain searches. It deliberately replaces the native
plain-search implementation with a metered byte-by-byte search, so plain
search performance may differ substantially from stock Lua. It also meters
replacement and capture copying in `gsub` and other matching paths. This is
an experimental patch, not proof that every native operation is bounded.

With a 500,000-unit shared budget and an 8 MiB Lua-allocation ceiling on the
local Linux x86-64 build, the tests passed for normal matching,
`find`, `match`, `gmatch`, `gsub`, pathological plain search, protected calls,
two coroutine cases, an allocation ceiling, and a to-be-closed variable when
the instruction budget expires. The allocator measured Lua-requested bytes
only. Repeated hook errors and the shared counter terminated the tested
protected-call and coroutine programs; per-coroutine hook state and other
cleanup cases still need more investigation.

**Finalizers.** Stock Lua 5.5.1's `GCTM` in `src/lgc.c` sets
`L->allowhook = 0` while running a `__gc` finalizer, so an instruction hook
does not bound a script-supplied finalizer. The probe confirmed this against
unpatched Lua: a two-million-iteration table finalizer finished although the
same loop exceeds the hook budget. A malicious infinite finalizer could
therefore occupy a server thread, including during automatic collection or
state closure.

The patch therefore changes `lgc.c` in two places:

* `luaC_checkfinalizer` does not register **tables** for finalization. Scripts
  can only create tables; userdata comes from C code. Lua libraries and the
  host keep finalizers on userdata (for example `luaL_Buffer` boxes, which
  need `__gc` to release their memory), so those still work. Registration is
  silent, matching Lua's existing rule that an object without `__gc` when its
  metatable is set is never finalized, so `setmetatable({}, {__gc = f})` does
  not raise an error.
* `GCTM` calls a finalizer only if it is a C function. A Lua closure, or a
  non-function value that could resolve through `__call`, is skipped. This
  covers a host metatable that is exposed to scripts and then given a Lua
  `__gc`.

The probe checks that bounded and infinite script finalizers never run, that
`__index`, `__close` and `__metatable` still behave normally, and that
host userdata with a native `__gc` is finalized during explicit and automatic
collection and state closure after instruction exhaustion or allocation
failure. A deliberately leaked host metatable no longer lets a script run a
Lua finalizer, but it does let a script **replace or skip** the native one,
which could leak the host resource. Normal operation therefore still requires
never exposing a host metatable, in addition to the `__metatable` field. The
probe also removes the `debug`, `package`, `require` and `io` globals. It
passed normally and under address and undefined-behavior sanitizers on this
machine; ThreadSanitizer crashed at startup even on a minimal C11 thread
program here, so a data-race check is untested.

This is **not** a complete argument that finalizers are safe. A C-function
finalizer that calls back into Lua, such as a library function applied to an
object with a `__call` metamethod, would run guest code with hooks disabled.
Scripts cannot attach a C finalizer to a table, nor change one on a protected
host userdata, but that relies on no other path exposing a metatable. Host
finalizers must also not run guest code or block. This remains a narrow
fixed-program experiment, not a reviewed sandbox.

The [upstream Lua 5.5.1 bug list](https://www.lua.org/bugs.html#5.5.1)
also includes reports involving weak tables during emergency collection and
error formatting with finalizers. Their relevance and fixes must be evaluated
against the actual restricted build. The patch has not been subjected
to comprehensive differential or fuzz testing. The shim and FFM binding now
support server execution as described above; these earlier probe results do not
establish the safety of that integration.

The earlier [JavaScript measurements](javascript.md#javascript-runtime-evaluation)
include both fresh processes and warm-host tests, different versions and
different limits. They cannot be combined with these numbers into a fair
startup, memory, or throughput ranking. In particular, configured heap
ceilings are not measured memory usage. Compare fresh processes separately
from fresh contexts in a warm server, and include authorization and host-call
costs.

## Resource and isolation implications

* **CPU and cancellation:** Instruction hooks provide useful VM-level
  checkpoints, not a universal CPU or wall-time quota. Handle catchable
  errors, coroutines, expensive native functions, compilation, and blocked
  host calls explicitly. A worker deadline must actually terminate and reap
  the worker when needed; in-process cancellation requires its own evidence.
* **Memory:** Native Lua supports a custom allocator through
  [`lua_newstate`](https://www.lua.org/manual/5.4/manual.html#lua_newstate).
  A properly implemented accounting allocator can reject Lua-managed
  allocations, as the small probe illustrates. Native extensions, C stacks,
  host allocations, IPC buffers and process overhead need separate limits.
  An ordinary JVM heap is shared: a per-script LuaJ allocation ceiling is not
  established by these native results.
* **Capabilities:** Construct restricted globals and expose only deliberate
  services; do not assume standard library initialization is a sandbox.
  Filesystem, OS, debugging, arbitrary module loading, Java interop and
  binary chunks need explicit handling. World handles must not grant
  authority; each server operation checks the current principal and target.
  Bound input, output, concurrency, IPC and host calls independently.
* **Execution model:** Coroutines are useful for cooperative suspension, but
  they do not themselves provide scheduling, fairness, persistence or safe
  interruption of a blocked host function.

## Candidate runtimes and licensing

* **Reference Lua:** Native C, with an explicit C embedding API and the
  [MIT license](https://www.lua.org/license.html). The local experiment used
  5.4.8, not the current release. As of the upstream
  [version history](https://www.lua.org/versions.html), 5.5.1 is current and
  5.4.9 is the final 5.4 release; version changes are not ABI-compatible.
  Review the exact release and packaged native dependencies before adoption.
* **LuaJava:** The [`party.iroiro.luajava` JNI binding](#luajava) embeds
  native Lua directly in the JVM and is distinct from LuaJ. Its current
  release includes Lua 5.5, but does not directly expose the Lua allocator
  and instruction hook APIs needed for the controls explored above.
* **LuaJ:** Pure Java and direct JVM integration. Its
  [3.0.2 documentation](https://github.com/luaj/luaj/blob/v3.0.2/README.md)
  describes a Lua 5.2-based interpreter and standard globals that include
  Java interop; those defaults are not an appropriate restricted embedding.
  The [3.0.2 release](https://github.com/luaj/luaj/releases/tag/v3.0.2) dates
  from 2019. Current maintenance, Java 25 compatibility, cancellation,
  per-execution memory controls, actual artifacts and licenses remain to be
  checked; do not infer them from native Lua.
* **Cobalt:** A [Java fork of LuaJ](https://codeberg.org/cc-tweaked/Cobalt)
  with recent repository activity and re-entrant execution. Its compatibility,
  embedding API, limits, distribution and licenses need their own evaluation.
* **Luau:** A Lua-derived language with deliberate differences, used by
  Roblox. Its [sandbox design](https://luau.org/sandbox/) removes or restricts
  several standard facilities, but the upstream VM is native and explicitly
  warns about trusting compiler-produced bytecode. Java bindings, runtime
  limits, compatibility and distribution still need independent evaluation.

## LuaJava

[LuaJava](https://github.com/gudzpoz/luajava) is an in-process Java interface
to native Lua, not a pure-Java reimplementation. Java can create a state,
evaluate scripts and provide callbacks without a worker IPC protocol. A
script's native interpreter work can therefore use the C engine while world
calls cross the JNI boundary. This is a credible way to test the user's
object-oriented API preference, but its actual startup, callback cost, memory
and throughput have **not** been measured here. The native Lua probe above
cannot be presented as a LuaJava or GraalJS benchmark.

### Versions and packaging

The [4.1.0 release](https://github.com/gudzpoz/luajava/releases/tag/v4.1.0)
documents native Lua **5.5.0** and 5.4.8, among other engines. The project's
current main-branch README lists Lua 5.5.1, but that is not evidence that
the published 4.1.0 binary contains it. At the time of this investigation,
the [Maven `lua55` metadata](https://repo.maven.apache.org/maven2/party/iroiro/luajava/lua55/maven-metadata.xml)
lists 4.1.0 as its latest release, while upstream Lua lists 5.5.1 as current.
Review [Lua's reported bugs](https://www.lua.org/bugs.html) and the update
path for any chosen native binary.

For Lua 5.5, the published artifacts include `lua55:4.1.0`, its transitive
`luajava:4.1.0` Java API, and a separate `lua55-platform:4.1.0` native
artifact with the `natives-desktop` classifier. The latter is a
[roughly 1.5 MB compressed multi-platform JAR](https://repo.maven.apache.org/maven2/party/iroiro/luajava/lua55-platform/4.1.0/),
not measured process memory. Platform, loader and Java 25 compatibility
still need runtime testing. No dependency has been added to TinyMIRE.

### Boundaries and limits

* **Java exposure is a central concern.** The
  [Java API documentation](https://luajava.iroiro.party/java.html#open-libraries)
  says a new state initially has the `java` library. Its
  [Lua API](https://luajava.iroiro.party/api.html) documents class imports,
  reflection-like method access, constructors and Java-object access.
  The 4.1.0 Lua 5.5 [native initialization](https://github.com/gudzpoz/luajava/blob/v4.1.0/lua55/jni/mod/luacustom.h)
  also opens the [base library](https://github.com/gudzpoz/luajava/blob/v4.1.0/lua55/jni/mod/luacomp.h);
  the pinned Lua source includes `dofile` and `loadfile` in that library.
  This source inspection has not been verified against the published binary.
  Opening the `package` library also enables Java-side module loading.
  Selective library loading, eliminating all ways to recover the bridge,
  safe userdata and host callbacks must be demonstrated, not presumed.
  Simply hiding a global name has not been established as sufficient.
* **The documented bridge is not a resource sandbox.** In the 4.1.0
  [generated Lua 5.5 native wrappers](https://github.com/gudzpoz/luajava/blob/v4.1.0/lua55/src/main/java/party/iroiro/luajava/lua55/Lua55Natives.java),
  `lua_sethook` and `lua_setallocf` are listed among the omitted C functions.
  The [state constructor](https://github.com/gudzpoz/luajava/blob/v4.1.0/luajava/src/main/java/party/iroiro/luajava/AbstractLua.java)
  uses `luaL_newstate`, not a caller-supplied counting allocator.
  A fork, additional native code or another mechanism may be needed for
  per-state memory and instruction accounting. This does not rule out
  alternative extension points, but none has been validated here.
* **An in-process timeout is not equivalent to stopping native execution.**
  Java thread interruption, Lua hooks, pattern matching, host calls and
  cleanup need explicit tests. Terminating a separate worker can stop work
  the host cannot safely preempt; in-process native crashes or memory
  exhaustion can affect the whole JVM. GraalJS's current isolate also has
  important limits and is not an OS process boundary by default.
* **Concurrency:** LuaJava's [thread-safety guidance](https://luajava.iroiro.party/threadsafety.html)
  requires external synchronization for accesses sharing a main state; separate
  main states may be used on separate threads. Lua coroutines belonging to
  a state do not make that state independently thread-safe.

### Licensing and decision

The tagged [project license](https://github.com/gudzpoz/luajava/blob/v4.1.0/LICENSE)
includes MIT and Apache 2.0 notices for incorporated code, among other
notices; the project README says its example directory is GPL-3.0, unlike
the rest of the project. The published `lua55` and `luajava` POMs declare
MIT; the latter also declares JSpecify 1.0.0 and jnigen-loader 3.1.1, whose
POMs declare Apache 2.0, and the loader depends on jnigen-commons 3.1.1.
These source notices and metadata are preliminary evidence, not a completed
review of the exact native JARs, their bundled libraries, platform system
dependencies, notices and redistribution obligations.

This preliminary assessment considered a LuaJava prototype for direct Java
callbacks and scripting ergonomics. The subsequent integration instead chose
the native shim described below; LuaJava has not been demonstrated as a
replacement for GraalJS's configured isolation and per-execution controls.

## Remaining comparison

The in-process Lua integration now exists alongside GraalJS, but has not been
benchmarked against it or a supervised-worker alternative. Before switching
the default language, use disposable fixtures and comparable host operations,
output limits, concurrency and wall deadlines. Measure cold process and warm
invocation separately, real memory (including worker and JVM), startup,
repeated calls, property-read latency and concurrent load. Test native pattern
and other expensive library calls,
catchable errors, allocation failures, denied host operations, blocked calls
and cancellation; assess coroutines if re-enabled and worker cleanup and crash
recovery if a worker is implemented. Inspect the exact runtime and distribution
licenses. Keep authority and the published revision contract identical across
language adapters.

## Server integration and remaining work

**Status:** Lua is integrated experimentally with the shared execution
coordinator, protected host callbacks and opt-in native-library configuration.
The maintainer decided to pursue Lua partly because the admin community is
interested in it, while **keeping GraalJS execution**.
The chosen approach is Lua 5.5.1 built from the verified upstream archive plus
the maintained [patch](../native/lua/pattern-budget.patch), called from Java 25
through the foreign function and memory (FFM) API and a small C shim. LuaJava
was rejected because it does not expose `lua_sethook` or `lua_setallocf`.
Maintaining the patch across the infrequent Lua releases was accepted. Earlier
chat summaries and any session notes outside the repository that predate this
document are not evidence; the numbers here are the only measurements.

### What exists

* [`native/lua/`](../native/lua/): `source.mk` pins the version and SHA-256,
  `pattern-budget.patch` modifies `lstrlib.c` and `lgc.c`, `probe.c` is a C
  harness, and `shim.c`/`shim.h` define the independent native shim.
  `make -C native/lua shim` builds `target/lua-probe/libtinymire-lua.so` and
  copies `LUA-LICENSE` beside it. This is a local Linux build, not an
  application distribution or Maven integration. The library exports only
  the shim API; on the tested Linux x86-64 host it links glibc and libm.
  Run `make -C native/lua test` for both the probe and shim tests.
  For address and undefined-behavior sanitizers use
  `make -C native/lua -W probe.c -W shim.c CFLAGS='-O1 -g -Wall -Wextra -fsanitize=address,undefined -fno-omit-frame-pointer' test`;
  force both files again without `CFLAGS` to restore the normal build.
  ThreadSanitizer did not run on this host.
* `probe.c` is the reference for the intended native behavior: an allocator
  ceiling in `lua_newstate`, one shared budget consumed by a count hook and by
  `tinymire_pattern_step` calls from the patched matcher, a persistent
  exhausted flag that re-arms the hook at one instruction, an atomic cancel
  flag checked by both, protected host userdata, and cross-thread
  cancellation of a running state. Budget units (1 per matcher step, 1000 per
  hook call) and the limits (500,000 units, 8 MiB) are arbitrary probe values,
  **not calibrated** to the JavaScript runtime's one-second CPU limit.
* The probe opens every standard library and then removes globals. It is not
  the sandbox to ship; see below.

### Native shim and FFM binding

The shim exposes create, one text-only run, atomic cancel, bounded output and
error-message byte spans, and close. Create, run, result reads and close must
use the same platform thread. The caller must ensure all concurrent cancel
calls have returned before close; cancel only sets an atomic flag. The shim
uses the counting allocator, a shared matcher/hook budget, and a persistent
terminal reason. Guest `pcall` cannot turn a recorded limit into success.
Compilation, initialization, other native library functions and cleanup are
not universally preemptible. A caller must discard undelivered output on
failure; output already passed to an interactive read cannot be retracted.
The 16 KiB output buffer and 128 KiB diagnostic buffer are outside Lua's
allocator limit; that limit is not a process memory ceiling. Error messages
are capped at 64 KiB, with remaining space for the traceback. Budget and memory
limits are supplied by the caller and are not calibrated.

The shim installs the restricted libraries listed above and rejects binary
chunks. A C callback validates handle arguments, calls Java for an authorized
read, copies the response into Lua-owned userdata, and raises Lua errors only
after the Java upcall returns. Java catches callback failures before returning
to C. Native state creation, execution and close happen on one platform thread;
a synchronized cancellation handle prevents close from racing the atomic
cancel call. There is no hard wall-clock stop.

The shim tests cover whitelist and byte output, exact output limit, invalid
chunks, allocation and initialization failures, protected calls, host handles,
matcher budgets, cancellation, and repeated state cleanup.
They are not comprehensive differential, fuzz, or data-race testing.

### Known gaps to close in the native layer

1. **Library whitelist.** The restricted subset is described above. Review
   upstream's [bug list](https://www.lua.org/bugs.html#5.5.1) before
   restoring coroutines or guest metatables.
2. **Native library review.** String and table functions are enabled with
   approximate charges and targeted tests, not a complete analysis of all
   inputs or native loops. Review their worst-case work, cancellation, memory,
   error paths and bytecode disclosure before testing with untrusted users.
   In particular, assess `string.format`, `string.pack`/`unpack`,
   `table.concat`, `table.sort`, `table.unpack`, `table.move` and large
   concatenations. UTF-8 functions remain disabled. The allocator ceiling
   bounds Lua allocations, not time or all process memory.
3. **Coroutines.** The server shim does not expose coroutines. Hooks are per
   Lua thread and copied at creation; before restoring the library, test
   repeated creation and resumption and investigate upstream close paths.
4. **Finalizers.** The `lgc.c` rules above must hold. Host finalizers must not
   run guest code or block. Prefer host handles that need no finalizer at all.
5. **Native cancellation and failure.** A pattern or library call inside C
   cannot be interrupted except through budget checks. A wall deadline can
   return to the caller but cannot stop such a call; the executing thread and
   its state and slot must remain alive until cleanup finishes. A native crash
   takes down the JVM; consider that accepted for the experiment, but say so.
   `lua_close` also needs bounded time and must run on the executing thread.
6. **Data-race check.** Re-run the cancellation tests under ThreadSanitizer on
   a machine where it works.

### FFM boundary rules

* A Lua state is single-threaded. Create, run and close each state on one
  platform thread, as `JavaScriptRuntime` does with its `script-execution`
  thread, and signal cancellation only through an atomic flag in the shim.
* Never let a Lua error unwind (`longjmp`) through a JVM frame, and never let
  a Java exception unwind through Lua. Host functions exposed to Lua should be
  C functions in the shim that call a Java upcall, copy the result, return a
  status, and **raise the Lua error from C** afterwards. Catch every Java
  exception in the upcall and convert it to a status code.
* Use `lua_pcall` from the shim for the entry point and return a status and
  bounded message to Java. Copy strings into native or Java memory before the
  state is closed.
* The shim owns the allocator accounting, budget, cancel flag and output
  buffers. Java owns the upcall stub and callback-result arena, and closes them
  after the native state is closed. Keep the exported C surface small and
  give every native resource a single owner with deterministic cleanup.
* Native access is enabled by the executable JAR's `Enable-Native-Access`
  manifest attribute and Surefire's `argLine`. Classpath launches need
  `--enable-native-access=ALL-UNNAMED`.
* Packaging is **Linux x86-64 only at first**, built separately with `make` and
  loaded from a configured path. The native output includes `LUA-LICENSE`.
  Configuring a missing library fails startup; omitting it leaves JavaScript
  working. Maven does not build or bundle the native library.

### Server touchpoints

* `World.ScriptLanguage` and `script_language_enum` include `LUA`.
  `ExperimentalWorld.move` dispatches on the pinned revision's language,
  retaining the existing transaction-lock and authorization order.
* `ScriptExecutionCoordinator` owns admission, the wall deadline and the
  busy/deadline exceptions; JavaScript retains its runtime-specific
  cancellation. It releases the slot only after execution and cleanup finish.
  The Lua adapter uses the same coordinator, so one limit applies across
  languages. Lua budget, memory and failure results map to
  the existing `MoveResult` values (`SCRIPT_LIMIT`, `SCRIPT_FAILED`,
  `SCRIPT_BUSY`, `SCRIPT_TIMEOUT`); `MudServer.move` already messages them.
  Keep the 16 KiB output limits and the control-character stripping that
  `MudServer.sendScriptOutput` applies.
* `@program #language <script>=<JS|LUA>` changes the saved draft under
  `edit_script` authorization. An open editor retains its snapshot and may
  overwrite the language on save. Publishing copies the saved language into
  the immutable revision.
* Lua publication checks syntax using a fresh, memory-limited Lua state and
  the shared execution coordinator; JavaScript publication does no syntax
  validation ([built-in commands](builtin-commands.md)).
* `ScriptExecutionCoordinatorTest` tests admission, deadlines and cleanup
  without PostgreSQL. Tests in `ExperimentalWorldIntegrationTest` (including
  the `javaScript...` tests) need a disposable database through
  `TINYMIRE_SCHEMA_TEST_DATABASE_CONFIG`; `MudServerTest` has a stub `World`.
  Native tests should run without PostgreSQL where possible. The repository
  `database.properties` and any existing test configuration may point at a
  real world: **never use them without confirmation**. Ask the maintainer for
  a disposable test database before running integration tests.

### Lua API design

The current API is shaped for method syntax. Reads and writes go through the
world's current-state authorization with the selected authority.

* A global `world` host object. `world:object(uuid)` validates a canonical
  UUID string and returns a **handle**: opaque userdata holding only the UUID,
  with a protected metatable (`__metatable`), no `__gc` and no mutable
  state. A handle grants no authority; each call authorizes the target.
* `handle:prop_read(path, default)` returns a native Lua value, or the default
  when absent. Denial is a catchable Lua error.
* `handle:prop_can_read(path)`, `handle:prop_exists(path)`, and
  `handle:prop_type(path)` provide permission and value metadata without
  loading the value. `prop_can_write`, `prop_write`, `prop_delete`, and
  `prop_delete_tree` use the same authorization and mutation coordination as
  built-in property commands. `prop_increment` and `prop_array_append` perform
  atomic read-modify-write updates and require both read and write permission.
* Arrays and dictionaries use tagged tables; `world.null` preserves JSON null.
* Output is captured and bounded exactly like JavaScript's; add a message
  service API only if it maps to an existing server service.
* The read-only invocation context exposes identities, not invoker or trigger
  authority. Do not expose Java objects or UUID generation to scripts.

### Verification and remaining work

The native, FFM and disposable-world tests cover publication and invocation,
owner authority and revocation, pinned revisions, property success and denial,
limits and protected calls, matching, blocked callbacks, shared admission,
and repeated state cleanup. Coroutine tests apply only to the separate probe;
coroutines are unavailable in the server shim. Continue investigating
unmetered native work, Lua's upstream bugs, cancellation during compilation
and cleanup, data races, and differential and fuzz testing.
