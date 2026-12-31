# TinyMIRE design

**Status:** Review draft. "Direction" records goals or decisions discussed so
far; "proposal" is a possible approach, not a finalized contract.

## Purpose and constraints

TinyMIRE explores replacing [TinyMUCK-Tapestries](https://github.com/WhiteFire-Sondergaard/TinyMUCK-Tapestries/)
while preserving the recognizable world built over 35+ years. The aim is a
better, more flexible system that can import the existing database, not
bit-for-bit reproduction of every legacy behavior. There is no live TinyMIRE
userbase yet, so experiments, redesigns, and dead ends are acceptable.

The server is intended to be maintainable for decades. Favor established,
maintained technologies and a small dependency footprint. The current target
is Java 25 and PostgreSQL 18, using the PostgreSQL JDBC driver without an
application framework. Avoid making a third-party library's API or data
format unnecessarily central to the domain.

A useful mental model is a virtualized environment with users, processes,
I/O, and a datastore, combined with messaging and presence. On the existing
MUCK, substantial messaging and security behavior lives in MUF programs;
TinyMIRE aims to move essential capabilities into coherent core services.
See [security](security.md) and [messaging](messaging.md).

## Current proof of concept

The current application is a Telnet prototype for local testing, backed by
PostgreSQL world objects; the schema is not automatically applied. It supports
password authentication, persona selection, looking, limited room movement,
examining and building objects, property editing, live room speech, and script
editing and publication. An active persona can invoke a single enabled,
published JavaScript or opt-in Lua destination through a room exit. This is
experimental: substantial authorization remains permissive, and there is no
importer, complete security policy, or implementation of the other proposed
messaging services. A restricted MPI slice runs local object descriptions; broader MPI
world integration remains future work. See [usage](usage.md), [database](database.md),
and [execution](execution.md) for precise limits.

## World object model

**Direction:** All world entities share a generic object identity and common
attributes, with type-specific details. The current schema uses a base
`objects` table and one detail table per type:

| Type | Display prefix | Intended role |
|---|---|---|
| ROOM | R | Rooms and environments, including global and starting rooms. |
| PERSONA | P | In-world character controlled by a USER; formerly a TinyMUCK player. |
| EXIT | E | Exit or action attached to an object. |
| THING | T | Physical object, item, or container. |
| SCRIPT | S | Executable program, with JavaScript the intended primary language. |
| GROUP | G | Shared ownership and building group. |
| USER | U | Out-of-character authentication account, separate from personas. |

UUIDs are intended as stable internal identities; reusable `#dbref` numbers
are for display and legacy-facing interaction. Reuse must not cause old
internal references to point at a different object. Locations and explicit
ordering replace the legacy intrusive linked lists for contents and exits.
The [database document](database.md) describes the present implementation and
its limits; Lua exposes selected read-only object information, while broader
domain object APIs remain incomplete.

**Direction:** USERs have no owner; PERSONAs are owned by USERs; GROUPs by
PERSONAs; and ordinary world objects by PERSONAs or GROUPs. Group membership
is persona-based to help protect alternate-character privacy. A user may
have multiple personas. Ownership establishes relationships, not by itself
the complete authorization policy.

The experimental schema includes flags and language tags inherited from
earlier ideas. Their presence does not settle the future security model or
promise a MUF runtime. Legacy pennies, thing values, and MUCKER-level bits
are intended to be retired in favor of a later security design, rather than
recreated merely for compatibility.

**Direction:** Drop the legacy VEHICLE and ZOMBIE features. They are disabled
on the existing system despite code remaining in the legacy tree, and their
legacy behavior is not a compatibility or migration requirement for TinyMIRE.
They introduced substantial security problems and should not be reintroduced
implicitly through matching, containment, commands, or scripting. Ordinary
things and containers remain part of the object model.

### Quotas

**Direction:** Replace the existing MUF-managed quota system with a core
feature. The current MUCK quota is based on object count. Object count remains
one possible measure; storage size, potentially using PostgreSQL size
measurements, is another possibility to investigate rather than an agreed
replacement. It is not yet clear whether quotas should apply to users,
personas, groups, or a combination, or how ownership transfers affect them.

PostgreSQL can measure stored data, but per-value or per-row size does not
automatically equal the full physical cost of an object: shared indexes,
out-of-line values, storage overhead, and obsolete row versions complicate
accounting. A fair, predictable definition of what counts and when it is
measured is needed before choosing size-based enforcement. Other questions
include concurrent creation, object updates, deletion, import, existing
over-quota worlds, exemptions, and clear reporting. No quota system exists in
the current server or schema.

### A no-op destination

**Direction for exploration:** Provide a distinct `NOTHING` UUID or
equivalent explicit destination, separate from SQL `NULL`, so an exit can
have a deliberately no-op link. On the existing MUCK, exits are sometimes
linked to a MUF program that does nothing so their MPI
success/osuccess/fail/ofail/drop/odrop messages can perform actions. Those
messages are also event-related behavior to consider in the new design.

This is different from `HOME`, which resolves to the mover's home. The current
schema supports only `OBJECT` and `HOME` link kinds and does not provide a
`NOTHING` UUID or destination kind. Whether to use a reserved UUID or another
explicit representation, how it differs from unlinked/null, and how outcome
events and authorization interact remain open. See [execution and
events](execution.md).

### Command dispatch

**Possibility:** Explore a shell-like command interface instead of relying
only on the current TinyMUCK `game.c` static exit/command lookup. This is not
a decision to expose an operating-system shell. Customization, compatibility,
and protection against private-message interception remain open. The current
starter implements a small fixed command switch and the exit resolution rules
below.

TinyMUCK normally leaves a bare line rather than displaying a prompt, and
recognizes exit names without requiring a `go` prefix. TinyMIRE searches
priority exits before ordinary exits across the room-parent chain, then chooses
the nearest match in that class. Same-room ambiguity is an error unless the
room explicitly enables random selection. An exact built-in name or alias can
be intercepted only when the command permits it and the exit is granted
`exit.override_builtin`. An exact exit-name or alias match beats a prefix-only
match to an eligible built-in without that grant; protected built-ins reserve
their names, aliases, and prefixes. The `go <exit>` form remains available.
TinyMIRE displays no prompt. A customizable JavaScript shell could optionally
provide one, but its design remains open.

### Built-in commands and shared APIs

**Direction:** Over time, built-in commands should primarily parse input,
call permission-checked domain services and object methods, and present
results. Where reasonable, use the same operations and authorization
boundaries that scripts can call rather than privileged built-in shortcuts.
Refactor existing commands incrementally as those interfaces become available.
This is an architectural goal, not a claim that the current APIs or commands
already satisfy it.

The goal is that a future script can implement or override a command using
the invoking persona's ordinary permissions, without special grants merely
to perform operations that persona could perform through the built-in.
Actual operations still require their normal permissions; invocation,
publication, and command override eligibility are separate decisions. The
server must retain the real caller and execution context rather than trusting
a script-supplied identity. Calls to object methods can have their own
receiver authority and call policy; they do not automatically execute as the
command's persona. See [object methods](objectmethods.md) and
[security](security.md).

Not every operation necessarily belongs in a script API. Examine and
document exceptions and their rationale rather than adding an interface
solely for symmetry or silently relying on an internal shortcut. For example,
a wizard-only shutdown might be a core-only operation, but a scheduled
shutdown with advance warnings could also be a useful scriptable workflow.
That example does not settle whether or how shutdown should be exposed.
Any administrative API would need explicit authorization, lifecycle and
failure semantics; avoiding an API is not a reason to bypass checks in a
built-in. Commands used before persona selection also need an appropriate
non-persona security context.

The proposed [look command](look-command.md#tinymire-direction-and-slice-boundaries)
is an initial application of this direction: matching, permission decisions,
descriptions, contents, and events should be available through suitable
shared boundaries, with the command responsible for presentation. Lua does
not yet provide all the necessary APIs or execution modes; no general
scripted command replacement is promised by this direction.

## Import and compatibility

**Direction:** Build an importer that reads the existing MUCK database and
generates SQL to load an unseeded TinyMIRE schema. Preserve legacy dbrefs for
recognizable references while mapping internal object relationships to UUIDs.
New-world bootstrap is separate from import: a seed must not reserve dbrefs
already used by the source world. The current seed assigns #0 to the global
environment and #1 to Start/Limbo; the source world's actual objects and
configuration must be mapped rather than overwritten. The desired user-facing
dbref for the global environment is always #0; internal code should identify
it by the configured UUID. If an import source uses #0 differently, reconcile
this goal with preservation of legacy dbrefs through an explicit, reported
mapping decision rather than silently overwriting an object.

No importer exists yet. The importer will need to establish USER accounts for
legacy personas, map source relationships and world settings, and decide how
to retain or report legacy data not directly represented by the new schema.
The process for claiming migrated personas and handling legacy password
hashes is not designed. A safe import should be repeatable against a copy,
produce a report, and leave the original database untouched.

Existing MUF programs will require rewriting, currently intended primarily in
JavaScript. The [extension-language design](extensions.md) also considers
other languages; an opt-in Lua runtime is available for experiments. MPI
remains relevant for existing descriptions and related content; JavaScript and MPI
are intended to share server-managed execution contexts and may call each
other. Experimental JavaScript and Lua runtimes are available through
single-script exits; restricted description MPI has authorized property reads,
but no general live-world adapter. The schema's MUF language tag is only a
representation, not an undertaking to execute legacy MUF.

### Legacy property lists

A property list is an ordered, one-based list of strings represented by
separate properties on an object. Existing world data uses several generations
of names for a list rooted at `prop` (the colon separates a property name from
its value in these examples):

```text
prop1:line1       prop2:line2
prop/1:line1      prop/2:line2
prop#/1:line1     prop#/2:line2
```

Lists can also have an explicit length, traditionally `prop/#:2` or more
recently `prop#:2`. A counted list can be sparse: an absent numbered property
within the count is a missing line, not necessarily the end of the list.
Without a count, a sequential reader generally stops at the first missing
line. Names alone do not always identify a unique list: formats may coexist,
counts may disagree, and flat names can overlap ordinary properties. Import
and migration need to preserve or report ambiguous data rather than assume
every numbered property belongs to a list.

These are multiple independently updated properties, so readers can observe
partially updated lists and concurrent writers can overwrite or interleave
changes. This was a problem in the legacy system and motivated native `ARRAY`
properties. An ARRAY stores the list in one property, but a separate
read-modify-write still risks lost updates; atomic operations or coordination
are needed for concurrent changes. Conversion and cleanup across multiple
properties are not atomic.

The experimental [Lua property-list library](user/lua.md#property-lists)
reads several formats and writes ARRAYs by default, with important limitations.
Description MPI reads these formats and native ARRAYs; see
[MPI research](mpi.md#properties-and-property-lists). Neither the importer
nor general live-world MPI property-list execution is implemented.

## Descriptions and MPI migration

**Direction:** System-defined methods such as description should invoke
user MPI in the way familiar `look` behavior expects, subject to explicit
method-call and execution policy. The description uses ordinary receiver
authority without WIZARD-derived privilege; see
[object methods](objectmethods.md#direction-for-executable-descriptions) and
[security](security.md).

Some descriptions use `{tell:...,me}` to send output in pieces and work around
the legacy approximately 4 KB return limit. TinyMIRE should support larger
responses. A possible transition is a globally defined `{print:...}` on the
existing MUCK that wraps the current tell behavior. For TinyMIRE description
calls, the intended `{print}` buffers a prefix to the returned MPI text,
separate from notifications; future foreground calls may deliver output
directly. See [MPI output](mpi.md#returned-output-versus-notifications).

**Proposal:** An importer may convert clearly recognizable cases on a
best-effort basis, preserve original MPI, and report uncertain cases for
review. Shared code and conditional calls can make it impossible to infer
whether a tell contributes to a description. Exact conversion rules, response
limits beyond the initial description slice, compatibility behavior, and the range
of authorized side effects remain open. `{print}` is implemented for local
descriptions; the proposed conversion is not.

## Design sequence and open questions

The initial authenticated-user/persona, room-look, and limited exit-movement
slice is implemented in the local prototype. It does not implement the broader
acceptance behavior: locks, zone rules, exit outcome messages/events, and
complete security semantics remain future work. Continue developing security
and object APIs through small vertical slices.

Questions for review include:

- Which legacy world data and behaviors are essential to preserve, and which
  can be transformed or intentionally retired?
- How should account creation and claiming work for imported personas?
- What should zones, environment inheritance, locks, and object methods mean
  in the new model?
- How should references embedded in structured JSON properties be represented
  and handled during recycling? Dedicated reference properties retain their
  target UUID even when the target is recycled.
- Which MPI constructs can be supported or converted safely, and how should
  descriptions behave when migration is ambiguous?
- What migration, backup, rollback, and verification processes are needed
  before using an imported world?

Security-specific questions are in [security](security.md); conversation
and presence questions are in [messaging](messaging.md).
