# Lock expressions: legacy behavior and implementation planning

**Status:** Research and proposed design. Lock expressions are intended to be
reimplemented for player-controlled game and roleplay decisions, but TinyMIRE
does not yet parse, store, or enforce them. The current permissive prototype
authorization policy is not security. Locks do not replace the system-wide
authorization model.

**Interim direction, not implemented:** For basic-lock testing, a shared
check should treat a BOOLEAN `false` in `/_/lok` as locked and other values
or an absent property as unlocked; read errors remain errors. Apply it to
basic-lock operations as they are identified, not to specialized locks
such as `@chown`. The proposed slice and its scope are described in the
[look-command plan](look-command.md#slice-4-basic-lock-stub-and-room-outcomes).
This temporary rule does not implement lock expressions.

A typical use is deciding whether a persona may use an exit. Locks also let
players express other object-specific conditions, including conditions that
depend on properties or programs. Preserve the useful workflows and familiar
syntax where practical, while explicitly identifying legacy quirks and any
intentional changes.

## Sources and scope

The supplied `@lock` help describes object keys, `property:value`, `&`, `|`,
`!`, and parentheses. The behavior below was checked against the local
TinyMUCK-Tapestries source at commit
`39c2f73d6921b38e87028f0a38fcfd732717eb46`, particularly
`src/boolexp.c`, `src/property.c`, `src/predicates.c`, `src/set.c`,
`src/interp.c`, `src/msgparse.c`, `src/smatch.c`, and `include/db.h`.
Paths in the legacy references are relative to `/home/wfire/Code/muck_source/`;
that checkout is not part of this repository. This is a source study, not a
test of every expression in the deployed world. Configuration, source
version and existing world data must be checked before promising exact
compatibility.
For future investigations, the preferred newer local source tree is
`/home/wfire/Tap/Code/muck_master/`. Recheck findings against it without
silently attributing the historical commit's behavior to that checkout.

## Legacy expression language

### Structure and parsing

The source parser represents an expression as object-reference or property
leaves joined by AND, OR, and NOT nodes. Precedence is `!` before `&` before
`|`; parentheses group expressions. Evaluation is left-to-right and
short-circuits AND and OR. Consequently a later program or MPI property
check may never run.

```text
@lock Door=(*Alice|*Bob)&!#42
@lock Door=badge:member
```

These are illustrative legacy commands, not implemented TinyMIRE commands.
The first requires one of the two player keys and negates object `#42`;
the second checks a property. A reference can also identify a program,
which changes the meaning of that leaf as described below.

At lock-setting time the interactive parser resolves names using the
setter's local matching context, including neighbors, possessions, `me`,
`here`, absolute dbrefs, registered names, and player lookup. `*name` requests
player lookup. Not-found and ambiguous keys are rejected. The parsed tree
contains resolved dbrefs: renaming an object does not cause the lock to
re-resolve the original name. Legacy storage and reload have separate dbref
parsing paths. See `parse_boolexp_F` in `src/boolexp.c` and matching in
`src/match.c`.

The parser consumes property leaves up to the boolean delimiters. It splits
at the first `:`, trims the property name and leading value whitespace, and
keeps the value only up to the first whitespace. Boolean delimiters and
parentheses are not a general quoted-string syntax; test actual input before
assuming a pattern containing them can be represented. In this checkout
`parse_boolexp` does not itself verify that all input was consumed after the
parsed expression. The new parser should require complete, valid input and
report a precise error rather than copying ambiguous acceptance behavior.

### Object keys

For an ordinary non-program object reference, `eval_boolexp_rec` succeeds
when the key is:

1. the subject being checked;
2. the subject's owner;
3. an object directly in the subject's contents; or
4. the subject's current location.

Thus a player key is not simply a string comparison, and an object key is not
necessarily a recursive inventory search. Resolving a key and evaluating it
are separate operations. In TinyMIRE, USER and PERSONA are separate and group
ownership differs, so the legacy owner comparison needs an explicit mapping
rather than inadvertently treating an account or group as a persona.

### Property keys and MPI

Property-backed lock evaluation is one of several distinct
[legacy property execution paths](execution.md#legacy-property-execution-soft-compatibility-requirements);
its behavior is a soft compatibility goal, not permission to bypass the
TinyMIRE lock and execution policies.

For `property:pattern`, the inspected implementation first checks the
property directly on the locked object. If that does not match, it searches
the subject and recursively its contents. When `lock_envcheck` is enabled,
the search also examines parent environments as `has_property` recurses;
the compiled default in this checkout is off. This is not merely “does the
persona have this property.” See `eval_boolexp_rec` in `src/boolexp.c` and
`has_property` in `src/property.c`.

When a candidate property is a string, the server evaluates **the property's
value** as MPI in a private lock context and matches the result against the
pattern from the lock expression. The pattern is the first argument to
`equalstr` and supports legacy case-insensitive wildcard matching, including
`*`, `?`, and character classes; it is not just literal equality. The
pattern language and the lock parser's delimiters together limit which
patterns can be entered directly. MPI runs with the subject as player and
the object whose property is being checked as `what` and permissions context,
which may be the locked object, the subject, an item, or an environment
object. The `how` variable is `(Lock)` and command/argument variables come
from the current legacy command context. If MPI parsing is disabled by
configuration, the source value is used without parsing.

For example, on the legacy server, a builder could set a property and use it
as a lock key:

```text
@set Door=gate:{if:{eq:{name:me},Alice},allow,deny}
@lock Door=gate:allow
```

The property on Door produces `allow` for Alice. If it does not match, the
legacy search still considers the subject and contents, so this alone is not
necessarily exclusive to Alice. The lock expression is **not** itself a
general inline MPI expression; execution occurs when a candidate property's
value is read. Property evaluation can have side effects and may happen more
than once, including during matching or nested checks. In this checkout an
MPI parse error produces an empty result, which a `*` pattern can match;
errors must not be assumed to deny the legacy lock.

The property leaf passes numeric comparison value zero to `has_property`.
For a non-string, non-lock property, the inspected code compares its stored
data value to zero rather than comparing it to the textual pattern. This
quirk, older on-disk property-lock representations, wildcard edge cases and
error behavior require representative fixtures before migration. Do not
silently assume `count:5` means a typed integer comparison.

### Program keys

When an object leaf resolves to a legacy PROGRAM and the subject is a player
or thing, the evaluator calls that MUF program instead of testing possession.
The subject is passed as player, its current location as location, and the
locked object as trigger. The invocation uses `PREEMPT` and `STD_HARDUID`;
actual effective authority also depends on program flags, level and caller
rules. The interpreter checks program/owner level and whether the trigger
owner may link to the program. It receives the current command arguments on
its initial stack.

The lock succeeds when the interpreter returns a truthy top-of-stack value;
zero, empty string, `NOTHING`, and the default lock value are among MUF's
false values. An empty stack, failure, or a suspended invocation returns no
successful result. A suspended frame may remain queued and continue later;
side effects can already have occurred or occur after the lock check.
See `src/boolexp.c:166` and `src/interp.c:119,280,720,780`.

This is a distinct mechanism from MPI property evaluation. MPI inside a
property may itself call `{muf:...}`; the inspected MPI implementation
imposes link/control and additional listener/lock-context checks on that call
(`src/mfuns2.c:1285`). TinyMIRE intends to rewrite MUF in JavaScript, not
run MUF automatically. A replacement needs an explicit script-predicate
contract and migration of referenced programs; neither is implemented.

### Default locks and their uses

Legacy primary locks live in the `_/lok` lock property. `@lock` replaces the
lock on a controlled object; `@unlock` clears it. An absent, wrong-type or
legacy default lock is represented by `TRUE_BOOLEXP` and evaluates true in
the ordinary lock evaluator. The same sentinel also represents parse failure,
but `@lock` and `setlockstr` reject failed parses rather than applying them
as an unlocked lock. Other callers must not be assumed to do the same.

The default depends on the operation, not just the expression. `test_lock`
evaluates the default as true, whereas `test_lock_false_default` treats that
same sentinel as false. Examples in this source include:

| Legacy property | Role in inspected code | Default/use |
|---|---|---|
| `_/lok` | Primary object lock, including exit/use and pickup checks. | Ordinary missing lock passes expression evaluation; exit `could_doit` also checks link and movement conditions. |
| `_/clk` | Container access for getting from or putting into a non-room container. | Missing/default lock fails the container check in these paths. |
| `_/chlk` | Ownership-transfer condition in selected paths. | Uses the ordinary true-default check, alongside other requirements. |
| `@/flk` | Force-related condition. | Uses a false-default check in selected paths; it is not the whole force policy. |
| `@/olk`, `@/rlk` | Owner/control and read-control checks. | False by default and can participate in legacy authority decisions; do not treat them as equivalent to new-system policy. |

These names are legacy data and migration inputs, not an already chosen
TinyMIRE lock schema. In the inspected `do_rlock`, clearing a read lock writes
the default to `@/olk` rather than `@/rlk` (`src/set.c:570`). Treat that as a
source discrepancy to investigate, not behavior to reproduce.

`could_doit` is more than raw expression evaluation: for exits it also
checks unlinked exits and selected movement restrictions. Legacy MPI
`{locked:...}` negates `could_doit`, while `{testlock:...}` tests a named
lock and returns `1` on successful evaluation; the latter's optional default
applies to the default lock. The in-game MPI help describes `testlock` with
the opposite polarity. See [MPI research](mpi.md) and `src/mfuns2.c:119`.
Keep expression result, operation eligibility and diagnostic status
distinct in any new API.

## What this implies for TinyMIRE

### Roles and security boundary

Locks are an expressive player-owned game mechanism. System authorization
still decides who may see, create, edit, execute or bypass a lock, access the
data it consults, and perform the underlying action. A true game lock must
not grant an otherwise unauthorized action; an authorized action may still
be denied by the applicable game lock. Exactly which lock slots, policy
overrides and actor/owner/group relationships apply remains to be designed.
Do not silently migrate legacy owner/read locks into global permissions.

Use a server-created context carrying at least subject, lock-bearing object
and slot, invoker, effective principal, trigger, purpose, and narrowly scoped
request relationship. The context must not be forged by code or widened
merely because an MPI property or JavaScript predicate was called. Reading a
property for a lock is a distinct policy question from allowing the subject
to read that property or learn its value. Match errors, timing, messages and
diagnostics must not reveal private data.

Expose a controlled way for scripts and other game systems to evaluate a
named or supplied lock against an authorized subject, not only an internal
exit check. Return the expression outcome separately from a complete
action-eligibility decision and enforce permission to perform the test.

### Parser, representation, and storage

Propose a bounded parser that produces a typed, versioned abstract syntax
tree for boolean operators, resolved object keys, property predicates and
explicit executable predicates. Preserve left-to-right short-circuiting;
reject invalid or trailing input with useful errors. Resolve user-facing
names at edit time using authorized matching. Store stable UUID references,
not reusable display dbrefs, and define dangling/recycled-reference behavior.
Keep a readable display or source form separately where useful, without
re-resolving old names when it is evaluated.

The current [schema](database.md) has no lock property type or lock AST.
Choose between a dedicated typed lock representation and another versioned,
validated storage design; do not treat arbitrary JSON as a validated lock
or make the representation an implicit authorization mechanism. Define slots,
default behavior, editing/clearing, display, reference tracking, import and
atomic updates. Decide which legacy property-key traversal and wildcard
semantics are required, and how strings, integers, booleans, references,
missing values and explicitly empty values are compared.

### Script and MPI predicates

Support both use cases in the design:

- A property predicate may evaluate an MPI-backed value in an explicit lock
  context before matching it, with a compatibility adapter for legacy
  `property:pattern` data.
- A script predicate may call an authorized JavaScript entry point with a
  typed context and require an explicit boolean result. Its syntax, export
  identity, authority and inputs need decisions; do not assume that a bare
  dbref to a rewritten SCRIPT is automatically executable.

Propagate common execution limits and cancellation through locks, MPI and
JavaScript, including recursion and nested lock tests. Decide whether
predicates may read world state, emit response text or notifications, write
properties, schedule work, or perform other side effects. A read-only
predicate profile is a useful candidate for a safer first slice, but may
break existing content; inventory and report affected legacy locks instead
of claiming compatibility. A later permitted effect must pass the same
authorized APIs as other code. Evaluation during matching, previews or
retries must not accidentally duplicate effects.

### Errors, consistency, and resource limits

Represent at least **pass**, **fail**, and **evaluation error** separately.
An error must not be converted into ordinary false inside a NOT expression,
where negation would turn it into a pass. Propagate errors through boolean
evaluation, deny the protected action at the outer boundary, and report a
safe failure to the subject plus actionable diagnostics to an authorized
owner/operator. A genuinely absent lock can have its explicitly defined
slot default; a malformed, unavailable, timed-out, unauthorized or dangling
lock must not quietly become an absent lock.

Bound expression length, parse depth, AST nodes, wildcard work, traversal of
contents/environments, script work, recursion, output and elapsed time.
Avoid uncontrolled fan-out and cycles; cancellation and non-cooperative
scripts must be containable. Define snapshot and transaction semantics for
checks followed by movement or mutation, including concurrent lock edits,
property changes, ownership changes and revocation. Do not hold database
locks across arbitrary script execution or user input. Do not assume a
boolean result remains valid after the state it depended on changes.

## Migration and staged implementation

1. **Inventory on a safe copy.** Locate lock properties and legacy lock
   fields, including owner/read/force/container uses, program keys and
   MPI-bearing properties. Record source object, slot, original expression,
   resolved targets, configuration such as `lock_envcheck`, and expected
   outcomes. Identify side effects and dynamic dependencies.
2. **Characterize the real server.** Build fixtures for matching, precedence,
   wildcard and whitespace behavior, direct versus nested contents, parent
   environments, typed properties, program truth values, MPI contexts and
   side effects. Exercise absent, malformed and inaccessible locks and
   compare `locked` with `testlock`.
3. **Implement a bounded static subset.** Add a typed representation,
   parser, stable object references, explicit slot defaults and a reentrant
   evaluator. Integrate with real authorization and one end-to-end use such
   as an exit, including failure messaging and state consistency. The
   current starter's exit movement does not enforce locks.
4. **Add controlled dynamic predicates.** Once MPI, JavaScript and their
   security boundaries exist, add authorized, budgeted property and script
   evaluation with explicit errors. Support compatibility only where
   validated; preserve original expressions and report unsupported or
   ambiguous cases rather than silently unlocking them.
5. **Expand by workflow.** Evaluate container and other lock slots separately
   against their policy and default requirements. Keep permissions-oriented
   legacy uses under security review and migrate deliberately.

Validation should include truth tables and precedence, short-circuit order,
no execution of skipped branches, `!error`, missing versus malformed locks,
ambiguous names, recycled references, typed-value and wildcard cases, parent
and nested-container limits, script truth/boolean conversion, MPI evaluation
context, permission denial, concurrent changes, cancellation and repeated
checks. Compare legacy outcomes and side effects using sanitized fixtures.
Test the actual exit flow as well as a raw expression evaluator: a passing
lock alone does not establish movement authorization.

## Open decisions

- Which legacy object-key and property-search semantics should be preserved,
  including ownership, recursive contents, environmental inheritance and
  wildcard matching?
- What should be the syntax and data representation for typed property and
  JavaScript predicates, and how are executable references authorized?
- Which lock slots exist, what are their explicit missing-lock defaults, and
  who may edit, inspect, bypass or execute each one?
- Which side effects and output are appropriate during a predicate, and how
  are legacy side-effecting expressions migrated?
- What transaction/revalidation guarantees are needed between evaluation
  and the action, especially with dynamic scripts and changing world state?

This plan does not implement locks, settle the system permission model, or
decide recycling, scripting, scheduling, and event semantics.
