# JavaScript scripting: capabilities and API planning

**Status:** The experimental GraalJS Community runtime can be tested by an
unquelled WIZARD through a single-script room exit. No MUF runtime, general
script API, event system, scheduler, or production authorization policy
exists. The existing permissive prototype policy is not a sandbox. Apart from
the current API below, names and examples in this document illustrate
possibilities, not an implemented or agreed interface.

JavaScript is the intended language for rewriting existing MUF programs, not
for interpreting MUF source. The goal is to preserve useful *workflows* and
provide a better programming environment, not to recreate a stack language,
Mucker levels, every primitive, or accidental legacy privileges. Some
functionality now implemented by privileged MUF should become core services,
exposed through consistent, authorized APIs that ordinary scripts can use
when the actor is permitted.

See [design](design.md), [security](security.md),
[execution and events](execution.md), [messaging](messaging.md), and
[MPI research](mpi.md) for related direction and unresolved decisions.

## Current experimental API

On a disposable test world, connect as an unquelled WIZARD and enter:

```text
@program #create demo
@program #edit demo
print("Hello from JavaScript!");
.end
@program #publish demo
@open run=demo
go run
```

`.end` saves the draft and exits the editor. Publishing snapshots it;
later edits do not run until published again. If a name is ambiguous, use
the `#dbref` returned when the script or exit was created. To change an
exit's destination, `@unlink` it first. Only one enabled script with a
published JS revision can be invoked this way. Ordinary personas and quelled
WIZARDs are denied; multiple destinations and exit chains do not execute.
The invoking persona stays in the room. Invocation records that persona and
the exit internally, but neither identity is exposed to JavaScript yet.

The only world API currently provided is:

```js
const prop = world.readProperty("01234567-89ab-cdef-0123-456789abcdef", "/example");
if (prop !== null) print(prop.type + ": " + prop.value);
```

The first argument is a canonical object UUID string, **not** a `#dbref`;
`examine` displays UUIDs. The second is a property path. Lookup is
case-insensitive, repeated slashes are collapsed, and a leading slash is
optional. A missing property returns `null`. Otherwise `type` and `value`
are read-only strings. Types are `STRING`, `INTEGER`, `FLOAT`, `BOOLEAN`,
`REFERENCE`, `ARRAY`, and `DICTIONARY`. Numbers and booleans are textual,
references are UUID strings, and arrays and dictionaries are PostgreSQL JSON
text. In particular, do not convert large integers to JavaScript `Number`
when exactness matters.

The script runs as its **owner**, not as the invoking administrator or exit
owner. Each read checks the owner's current activity and property permission;
private and hidden property access may therefore be denied even to a script
invoked by a WIZARD. Denial and invalid arguments throw catchable exceptions;
database failures are logged and exposed as `Unable to read property.`
without database details. There are no property writes, object lookup,
messaging, interactive input, module imports, or nested script calls yet.

`print(...)` and `console.log(...)` write to captured standard output;
`console.error(...)` writes to captured standard error. Output goes only to
the invoking connection after successful completion, with standard error
lines prefixed `[script stderr] `. Line endings are normalized and control
characters removed. An empty successful execution reports `Script completed.`
On an uncaught exception or resource limit, captured output is discarded,
the player receives a generic failure, and details are logged on the server.
When the server is at script capacity, invocation is rejected; it is not
queued. A wall-clock deadline produces a distinct timeout message.

Each invocation uses a fresh `UNTRUSTED` isolate. Provisional limits include
128 MB isolate memory, 16 MB guest heap, one second CPU, 100,000 statements,
one guest thread, AST depth 100 and 16 KB per output stream. The configurable
defaults allow 128 concurrent script executions and 16 seconds of wall time.
The deadline starts after exit resolution and invocation authorization, and
includes isolate creation and host calls. On timeout, the client receives an
error and cancellation is requested; the slot remains occupied until the
execution actually stops. Cancellation cannot guarantee immediate interruption
of a blocked Java host call. Property reads use a three-second PostgreSQL lock
timeout, five-second statement timeout, and ten-second network read timeout.
These are capped at the configured wall limit minus 200 ms, minus 100 ms, and
the wall limit itself, respectively. A connection attempt has its
own existing five-second timeout; the caller's wall deadline still applies.

The concurrency limit is global to the server's world, not per persona. A
high limit can still consume substantial native and JVM memory: 128 isolates
each have a 128 MB isolate-memory ceiling, which is not a total-process
memory limit. Tune `script.maxConcurrent` to the host before enabling wider
access. There is no reviewed OS isolation. This is a test feature, **not** a
production security boundary; see
[execution](execution.md).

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

## MUF-to-JavaScript capability map

The legacy names in the tables are source evidence, not proposed JavaScript
method names. Together they account for the registered names in the checkout;
compiler constructs and library functionality are noted separately. A
listing does not mean every legacy behavior has been independently verified.

### Language and data handling

| Legacy names or features | JavaScript direction and needed support |
|---|---|
| `JMP`, `EXECUTE`, `EXIT`, `IF`/`ELSE`/`THEN`, loops, `PUBLIC`, compiler directives | Use JavaScript control flow, functions, exceptions and modules. A documented, versioned module and library mechanism must replace public MUF calls and `$include`; module loading must not imply arbitrary host filesystem or network access. |
| `POP`, `DUP`, `SWAP`, `OVER`, `PICK`, `PUT`, `ROT`, `ROTATE`, `DEPTH`, `@`, `!`, `VARIABLE`, `LOCALVAR`, `CHECKARGS` | Ordinary variables, arguments, arrays, objects and explicit validation replace stack manipulation. No MUF stack or address model is needed. |
| `INT?`, `STRING?`, `DBREF?`, `ADDRESS?`, `LOCK?`, `INT`, `DBREF`, `DBCMP` | Use explicit value types and validation, with distinct object references and lock values. Do not equate an object reference with a numeric dbref or an arbitrary string. |
| `+`, `-`, `*`, `/`, `%`, `<`, `>`, `=`, `<=`, `>=`, `AND`, `OR`, `NOT`, `BITOR`, `BITXOR`, `BITAND`, `BITSHIFT`, `RANDOM` | Use JavaScript operators and a documented random source; legacy integer division, overflow, truth and comparison differ. Provide testable random behavior and a separate secure random facility only if justified. |
| `NUMBER?`, `STRINGCMP`, `STRCMP`, `STRNCMP`, `STRCUT`, `STRLEN`, `STRCAT`, `ATOI`, `INTOSTR`, `EXPLODE`, `SUBST`, `INSTR`, `RINSTR`, `TOUPPER`, `TOLOWER`, `STRIPLEAD`, `STRIPTAIL`, `STRINGPFX`, `SMATCH` | Most uses map to JavaScript string, array and pattern facilities. Decide text encoding, Unicode, case and indexing semantics; identify legacy wildcard or case-matching behavior that needs a migration helper. |
| `TIME`, `DATE`, `GMTOFFSET`, `SYSTIME`, `TIMESPLIT`, `TIMEFMT`, `TIMESTAMPS` | Standard JavaScript date/formatting facilities plus authorized world timestamps where needed. Define clocks, time zones, precision and testability; standard features available depend on the selected runtime. |
| `STRENCRYPT`, `STRDECRYPT` | No JavaScript encryption API is planned for these legacy words. Their main use is page `#mail`; decrypt existing mail during import if needed, rather than carrying the primitives into scripts. |

JavaScript `Number` cannot exactly represent every PostgreSQL `bigint`.
Define integer range and conversion, likely including `BigInt` or an explicit
integer representation, before exposing typed properties. JSON serialization
does not directly represent `BigInt`; arrays, dictionaries, nested references,
missing values, `null`, empty strings, zero and `false` need distinct,
documented contracts. The current schema stores typed values and UUID-based
reference properties, but JSON-embedded references are not tracked; see
[database](database.md).

### World objects and building

| Legacy names | Needed server functionality |
|---|---|
| `MATCH`, `RMATCH`, `PART_PMATCH`, `DBREF`, `OK?` | Resolve human-facing names, registered names and dbrefs under explicit scope, visibility and ambiguity rules. Return a structured match/not-found/ambiguous result instead of conflating special negative dbrefs with real objects. |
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
counts or membership through errors, iteration or metadata.

### Properties, locks, and MPI

| Legacy names | Needed server functionality |
|---|---|
| `GETPROP`, `GETPROPSTR`, `GETPROPVAL`, `SETPROP`, `ADDPROP`, `REMOVE_PROP` | Typed property reads, writes and explicitly scoped removal. Distinguish absence from legitimate empty or zero values; define value removal versus subtree removal and atomic updates. Apply per-object and per-property authorization. |
| `ENVPROP`, `ENVPROPSTR`, `NEXTPROP`, `PROPDIR?` | Explicit inherited lookup returning both value and source, and permission-filtered child enumeration. Define ordering, paths, empty values, bounds and whether inheritance is appropriate per operation. |
| `GETLOCKSTR`, `SETLOCKSTR`, `PARSELOCK`, `UNPARSELOCK`, `PRETTYLOCK`, `LOCKED?`, `TESTLOCK` | A separately specified lock service: parse, validate, render, store and evaluate game locks with a trusted subject and context. Parse failures must not silently become permissive locks; a lock is not a substitute for core authorization. |
| `PARSEPROP` | Controlled MPI execution from JavaScript, with explicit source, response output, context, shared budgets and errors. The reverse bridge may also be useful, but neither side should gain authority by changing languages. |

Use the same world APIs for built-in commands, MPI and JavaScript. For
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
| `READ` | Request input for an interactive command/editor through a server-managed, connection-scoped interaction. Specify routing when multiple connections share a persona, cancellation, timeout, disconnect, concurrent sessions, input limits and private input. Background/event jobs must not capture arbitrary user input. |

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
| `SLEEP`, `QUEUE`, `FORK`, `KILL`, `PID`, `ISPID?` | Cancellable waits, explicit child jobs, queued/scheduled jobs and process inspection where authorized. Do not clone an executing JavaScript stack as MUF `FORK` does; pass explicit serializable job inputs and context. |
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

### Entry points, libraries, and ergonomics

Provide a documented entry-point contract for commands, methods and event
handlers: structured arguments, a server-created context, an explicit result
or response stream, and typed errors. Allow reusable libraries with named
exports and documented versions. ES module `import`/`export` is a promising
fit, using a TinyMIRE-controlled resolver rather than unrestricted filesystem
or package access. Script objects now have database storage and prototype
in-game commands for editable drafts and published revisions (see
[built-in commands](builtin-commands.md#program)). Decide how scripts are discovered and pinned,
and how publication and calls are authorized. Use scoped logging,
diagnostics and source locations without exposing private input or other
users' data.

**Initial direction:** Do not share mutable module-instance state between
independent script executions. A fresh module graph per execution is one
straightforward way to do this; imports of the same module within that graph
would still share its instance. Module initialization would run again for
each execution, so persistent shared data must use authorized world services,
not module globals. Running executions can finish with the module versions
they loaded; new executions should resolve the appropriate current or
explicitly pinned versions. Exact update and pinning rules remain open.

Isolation avoids coordinating live module state when a library changes, but
does not eliminate the need to identify the right source version. Any future
cache of parsed or compiled code must be version-aware and must not share
mutable module state accidentally. Consider such optimizations only if
needed, preserving the observable isolation contract.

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
generic JavaScript engine, Java interop restriction, module loader or
`eval` prohibition alone is a secure sandbox. Evaluate engine/runtime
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
silently inherit broader authority than authorized. Script-owner authority is
the default; eligible revisions and exits may separately select caller-context
or exit-owner authority. Imports must not provide a shortcut around the
trusted-writer requirement. See [script and exit authority](security.md#script-and-exit-authority).
The intended
receiver-authority description method and narrowly scoped requester
relationship are explained in [security](security.md).

Ordinary commands and user scripts should use the same domain APIs and
permissions. An API may permit a normal persona's custom speech or building
action without granting that script general notification, impersonation,
property or administrator authority.

### Preliminary engine comparison

An exploratory comparison used upstream [QuickJS 2026-06-04](https://bellard.org/quickjs/)
embedded through its C API and GraalJS 25.0.5 embedded through the Polyglot
API on Ubuntu x86-64 with OpenJDK 25.0.5.1. Neither was integrated into
TinyMIRE. The GraalJS Maven dependency tree for this experiment used
`org.graalvm.polyglot:polyglot` and `org.graalvm.polyglot:js`, both at
25.0.5. Its resolved artifact POMs declared UPL, MIT, or Unicode/ICU
licenses, with no `js-isolate` or `truffle-enterprise` artifact. POM
metadata is not a substitute for a complete distribution license review.
The [25.0.5 `js-community` POM](https://repo.maven.apache.org/maven2/org/graalvm/polyglot/js-community/25.0.5/js-community-25.0.5.pom)
marks that coordinate deprecated in favor of `js`; the
[25.0.5 `js` dependency tree](https://repo.maven.apache.org/maven2/org/graalvm/js/js/25.0.5/js-25.0.5.pom)
differs from documentation that describes `js` as proprietary.
Always inspect the actual pinned version and transitive artifacts.
QuickJS is MIT-licensed. The
[JDK 25 documentation](https://www.graalvm.org/jdk25/security-guide/sandboxing/)
states that GraalVM Community does not provide sandboxing, but the
[current documentation](https://www.graalvm.org/latest/security-guide/sandboxing/#compatibility-and-limitations)
states that Community supports it starting with GraalVM 25.1 using
`js-isolate-community`. The comparison below tested 25.0.5 without that
artifact, not the newer Community sandbox. The 25.1.3 Community isolate
POMs declare MIT and UPL; the complete dependency and distribution licenses
still need review.

Disposable processes ran in a basic Linux bubblewrap namespace with no
network namespace sharing, a cleared environment, read-only runtime and
synthetic fixture mounts, CPU and virtual-address-space limits, and a
12-second external timeout. In ten fresh-process evaluations of `6 * 7`,
including namespace and process startup, QuickJS had a median of 14.3 ms
(13.3-16.8 ms) and GraalJS 866.3 ms (836.9-918.5 ms). These are small,
machine-specific samples, not representative throughput benchmarks.
GraalJS on a stock JDK ran without the Graal compiler. A single warm-context
run of 1,000 trivial evaluations took 3.8 ms for QuickJS and 27.2 ms for
GraalJS, excluding initial evaluation; GraalJS reused a cached source while
QuickJS reparsed it, so these numbers are not a controlled throughput
comparison.

Both experiments imported an allowed synthetic module and rejected a
different one; QuickJS used a custom module loader and GraalJS a restricted
filesystem selector. QuickJS's bare C context did not expose `Java`,
`process`, `require`, or `fetch`; GraalJS exposed a `Java` object but
denied a `Java.type` lookup with host lookup disabled, and did not expose
the other three. This is a narrow probe, not proof of isolation. In
particular, QuickJS's standard command-line library includes powerful
`std` and `os` modules and is not an appropriate untrusted-script host.

Both interrupted a synchronous infinite loop: QuickJS through its interrupt
handler and GraalJS through cross-thread `Context.close(true)` after the
loop began. GraalJS also stopped that loop with a 10,000-statement limit.
A 200 MiB `ArrayBuffer` failed under QuickJS's 16 MiB runtime memory limit
and in a GraalJS worker with a 96 MiB JVM heap. The latter is a
**worker-wide JVM heap limit**, not a per-context memory guarantee; neither
limit covers all process memory or every host operation. A toy cumulative
1 KiB host-output limit rejected excess output in each prototype. These
isolated cases do not establish coverage for regexes, microtasks, blocking
host calls, native memory, races, or recovery. Production output and IPC
need independently enforced bounds.

QuickJS favors small, fast-starting worker processes and provides explicit
runtime memory and interrupt APIs, at the cost of a native build, platform
packaging and a Java-to-worker protocol. GraalJS has a direct Java API and
may benefit from a long-lived worker and compilation, but needs a robust
external boundary and has significant cold-start overhead in this test.
Either approach needs a controlled module registry, authorized host calls,
process supervision, quotas and a reviewed OS isolation design. Suspended
executions would retain worker state and consume resources; neither test
established safe preemption, durable suspension, or restart recovery.
These results initially favored QuickJS for an isolated-worker prototype.
The subsequent Community sandbox experiment below changes that assessment.

### Community sandbox experiment

The separate experiment used `org.graalvm.polyglot:polyglot` and
`org.graalvm.polyglot:js-isolate-linux-amd64-community` 25.6.5.1 on
Ubuntu x86-64 and OpenJDK 25.0.5.1; see the
[25.6 release notes](https://www.graalvm.org/release-notes/25.6/) and
[versioned sandbox guide](https://www.graalvm.org/jdk25.6/security-guide/sandboxing/).
All nine resolved POMs declared UPL or
MIT/UPL, and the dependency tree did not contain the non-Community
`org.graalvm.polyglot:js-isolate` or `truffle-enterprise`. This is a
metadata check, not a complete license or native-binary distribution
review. The platform-specific isolate JAR was
about 59 MiB compressed and its extracted runtime cache about 140 MiB.
Other platforms need their corresponding isolate artifacts.

Using `SandboxPolicy.UNTRUSTED`, both the default in-process native isolate
and the experimental `engine.IsolateMode=external` ran on the installed
OpenJDK. The latter created a separate launcher process. The host supplied
an in-memory module filesystem; the policy rejected an earlier filesystem
that delegated to the real host filesystem. A permitted module loaded and
a different module was denied. An explicitly exported synthetic Java
property method returned an allowed value; a denied access raised a host
exception, which JavaScript could catch or allow to propagate. The example
did **not** call TinyMIRE's actual authorization code. Unexported methods,
host class lookup, `process`, `require`, and `fetch` were unavailable in
the tested context.

The sandbox guide describes ECMAScript 2022 as the default supported
version, while the 25.1 release notes say ECMAScript 2026 is enabled by
default. In this 25.6 sandbox, `Array.fromAsync` and `Set.prototype.union`
were present, but `Temporal` was absent. These presence checks do not
establish conformance; the supported language version needs clarification
and targeted compatibility testing.

In both modes, the configured 10,000-statement limit stopped an infinite
loop, a 200 ms CPU limit stopped a loop and a self-replenishing Promise
microtask, a 16 MiB guest heap limit stopped an allocation loop, and a
1 KiB output limit stopped excess output. Explicit cancellation after
entering a loop also worked. A script could not catch the terminal
CPU-limit cancellation as an ordinary JavaScript exception. A tested
regular expression completed rather than triggering the limit; this did
not establish regex cancellation coverage. These are isolated probes, not
proof that all workloads or host calls are bounded. The documented guest
heap accounting limit is soft; the isolate heap limit is a separate,
engine-wide ceiling. Neither replaces limits on total process memory, host
operations, wall time, or concurrent executions.

The tests used bubblewrap, a cleared environment, CPU and wall-clock
limits, a 96 MiB host JVM heap, a 128 MiB isolate heap ceiling, and a
64 GiB virtual-address-space limit. Isolate creation failed with a 16 GiB
virtual-address limit in this environment; reservation is not the same as
physical memory consumption, and the requirement may vary by platform.
These controls were experimental, not a validated production sandbox.

With the native resource cache already populated, ten fresh host processes
running `6 * 7` had median startup-to-result times of 521 ms in-process
(492-544 ms) and 578 ms external (553-603 ms). With a fresh empty cache for
each process, the corresponding medians were 1,222 ms and 1,192 ms,
respectively, including repeated extraction. These include namespace and
JVM startup and are small, machine-specific samples. The previous QuickJS
cold-start measurement was 14.3 ms under a different setup and is not a
controlled head-to-head throughput benchmark.

In single exploratory warm-host runs with a populated cache, creating and
closing five fresh engines after one warm-up took 26 ms in-process or
80 ms external. Thirty fresh contexts sharing one engine, each importing
a module and observing its own counter starting at one, took 48 ms
in-process or 180 ms external after one warm-up. These tiny workloads do
not include actual database calls or concurrent load. A separate
1,000-call loop to a trivial exported Java method took 26 ms in-process
or 86 ms external after an initial run. The documentation says engines
must not be shared between different trust domains; the shared-engine
probe is therefore relevant only within one such domain.

For a small matched computation, both engines compiled the same JavaScript
function once, called it 30 times for warm-up, then timed ten calls. Each
call ran a 200,000-iteration integer/modulo loop and returned 840003.
Across three separate processes, QuickJS took 51-54 ms for the timed calls,
the in-process GraalJS sandbox 266-275 ms, and the external sandbox
278-290 ms. QuickJS used its 16 MiB runtime limit and an interrupt handler;
GraalJS used the sandbox limits above. Their limit mechanisms and Java/C
call overhead differ, and this one loop does not represent real scripts,
database work, or sustained throughput. It does show that the GraalJS
sandbox should not be assumed faster without workload-specific testing.

#### External isolate boundary probe

In a separate Linux x86-64 experiment with 25.6.5.1, the external isolate
ran as a native child process. With the default launcher it inherited the
host's environment, standard streams, user identity, and user, network,
mount, and PID namespaces. Java callbacks ran in the host JVM. Closing the
context normally terminated the child.

The internal, experimental `engine.IsolateLauncher` option accepted a
custom launcher. A bubblewrap launcher failed because bubblewrap forked:
Graal's bridge checks that the isolate's immediate parent is the host JVM.
An `exec`-based launcher preserved that relationship and successfully used
separate user, network, and mount namespaces, a cleared environment, a
restricted filesystem view, and Graal's existing Unix-socket bridge.
Synthetic allowed and denied Java callbacks worked. In a disposable
PostgreSQL cluster, two existing integration tests also passed with a
temporary external-mode copy of the runtime: the real property-read
authorization and the script-exit owner/invoker checks, including tested
script and resource failures. The application's runtime was not changed
to external mode.

This is not a production sandbox. The prototype retained the host PID
namespace, inherited standard streams, and a host `/proc` view; its IPC
directory was shared with the host. A synthetic file outside the mounted
view was not readable directly or through the tested host `/proc` root
link, and a helper in the isolated network namespace could not connect
to the disposable host-loopback database. Those checks do not prove that
the filesystem, IPC, process information, or network are secure. The
launcher did not install seccomp or `no_new_privs`, and per-invocation IPC
isolation, inherited descriptors, process privileges, and OS-level resource
limits require further design and adversarial testing. Writable cgroups
were not available to the test user.

Killing the isolate while an exported Java callback was blocked did not
unblock that callback; evaluation failed only after the callback was
released. When the disposable host JVM was forcibly killed in a separate
test, its isolate child exited. These observations do not guarantee
cleanup or cancellation in every failure mode. Host calls still need their
own deadlines, and production supervision and aggregate limits remain
unresolved.

The Community sandbox is now a strong candidate: the Java API, scoped
host access, built-in limits and optional external isolate could avoid
implementing a separate QuickJS IPC protocol. External mode is explicitly
experimental, and neither mode is a substitute for reviewed operating
system isolation. Further tests should cover module revision pinning,
resource accounting across nested calls, concurrency, blocked host calls,
suspended executions, crash recovery, platform packaging and realistic
server workloads. Confirm the full license and security-support story for
the exact release.

### Execution, resources, and failures

Design real enforcement for CPU/work, wall-clock time, memory, call depth,
output, input, property size, collection size, host-call rate, and concurrent
or scheduled jobs. Account for tight synchronous loops, recursive calls,
regular expressions, Promise/microtask starvation and expensive host calls.
Cancellation must interrupt or contain non-cooperative code, not merely set
a JavaScript flag. Isolation and termination need evidence from the chosen
runtime; process isolation may be needed if in-process controls cannot meet
the threat model.

Define whether nested MPI/JavaScript executions share budgets and how child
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

Interactive programs need a response channel and an explicit input lease
bound to the relevant connection, with cleanup on completion, cancellation,
timeout or disconnect. Concurrent commands and multi-connection personas
must not accidentally route input to another session. Whether and how input
intercepts ordinary commands remains a design decision.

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

- Which runtime and isolation mechanism can enforce limits and safely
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

No runtime, language bridge, scheduler, policy, recycling model, or
one-to-one compatibility layer is specified as complete by this document.
