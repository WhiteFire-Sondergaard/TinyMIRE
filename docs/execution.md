# Execution, events, and scheduling

**Status:** The starter has an execution-context foundation and experimental
administrator-only JavaScript and opt-in Lua exit execution, but no world event system,
scheduler, or shell. The execution context and
authority boundaries are described in [security](security.md).

## Legacy execution and the open concurrency question

The existing MUCK supports cooperative multithreading for MUF: the server can
pause programs to give other users time slices, and MUF has critical-code
primitives for sections that should not be interrupted. MPI has a more
limited mechanism, `{delay:}`. These are legacy behaviors to understand;
they are not a commitment to reproduce the same scheduler or primitives.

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

The current prototype uses script-owner authority. A future design may allow
eligible revisions and exits to select caller-context or exit-owner authority
as described in [security](security.md#script-and-exit-authority); neither
mode is implemented. Nested invocation and delegation remain to be designed.
An execution retains its selected principal even if the script or triggering
object changes owners; each API call still evaluates current permissions and
object ownership, which can either grant or remove access during the run.

The internal foundation can construct a process identity and initial frame
from an active persona, optional existing trigger, and an enabled script's
published revision. It snapshots the revision's source and language and
selects the script owner as principal, including group owners. Its internal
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
and cleanup actually finish. PostgreSQL property reads also have statement,
lock, and network timeouts.

An opt-in Lua 5.5.1 adapter uses the same coordinator and property
authorization with a fresh native state. Its libraries and work budget differ
from GraalJS; see [Lua](lua.md) for restrictions and limitations.

An unquelled WIZARD can invoke a single enabled, published JavaScript or Lua
destination of a room exit. The server verifies the exit and dedicated
invocation policy and snapshots the revision and owner under transaction
locks, then releases the locks before running guest code. Other users are
denied. Constructing a context alone is **not** permission to invoke it.
See the [JavaScript](javascript.md#current-experimental-api) and
[Lua](lua.md#current-experimental-api) APIs for output and failure behavior.
Cancellation cannot guarantee immediate interruption of
a blocked host call. The experiment does not provide reviewed OS isolation,
modules, nested calls, scheduling, or caller/exit-owner authority.

The prototype script editor routes input separately from ordinary commands,
before command parsing strips leading whitespace or interprets punctuation.
It preserves accepted leading and trailing spaces and rejects truncated or
unsupported editor lines. Future interactive program input needs an explicit
equivalent routing and validation contract; it is not implemented yet.

When scheduling is implemented, a new scheduled execution should select the
script's published revision when it starts. An already-running or suspended
execution, including one in a delay, should continue with the revision it
loaded. Revision storage exists, but this execution behavior is not yet
implemented for scheduling. The initial context holds its loaded source even if
the database revision is later deleted. Dependency snapshots, process
termination on object deletion, and restart recovery still need explicit
policies before running scripts.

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
the same chain. Within either class the nearest room wins. Same-room ties are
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
grant syntax. The explicit `go <exit>` built-in remains available. Future
dispatch, event handling, and scheduling still need to preserve command
privacy and the same authorization boundaries across both user commands and
scripts.
