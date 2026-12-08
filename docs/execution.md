# Execution, events, and scheduling

**Status:** The starter has an execution-context foundation and experimental
JavaScript and opt-in Lua exit execution for active personas, but no world event system,
scheduler, or shell. The execution context and
authority boundaries are described in [security](security.md).

## Legacy execution and the open concurrency question

The existing MUCK supports cooperative multithreading for MUF: the server can
pause programs to give other users time slices, and MUF has critical-code
primitives for sections that should not be interrupted. MPI has a more
limited mechanism, `{delay:}`. These are legacy behaviors to understand;
they are not a commitment to reproduce the same scheduler or primitives.

### Legacy invocation context: MUF and MPI

The following observations are from the locally available
`/home/wfire/Tap/Code/muck_master/` source tree, at Git revision
`2c08baef12b496bf14809cce4d2d71369a0d5e40`, and the separately supplied
`/home/wfire/Tap/Ingame_Documentation/man.txt` and `mpihelp.txt`. Source paths
in this subsection are relative to that legacy tree. The manuals, source,
configuration, and deployed world may differ; these examples are not an
exhaustive account of every entry point or a TinyMIRE compatibility promise.
They supplement, rather than replace, the historical-checkout research in
[extensions](extensions.md#evidence-and-limits) and
[MPI](mpi.md#evidence-and-scope).

**MUF's initial frame.** `interp` initializes `ME` to the supplied player,
`LOC` to the supplied location, `TRIGGER` to the supplied source object, and
`COMMAND` to `match_cmdname`; it pushes `match_args` as the initial stack
string. It also creates a process ID and records the original source
separately as `fr->trig` (`src/interp.c:120-217`). These are values provided
by the particular caller, not an independently typed reason for execution.
`ME`, `LOC`, `TRIGGER`, and `COMMAND` are writable MUF variables;
`TRIG` returns the separately recorded original trigger, `PROG` the current
program, and `CALLER` the previous program in the call stack or the initial
source for a top-level invocation (`src/p_stack.c:215-239`).

For ordinary cross-program `CALL`, the interpreter keeps the running frame
and stack, tracks the called program, and copies its per-program variable
set (`src/interp.c:618-695`). The manual says `ME`, `LOC`, `TRIGGER`, and
other variables are inherited (`man.txt`, `CALL`). By contrast, `INTERP`
starts a new interpreter invocation with a caller-supplied program, trigger
and stack string, and the player's then-current location
(`src/p_stack.c:569-594`). Those two operations should not be treated as
equivalent when investigating caller or variable behavior.

| Legacy entry path | Context supplied or observable in the inspected source |
| --- | --- |
| Exit linked to a program | The exit invokes the program with the player, player's current location, and exit as source, in foreground mode (`src/move.c:460`). The manual describes `COMMAND` as the matched command or alias and the initial stack string as its arguments (`man.txt`, `COMMAND`). |
| Property event | For the MUF branch of `propqueue`, the initial stack string is `toparg` and `COMMAND` is `"Queued event."` (`src/timequeue.c:893-901`). For example, movement supplies `"Depart"` for `_depart`, with the old location and the movement exit as trigger (`src/move.c:207-216`). The object bearing the property and the trigger are separate inputs and need not be the same. In this source the shown `propqueue` branch calls `interp` directly in background mode, despite the manual describing these property programs as queued; do not infer timing from the marker alone. |
| Listener | `listenqueue` schedules a MUF program with `toparg` as its stack string and `"(_Listen)"` as `COMMAND`; it may instead schedule MPI (`src/timequeue.c:932-1016`). The queue restores its saved command and argument before starting MUF (`src/timequeue.c:484-493`). |
| Explicit `QUEUE` | The primitive schedules the specified program and string with trigger `NOTHING` and command `"Queued Event."`; it uses `LOC` if that variable contains an object, otherwise the player's location (`src/p_misc.c:140-170`). |
| Autostart | At database load, qualifying autostart programs are compiled; successful compilation also queues a qualifying program with its owner as player, `NOTHING` as location and trigger, `"Startup"` as stack string, and `"Queued Event."` as command (`src/db.c:1383-1389`, `src/compile.c:463-468`). Thus this compilation path is not by itself proof that the server just started. |
| MPI `{muf:...}` | The supplied MPI argument becomes the MUF stack string; `COMMAND` is the current MPI `how` value followed by `"(MPI)"`. The MPI permission object becomes the MUF source and the player's current location is supplied (`src/mfuns2.c:1286-1310`). This is a string convention, not a separate MUF caller type. |
| Message-property program | `exec_or_notify` may evaluate MPI in the property text first, then use its result as the MUF stack string and `whatcalled` as `COMMAND`, with the property object as source (`src/look.c:152-205`). |

Capitalization and punctuation above are literal for the cited paths; they
are not a complete list of marker strings. A program can also run with a
user-supplied string that resembles a marker. Consequently, checking
`COMMAND`, the initial stack string, trigger type, or missing location alone
is not a reliable general-purpose origin test.

**MPI's context.** The parser is supplied a player, message object (`what`),
permission object (`perms`), explanatory `how` text, and message-type flags
(`src/msgparse.c:16-29`). The common `do_parse_mesg` wrapper supplies `what`
as `perms` (`src/msgparse.c:1287-1296`); keep the two concepts distinct
when analyzing the underlying evaluator. The reference matcher maps `this`
to `what`, `me` to the player, and `here` to the player's location at
matching time (`src/msgparse.c:548-560`).

`do_parse_mesg_2` initializes the string variables `how`, `cmd`, and `arg`
from its `abuf`, `match_cmdname`, and `match_args`, respectively, and
restores the command and argument globals after parsing
(`src/msgparse.c:1235-1280`). MPI variables can be shadowed with `with` or
changed with `set`; they are not immutable provenance. The help describes
`how` examples such as `"(@desc)"` and command/argument use in exit messages
(`mpihelp.txt`, `&HOW`, `&CMD`, `&ARG`). Values depend on the caller:
`PARSEPROP`, for example, accepts the `how` string from MUF
(`src/p_props.c:687-752`; `man.txt`, `PARSEPROP`).

The timequeue assigns `"(MPIlisten)"`, `"(MPIdelay)"`, or `"(MPIqueue)"`
as `how` when it evaluates the corresponding queued MPI work, while restoring
the saved command and argument (`src/timequeue.c:440-460`). The delay
function saves its current `cmd` and `arg` and listener/public flags
(`src/mfuns2.c:1240-1255`); see
[MPI scheduling findings](mpi.md#verified-helpcode-differences-and-compatibility-hazards)
for the separate question of when its expression is evaluated.

JavaScript and MPI need a shared server-managed execution context and may
call each other. Processes, callbacks, delayed work, and events must retain
the appropriate invoker, effective principal, trigger, and request context
according to explicit rules. User code must not forge or silently escalate
those identities. A useful starting distinction is a process with identity,
cancellation and resource budgets, and an invocation frame with the current
code and revision, initiator, caller, trigger, receiver, arguments and response
channel. The server retains authority-bearing context separately from any
read-only view exposed to code. API calls authorize the actual operation and
target; actor information does not itself grant authority.

The prototype supports script-owner authority by default and opt-in
exit-owner authority for eligible revisions, as described in
[security](security.md#script-and-exit-authority). Caller-context authority
is not implemented; its planned approvals and wizard restrictions are in
[security](security.md#planned-invoker-authority-and-wizard-execution).
Nested invocation remains to be designed.
An execution retains its selected principal even if the script or triggering
object changes owners; each API call still evaluates current permissions and
object ownership, which can either grant or remove access during the run.

The internal foundation can construct a process identity and initial frame
from an active persona, optional existing trigger, and an enabled script's
published revision. It snapshots the revision's source and language and
selects the script or exit owner as principal, including group owners. Its internal
property read checks the principal and current jCasbin policy using stable
UUIDs and reports denial with a typed exception.

An experimental GraalJS Community runtime evaluates the pinned JavaScript
revision in a fresh `UNTRUSTED` isolate with no filesystem or network access.
Its `world.readProperty(uuid, path)` host method uses that same authorized
property read; it returns `null` for an absent property or an object with
read-only `type` and textual `value` fields. Denials are catchable exceptions.
Output and error streams are captured and bounded. The provisional limits
are 128 MiB per isolate, 16 MiB guest heap, one second of CPU time, 100,000
statements, one thread, AST depth 100 and 16 KiB per output stream. They
are test limits, not operational defaults. A server-wide admission limit
defaults to 128 executions; additional executions are rejected, not queued.
The default 16-second wall deadline starts after invocation authorization,
including isolate creation and host calls. Timeout requests cancellation and
returns an error to the caller, but the slot remains occupied until execution
and cleanup actually finish. PostgreSQL script property operations have statement,
lock, and network timeouts.

An opt-in Lua 5.5.1 adapter uses the same coordinator and property
authorization with a fresh native state. It exposes a read-only invocation
snapshot including identities, the exit and available command information;
see [Lua](user/lua.md#invocation-context). Its libraries and work budget differ
from GraalJS; see the [scripting guide](user/lua.md#output-and-execution-limits)
for restrictions and [Lua development](lua.md) for implementation limitations.
Lua property writes and deletions commit per call; later script failure or
cancellation does not roll back previously committed operations.

An active persona can invoke a single enabled, published JavaScript or Lua
destination of a room exit. The server verifies the exit and dedicated
invocation policy and snapshots the revision, script owner and selected
principal under transaction locks, then releases the locks before running
guest code. Constructing a context alone is **not** permission to invoke it.
See the [JavaScript](javascript.md#current-experimental-api) and
[Lua](user/lua.md#output-and-execution-limits) APIs for output and failure behavior.
Cancellation cannot guarantee immediate interruption of
a blocked host call. Lua supports the restricted in-world library loading
described in [Lua](user/lua.md#libraries); JavaScript modules and separately
authorized nested script invocations are not implemented. The experiment
does not provide reviewed OS isolation, scheduling, or caller-context authority.

The prototype script editor and Lua `read()` route input separately from
ordinary commands, before command parsing strips leading whitespace or
interprets punctuation. Both preserve accepted whitespace and reject
truncated or unsupported lines. Lua input is scoped to the invoking
connection, `@q` aborts the invocation, and the wall deadline pauses while
waiting. See [Lua interactive input](user/lua.md#interactive-input).

When scheduling is implemented, a new scheduled execution should select the
script's published revision when it starts. An already-running or suspended
execution, including one in a delay, should continue with the revision it
loaded. Revision storage exists, but this execution behavior is not yet
implemented for scheduling. The initial context holds its loaded source even if
the database revision is later deleted. Lua libraries are resolved separately
on first import, not snapshotted as a graph. Other dependency snapshot policies,
process termination on object deletion, and restart recovery still need
explicit decisions.

The final execution model is undecided. Questions include native threads versus
cooperative scheduling, whether user code can run concurrently, isolation
between programs, yielding and cancellation, and how JavaScript/MPI calls
interact. If work runs concurrently, the design must address race conditions,
lock ordering, blocked I/O, deadlock prevention and recovery, and consistent
database state. Even without parallel user execution, database and external
operations may block or conflict; a particular threading model alone does not
guarantee freedom from deadlocks.

Resource limits and fairness are also open: CPU/time budgets, recursion,
memory, output, process counts, critical sections, stalled or malicious
code, and what happens to pending work when an account, persona, or script
is deactivated or removed. The desired behavior for interrupted work and
transactions must be explicit.

For future script APIs, favor granular, bounded database operations over
unrestricted complex queries and searches, and review their indexes, locking,
timeouts and possible contention. Scripts that fail or are stopped may leave
their own previously committed changes incomplete; the database must remain
consistent, but repairing application-level state is the script developer's
responsibility. Storage failure and bottlenecks are operational concerns;
the server should attempt to raise an alarm.

Future operational work should consider logging long executions and a
configurable threshold that disables a script for subsequent invocations
pending review. This would not stop an already running execution. System
error logs might be written to a file rather than depending on the database;
logging destinations, thresholds and failure handling are not decided.
Unexpected SQL exceptions reported by server operations, including JavaScript
and Lua host calls, are logged with diagnostic details and stack traces to
stderr. Connected WIZARD personas, including quelled wizards, receive a concise
database stability alert without exception messages, query details or property
values. Alerts are limited to one per minute per server, with the number of
rate-limited failures included in the next alert. Diagnostics are never
rate-limited. Delivery uses existing bounded output queues without querying the
database; an alert that cannot be queued is logged and dropped without closing
the connection. If no eligible connection can accept an alert, the next failure
can try again immediately. Alerts are not persisted or replayed on login.

Wizard eligibility is the last successfully checked status for each connected
persona, refreshed at login and after in-game WIZARD flag changes. Failed
checks retain the previous status; initially unknown status is ineligible.
Direct database edits, and changes whose refresh fails, may leave it stale
until a later refresh. Future work includes proper log files, log access,
retention and handling of sensitive details. During development, Lua errors
and stack traces are also shown to the invoking user; the eventual logging and
error-reporting design must consider what information they may disclose.
Lowering worker priority may reduce contention but is not a guaranteed stop
mechanism. Evaluate process isolation separately if hard termination of
runaway native code is required. The intended deployment places the database
on the server host; this does not remove lock or storage waits.

## Events and handlers

The existing system uses properties such as `_arrive`, `_depart`, `_listen`,
`_connect`, and `_disconnect`, as well as subproperties such as
`_arrive/do_something`, to invoke MPI or MUF on server events. Exit outcomes
can also execute MPI through success/osuccess/fail/ofail/drop/odrop messages.
These are compatibility and migration inputs, not an already-specified
TinyMIRE event API.

A future event system needs to define event types and payloads, handler
discovery and ordering, inheritance and subproperty behavior, origin and
execution authority, cancellation, errors, reentrancy, and delivery
semantics. It must coordinate with process scheduling and with world-state
transactions: it is not yet decided whether handlers run synchronously,
asynchronously, before or after a state change, or how retries work.

Privacy is part of the design. Room `_listen` behavior is for public room
speech; receiving an event must not expose whispers or private messages.
Command-interception authority and access to message content are separate
decisions. See [messaging](messaging.md) and [security](security.md).

## Scheduled and long-running work

Today some periodic work, such as sweeping idle personas home from rooms, is
handled by auto-started long-running MUF programs. When one crashes, its
service can remain offline until someone notices. A core scheduler is needed
for events and other processes; a cron-like facility is one possible way to
express recurring jobs.

The scheduling model, persistence and recovery of jobs, clock/time-zone
behavior, startup, overlap, retries, failure visibility, supervision,
authorization, and administrative control are all open. A scheduled job must
not acquire unrestricted authority simply because it is automatic. No
particular retry, delivery, or restart guarantee has been chosen.

## Command dispatch

After a persona connects, dispatch searches matching priority exits across the
current room's parent chain through the global room, then ordinary exits across
the same chain. Within either class the longest eligible name wins, followed
by the nearest room. Script-linked exits accept suffixes; other exits require
HAVEN or the `exit.accept_arguments` public object policy. One separating
space is removed and remaining whitespace is retained. Same-room ties are
ambiguous unless the room has `room.randomize_exit_ambiguity`, in which case
one matching exit is selected randomly.

Built-ins normally use their exact-name, alias, and prefix rules. An exact
built-in name or explicit alias can be intercepted only by an exit with
`exit.override_builtin`, when the built-in is eligible. Prefixes of protected
built-ins bypass exit matching. If a token only prefix-matches an eligible
built-in but exactly matches an exit name or alias, the exit is tried first
without requiring `exit.override_builtin`; the built-in prefix is the fallback
when no exit matches. Thus `s` can match an exit alias such as `south;s`
without authorizing interception of the exact `say` command. The command table
marks eligible built-ins; commands default to protected. See
[built-in commands](builtin-commands.md) for the current lists and capability
grant syntax. The explicit `go <exit>` built-in remains available. Built-in
protection is based on the first input word even for multiword exit names.
Future dispatch, event handling, and scheduling still need to preserve command
privacy and the same authorization boundaries across both user commands and
scripts.
