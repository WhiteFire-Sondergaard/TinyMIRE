# Object methods

**Status:** An internal, fixed built-in `describe` method is implemented
and used by `look`, including restricted MPI evaluation. General method
dispatch, script bindings, user-defined methods, and guest-language calls
are not implemented. The broader design remains proposals and open questions.

## Motivation

Callers should be able to request behavior from a world object without knowing
which properties contain its data or which language implements that behavior.
For example, `look` could request a description rather than execute or read a
description property itself. Properties remain useful as data: a default
description method could read `/_/de`, evaluate existing MPI, or use other
data.

Separate a **method contract** (name, arguments, result, and policies), an
**implementation** (built-in code or a script export), and a **binding**
that selects an implementation for a receiver. Not every operation must
be overridable: core services and fundamental authorization remain under
server control. Method calls are distinct from command dispatch and events,
although a command or event could eventually invoke a method.

## Definitions, resolution, and customization

**Direction:** Define standard system methods centrally and allow a MUCK site
to define additional methods at runtime as it learns what is useful. The site
defines method availability and default call policies; an individual may
allow or restrict access to methods on their own object relative to those
defaults, subject to separately defined site-wide constraints. This requires
explicit allow and deny decisions; the current additive grants alone cannot
express every restriction.
Object owners may eventually select approved implementations for methods on
their own objects. How site methods are registered, who can define or change
their contracts, what metadata is stored, and whether contracts are versioned
are open questions. Their argument and result contracts should be discoverable
without requiring a caller to understand the implementation language.

One possible resolution order is an object-specific binding, followed by a
type default, then a system default. This is a proposal, not a decision to
inherit from an environment or to support every level initially. An explicit
way to call the default implementation could let an override extend rather
than replace it; its authorization, recursion behavior, and authority need
definition.

Fallback should distinguish an **absent binding** from a binding that is
disabled, unauthorized, invalid, or fails at runtime. The latter cases should
not silently fall back and potentially disclose information or disguise an
error. An implementation's explicit empty or absent result is also not a
missing binding.

## Three separate permissions

The following questions must not be collapsed into one permission:

1. **Calling:** May this requester invoke this method on this receiver in
   this context? A reference or method name alone is not permission.
2. **Binding and trust:** Who may select an implementation, and is that
   particular code approved for the authority it will receive? Publication,
   binding, and eligibility for a privileged execution mode are separate
   decisions.
3. **Execution:** Which principal and narrowly scoped capabilities does the
   implementation use for each operation it attempts?

The general direction is for a method to act with the receiver's authority
rather than the requester's. What that means for each object type and for
persona or group ownership needs a precise definition. Arbitrary code must
not gain that authority merely because an object points at it. Receiver-mode
eligibility, who can grant it, whether it applies to a revision or a script,
imports, updates, revocation, transfers, and active calls need design.
Existing `script.publish_delegated` eligibility concerns exit-owner
execution; it does not by itself approve a receiver-authority method.

The server must retain the requester, receiver, executing code, effective
principal, and origin independently of guest-supplied values. A
request-scoped relationship may eventually allow limited access to selected
requester attributes without granting the requester's authority or revealing
their location. Nested calls must not silently amplify authority or reset
resource limits. See [security](security.md#object-methods-and-request-scoped-relationships)
and [execution](execution.md).

### Possible future information methods

The user reports that the existing world's `#0` MPI macros include `gender`,
`sex` (an alternate name for gender), `species`, `minidle`, and `rpflag`;
`rpflag` returns a three-character roleplaying-status flag. Consider these
as candidates for object information methods and for adapting the
corresponding MPI macros. This is a workflow inventory, not a verified
specification or a commitment to particular names, aliases, return types,
applicable object types, visibility, or availability. Examine the relevant
legacy code and behavior before defining contracts.

The existing global `print` macro is an output operation, not an object
information method; its proposed TinyMIRE behavior is discussed under
[MPI output](mpi.md#returned-output-versus-notifications).

Room-defined obvious exits are another possible method: a room could select
exit display names and potentially customize their presentation. The
contract, authorization, formatting, and interaction with legacy success
messages remain open; see the
[obvious-exits slice](look-command.md#slice-9-room-defined-obvious-exits).

## Calling convention and values

**Proposed API direction:** Expose standard methods as named operations on
object references, and site-defined methods through an explicit generic call,
so dynamic names cannot collide with the host API. For example, in Lua:

```lua
local description = object:describe()
local result = object:call("garden.water", arguments)
```

In JavaScript, the corresponding shape might be `object.describe()` and
`object.call("garden.water", arguments)`. These examples are illustrative:
neither method is available today. The API namespace for standard methods
still needs management as it grows. Dynamic methods might use namespacing,
but naming, registration, and compatibility rules are not settled.

Calls need explicit, language-neutral argument and result contracts, including
how absence, null, empty strings, errors, and multiple values are represented.
The existing Lua property table/JSON conversion is a promising starting point
for structured arguments and results, but reuse is a design option, not a
promise that every property rule is suitable for method calls. In particular:

- Lua uses tagged tables to distinguish empty arrays and dictionaries and
  `world.null` for JSON null; `nil` has a different meaning.
- A JSON string of `#` followed by a canonical UUID is interpreted as a
  reference. Such a handle grants no authority; embedded references can be
  dangling and are not tracked as database references.
- Integer range, floating-point precision, valid UTF-8, nested values, cycles,
  unsupported values, and size/depth limits need an agreed cross-language
  contract. JavaScript numbers cannot exactly represent every 64-bit integer.

See [Lua values and collections](user/lua.md#values-and-collections) and
[extension-language planning](extensions.md#entry-points-libraries-and-ergonomics).
Conversion must not be used to manufacture a trusted caller or permission.
Whether to serialize through JSON on every call, or use a shared typed value
model with equivalent conversion rules, remains open.

A returned value and a response stream serve different needs. A simple
description may return a string; large or incrementally produced descriptions
and MPI migration may require a bounded response stream. Ordinary script
output must not accidentally become the method result or unrestricted
messaging. Delivery and recipient selection belong to the relevant server
service, not automatically to a formatting method.

## Implemented first slice: local `describe`

**Current behavior:** `look` displays an authorized object's description
and visible contents. The internal built-in
`ObjectMethods.describe(requester, receiver)` checks the current `look`
policy rather than granting direct property access, then evaluates the
description with restricted MPI. For a selected detail, the internal detail
variant evaluates the matched direct property from an approved namespace
under its local receiver's authority and the same checks. Details on local
personas and things also require the remote-look policy; details on the
current room do not. A missing ordinary description has no method result;
the command supplies a fallback for non-rooms. A non-`STRING` description is
an error.
See [built-in commands](builtin-commands.md#look),
[property security](security.md#property-access), and
[design](design.md#descriptions-and-mpi-migration).

The server-defined `describe` contract identifies the requester and receiver;
the internal remote variant also takes its local container for authorization.
Its Java result is `Optional<String>`; the internal detail variant takes the
selected property path and whether the remote-look gate applies. These variants
have no response stream or guest-language return convention yet. The call
proceeds as follows:

1. `look` selects the current room, requester, or an object directly in the
   room or carried by the requester, and submits the server-identified
   persona and selected receiver, or a child of a local container with its
   container as authorization context.
2. The method-invocation boundary validates an active persona and account,
   requires the receiver to remain local or directly inside the authorized
   local container, and checks
   the existing `look` policy using the database connection. For details on
   another local container or an object inside it, it also checks and rechecks
   the remote-look gate.
   This does not introduce a general method grant model. All paths to this first method
   go through the check; authorization to read the underlying property is
   not implied. The default `look` policy remains permissive; the explicit
   locality and remote-look checks constrain contained descriptions.
3. The implementation snapshots the description and execution principal,
   then runs the bounded evaluator. A persona receiver is its own principal;
   other receivers use their persona or group owner. It rechecks locality,
   call authorization, requester-name access if used, property-read
   permissions, and the receiver's ownership generation before returning.
   In-game changes coordinate with those checks. A transfer away and back
   still invalidates the call.
4. `look` rechecks its receiver and renders the result with visible contents,
   or just the description for a detail.
   Missing means no method result, and an empty string remains present.
   `look` presents an empty result as `You see nothing special.` Errors and
   limit failures discard buffered output and do not fall back to raw text.

**Remote descriptions:** The description method returns the evaluated
string unchanged, including an empty string. It selects a
nonempty `_/rde`, falling back to `_/de` when that property is absent
or empty before evaluation; the caller need not know which source was used.
For any description request, `look` displays its usual
`You see nothing special.` message when the result is empty; presentation
does not replace the method result. Making remote behavior overridable is a
future design goal; method bindings do not exist yet. See the
[container slice](look-command.md#slice-3-containers-and-remote-descriptions-implemented).

The evaluator permits `{print}`, `{exenv}`, `{name:me}`, `{name:this}`, `{ref:me}`,
`{ref:this}`, and the implemented internal arithmetic, comparisons, text,
list, variable, local-function, control-flow, random, and clock functions.
Only `me` and `this` are accepted identity targets.
The available internal names are:

| Category | Functions |
|---|---|
| Arithmetic and random | `add`, `subt`, `mult`, `div`, `mod`, `abs`, `sign`, `min`, `max`, `isnum`, `dist`, `dice`, `lrand` |
| Logic and control | `eq`, `ne`, `gt`, `lt`, `ge`, `le`, `not`, `and`, `or`, `xor`, `if`, `default`, `lit`, `eval`, `null` |
| Variables and iteration | `v`, `with`, `set`, `inc`, `dec`, `func`, `while`, `for`, `foreach`, `filter`, `parse`, `fold` |
| Text and lists | `strlen`, `midstr`, `instr`, `subst`, `strip`, `tolower`, `toupper`, `right`, `left`, `center`, `mklist`, `count`, `sublist`, `lmember`, `commas`, `lcommon`, `lremove`, `lsort`, `lunion`, `lunique`, `smatch`, `nl` |
| Clock and durations | `secs`, `time`, `date`, `tzoffset`, `ftime`, `convtime`, `convsecs`, `timestr`, `ltimestr`, `stimestr` |

`{exenv:field}` reads a server-supplied invocation snapshot as text;
`{exenv:field,status}` returns `available`, `notApplicable`, `unavailable`,
or `withheld`. Field names and `status` are case-insensitive. An unavailable,
inapplicable, or withheld value returns `""`; an available empty value also
returns `""`, but its status is `available`. Unknown fields or options are
errors. Arguments are evaluated, but the result is data and is not implicitly
evaluated as MPI. Object values are `#dbref` strings and do not grant access.

| Field | Current description behavior |
|---|---|
| `invocation.kind` | `description` for descriptions and details. |
| `initiator`, `requester`, `receiver` | The current requester's dbref for the first two; the described object's dbref for the last. |
| `authority.principal` | Effective principal's dbref when the receiver is its own principal, or the principal may read the receiver's relationships and the principal's identity; otherwise withheld. The identity is pinned at the start; disclosure is decided and cached on first access, then rechecked before returning if disclosed. |
| `origin.kind` | `command` for an explicit `look` command; unavailable for automatic room displays and direct world calls. |
| `invocation.caller` | Not applicable for explicit `look`; otherwise unavailable. |
| `command.line`, `command.name`, `command.arguments` | The accepted line, entered command name or abbreviation, and text after one separating space, respectively, for explicit `look`. Line and arguments are unavailable if input was truncated or rejected. No command is invented for automatic displays or direct world calls. |
| `command.truncated`, `command.rejected` | `1` or `0` for explicit `look`; unavailable otherwise. |
| `script`, `script.owner`, `script.revisionId` | Not applicable: this path evaluates a property, not a script object. |
| `origin.chain`, `invocation.trigger`, `location`, `authority.mode`, `process.id`, `event` | Currently unavailable. In particular, the receiver is not assumed to be a trigger. |

The legacy variables remain independently mutable. In this path `how` starts
as `(@Desc)` for descriptions and `(@detail)` for details; `cmd` and `arg`
start as the entered command name and argument text for a complete explicit
`look`, or empty when that input is unavailable. The inspected legacy
`muck_master` `src/look.c` uses these `how` strings for its corresponding
paths, while `src/game.c` sets command globals before matching. Legacy
`match_all_exits` may subsequently change those globals for object looks;
the current explicit-command values are not a claim of exact reproduction
of those matching side effects. Remote-description and automatic-look
legacy contexts need further characterization.

`{print}` accumulates output in order and prefixes the final result:
`A{print:B}C{print:D}E` produces `BDACE`. Source and combined output are
limited to 4095 UTF-8 bytes, recursion to 26 levels, function and local-function
calls to 2048, and property probes to 2048. Property inheritance is limited
to 256 objects and lists to 512 entries. Limits fail explicitly; this
synchronous slice has no separate wall-clock timeout or cancellation API.
Limits apply together, so a list requiring many inherited probes can exhaust
the property budget before reaching 512 entries. The new list and pattern
operations and their compatibility limits are described in the
[function inventory](mpi-function-status.md).

Property reads use `{prop:path[,object]}` (inherited) or
`{prop!:path[,object]}` (strict). The default object is the receiver;
explicit targets support `this`, `me`, `here`, dbrefs, and the existing
object matcher. Strict reads use the execution principal's ordinary permissions and
grants to either that principal or the receiver, without WIZARD authority or
an invoker-specific script grant. Inherited reads instead use the shared
[envprop gate](policy-gates.md#environment-property-reads), matching rules for
both the server-selected receiver and principal. A rejected candidate,
including the starting object, is skipped without inspecting whether the
property exists. Inheritance follows the location chain, including non-room
objects. Empty inherited scalar values are skipped, while strict reads return
an empty string for a missing value. USER accounts are not targets.
The relevant authorization or gate is checked again before returning;
property values themselves are not snapshotted across reads.

`{propdir:path[,object]}` tests whether the target directly has any readable
descendants below the path. `{listprops:path[,object[,pattern]]}` lists its
readable immediate children as carriage-return-separated paths, including
implicit directories; it does not search the environment. The optional pattern
uses MPI's `{smatch}` wildcard rules on each child name, not the whole path.
The requested directory's spelling and leading slash are retained in results;
an empty root path produces paths beginning with `/`. Case-insensitive property
identity determines the children. As in the current local `muck_master`
`src/mfuns.c`, each addition is rejected if the current UTF-8 output plus the
next path and two bytes for a separator and terminator would exceed 512 bytes.
MPI matching shares the invocation's pattern-work limit.

Discovery applies strict property authority, including receiver grants, and
rejects an inaccessible requested directory while excluding unreadable
descendants and immediate child paths, including implicit directories. Its
permitted directory and property checks are rechecked before
returning; a directory test records the readable descendant that established
its result. Building a directory listing checks readable properties on the
target, including properties outside the requested directory, against the
shared 2048-probe limit and the directory service's tree limits. This can
fail before the 512-byte output limit. Unlike legacy `propdir`, this test does
not reveal a directory whose only descendants are unreadable.

`{store:value,path[,object]}` writes a STRING and returns the value. A nonempty
value replaces any existing property value, including an ARRAY or DICTIONARY;
an empty value clears only the named value and leaves descendants intact.
`{delprop:path[,object]}` returns empty text and removes the named value and
all descendants, regardless of type. It does not remove sibling names such as
`path#` or `path1`. Missing paths are harmless; an empty or root-only path is
invalid. Path matching is case-insensitive, and repeated or trailing slashes
are normalized.

Both operations use the execution principal's ordinary permissions and grants
to the principal or receiver, without WIZARD-derived authority. Subtree
deletion checks the requested path and each affected stored path; if any is
denied or the shared 2048-probe limit is exceeded, nothing is deleted. This
differs from legacy deletion of protected descendants. A generic denial can
still reveal that some part of a requested subtree was not writable.
Before each mutation, call authority and prior disclosed property and identity
permissions are rechecked. Each successful mutation commits independently;
later evaluation errors discard output but do not undo earlier mutations.

`{list:path[,object]}` joins lines with carriage returns, and `{concat:...}`
joins them as prose. A native ARRAY at the list root takes precedence,
including an empty ARRAY, over numbered properties on that same object. The
nearest eligible object with an ARRAY, a nonempty count, or any nonempty
numbered entry supplies the entire list; farther objects are not consulted.
For numbered lists, the count is chosen independently as `path#`, then
`path/#`, and one line format is chosen as `path#/N`, then `path/N`, then
`pathN`. Any nonempty canonical integer position, including zero, a negative
position, or a sparse later position, can establish the line format.
Empty strings do not establish a source or format. A count alone still claims
the source, even without numbered entries. Counted gaps become empty lines;
an uncounted list stops at its first empty or missing item. A missing list
returns empty text. This deliberately differs from legacy MPI's per-position,
per-ancestor mixing and from the Lua editor's format detection.
Checking eligible numbered paths during format detection also consumes the
shared property-probe budget.
Descriptions render carriage-return-separated lines separately over Telnet.

Reads convert strings, integers, floats, booleans (`1`/`0`), and references
(current non-USER dbrefs) to text. Unlike legacy scalar conversion, numeric
zero remains `0`. ARRAY elements may be strings, numbers, booleans, or
reserved `#UUID` references, joined with carriage returns. Nested structures,
null elements, dictionaries, and unavailable references fail. A list or
ordinary property read returns data without parsing it. `{eval:{list:...}}`
explicitly parses the selected content under the same authority and limits;
`{index:path}` and `{index!:path}` read a property naming another property
and, matching legacy semantics, automatically parse the second value. The
pointer uses environmental read authorization for `index` and direct read
authorization for `index!`; the destination uses `mpi.property` execution
authorization. Both parse the result in the current `this` context.
Only evaluate content whose writers are trusted with that authority.
In particular, `{eval:...}` can execute text obtained through ordinary reads;
authorization checks for direct property execution do not
automatically apply to text assembled and passed to `eval`. See the
[MPI evaluation notes](mpi.md#text-calls-and-evaluation) for the
compatibility decision and possible future strict-mode exploration.

`{select:index,path[,object]}` searches downward from the requested index for
the first nonempty entry, checking at most 1000 positions, and returns it as
data without evaluating it. Numbered lists can include zero or negative
positions; nonpositive starting indices check only that exact position.
`{rand:path[,object]}` selects a random entry, and
`{timesub:period,offset,path[,object]}` selects an entry using epoch seconds,
a period in seconds, and a seconds offset. Both evaluate the selected text
as MPI under the same authority and limits. They fail on an empty or missing
list, and `timesub` requires a positive period. Only the selected entry is
executed, subject to `mpi.property` authorization.

`{exec:path[,object]}` executes the first eligible inherited value;
`{exec!:path[,object]}` uses only the target object. `{lexec:path[,object]}`
joins a pinned property list without separators and executes it as one
expression; it fails on a missing or empty list. These functions set `this`
to the requested target while parsing, even if the value is inherited, then
restore the previous target. They retain the original description consumer's
authority; the property holder does not confer its owner's authority.
`mpi.property` checks the actual code-bearing property holder and path.
In inherited lookup, a candidate invisible to both environmental read and
execution access is skipped; a visible nonempty candidate without execution
permission fails rather than falling through.

Executable list discovery uses environmental-read or execution eligibility.
When an executable numbered entry establishes access to a list, its associated
count is used internally without an additional read grant. `lexec` checks each
numbered position it consumes; a missing or empty position without execution
permission is accepted only if environmental read access establishes that it
is empty. An ARRAY uses execution permission on the ARRAY property. Execution
permissions and any environmental reads used are rechecked before mutations
and successful completion. Execution access does not grant ordinary property
reads or directory enumeration.

For these selectors, an ARRAY on the selected source takes precedence over
numbered properties on that source. Its entries are one-based elements, even if an element
contains carriage returns. `select` skips empty elements when searching
downward; zero or negative indices return empty without checking numbered
properties. `rand` and `timesub` may select an empty element. The existing
`list`/`concat` behavior, including returning empty text for a missing list
and rejecting invalid counts, is unchanged. The property-probe limit can stop
a sparse search before the 1000-position legacy bound.

For example, in a room you control:

```text
@set here=/_wearing:coat
@set here=/_descs/clothing/coat/1:A warm coat.
@set here=/_descs/clothing/coat/2:It has {add:2,3} buttons.
@set here=/_/de:{eval:{list:_descs/clothing/{prop:_wearing}/}}
look
```

The same expression can read a native ARRAY at `/_descs/clothing/coat`
instead. The same restricted evaluator is used for other local receivers.

The server retains the initiator, requester, receiver, and pinned execution
principal; it never grants WIZARD-derived authority. Requester-name access
has a live site default and persona `inherit`/`allow`/`deny` override; see
[requester-name policy](user/capabilities.md#requester-name-policy).
An opt-out removes only the relationship permission, not independently
authorized identity access. In this local slice the requester is local
to the receiver, so ordinary local identity access may still permit the name.

Other property operations, notifications,
nested methods, guest-language method calls, and general script execution are unavailable.
Unsupported functions fail without evaluating their arguments or invoking the
legacy test-world permissions. No Lua `object:describe()` entry point exists.

## Direction for executable descriptions

The following describes the broader future method design. The restricted local
description implementation above does not yet provide general method-call
policy, guest-visible method context, or a requester-method API.

### Authority and identity

A description request is authorized before executing its contents. The
server retains an immutable initiator, the server-established requester
relationship, immediate caller, receiver, executing code, and effective
principal outside guest code. Guest code may receive read-only views subject
to disclosure policy; knowing an identity does not grant that identity's
permissions.

For an ordinary object such as a room or thing, description code uses its
owner persona or group's ordinary authority, plus applicable grants to the
receiver. A persona's description uses the persona's own ordinary authority,
not the owning USER account or other personas on that account. A group does
not acquire its members' individual privileges. Caller-provided access is
limited to the request relationship described below; the caller's general
permissions are not copied into the description.

Description MPI and programs executed through similar events must not receive
WIZARD-derived authority, even when the receiver or its owner is a wizard.
There is no proposed blessing mechanism to enable wizard-bit authority for
these paths. Independently assigned capabilities and other non-WIZARD grants
still apply; if an operation cannot be expressed as a grantable capability,
consider adding one rather than inheriting the wizard bit. These are future
rules for these invocation paths, not a change to the separately approved
invoker-mode wizard execution that exists for scripts through exits.

The selected principal is pinned for the call. Authorization is checked
against current policy throughout execution: revocations take effect on the
next relevant operation, and new grants can become available. Revocation of
the permission to call or of the request relationship invalidates the call.
Changing the receiver's owner also invalidates it, including for a persona;
the call never adopts the new owner. Invalidated calls discard buffered
description output but retain effects already completed. Coordination and
rechecks must enforce these rules even if revocation or transfer races with
an active evaluation or final response.

Descriptions may perform individually authorized side effects, including
property writes. Successful effects are not rolled back if later evaluation
fails or is cancelled. Resource limits, failure reporting, transaction
boundaries, and partially completed operations still need explicit design.

### Requester relationship

A scripted call inherits the request relationship already established by
its server-managed calling context; if none exists, it receives none. The
initiator remains the original initiator, and the immediate calling script
and its effective authority remain separate. A script cannot choose a
different requester merely by passing an object reference; any future
delegation must be separately authorized.

The relationship makes selected methods on the requester eligible for
invocation, rather than automatically granting raw property reads or the
requester's general authority. Site-defined methods and defaults can be
extended at runtime; each requester can allow or deny access on their own
object relative to those defaults, within any site-wide limits. For example,
a description may call a requester's species method when its policy permits,
without gaining access to arbitrary requester properties. Independently
authorized operations remain separate. Existing MPI macros such as
`{species:persona}` or `{sex:persona}` may eventually adapt to method calls;
their legacy locality behavior and compatibility need characterization.

The relationship is separate from physical locality and does not by itself
disclose the requester's location or grant access to third-party objects.
Nested calls retain the initiator and only the server-established
relationship allowed in their calling context; merely knowing an identity
does not create a new or reciprocal relationship. Each method invocation
and operation still needs authorization.

### MPI `me`, `here`, and output

In a description, MPI `me` denotes the inherited requester and is unavailable
when there is none; `this` denotes the receiver. The initiator remains a
separate context identity. MPI `here` means the requester's location, but
its resolution must be authorized independently. A request relationship
alone does not disclose a remote location.

When location is withheld, expose a distinct, human-recognizable non-object
marker, not `NOTHING` and not a fabricated room. Safe display or
introspection operations can propagate it so older descriptions show why
their output is unexpected. Operations requiring an actual object, including
writes, notifications, and nested method calls, reject it. Its textual form
must never resolve to a real object or cause a default-target fallback.
Choosing the spelling, matching semantics, and function-by-function
behavior requires compatibility and privacy tests; exposing a distinct
marker itself reveals that location was withheld.

For a description method call, `{print:...}` appends its value to a bounded
print buffer and contributes an empty string at its expression position.
On successful completion, concatenate printed values in execution order,
without automatic separators, followed by the final MPI result. For example,
`A{print:B}C{print:D}E` produces `BDACE`. Authors can explicitly print
newlines. Macros and `{exec}` within the same method share its buffer;
separately invoked methods have their own buffers, whose combined output
becomes their return value. Nested work shares an overall resource budget.
On error, timeout, cancellation, or invalidation, discard the method's
buffered description output and report the failure; completed effects remain.
Future foreground MPI may deliver prints directly and needs separate rules.

`{tell}` and `{otell}` remain notifications, not implicit `{print}` or
description output. A request relationship may permit bounded `{tell}` to
the requester according to a site default that the requester can individually
allow or restrict, within site-wide delivery limits. That permission does not
permit notifying other recipients. Already delivered notifications are not
retracted when the description later fails.

### Executable content and macros

By default only controllers may edit `/_/de`. A controller who grants
another party write access to executable description content also trusts that
writer to supply MPI that runs with the description's ordinary authority.
Broad grants, type defaults, and group control can have the same consequence.
A warning for grants that expose descriptions, messages, or event entry
properties is worth exploring, but an additional approval step for each
description edit is not planned.

Evaluating code or data from another object's properties likewise requires
care by the description author; ordinary reading need not execute content.
A future read-only execution context is worth considering separately, with
rules for messaging and nested calls as well as writes.

MPI `_msgmacs/` lookup uses a separate eligibility decision for executable
macro content: appropriate same-owner sources are eligible by default, while
cross-owner sources require explicit authorization. A receiver owner may
approve individual macro paths or subtrees for a particular object or for
objects owned by a named persona or group they are authorized to manage.
Consumer trust may also select macro sources owned by a named persona or
group, rather than only individual source objects. Site grant managers may
approve broader use, including a global macro directory. Macro read access
and authorization to execute a macro are distinct. Cross-owner use requires
source-side execution permission as well as consumer-side trust;
consumer trust alone cannot authorize use of another owner's private macro.
The separate `mpi.macro` and `mpi.property` gate policies can be managed;
direct property execution enforces `mpi.property`, while macro lookup enforces
`mpi.macro`. See
[execution gates](policy-gates.md#mpi-macro-and-property-execution).
A consumer-side deny may exclude a macro source or path for an individual
object or for objects owned by a named persona or group, despite broader
consumer trust or default same-owner eligibility. Denied candidates are
skipped; a deny also wins over site-wide or site-mandated trust.
Source-side execution permission can permit use without granting general
property reads and may be scoped by macro path or subtree to named consumers
or to public eligibility. Named scopes can select a particular consuming
object or objects owned by a named persona or group. A group-owned scope
does not automatically include objects owned by individual group members.
Explicit source-side denies can exclude consuming objects or owners despite
broader execution grants, including public grants, or default same-owner
eligibility. A source-side deny also wins over site-mandated execution grants.
On either side, any applicable deny wins over an allow, even a more-specific
allow. Site policy may also deny a macro source or path for all consumers,
including same-owner consumers. These are restrictions on property-macro
lookup, not bans on same-named invocation-local functions.
Path-scoped rules use the database's case-insensitive property identity.
Subtrees match complete path components: `_msgmacs/foo` covers
`_msgmacs/foo/bar`, but not `_msgmacs/foobar`.
Public eligibility does not itself make any consumer trust the macro. A
macro runs in the consuming description's frame, not with the source owner's
authority. Expansion or diagnostics may still disclose information, so
execution permission is not a confidentiality guarantee.
Approving a source also trusts those who can subsequently edit the approved
content. Lookup skips candidates not authorized for execution and continues
to later sources; if none is eligible, report an unknown or unavailable macro
without revealing hidden candidates. An empty macro value is also skipped,
matching the inspected legacy behavior. A failure in a selected eligible macro
or a database failure is an error, not a reason to fall back.
For eligible non-string macro properties, aim to preserve legacy scalar
conversions and empty-value behavior where practical. In the inspected legacy
implementation, nonzero integers and dbrefs can become text, while integer
zero is treated as empty. Standalone floating-point zero is also treated as
empty; nonzero floats become numeric text. A standalone boolean becomes `1`
or `0`, so false is a nonempty selected value. Resolve a standalone reference
to its live target's current user-facing dbref, subject to the applicable
disclosure policy; a dangling reference is an error. An eligible
dictionary-valued macro is an error, not an implicit JSON conversion or a
reason to fall back. Convert an array of strings to MPI list text by joining
its elements, including empty elements, with carriage returns. Scalar
elements such as numbers and booleans are also supported: numeric zero
remains `0` in an array, and booleans become `1` or `0` for MPI truth
compatibility. A reserved JSON reference string (`#` followed by a canonical
UUID) is resolved to the live target's dbref under the same disclosure and
dangling-reference rules as a standalone reference. Other exact numeric
conversions remain to be defined. The separators become part of the parsed
macro text. Preserve carriage returns already present in string elements,
even though MPI cannot distinguish them from list separators.
Nested arrays, dictionaries, and null elements are errors rather than
implicitly flattened, serialized, or converted to empty text.
Apply the empty-value skip after conversion: both `[]` and `[""]` yield empty
text and are skipped, while `["", ""]` yields a carriage return and is
selected.

**Lookup:** Descriptions use the inspected legacy precedence: built-in MPI
functions, invocation-local functions, a macro on the source object's owner,
then eligible macros on the source object and its ancestor environments,
followed by the configured global environment. The owner therefore wins over
a same-named macro on the object when both are eligible. Resolve the global
environment by its configured UUID, not by assuming dbref `#0`; `#0` is
desired as its user-facing dbref, but internal identity does not depend on it.
During nested property execution, lookup follows the current MPI execution
source (`this`), rather than remaining anchored to the original description
receiver. This changes lookup context, not effective authority: the original
consumer's applicable trust and source-side execution permissions still
govern cross-owner macros. Same-owner eligibility compares the macro source's
owner with the consuming object's owner, not the nested lookup source's
owner. When a property is inherited from an ancestor, the object targeted by
the execution request remains `this`; retain the
actual property holder separately for provenance and any applicable
authorization. Invocation-local `{func}` definitions share the description
invocation's function scope, including across nested property execution.
Definitions and redefinitions made by nested content remain available for
the rest of that invocation. A local function uses the current execution
source at its call site, not the source where it was defined. A separately
invoked method has its own function scope.
Within one lookup, consider each object and macro path only once, at its
earliest position in the search order, even if the object also appears later
as an ancestor or the global environment.

For example, an owner can define a macro and use it in a room they own:

```text
@set me=/_msgmacs/greet:Hello, {:1}!
@set here=/_/de:{greet:traveler}
```

The description displays `Hello, traveler!`. Macro arguments are substituted
as raw MPI text, so an argument used twice can be evaluated twice.

Revoke cross-owner approvals specific to a macro source when it changes owner,
rather than carrying trust in the old owner's writers to the new owner.
Source-owner-scoped approvals remain in place for their named owners: an
object transferred to an approved owner is covered by that owner's existing
approval. Recompute same-owner eligibility from current ownership. Stable
group ownership may support joint projects without repeatedly transferring
objects. Source-side execution grants, including public grants, are also
revoked when the macro source changes owner; cross-owner execution still
requires an applicable new source-side permission. Source-side denies are
retained across the transfer until the new owner changes them.

When a consuming object changes owner, revoke approvals scoped specifically
to that object. An approval scoped to the previous owner stops applying to
that object but remains valid for the owner's other objects. Site-wide
approvals remain independently applicable. Source-side grants naming that
specific consuming object are also revoked; source grants scoped to the
previous owner stop matching it, while public grants remain public.
Object-specific consumer denies remain until the new owner changes them.
Source-side denies naming that consuming object also remain until the source
policy is changed. Consumer denies scoped to an owner match dynamically:
they apply to objects transferred in and stop matching objects transferred
out.

When a group itself changes owner, revoke affected macro approvals and grants
for the group and its objects. This does not revoke the default same-owner
eligibility between objects that remain owned by that group: their shared
group UUID still establishes that relationship. This rule concerns macro
permissions; applicable macro denies remain until their policy managers
change them. Effects on other capabilities are a separate question. Ordinary
group membership or role changes do not revoke approvals. Current group
permissions determine who can edit; an approval trusts future authorized
writers as well as current ones.

If a selected macro loses effective eligibility during a description,
invalidate the consuming call, even if its expansion has already finished.
Discard buffered output and retain completed effects. Removing one approval
does not invalidate the call if another still makes the same source eligible.
An applicable consumer- or source-side deny can nevertheless make that
source ineligible. Recheck the eligibility of macros selected during the
description before each authorized property mutation and before successful
completion. A future synchronous nested method must also check its callers' outstanding
macro eligibility obligations at these boundaries; this does not transfer
their authority or output buffers. After a nested method returns successfully,
its selected macros remain obligations of the outer description until that
description completes. Check each against the consuming context in which it
was selected. Future calls perform lookup again and may skip the
now-unapproved candidate.
An environment change that removes the selected source from the current
lookup path does not by itself invalidate the call: continue if the selected
macro remains authorized. Later expansions perform a fresh lookup using the
then-current environment.

An expansion uses the approved macro text selected when that expansion
begins. An authorized edit does not alter an expansion already in progress;
a later expansion, including one in the same description, can select the
updated text. Eligibility remains live throughout.

Future method calls and other side effects need to extend these checks.

### Next steps

A later implementation could use a trusted system script.
That would exercise a real script return path, but requires
designing its entry point, revision and execution authority, handling its
failure, and allowing exactly the intended protected description read. The
current exit-only execution and captured output are not a method-return API.
These choices should be explicit before implementing that alternative.

The restricted description evaluator does not use the test interpreter's
in-memory legacy permission policy. General authorized world adapters and
notification handling remain future work. Legacy description,
detail, and action-message dispatch distinctions are recorded as
[soft compatibility requirements](execution.md#legacy-property-execution-soft-compatibility-requirements);
their program-reference syntax does not automatically authorize a method or
script call.

Focused integration tests cover allowed and denied calls, local-receiver scope,
inactive requesters and accounts, missing/empty/non-string properties,
case-insensitive property lookup, bounded MPI evaluation, no direct-property
access granted by a successful call, and preserved room results. A later script-backed
slice should test typed results, failure without fallback, trust and revocation,
and nested-call budgets before offering object-owner overrides.

## Open questions

- Which methods can owners override, and how are site-specific contracts
  defined, named, changed, and retired?
- How do call permission, locality, locks, visibility, and container policy
  interact for each method? Remote `cinfo` and remote `look` differ; see
  [acceptance scenarios](scenarios.md).
- How are receiver-specific grants combined with owner permissions, and how
  are external scripts approved without granting caller or wizard authority?
- Which side effects and requester methods are permitted by default, and how
  are nested calls and explicit allow/deny precedence constrained?
- How are results bounded, errors reported without leaking private data, and
  calls affected by cancellation, concurrent updates, and revocation?
- How should MPI descriptions and other legacy behavior migrate, including
  location markers, macro approvals, and foreground output semantics?
