# Extension languages: capabilities and API planning

**Status:** This document describes shared requirements and possible
interfaces for extension languages; most are not implemented. Experimental
JavaScript and opt-in Lua runtimes are available, and active personas
can invoke them through a single-script room exit. There is no MUF runtime,
general script API, event system, scheduler, or production-ready scripting
boundary. A restricted Java MPI evaluator runs room descriptions, but general MPI is not wired
to live world data or script invocation. See the [current JavaScript API and runtime evaluation](javascript.md)
for what works and its limits. See [Lua scripting](user/lua.md) for its API and
restrictions, and [Lua development](lua.md) for runtime evaluation.

The design should accommodate more than one extension language, without
assuming that every language uses the same syntax, type system, module
mechanism, or sandbox. JavaScript is the current intended primary language
for rewriting MUF programs; MPI has a separate compatibility-oriented role
for existing world text. Lua is a separate experimental implementation.
Cross-language
calls, if added, must preserve server-managed identity, authorization,
resource budgets, and failure semantics.

The goal is to preserve useful *workflows*, not interpret MUF source or
recreate its stack language, Mucker levels, every primitive, or accidental
privileges. Some functionality currently supplied by privileged MUF should
become core services exposed through consistent, authorized APIs.

See [design](design.md), [security](security.md),
[execution and events](execution.md), [messaging](messaging.md), and
[MPI research](mpi.md) for related direction and unresolved decisions.

## Evidence and limits

This study compares `/home/wfire/Tap/Ingame_Documentation/man.txt` with the
local TinyMUCK-Tapestries source at commit
`39c2f73d6921b38e87028f0a38fcfd732717eb46`. The manual identifies itself
as a TinyMUCK 2.2fb5.64 MUF manual; it mixes older entries, later additions,
compiler macros, and language constructs. It is useful evidence of workflows
but is not an authoritative list of callable primitives or current
permissions.

`src/inst.c` and `include/p_*.h` register 161 names: six interpreter-handled
instructions and 155 names in seven primitive groups. `src/compile.c`
defines additional compatibility words and imports property-based definitions.
Selected implementations in `src/interp.c`, `src/p_db.c`, `src/p_props.c`,
`src/p_strings.c`, `src/p_connects.c`, `src/p_misc.c`, `src/timequeue.c`,
and `src/speech.c` were examined, as were the manual's libraries, permissions,
listeners, and process descriptions. Source references below are relative to
that legacy checkout; neither it nor the manual is included in TinyMIRE.

This is a capability inventory, not a complete audit of every primitive or
every program in the live world. Availability and behavior may also depend
on the deployed source, configuration, libraries, and world data. In
particular, standard and site-specific MUF libraries can implement important
features not visible in the primitive registry. Inspect representative
programs and property definitions before treating this plan as complete.

## What existing programs do

The legacy environment supplies more than a programming language:

- Actions and commands invoke programs with a player, trigger, location,
  command and arguments; programs can call public functions of other programs.
- Programs examine and modify objects, properties, ownership, locations,
  links, flags and locks; some build or copy world objects.
- Programs format and deliver text, read interactive input, inspect
  connections and presence, and react to room or player events.
- Queued, background, delayed and long-running programs support listeners,
  recurring maintenance and other services. Libraries provide common
  formatting, matching, lists, editors and messaging utilities.
- Privileged programs perform administration, cross-object operations and
  some authentication/connection tasks. Their actual use cases must be
  understood without carrying their broad authority forward by default.

These are not all requirements for the first runtime slice. The mapping below
separates language facilities from server capabilities and identifies
dependencies and dangerous operations.

For the current legacy checkout's MUF invocation variables, caller behavior,
and concrete exit, event, startup, and MPI entry paths, see
[legacy invocation context](execution.md#legacy-invocation-context-muf-and-mpi).

## MUF-to-extension capability map

The legacy names in the tables are source evidence, not proposed extension
method names. Together they account for the registered names in the checkout;
compiler constructs and library functionality are noted separately. A
listing does not mean every legacy behavior has been independently verified.
Language-specific examples describe possible JavaScript mappings, not
requirements that all languages adopt JavaScript semantics.

### Language and data handling

| Legacy names or features | Language facilities and needed support |
|---|---|
| `JMP`, `EXECUTE`, `EXIT`, `IF`/`ELSE`/`THEN`, loops, `PUBLIC`, compiler directives | Use the selected language's control flow, functions and errors. A documented, versioned library mechanism must replace public MUF calls and `$include`; loading must not imply arbitrary host filesystem or network access. |
| `POP`, `DUP`, `SWAP`, `OVER`, `PICK`, `PUT`, `ROT`, `ROTATE`, `DEPTH`, `@`, `!`, `VARIABLE`, `LOCALVAR`, `CHECKARGS` | Ordinary variables, arguments, arrays, objects and explicit validation replace stack manipulation. No MUF stack or address model is needed. |
| `INT?`, `STRING?`, `DBREF?`, `ADDRESS?`, `LOCK?`, `INT`, `DBREF`, `DBCMP` | Use explicit value types and validation, with distinct object references and lock values. Do not equate an object reference with a numeric dbref or an arbitrary string. |
| `+`, `-`, `*`, `/`, `%`, `<`, `>`, `=`, `<=`, `>=`, `AND`, `OR`, `NOT`, `BITOR`, `BITXOR`, `BITAND`, `BITSHIFT`, `RANDOM` | Use language operators and a documented random source; legacy integer division, overflow, truth and comparison may differ. Provide testable random behavior and a separate secure random facility only if justified. |
| `NUMBER?`, `STRINGCMP`, `STRCMP`, `STRNCMP`, `STRCUT`, `STRLEN`, `STRCAT`, `ATOI`, `INTOSTR`, `EXPLODE`, `SUBST`, `INSTR`, `RINSTR`, `TOUPPER`, `TOLOWER`, `STRIPLEAD`, `STRIPTAIL`, `STRINGPFX`, `SMATCH` | Most uses map to language string, collection and pattern facilities. Decide text encoding, Unicode, case and indexing semantics; identify legacy wildcard or case-matching behavior that needs a migration helper. |
| `TIME`, `DATE`, `GMTOFFSET`, `SYSTIME`, `TIMESPLIT`, `TIMEFMT`, `TIMESTAMPS` | Language date/formatting facilities plus authorized world timestamps where needed. Define clocks, time zones, precision and testability; available features depend on the selected runtime. |
| `STRENCRYPT`, `STRDECRYPT` | No extension API is planned for these legacy words. Their main use is page `#mail`; decrypt existing mail during import if needed, rather than carrying the primitives into scripts. |

JavaScript `Number` cannot exactly represent every PostgreSQL `bigint`.
Define integer range and per-language conversion, potentially using `BigInt`
or another explicit integer representation, before exposing richer typed
properties. The current JavaScript API returns values as text. JSON serialization
does not directly represent `BigInt`; arrays, dictionaries, nested references,
missing values, `null`, empty strings, zero and `false` need distinct,
documented contracts. The current schema stores typed values and UUID-based
reference properties, but JSON-embedded references are not tracked; see
[database](database.md).

### World objects and building

| Legacy names | Needed server functionality |
|---|---|
| `MATCH`, `RMATCH`, `PART_PMATCH`, `DBREF`, `OK?` | Resolve human-facing names, registered names and dbrefs under explicit scope, visibility and ambiguity rules. Lua exposes the current matcher as `world:match`; MPI integration and the remaining legacy variants are future work. Return a structured match/not-found/ambiguous result instead of conflating special negative dbrefs with real objects. |
| `NAME`, `TRUENAME`, `UNPARSEOBJ`, `PLAYER?`, `THING?`, `ROOM?`, `PROGRAM?`, `EXIT?` | Typed object identity and authorized names, types and display formatting. PLAYER maps to PERSONA, not necessarily USER. |
| `LOCATION`, `CONTENTS`, `EXITS`, `NEXT`, `GETLINK` | Authorized location, contents, exits, destinations, home and drop-to queries. Return bounded collections or iterators with explicit ordering, pagination and visibility, not linked-list pointers. Distinguish no destination, HOME and a possible future NOTHING destination. |
| `OWNER`, `CONTROLS`, `FLAG?`, `MLEVEL` | Query permitted ownership, relationships, selected flags and policy decisions. Replace legacy control and level tests with action-specific authorization; do not make group ownership or a flag an automatic grant. |
| `SETNAME`, `SET`, `MOVETO`, `SETLINK`, `SETOWN` | Rename, change supported attributes, move, link/unlink and transfer ownership through validated domain operations. Check authority, locality, destination rules, cycles, quotas and transaction consistency. Define event effects and concurrency. |
| `NEWOBJECT`, `NEWROOM`, `NEWEXIT`, `COPYOBJ`, `RECYCLE` | Authorized creation and, if useful, copying; support quotas and partial-failure rules. Recycling needs its own separate design, including active scripts, contents, links and dangling references; it is not assumed to be safe merely because a primitive existed. |
| `PENNIES`, `ADDPENNIES` | Identify actual economy-dependent programs. Legacy pennies and thing values are intended to be retired, not automatically recreated; any replacement economy would be a separately designed service. |
| `STATS`, `DBTOP`, `VERSION` | Consider filtered world statistics and non-sensitive server/version information. Full database enumeration and usage data need explicit authorization and bounds. `DBTOP` is not a stable object index in the new model. |

UUID-backed references should remain stable when display dbrefs are reused.
Define behavior for recycled or inaccessible targets and references stored
inside collections. Object lookup, data access, and mutation are distinct
permissions. Queries must not leak hidden names, location, alternate personas,
counts or membership through errors, iteration or metadata, except for
deliberate disclosure such as the local identity behavior described below.

#### Object information: read policy

**Current experimental behavior:** Lua exposes read-only object information
for name, type, dbref, owner, location, contents, exits, flags, exit
destinations, home, drop-to, and unparse formatting. Object relationships
return handles. Bounded collections fail explicitly when the limit is
exceeded. Exit destinations distinguish an unlinked exit, object
destinations, and HOME. See the [Lua guide](user/lua.md#object-information)
for exact result shapes and limits.

- UUIDs and dbrefs are not secrets. A script with a non-USER object handle
  can obtain its dbref, but a handle does not itself grant other reads.
  Never return a USER as an owner or other related object.
- Check identity, relationships/contents, and flags separately, with
  grantable capabilities for each. Controllers and unquelled WIZARDs have
  access. Identity and owner are also visible locally, including for direct
  contents of controlled containers. A non-USER owner is also readable for
  any non-USER object handle. An exit destination, home, drop-to, or room
  parent referenced by a controlled object is identifiable. If a contents
  read is allowed, its returned non-USER object UUIDs are not filtered by
  identity permission.
- For scripts, determine locality from the object whose authority mode is
  used: the invoker for invoker authority, the exit for exit-owner authority,
  and the script for script-owner authority. Local surroundings
  include that object, its location, objects directly at that location, and
  its direct contents.
- Allow local room contents and exits and local objects' locations by
  default; other relationship reads require control or a grant. A DARK room
  hides its contents except from a principal controlling the room or holding
  an explicit relationship-read grant on it. It also hides an object's
  location, with those same exceptions and an exception for control of the
  object. Provide a separately manageable hide-contents policy for rooms,
  things, and personas as well as the DARK room effect; it likewise hides
  the location of their contents, subject to the same exceptions. DARK on
  PERSONA has no new effect; its legacy behavior needs separate
  consideration. Local identity remains available even inside a hidden
  container; checking whether identity is available can therefore reveal
  proximity despite location and contents being hidden. DARK rooms are
  intended for roleplay and presentation, not as a privacy screen; see the
  [visibility matrix](security.md#object-information-visibility).
- Unparse returns a dbref-only representation without identity permission.
  With identity permission, it returns a name alone unless the principal
  controls the object, has flag-read permission, or has link-destination,
  exit-destination, or room-parent permission on it. When one of those
  conditions holds, it includes the dbref and flags. Link permission alone
  does not grant identity. This display rule does not restrict direct
  dbref reads.
- Examining an uncontrolled object reveals only its non-USER owner, not
  properties or other details. Looking from inside a DARK room still shows
  the room name, description, and exits.
- DARK-room visibility applies to the invocation-location context snapshot,
  which is marked withheld when denied. Lua pronoun substitution requires
  identity-read permission for `%n` and `%N`.

The capability system is additive; a hide policy is a restriction, not
another ordinary positive grant. Object-information reads coordinate with
ownership, grants, flags and location changes. Matching remains a separate
operation and does not itself enforce the identity-read policy.

### Properties, locks, and MPI

The intended Lua object API uses `prop_*` names for property operations.
The implemented methods include `prop_read`, `prop_can_read`, `prop_exists`,
`prop_type`, `prop_can_write`, `prop_write`, `prop_delete`, and
`prop_delete_tree`, `prop_is_dir`, `prop_find`, `prop_list_dir`,
`prop_increment`, `prop_array_append`, `prop_copy`, and `prop_move`; see
[Lua](user/lua.md#properties) for their current contract. Copy/move operate on a single value
by default, with opt-in wildcard selection for multiple values.

`prop_read(path, default)` distinguishes a missing value from empty, zero and
false. Enumeration includes visible implicit directories.
Numbered property-list reading is distinct from listing directory entries.
The eventual MPI adapter should agree on data while applying MPI's string
representation, rather than requiring identical language-level return types.

Lua collections use tagged tables and a JSON-null sentinel. A reference inside
JSON is encoded as `#` followed by its UUID, and such strings are decoded as
object references; this reserves that string format and does not grant access
to the referenced object. See [Lua](user/lua.md#values-and-collections) for conversion limits.
Lua has an experimental environment-property lookup; MPI execution remains
deferred.

**Current Lua behavior:** Search in environment
order for the first readable value: skip an existing value when access to it is
denied and continue looking. Return not-found if no readable value exists,
without revealing skipped values. Invalid requests and database failures are
errors, not reasons to continue the search. Check current authorization on
the object containing each candidate; an inherited lookup must not grant
general access to the environment or its other properties. The starting object
is searched first, followed by ancestor rooms; intermediate non-room objects
are skipped. See [Lua](user/lua.md#properties) for the return contract
and limits. Reuse for MPI, its syntax and compatibility require separate
research.

**Future envprop direction:** Separate source permission to supply a value
from consumer trust in that source. Skip untrusted or unauthorized candidates
and continue searching; an envprop-specific permission need not also grant or
require ordinary direct property read. This is not yet implemented. See
[policy gates](policy-gates.md#environment-property-reads).

Lua's `pronoun` and `pronoun_sub` helpers use a configurable defaults array
on the global environment and selected object properties; see [Lua](user/lua.md#pronouns)
for their access and substitution contract. The current legacy
`src/stringutil.c:210` and `src/property.c:511` informed the forms and
classification but are not a requirement to reproduce legacy behavior.

| Legacy names | Needed server functionality |
|---|---|
| `GETPROP`, `GETPROPSTR`, `GETPROPVAL`, `SETPROP`, `ADDPROP`, `REMOVE_PROP` | Typed property reads, writes and explicitly scoped removal. Distinguish absence from legitimate empty or zero values; define value removal versus subtree removal and atomic updates. Apply per-object and per-property authorization. |
| `ENVPROP`, `ENVPROPSTR`, `NEXTPROP`, `PROPDIR?` | Lua implements inherited lookup returning value and source, and permission-filtered child enumeration. Evaluate other languages and whether inheritance is appropriate per operation. |
| `GETLOCKSTR`, `SETLOCKSTR`, `PARSELOCK`, `UNPARSELOCK`, `PRETTYLOCK`, `LOCKED?`, `TESTLOCK` | A separately specified lock service: parse, validate, render, store and evaluate game locks with a trusted subject and context. Parse failures must not silently become permissive locks; a lock is not a substitute for core authorization. |
| `PARSEPROP` | Controlled MPI execution from another language, with explicit source, response output, context, shared budgets and errors. A reverse bridge may also be useful, but neither side should gain authority by changing languages. |

Use the same authorized world services for built-in commands and extension
languages, with language-specific bindings where necessary. For
multi-step edits, decide whether to offer transactions or narrow atomic
operations, how conflicts are reported, and how authorization facts remain
current. Do not hold database locks across arbitrary user code, interactive
input, or unbounded waits.

### Messaging, presence, and interaction

| Legacy names | Needed server functionality |
|---|---|
| `NOTIFY`, `NOTIFY_EXCLUDE`, `PRONOUN_SUB` | Authorized structured direct and room messaging, recipient exclusion and pronoun/format helpers. Preserve sender identity, metadata, event/privacy boundaries, ordering, delivery failures and limits. |
| `AWAKE?`, `ONLINE`, `CONCOUNT`, `CONDBREF`, `CONIDLE`, `CONTIME` | Presence and connection facts with separate visibility rules for online status, idle time, duration, persona identity and counts. Multiple connections may belong to one persona. |
| `CONDESCR`, `DESCRCON`, `NEXTDESCR`, `DESCRIPTORS`, `CONNOTIFY` | Some interactive/admin workflows need connection-specific input or output. Consider opaque, scoped, revocable session handles rather than exposing descriptors or unstable connection indices. Persona-level messages should normally reach all relevant connections. |
| `CONHOST`, `CONUSER`, `CONBOOT`, `DESCR_SETUSER`, `CHECKPASSWORD` | Highly sensitive administration and authentication operations. Explore narrowly scoped audited services for legitimate needs; do not expose raw credentials, host information, password verification or persona switching to ordinary scripts. |
| `READ` | Lua `read()` supports connection-scoped input for the current exit invocation; see [Lua interactive input](user/lua.md#interactive-input). Background/event jobs must not capture arbitrary user input. Private input and other invocation types remain to be designed. |

Legacy `NOTIFY` and `NOTIFY_EXCLUDE` invoke listener machinery, not just
socket writes (`src/p_strings.c`, `src/speech.c`). A new messaging service
should distinguish command-response output from room speech, direct
notifications, and future whispers/DMs. Room listeners may observe public
room messages, not private conversation content or metadata merely because
they can receive public events.

For script-defined `say`/`pose`, allow the command to prepare a sender-facing
and other-recipient version without special privilege. The messaging API
enforces authorization and identity: ordinary other-facing room speech begins
with the server-resolved persona name, and all connections of the sender
receive the sender-facing variant. Room speech remains single-line; spoofing
is a different capability with separate room/owner policy. Current
`MessagingService` only provides the experimental room and internal
notification slice; it is not yet a general script API.

### Processes, calls, and events

| Legacy names or features | Needed server functionality |
|---|---|
| `CALL`, `INTERP`, `PROG`, `TRIG`, `CALLER` | Explicit invocation of authorized script exports or methods and server-supplied call/trigger context. Define typed arguments, result, errors, reentrancy, delegation and shared budgets. |
| `SLEEP`, `QUEUE`, `FORK`, `KILL`, `PID`, `ISPID?` | Cancellable waits, explicit child jobs, queued/scheduled jobs and process inspection where authorized. Do not clone an executing language stack as MUF `FORK` does; pass explicit serializable job inputs and context. |
| `MODE`, `SETMODE`, `PREEMPT`, `FOREGROUND`, `BACKGROUND` | Preserve useful interaction, fairness and atomicity requirements through explicit runtime and interaction contracts, not necessarily identical scheduling modes. A critical section is not permission to monopolize the server. |
| `ABORT`, `FORCE`, `SYSPARM` | Structured cancellation and errors, and a curated settings API if needed. Consider `FORCE` only in the future if no alternative meets a demonstrated need; first investigate whether the need reveals a permissions or scripting gap. Do not expose arbitrary configuration or secrets. |
| `_listen`, `_arrive`, `_depart`, `_connect`, `_disconnect`, action success/failure messages and `AUTOSTART` | Event subscriptions and lifecycle/scheduler services with defined payload, discovery, authority, ordering, delivery, failure and privacy. Model startup and recurring services explicitly; avoid relying on an unsupervised forever-loop. |

The manual describes foreground input blocking, background write-only work,
preempt execution, delayed work and fork. In the inspected interpreter,
`READ` rejects write-only and background frames; `SLEEP` queues a frame;
`FORK` copies frame state; `QUEUE` creates another invocation; `CALL` may
select a named public function and checks linkability
(`src/interp.c`, `src/p_misc.c`, `src/timequeue.c`). The exact behavior of
particular programs still needs observation. A JavaScript Promise alone does
not specify process ownership, persistence, cancellation or fairness.

## Help/code discrepancies worth carrying into migration

These observations refer to the inspected checkout, not a guarantee about
the running server:

| Manual claim or presentation | Inspected implementation | Planning consequence |
|---|---|---|
| `CONCOUNT` and `ISPID?` require Mucker 3 (`man.txt:739,808`). | Neither primitive contains that level check (`src/p_connects.c:59`, `src/p_misc.c:416`). | Do not use manual levels as a security specification; counts and process existence can disclose activity. |
| `PROPDIR?` requires Mucker 3 (`man.txt:830`). | The primitive rejects levels below 2 (`src/p_props.c:653`). | Property existence/enumeration need explicit privacy checks, independent of legacy levels. |
| `NEWROOM`, `NEWOBJECT`, and `NEWEXIT` say wizbit only (`man.txt:677`). | `NEWEXIT` requires level 3 and checks control below level 4; `NEWROOM`/`NEWOBJECT` have conditional checks for levels below 3 (`src/p_db.c:1086`). | Model creation privileges and quotas directly; do not assume the documented prerequisite describes actual use. |
| `COPYOBJ` says one new object per run (`man.txt:154`). | Its one-copy check is conditional on level below 3. `NEWROOM` and `NEWOBJECT` check the same frame counter, but their shown implementations do not increment it; `COPYOBJ` does (`src/p_db.c:521,1086,1138`). | Treat the precise legacy limit as a quirk requiring fixtures, not a quota design. |
| `GETLINK` describes a program home (`man.txt:229`). | The primitive explicitly rejects program objects and returns only the first destination for an exit (`src/p_db.c:906`). | Define type-specific links and multi-destination behavior rather than copying the manual's single result. |
| Names such as `DESC`, `SETDESC`, `NOTIFY_EXCEPT`, `STRIP`, and execution-mode words are presented alongside primitives. | `init_defs` expands these as compiler definitions; property-defined macros can add or override definitions (`src/compile.c:299`). | Migration must inspect macro definitions and backing properties, not assume a registered native primitive. |
| `CALL` says the target must already be compiled (`man.txt:143`). | The interpreter attempts compilation on demand when needed and also supports named public calls (`src/interp.c:622`). | Offer explicit exports and load/version errors; do not depend on old compilation behavior. |
| `KILL` is described as requiring Mucker 3 (`man.txt:920`). | Self-cancellation is handled separately; lower-level callers can cancel a process they control (`src/p_misc.c:180`). | Define separate cancellation, inspection and administrative authority rather than one blanket level. |

The manual also describes `RECYCLE` at both wizbit and Mucker 3 in different
sections. The implementation allows level 3 with control and higher-level
broader access, subject to protected-object and active-program checks
(`src/p_db.c:1249`). This is evidence for migration, **not** a decision about
TinyMIRE recycling.

## Proposed scripting model

### Language-independent contract

The server, not a language runtime, owns script identity, published revision,
invocation authorization, execution context, domain operations, and accounting.
Each language needs an adapter that maps its values and errors to an explicit
server contract; it must not receive database connections or unrestricted
host objects. A stored revision's language selects an available runtime:
an unsupported or disabled language must fail explicitly, not fall back to
another language. Storage of a language identifier does not mean an engine
for it is implemented.

Define common representations for object identity, exact integers, structured
values, missing values, errors, and bounded output, while documenting
language-specific conversions. Define how calls between languages propagate
the trusted context, authority, deadlines and resource use, and what happens
to side effects on failure. Different engines may enforce limits differently;
none should be assumed safe merely because another one passed its tests.
Publication, dependencies, and API versions must identify both language and
revision. These are design requirements, not implemented cross-language APIs.

### Invocation context direction

The server creates the authoritative context and each language exposes an
idiomatic read-only view. Distinguish the root origin from the immediate
invocation and make both easy to inspect. A bounded causal chain should
preserve intervening steps when available and indicate truncation; scheduling
must not imply that an old connection remains live. Define propagation,
disclosure and authority separately for each future event, call and job.

Use descriptive grouped names in Lua and JavaScript. Lua object references
offer a stable ID and a convenient handle; a handle grants no authority.
The Lua prototype exposes a `context` global now; future named entry points
may also receive the same view as an argument. JavaScript exposure, its
object-reference presentation, and named entry points are not implemented.

For unavailable fields, Lua uses `nil` and JavaScript should use `null`, with
a separate status query distinguishing `notApplicable`, `unavailable`, and
`withheld` where disclosure permits. `available` includes values such as
`false` and the empty string. A status lookup of an invalid field is an error,
not an unavailable result; known nested fields can be queried even if their
parent is absent. If revealing that a value is withheld would itself disclose
restricted information, return a non-disclosing status instead. Values and
statuses describe a server-supplied snapshot, not guest-supplied authority.
See the [implemented Lua contract](user/lua.md#invocation-context) for its current
fields and limitations.

For command invocations, retain the accepted full input line, the entered
name or alias matched to the exit, and the separately parsed argument text.
Do not reconstruct a full line from normalized fields. Distinguish incomplete
or unavailable input and avoid automatically propagating or logging private
text. Exit argument parsing is implemented for the current Lua exit path;
other invocation types and JavaScript context exposure remain future work.

MPI should retain legacy context variables and reference meanings. New
context operations should use short, familiar names such as `origin`,
`caller`, `trigger`, `program`, and `event`, without equating MPI's `this`
with a potentially different event trigger or reusing `how` for a new
meaning. New built-in names can shadow existing MPI macros and require a
compatibility review. MPI syntax, missing-value representation, object
references and projection of future contexts remain open.

### Entry points, libraries, and ergonomics

Provide a documented entry-point contract for commands, methods and event
handlers: structured arguments, a server-created context, an explicit result
or response stream, and typed errors. Allow reusable libraries with named
exports and documented versions. Languages need not share a module syntax:
for JavaScript, ES module `import`/`export` is a promising fit, using a
TinyMIRE-controlled resolver rather than unrestricted filesystem or package
access. Script objects now have database storage and prototype
in-game commands for editable drafts and published revisions (see
[built-in commands](builtin-commands.md#program)). Decide how scripts are
discovered and pinned, and how publication and calls are authorized. Use scoped logging,
diagnostics and source locations without exposing private input or other
users' data.

**Initial direction:** Do not share mutable module-instance state between
independent script executions. A fresh module graph per execution is one
straightforward way to do this; imports of the same module within that graph
would still share its instance. Module initialization would run again for
each execution, so persistent shared data must use authorized world services,
not module globals. Running executions can retain the module versions they
loaded, subject to authorization revocation; new executions should resolve the
appropriate current or explicitly pinned versions. Exact update and pinning
rules remain open.

Isolation avoids coordinating live module state when a library changes, but
does not eliminate the need to identify the right source version. Any future
cache of parsed or compiled code must be version-aware and must not share
mutable module state accidentally. Consider such optimizations only if
needed, preserving the observable isolation contract.

**Implemented Lua library resolution:** `require` loads an enabled script's
published Lua revision by UUID when its owner is the selected effective
principal (including groups) or the script is approved. Nested imports use the
same principal, except invoker mode additionally requires public library approval.
Approval applies to future publications until revoked or ownership changes.
Each execution caches its own imported values; versions are selected on first
import, not snapshotted across the whole graph. See [Lua](user/lua.md#libraries)
for authorization, caching and registered-name lookup.

**Invoker authority:** Invoker-mode executions require separate invoker
approval for both the top-level script and every imported library, in
addition to library approval. Wizard authority has further requirements
across the loaded graph, and revocation affects running executions; see
[security](security.md#invoker-authority-and-wizard-execution).

Illustrative only, omitting unresolved method names and return types:

```javascript
export async function command(context, input) {
  const target = await context.world.match(input);
  const description = await context.world.readProperty(target, "/description");
  await context.response.write(description);
}
```

In a real interface, matching must represent ambiguity and denial explicitly,
property reads must represent absence and type safely, and `response` must
be bounded. The example is not an implementation specification or evidence
that any of these APIs exist.

### Host boundary and authority

The runtime receives only server-provided capabilities. Do not assume a
language engine, interop restriction, module loader or evaluation
restriction alone is a secure sandbox. Evaluate each engine/runtime's
maintenance, Java 25 support, licensing, isolation and enforcement against
real threat scenarios before selecting one. By default, scripts should not
obtain JVM objects, filesystem, network, OS processes, environment variables,
database connections, credentials or arbitrary package access. Any
exceptions require a specific service, policy and operational review.

Keep invoker, effective principal, script identity/owner, trigger, receiver,
origin and request relationship in server-managed state. Do not trust
script-supplied actor or location claims. Each host operation authorizes its
actual action and target with current facts; invocation and module access are
separate decisions. A nested call, callback, event or scheduled job must not
silently inherit broader authority than authorized. The current runtime
supports script-owner, exit-owner for eligible revisions, and separately
approved invoker authority.
Imports must not provide a shortcut around the
trusted-writer requirement. See [script and exit authority](security.md#script-and-exit-authority).
The intended
receiver-authority description method and narrowly scoped requester
relationship are explained in [security](security.md).

Ordinary commands and user scripts should use the same domain APIs and
permissions. An API may permit a normal persona's custom speech or building
action without granting that script general notification, impersonation,
property or administrator authority. The broader direction, including
review and documentation of cases where a script API does not make sense,
is described in [built-in commands and shared APIs](design.md#built-in-commands-and-shared-apis).

### Execution, resources, and failures

Design real enforcement for CPU/work, wall-clock time, memory, call depth,
output, input, property size, collection size, host-call rate, and concurrent
or scheduled jobs. Account for tight synchronous loops, recursive calls,
regular expressions, Promise/microtask starvation and expensive host calls.
Cancellation must interrupt or contain non-cooperative code, not merely set
a guest-language flag. Isolation and termination need evidence from each
runtime; process isolation may be needed if in-process controls cannot meet
the threat model.

Define whether nested cross-language executions share budgets and how child
jobs get separately bounded allocations. Decide transaction and side-effect
ordering, partial output, rollback boundaries, retries, deadlines, and
failure reporting. Messages already delivered cannot simply be rolled back
with a database transaction. Scheduled work needs lifecycle rules for
ownership changes, revocation, script updates/deletion, restarts, duplicate
execution and quotas. Do not silently convert errors into success-shaped
values.

### Events, services, and interaction

Provide explicit event types and payloads rather than letting scripts infer
private events from transport details. Decide subscription permissions,
ordering, snapshot versus live state, synchronous versus queued execution,
reentrancy, retries and failure handling. Command overrides, event observation
and access to private message contents are separate rights. Use supervised
scheduled jobs for periodic work where appropriate, with visible failures
and bounded retries.

Lua's current exit interaction binds input to the invoking connection and
intercepts its commands while reading. Other invocation types need an
explicit input lease and cleanup on completion, cancellation, timeout or
disconnect. Concurrent commands and multi-connection personas must not
accidentally route input to another session.

## Migration and validation plan

1. **Inventory real usage.** On a safe copy, catalog programs and libraries,
   registered names, `/_defs/` macros, public entry points, triggers,
   properties, flags, scheduled jobs and permissions. Include common
   commands, descriptions, interactive editors, `wa`/`wft`, messaging,
   building and administrative workflows. Identify which features are core
   services versus script-specific behavior; record unknown and dynamic calls.
2. **Make a dependency map.** For each representative workflow record input,
   output, actor/trigger, state touched, privacy needs, side effects,
   resource demands and failure/restart behavior. Compare help to the actual
   deployed source and behavior; use sanitized fixtures.
3. **Prototype a narrow vertical slice.** After a real security boundary is
   designed, exercise one ordinary command with server-managed context,
   bounded response output and authorized read-only world access. Add
   reusable libraries, mutation, messaging, interaction and events only as
   their policies and services are ready. The ordering is a proposal, not a
   promise of a particular first feature.
4. **Rewrite and verify incrementally.** Preserve legacy source and mapping
   information for review, report unsupported primitives and manual
   rewrites, and compare observable workflows rather than instruction-by-
   instruction output. Do not claim automatic MUF conversion or execution.
5. **Test adversarially and operationally.** Cover object/reference reuse,
   missing versus empty typed properties, permission changes and races,
   cross-language authority, spoof and private-message isolation, multiple
   connections, interactive input ownership, event ordering, cancellation,
   exhaustion, runaway synchronous and microtask execution, restart and
   partial failure. Test representative ordinary and privileged workflows,
   including library and scheduler failures.

## Open decisions

- Which runtimes and isolation mechanisms can enforce limits and safely
  interrupt untrusted code while remaining maintainable on Java 25?
- How are script exports, modules, dependencies, API versions and updates
  identified, authorized and made reproducible?
- What exact object, property, matching, transaction and pagination contracts
  are appropriate, including stable references and large integers?
- Which event handlers run synchronously, what ordering and retry guarantees
  exist, and what execution context survives scheduling or restart?
- How should interactive input, response streams and notifications interact
  with multiple connections, cancellation and private data?
- Which legacy administrative, presence and economy use cases
  justify new narrowly scoped services, and which should be retired?
- How will scripts be authored, debugged, deployed, audited and recovered
  without exposing credentials, private messages or unrestricted host access?

No general-purpose extension runtime, language bridge, scheduler, policy,
recycling model, or one-to-one compatibility layer is specified as complete
by this document. The narrower experimental runtimes are described in the
[JavaScript](javascript.md) and [Lua](lua.md) documents.
