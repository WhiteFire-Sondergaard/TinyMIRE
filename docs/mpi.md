# MPI: legacy behavior and a TinyMIRE design

**Status:** Research, proposals, and a restricted local-description runtime;
not a finalized compatibility specification or a general MPI runtime.

MPI is a text-oriented language embedded in world data: descriptions, message
properties, event handlers, and other text can combine literal prose with
expressions. It is useful both for compact dynamic descriptions and for
small programs with variables, loops, database access, and side effects.
Preserving familiar, useful behavior matters, but unsafe or accidental legacy
behavior is not automatically a requirement.

## Current Java implementation slice

The initial interpreter sources and tests were incorporated from
[`NivvyDaSkrl/mpi-tools`](https://github.com/NivvyDaSkrl/mpi-tools) at commit
[`548dd5429610f738e74b4837cb2bdcc47cd5b8d1`](https://github.com/NivvyDaSkrl/mpi-tools/tree/548dd5429610f738e74b4837cb2bdcc47cd5b8d1).
The upstream MIT notice is preserved in
[`mpi-tools-LICENSE`](../src/main/resources/META-INF/LICENSES/mpi-tools-LICENSE).
The `org.tinymire.mpi` package includes the parser, function registry, common
legacy functions, request/result types, dbref-facing interfaces, and an
in-memory legacy emulator for tests. A separate restricted invocation evaluates
authorized `/_/de`, `/_/rde`, and local details with internal functions,
buffered `{print}`, `me`/`this` identity access, authorized property reads and
mutations, and a read-only `{exenv}` invocation snapshot. It does not use
the emulator's world or permissions. See
[local describe](objectmethods.md#implemented-first-slice-local-describe) for
the allowlist and limits. General MPI world adapters are not implemented.
See the [function status inventory](mpi-function-status.md) for the current
availability of every registered legacy function.

The in-memory `LegacyPermissions` policy exists to characterize old behavior.
It allows reads of any matched object and is **not** TinyMIRE authorization.
The MPI engine returns `{tell}` and `{otell}` notifications separately from
evaluated output, matching the imported implementation; neither is connected
to TinyMIRE messaging.

Standalone property discovery requires a `PropertyStore` that supplies stored
paths; older stores without that hook report discovery as unavailable. Discovery
applies the supplied object and property policy, including checks on implicit
child directories, and limits a listing to 4096 readable descendant values.
The test store normalizes property names to lowercase.
Standalone `{delprop}` additionally requires a store implementing atomic
subtree deletion with per-path permission checks; unsupported stores fail
explicitly rather than deleting only the parent.

The legacy property entry paths and their different MPI, program, output, and
event behaviors are summarized as
[soft compatibility requirements](execution.md#legacy-property-execution-soft-compatibility-requirements).
They guide integration and migration without bypassing TinyMIRE authorization.

## Evidence and scope

This study compares the locally supplied `mpihelp.txt` with the
TinyMUCK-Tapestries source checkout at commit
`39c2f73d6921b38e87028f0a38fcfd732717eb46`. The help is a useful guide to
intent, not a complete or current specification. The 128 callable names in
`include/mfunlist.h` were checked against the inventory below; parser,
permission, list, notification, scheduling, and selected function
implementations were examined. The inventory is a map for further work, not
a claim that every function and edge case has been exhaustively verified.
Neither the help nor that external source checkout is included in this
repository.

Lua and inherited MPI description property reads use the same envprop gate.
Their traversal and value conversion differ to preserve their language
contracts; see [extensions](extensions.md#properties-locks-and-mpi) and
[local describe](objectmethods.md#implemented-first-slice-local-describe).
General MPI world integration remains unimplemented.

For the historical investigation on the author's machine, the inputs were
`/home/wfire/Tap/Ingame_Documentation/mpihelp.txt` and
`/home/wfire/Code/muck_source/`. References below use paths relative to the
latter. Relevant code includes `include/mfunlist.h` (registry and evaluation
flags), `include/msgparse.h` (limits), `src/msgparse.c` (parser, matching,
properties and macros), and `src/mfuns.c` and `src/mfuns2.c` (functions).
Source observations are specific to this checkout and should be confirmed
against the actual migration source and representative world data.
For future investigations, the preferred newer local source tree is
`/home/wfire/Tap/Code/muck_master/`. Recheck findings against it without
silently attributing the historical commit's behavior to that checkout.

## How the language behaves

### Text, calls, and evaluation

MPI processes ordinary text and substitutes the results of calls such as
`{add:2,3}`. A call without arguments may be written `{nl}`. Arguments are
separated by commas at the current nesting level; nested calls can themselves
contain commas. Function names are resolved through the registry before
macro lookup.

```text
Result: {add:2,{mult:3,4}}
{if:{eq:{&mood},happy},smiles.,looks thoughtful.}
{with:who,Ada,Hello {&who}!}
{lit:{add:2,3}}
```

These illustrate nested evaluation, a selected branch, a temporary variable,
and returning an expression as text instead of immediately evaluating it.
They are examples of legacy syntax, not a promise of current TinyMIRE
behavior. `{v:who}` also reads a variable. `{&who}` is special parser syntax:
it routes through `sublist`, so additional arguments select from a
carriage-return-delimited variable value rather than being ignored.

Backslash escapes the following character; `\r` in MPI source denotes a
carriage return. Paired backticks toggle literal mode, and `{{` produces a
literal opening brace. `{lit:...}` suppresses argument evaluation, while
`{eval:...}` evaluates its input and parses the result again. Quoting,
nesting, whitespace, and malformed input need tests against the source rather
than assumptions from another language.

Evaluation order is part of the language. The registry specifies per-function
argument preparsing, whitespace stripping, result postparsing, and arity.
For example, `if`, `and`, `or`, `default`, loops, and `with` control their
own evaluation; `if` chooses a branch and `and`/`or` short-circuit. `null`
evaluates its arguments but returns no text. `eval`, `index`, `index!`,
`rand`, and `timesub` postparse their returned text. Do not model all
functions as eager Java methods: doing so changes side effects and can turn
data into executable code at the wrong time.

In the compatibility-oriented mode, `{eval:...}` deliberately remains an
explicit decision by the author to execute its input. That input can be built
from properties, lists, variables, and other expressions, so future checks on
direct property execution will not by themselves prevent
`{eval:{prop:...}}` or `{eval:{list:...}}` from executing readable content.
The author must trust everyone who can supply or change that content with the
consumer's execution authority. Document this prominently in user guidance;
ordinary read permission does not imply that content is safe to execute.

Keep a future strict MPI mode on the roadmap as a way to explore safer,
cleaner, or extended behavior without breaking compatibility-oriented content.
The difficulty of tracking the provenance of text passed to `{eval:...}` is
one concrete reason to investigate that mode. Provenance tracking or other
restrictions are possibilities to evaluate, not a settled design or an
implemented protection; they could break existing code.

The legacy truth test ignores leading whitespace and treats an empty value or
a numeric value whose integer conversion is zero as false; other values are
true. Comparisons use integer comparison when both values satisfy the legacy
`number` predicate, otherwise case-insensitive `string_compare`. Arithmetic
uses C integer conversion, including behavior for non-numeric inputs; division
and modulo by zero return zero in the inspected implementation. Overflow,
locale, encoding, and edge cases must be characterized rather than assumed
to match Java.

### Variables, macros, and lists

An invocation supplies variables including `how`, `cmd`, and `arg`.
`with` introduces temporary, shadowable variables; `set` changes an existing
variable. `func` defines an invocation-local function through the macro
mechanism. The old implementation uses global/static variable, function, and
evaluation state; that is unsuitable as a concurrency model for TinyMIRE.
For detailed context values and cross-language entry paths checked against the
newer legacy tree, see
[legacy invocation context](execution.md#legacy-invocation-context-muf-and-mpi).
The agreed cross-language direction, including MPI's familiar naming and
compatibility concerns, is in
[invocation context direction](extensions.md#invocation-context-direction).

Macros are text templates, not ordinary functions with already evaluated
values. In a macro body, `{:1}` through `{:9}` are replaced with the
corresponding raw argument text before the expansion is parsed. Consequently,
evaluation can occur more than once, not at all, or in a different context.
The inspected lookup order is invocation-local function, macro property on the
trigger owner's object, a restricted trigger/ancestor lookup, then object
`#0`. The ancestor lookup has ownership, wizard, and `~mpi_macros_ok` rules.
See `msg_is_macro`, `msg_unparse_macro`, and `safegetprop_limited` in
`src/msgparse.c`. This describes legacy behavior, not a proposed permission
policy.

**Future direction:** For description execution, an appropriate same-owner
`_msgmacs/` source is eligible by default. An unapproved group-owned source
also receives the ownership-based default for objects owned by that group and
its owning persona, but not for ordinary members solely through membership.
Other cross-owner use requires explicit trust scoped to individual macro paths
or subtrees. Receiver owners may approve use for their own objects, while
site grant managers may approve broader sources such as global macros. Trust
may select sources owned by a named persona or group as well as individual
sources. Cross-owner use outside the ownership-based default also requires
source-side execution permission, which may be granted without general
property-read access. Consumer denies scoped to an object or its
owner can override broader trust or default same-owner eligibility, including
site-mandated trust.
Source-side denies can also override broader execution grants, including
site-mandated grants, or default same-owner eligibility. On either side, any
applicable deny wins over a more-specific allow. Site policy may deny a
macro source or path for all consumers, without banning a same-named local
function. Path scopes use case-insensitive property identity and
component-bounded subtrees. A macro executes with the consuming frame's
authority, not its source owner's. Changing a macro source's owner revokes
its source-specific cross-owner trust approvals and source-side execution grants.
Existing trust scoped to the new source owner can cover the transferred
object, but cross-owner use still needs source-side permission; source-side
denies remain until the new owner changes them. Consumer-object denies also
remain across that object's ownership transfer, including source-side denies
that name it. Owner-scoped consumer denies match current ownership dynamically.
Applicable macro denies also survive a group ownership transfer.
Independent `mpi.macro` and `mpi.property` gate rules and decision evaluators
are available for management, but neither macro lookup nor the existing MPI
functions enforce them yet. Owner-issued execution grants require a
site-opened path; same-owner defaults include `@` paths. See
[execution gates](policy-gates.md#mpi-macro-and-property-execution).
Detailed eligibility and active-expansion tracking still need design. Loss of
effective eligibility of a selected macro invalidates the consuming description.
Recheck selected macros before authorized side effects and successful
completion, including outstanding caller obligations in synchronous nested
methods. Macros selected by a successfully returned nested method remain
obligations until the outer description completes.
Changing the environment lookup path alone does not invalidate an already
selected macro that remains authorized; later expansions use a fresh lookup.
Lookup skips unapproved or empty candidates but reports failures in an
eligible macro rather than silently falling back. Retain the legacy
direction for scalar property-to-text conversion; standalone float zero is
also empty, standalone booleans become nonempty `1` or `0`, and an eligible
dictionary macro is an error. Resolve standalone references to live
user-facing dbrefs under applicable disclosure policy; dangling references
are errors.
Convert array scalar elements to text and join them with carriage returns to
form MPI list text; preserve embedded carriage returns despite ambiguous
boundaries. Booleans become `1` or `0`, and
numeric zero remains `0` as an array element. Reserved JSON reference strings
resolve to live dbrefs under the standalone reference rules. Exact scalar
rules remain open; nested arrays, dictionaries, and null elements are errors.
Skip an array candidate if its converted text is empty.
Retain the legacy owner-before-source precedence and resolve the final global environment by
its configured UUID, independently of its display dbref. Check each object
and macro path only once per lookup, at its earliest position. Nested property
execution follows the current MPI execution source (`this`) for macro lookup,
without changing the consumer's authority
or bypassing macro eligibility checks. Same-owner eligibility compares the
macro source's owner with the consuming object's owner. If the property is
inherited, the execution target remains `this`, while the actual property holder is tracked
separately. Invocation-local `{func}` definitions are shared across nested
execution for the duration of a description invocation and use the current
execution source at their call site; separately invoked methods have their
own function scopes. See
[executable descriptions](objectmethods.md#executable-content-and-macros).

Most MPI lists are strings separated by carriage returns, including the
result of `{nl}`. Several operations accept another separator. Property lists
can also be represented as numbered properties: legacy lookup tries `name#/N`,
`name/N`, and `nameN` separately for each position and may mix ancestors;
counts may come from `name#` or `name/#`, or be inferred from consecutive
nonempty entries. TinyMIRE's `list`, `concat`, `select`, `rand`, and `timesub`
instead pin the nearest eligible source and one line format, with count and
line formats selected independently. See the
[description contract](objectmethods.md#implemented-first-slice-local-describe)
for the rules. The standalone interpreter's `lexec` still uses the old
lookup pending executable-property design. Standalone stores must support
property-path discovery for the new list operations.
`list`, `concat`, `lexec`, `rand`,
`select`, and `timesub` do not all join, select, or evaluate their entries in
the same way. In particular, `select` searches downward for a nonempty
entry and `rand`/`timesub` have registry-level result postparsing.

`prop`, `exec`, and `index` use inherited property lookup, whereas their
`!` variants use strict lookup. Legacy inherited lookup can skip empty values;
integer and object-reference properties are converted to strings. `index`
performs a second property lookup using the first value and postparses the
result. Read, execute, write, and property privacy checks are not equivalent.
This needs an explicit mapping to TinyMIRE's typed properties and future
authorization, not a raw database shortcut.

For future integration, `{index}`'s first lookup is an environmental read
of the pointer; its second lookup executes the named property's value and
must use the direct-property execution gate. `{index!}` uses strict,
non-inherited lookups instead. The two inherited lookups can select different
holders. Both forms evaluate the result in the current MPI context rather
than adopting `{exec}`'s execution target. The execution gate is not wired
to either form yet.

## Registered function inventory

The names in this section cover the complete registry in the inspected
checkout, grouped by their main role. Arity, stripping, and parse flags are
defined in `include/mfunlist.h`; descriptions here are intentionally concise.
Some functions fit more than one group. Presence in the registry does **not**
mean the function exists in TinyMIRE or should be enabled without policy.
`default` and `fox` are registered but absent from the help index. Help topic
aliases should not be assumed to be callable aliases.

### Control, variables, and evaluation

| Functions | Purpose and considerations |
|---|---|
| `if`, `default` | Conditional choice and lazy fallback. |
| `and`, `or`, `not`, `xor` | Truth operations; `and` and `or` short-circuit. |
| `eq`, `ne`, `lt`, `le`, `gt`, `ge` | Comparisons using legacy numeric/string rules. |
| `with`, `set`, `v` | Create temporary variables, update an existing variable, and read one. |
| `func` | Define an invocation-local macro-like function. |
| `eval`, `lit`, `null` | Evaluate again, preserve literal input, or evaluate for side effects and return empty text. |
| `for`, `while` | Numeric and conditional iteration with locally scoped variables where applicable. |
| `debug`, `debugif` | Evaluate with diagnostic tracing; tracing can disclose sensitive content and needs its own policy. |

### Numbers, text, and ordinary lists

| Functions | Purpose and considerations |
|---|---|
| `abs`, `sign`, `inc`, `dec` | Absolute value, sign, increment, decrement. |
| `add`, `subt`, `mult`, `div`, `mod` | Integer arithmetic; preserve or explicitly report legacy conversion and zero-divisor differences. |
| `min`, `max`, `dist`, `dice` | Numeric extrema, distance, and random dice. Randomness should be injectable for tests. |
| `center`, `left`, `right`, `midstr` | Text alignment and slicing. |
| `instr`, `strlen`, `strip`, `subst` | Search, length, whitespace removal, and substitution. |
| `tolower`, `toupper`, `smatch`, `pronouns`, `nl` | Case conversion, pattern matching, pronoun substitution, and carriage return. Locale, privacy, and character model need decisions. |
| `mklist`, `count`, `sublist` | Construct, count, and extract list items. |
| `lmember`, `lrand`, `lremove`, `lcommon`, `lunion`, `lunique` | Membership, random selection, difference, intersection, union, and uniqueness. |
| `lsort`, `commas` | Sort or format a list; optional expressions can run during processing. |
| `foreach`, `filter`, `fold`, `parse` | Evaluate expressions across list items, filtering, combining, or transforming them. Their evaluation order and scoped variables matter. |

### Properties and property lists

| Functions | Purpose and considerations |
|---|---|
| `prop`, `prop!`, `propdir`, `listprops` | Read inherited or strict properties, test a property directory, and enumerate properties. Enumeration and reads can disclose private data. |
| `store`, `delprop` | Write a property or remove property data; their effects and permissions differ and must not be conflated. |
| `exec`, `exec!` | Read and execute an inherited or strict property value. |
| `index`, `index!` | Indirect inherited or strict property lookup followed by parsing the result. |
| `list`, `concat`, `lexec` | Read a numbered property list with different joining/evaluation behavior; `lexec` executes it. |
| `select`, `rand`, `timesub` | Select a numbered property-list entry by index, randomly, or by time; result evaluation differs. |

Existing lists use flat (`prop1`), slash (`prop/1`), and newer hash-slash
(`prop#/1`) element names, sometimes with `prop/#` or `prop#` as a count.
Counted lists may have gaps. See
[legacy property lists](design.md#legacy-property-lists) for examples and
concurrency considerations.

**Current description slice:** `list` and `concat` read native ARRAYs or the
legacy numbered formats, with authorized inheritance. `prop`, `prop!`, `index`
and `index!` are available as well. See the [description contract](objectmethods.md#implemented-first-slice-local-describe)
for exact precedence, conversion, limits, and evaluation behavior. This is
not a general MPI world adapter or a shared property-list reader.

### World objects, identity, and permissions

| Functions | Purpose and considerations |
|---|---|
| `ref`, `isdbref`, `dbeq` | Resolve/test/compare legacy object references. Matching and reference visibility require explicit policy. |
| `name`, `fullname`, `type`, `istype`, `flags` | Object names, types, and flags; their visibility is not necessarily uniform. |
| `owner`, `controls`, `nearby` | Ownership, control, and proximity queries. Do not equate any one of these with general authority. |
| `loc`, `links`, `contents`, `exits`, `contains`, `holds` | Location, links, contents, exits, and containment relationships; results can reveal private location or inventory. |
| `created`, `modified`, `lastused`, `usecount`, `money` | Object metadata and legacy currency; availability and privacy differ in TinyMIRE. |
| `locked`, `testlock` | Distinct lock checks with different return semantics; see the discrepancy table. |
| `force` | Execute commands as another object. Do not implement unless no alternative can satisfy a demonstrated need; investigate any such need as a possible permissions or scripting gap first. |

### Output, presence, time, and external execution

| Functions | Purpose and considerations |
|---|---|
| `tell`, `otell` | Send notifications as side effects and return text; identity, audience, CR splitting, and permissions matter. |
| `online`, `awake`, `idle`, `ontime` | Presence and connection metadata; access must respect persona privacy. |
| `secs`, `time`, `date`, `ftime`, `tzoffset` | Current time, formatted date/time, and server time-zone information. |
| `convsecs`, `convtime`, `timestr`, `ltimestr`, `stimestr` | Parse, convert, or format times and durations; see the function inventory for time-zone rules and intentional differences. |
| `delay`, `kill` | Schedule work and cancel queued processes; require a scheduler, quotas, lifecycle, and authority rules. |
| `muf` | Call a legacy MUF program under legacy checks. TinyMIRE does not run MUF. |
| `muckname`, `version`, `fox`, `isnum` | Server name, version, novelty output, and a numeric predicate. |

## Verified help/code differences and compatibility hazards

| Topic | What the inspected code shows | Implication |
|---|---|---|
| Truth | `truestr` also treats numeric zero representations and leading whitespace as described above; help simplifies false values to empty or `0`. `src/msgparse.c:651`. | Test values such as `00`, `-0`, and whitespace. |
| Lock polarity | Help describes `testlock` as true when locked; `mfn_testlock` returns `1` when `eval_boolexp` succeeds, while `locked` negates `could_doit`. A supplied default applies to the true/default lock case. `src/mfuns2.c:119`. | Verify actual locks and caller expectations with fixtures before choosing migration semantics. |
| List and loop limits | Help describes 256; `MAX_MFUN_LIST_LEN` is 512, and `while` explicitly errors at its limit. Other operations have their own bounds. `include/msgparse.h`, `src/mfuns.c`. | Do not assume one universal bound or silently truncate. |
| Depth and work | Recursion beyond 26 returns input literally; the default instruction limit is 2048 and configurable. Legacy buffers and truncation vary by path. `src/msgparse.c`, `include/defaults.h`, `include/db.h`. | A bounded implementation needs deliberate error and partial-output semantics, not an accidental copy of C buffers. |
| Result evaluation | The registry postparses `rand` and `timesub` as well as `eval` and `index` variants. | A list item can execute MPI even where a casual reading suggests data retrieval. |
| Reference matching | The inspected raw matcher starts with player-relative matching and then trigger-relative remote matching; help gives a different simplified order. `mesg_dbref_raw` in `src/msgparse.c`. | Record ambiguous and remote matches in differential tests rather than assuming either description covers all cases. |
| Reference display | `ref` produces `#number`, but functions using `ref2str` render players as `*name`. `src/mfuns2.c:282`, `src/msgparse.c:634`. | Reference representations vary by operation; map legacy numbers and names explicitly. |
| Time offsets | Help describes offsets in seconds. `time` and `date` multiply their optional integer offset by 3600; `ftime` applies its offset only in the two-argument path in this checkout. `src/mfuns.c:1191`. | TinyMIRE `ftime` deliberately accepts seconds east of UTC in both forms; its `time` and `date` retain their existing hour-shift behavior. Warn users migrating timezone arguments. |
| Scheduling | `delay` preparses its expression before scheduling, and the scheduled result is evaluated again; literal quoting can defer code. `include/mfunlist.h`, `src/mfuns2.c:1240`, `src/timequeue.c`. | Scheduling is not simply “evaluate this expression later”; authority and side effects can occur at both stages. |

The source's number predicate and C conversions have unusual corner cases;
the above is not a complete numeric specification. Similarly, raw object
matching is wrapped by different read, write, proximity, and execution
checks. A successful match does not imply permission to use an object.

## Proposed TinyMIRE architecture

### Compatibility layer and execution

Build a reentrant parser and evaluator with a per-invocation frame: parsed
input, variables and local functions, source location, deterministic
dependencies, error reporting, and shared resource budgets. Represent each
built-in with explicit arity, argument evaluation strategy, whitespace rules,
and result evaluation strategy. Keep compatibility conversions and legacy
quirks at the MPI boundary, separate from the server's typed object model.
Parsing a string as data must not accidentally evaluate it.

The server creates a trusted execution context; scripts cannot choose or
forge its invoker, effective principal, trigger, receiver, script identity,
or request relationship. The context crosses nested MPI/JavaScript calls
without silently increasing authority. See [security](security.md) and
[execution](execution.md). Define how contexts are narrowed or delegated,
how callbacks and queued work retain them, and how authorization is
rechecked against changed world state.

Expose world operations through the same authorized domain APIs used by
commands and other languages: property read/write/execute and enumeration,
object matching and relationships, presence, locks, messaging, and scheduling
are separate actions. Deny operations whose policy or backing service is not
implemented; report unsupported features and permission failures explicitly.
Do not grant extra authority just because a script defines a command.
Ordinary scripts should be able to implement custom `say` formatting using
the same permitted messaging API available to ordinary commands.

### Returned output versus notifications

Treat an invocation's evaluated text and bounded response output as
request-scoped. For a local description, `{print:...}` accumulates
values in execution order without automatic separators, returning an empty
string at its expression position. On success the printed prefix precedes
the final result; `A{print:B}C{print:D}E` produces `BDACE`. Failure discards
the buffered output. Future same-frame macros and `{exec}` should share the
buffer; a separate method call should buffer and return its own output.
Future authorized effects would not be rolled back on later failure. A
foreground calling mode may deliver prints directly and needs its own
contract. `ResponseBuffer` buffers command responses, not MPI output.

Route `tell`/`otell`-style side effects through authorized messaging services,
not directly to sockets. Preserve structured message metadata to connection
outputs where supported. The existing [messaging prototype](messaging.md)
provides single-line room messages and internal direct notifications, not a
general MPI notification API. Legacy notifications split CR-delimited text
into multiple lines, so an adapter must explicitly define splitting, limits,
identity, recipient selection, ordering, and failures. Do not accidentally
reclassify all legacy `tell` calls as response output: some really notify
other people.

Keep legacy `{tell:...}` and `{otell:...}` as notifications rather than
silently converting them to response output. The site can set a default for
bounded description notifications to the requester, with individual
requester allow/deny overrides and site-wide limits. That permission does not
extend to others; completed notifications survive later failure. A
`{print:...}` migration path can move content into response output while
preserving legacy side effects until world content is deliberately updated.
Detailed delivery ordering and foreground partial output still need
specification.

Room speech remains single-line. An ordinary script may supply cooked
sender-facing and other-recipient text; the messaging API, not the script,
must enforce the relevant authorization and identity rules. All connections
of the sending persona receive the sender-facing variant. Spoofing requires a
separate permission and room/owner policy, not an unrestricted formatting
escape. Multi-line DMs, whispers, events, and their privacy rules are future
design work.

### Resource and operational boundaries

Share budgets across nested evaluation, macro expansion, property execution,
and MPI/JavaScript calls: instruction/work count, recursion, memory,
intermediate and final output, list sizes, side-effect counts, and elapsed
time. Bound queues and concurrent/scheduled processes separately. Budget
exhaustion, cancellation, malformed input, denied access, and unsupported
functions should produce explicit, appropriately visible errors; avoid
logging private message or property contents by default.

Specify whether effects happen immediately, which effects survive a later
error, and how database transactions, notifications, and partial response
output interact. Prevent unbounded reentrancy, lock contention, and scheduler
amplification. Limits and failure semantics should be configurable only
where operationally justified and tested as actual boundaries.

### Migration and interoperability

Preserve original MPI text and identify its source object/property during
import. Report unknown functions, legacy dbrefs and special references,
type conversions, unsupported MUF calls, property privacy assumptions,
indirect evaluation, side effects, and potentially ambiguous `tell` calls.
Maintain an explicit old-to-new identity map; do not assume legacy players
map directly to TinyMIRE USER accounts, or expose account/persona links.
Support inherited versus strict reads only with well-defined current-world
semantics and authorization.

Existing MUF programs require rewriting in JavaScript. A future MPI/JavaScript
bridge should use explicit calls, typed conversions, the shared context and
budget, and the same authorized APIs; it is not an automatic implementation
of `{muf}`. Keep the existing description-migration proposal for
`{print:...}` and uncertain `{tell}` conversions in
[design](design.md#descriptions-and-mpi-migration). Never silently rewrite
ambiguous side effects.

## Suggested implementation sequence

1. **Characterize before promising compatibility.** Collect representative
   sanitized MPI snippets and world fixtures; run them against the actual
   source server and record values, side effects, errors, identities, and
   evaluation order. Inventory use of each built-in and macro.
2. **Implement a bounded pure core.** An initial Java parser, per-invocation
   state, common control/numeric/text/list functions, explicit errors, and
   an in-memory legacy test world now exist. The restricted local-description
   mode has its own execution context and resource boundaries.
3. **Add authorized read-only world access.** Introduce typed reference and
   property adapters and strict/inherited lookup under real policies. Mark
   incompatible or unavailable functions explicitly.
4. **Add response output and messaging.** Define the response-stream contract
   and approved notification adapters; test ordering and all sender
   connections. Defer privacy-sensitive or spoof capabilities until policy
   and messaging support exist.
5. **Add controlled effects and integration.** Only after their services and
   security rules exist, consider property mutation, events, scheduling,
   cross-language calls, and individually justified legacy operations.
   Automatic MUF compatibility is not a prerequisite for a useful initial
   MPI slice. Consider `force` in the future only if no alternative meets a
   demonstrated need, after investigating gaps in permissions or scripting.

For each supported subset, combine unit and golden tests with differential
tests against the relevant legacy server. Include escaping and nesting,
eager/lazy/postparse side effects, variable shadowing, numbered lists,
numeric edge cases, matcher ambiguity, lock polarity, inherited properties,
limits at and beyond their thresholds, concurrent isolation, notification
ordering, recipient privacy, denied access, cancellation, and partial
failure. Record intentional divergences and unsupported features in migration
reports rather than labeling the whole language compatible.

### Candidate implementation slices

These are development groupings, not a commitment to implement every function
or to allow every operation in descriptions. Prioritize using representative
description and holiday-event content, and divide groups further when their
underlying services or policies differ. The
[function status inventory](mpi-function-status.md) distinguishes standalone
reference code from functions available in live descriptions.

1. **Property macros and reusable code:** `_msgmacs/`, `exec`, `exec!`, and
   `lexec`. Characterize legacy lookup and evaluation, then define eligible
   code sources and their authority. Some standalone reference code exists.
2. **List, text, and pattern operations:** `commas`, `fold`, `lcommon`,
   `lremove`, `lsort`, `lunion`, `lunique`, and `smatch` are implemented in
   both the standalone interpreter and descriptions. See the function
   inventory for evaluation, limits, and known differences.
3. **Property-list operations:** `rand`, `select`, and `timesub` are available
   in descriptions and the standalone interpreter. `select` returns data;
   `rand` and `timesub` evaluate their selected value. Description ARRAY
   selection and remaining `list` and `concat` differences are described in
   the [description contract](objectmethods.md#implemented-first-slice-local-describe).
4. **Object identity and relationships:** extend `name` and `ref` where
   authorized, and consider `dbeq`, `type`, `owner`, `loc`, `contents`,
   `exits`, and related operations. Standalone code is available for several;
   live matching, visibility, dbrefs, and authorization need integration.
5. **Appearance and pronouns:** `pronouns` and world macros such as `gender`,
   `sex`, and `species`. Check actual macro definitions and the existing
   pronoun service rather than assuming these are all built-ins.
6. **Time and object metadata:** Time and duration conversions are implemented;
   see the [function inventory](mpi-function-status.md) for format and
   compatibility details. Object metadata functions such as `created`,
   `modified`, `lastused`, and `usecount` remain separate future work: decide
   timestamp maintenance and read permissions before exposing them.
7. **Property discovery and changes:** `propdir` and `listprops` are available
   for descriptions and standalone stores that provide enumeration. They
   use direct, permission-filtered discovery rather than inheritance;
   `listprops` uses the MPI wildcard matcher. See the
   [description contract](objectmethods.md#implemented-first-slice-local-describe)
   for limits and authorization. `store` and `delprop` also work in descriptions;
   subtree deletion fails atomically if any affected path is not writable.
   Standalone deletion requires an atomic-deletion store.
8. **Messaging:** `tell` and `otell` have standalone reference code, but need
   authorized delivery, recipient and identity rules, and failure semantics.
   Notifications remain distinct from description `print` output.
9. **Presence, locks, and authority queries:** `awake`, `online`, `idle`,
   `locked`, `testlock`, `controls`, and related functions. These depend on
   different services and disclosure policies and need not be one release.
10. **Scheduling and cross-program actions:** `delay`, `kill`, `muf`, and
    `force`. These depend on larger scheduling, authority, and interoperability
    decisions; MPI support does not imply a MUF runtime.

Miscellaneous functions such as `version`, `muckname`, `debug`, `debugif`,
and `fox` can be prioritized separately when useful. Even a function with
standalone code needs compatibility and live-authorization checks before
being enabled in another execution context.

When a user-facing MPI guide is written, include a prominent migration warning
that TinyMIRE's `ftime` timezone argument is seconds east of UTC and applies
in both forms; the inspected legacy implementation uses different units and
ignores the timezone when a timestamp is supplied. Also note the corrected
multi-unit `ltimestr` output.

### Invocation defaults and read-only context

Invocation context is a separate work area from function availability.
Legacy `how`, `cmd`, and `arg` remain mutable MPI variables, not trusted
provenance. Descriptions now supply initial values and the read-only
`{exenv:field}` snapshot described in
[local describe](objectmethods.md#implemented-first-slice-local-describe).
Characterize legacy values for remaining entry paths and nested execution;
the current description defaults are not a contract for every path.

Extend the **read-only** MPI view of the structured, server-managed execution
context as more paths exist. Distinguish origin, immediate caller,
trigger, receiver, executing code, effective principal, event, and requester
where applicable; do not conflate MPI `this` with an event trigger.
Establish which fields may be disclosed, how missing or withheld information
and dbrefs are represented, and how context propagates through nested calls
and future scheduled work. A visible value must not grant authority, and
changing or shadowing an MPI variable must not change the trusted context.
Review new operation names for collisions with existing macros. The shared
direction and remaining language-specific questions are documented in
[invocation context direction](extensions.md#invocation-context-direction).

## Decisions still needed

- Which legacy quirks must be preserved, and which should be migration
  warnings or explicit errors? How will versions or compatibility modes be
  selected without changing existing content unexpectedly?
- How should a future strict MPI mode provide cleaner or extended behavior,
  including potentially safer indirect evaluation, while leaving the
  compatibility-oriented mode unchanged?
- What should `{print}` return, how do returned text and writes interleave,
  and what happens to partial output and side effects on failure?
- Which description or event contexts may mutate state or notify anyone, and
  what narrowly scoped requester information is available?
- How should CR-delimited legacy data and multiline notifications map to
  typed properties, single-line room messages, and future client protocols?
- Which property inheritance, macro lookup, object-reference, lock, presence,
  and privacy semantics are appropriate for the new model?
- How are scheduled authority, revocation, retries, quotas, and lifecycle
  handled? Which cross-language calls and dangerous operations are allowed?

This document does not specify a finished sandbox, event system, scheduler,
MUF interpreter, import converter, or all future conversation types. Those
remain separate design and implementation work.
