# Server-recognized properties and migration

This is a user reference for properties with a specific meaning to TinyMIRE,
and a working inventory of legacy properties that may need migration. A
property is listed here because a server feature recognizes its name, not
merely because a script can read or write it.

**Status matters:** The current-behavior tables describe the implementation.
Candidate names and migration approaches are proposals, not aliases or
features available today. The legacy inventory is a starting point, not an
exhaustive list of properties used by the legacy server, its programs, or
the world. TinyMIRE has no legacy importer.

## Reading the tables

Paths are shown with TinyMIRE's leading `/`; legacy documentation often omits
it. TinyMIRE compares property paths case-insensitively and stores typed
values. A property can have both a value and descendants. Empty strings,
false, and zero are different from a missing value. See
[property storage](database.md#base-objects-and-relationships) and
[property access](security.md#property-access).

Recognizing a property does not generally make it directly readable.
Descriptions and pronouns use specific service-mediated exceptions; neither
grants arbitrary property access. See the linked feature documentation for
permissions, errors, and limits.

The current inventory was checked against TinyMIRE's message setters,
description, detail, registration, and pronoun implementations. Legacy
evidence includes the supplied `cmd-look` study in
[look command](look-command.md), the separately documented
[property-execution study](execution.md#legacy-property-execution-soft-compatibility-requirements),
and `/home/wfire/Tap/Code/muck_master/` at commit `7b2210853a2b`:
`include/db.h`, `src/look.c`, `src/match.c`, `src/speech.c`, and
`src/move.c`. These are source observations, not a deployed-world inventory
or runtime comparison; configuration and other programs may differ.

## Current TinyMIRE properties

### Descriptions and details

| Current path | Type and use | Editing and display | Migration or naming status |
| --- | --- | --- | --- |
| `/_/de` | STRING. Ordinary description, evaluated by the restricted MPI description method. | `@describe`; controlled-object `examine` shows the raw value when the viewer may read it. | Same legacy message path. Keep as the current name. The old TinyMIRE prototype path `/_/desc` is not read or automatically converted. |
| `/_remote_desc` | STRING. For an authorized look at an object inside another local container, a nonempty value is evaluated instead of `/_/de`. Missing or empty source falls back to `/_/de`. | Set as a property; there is no `@rdescribe` command or dedicated `examine` field yet. | Legacy `cmd-look` uses this name. Candidate: `/_/rde`; see [remote-description proposal](#candidate-remote-description-standardization). |
| `/_thing/<name>` | STRING detail. Exact name match only. | Set as a property; a successful detail look displays its evaluated value. | Legacy detail namespace currently retained; no rename proposed. |
| `/_details/<aliases>` | STRING detail. Semicolon-separated names permit exact and partial matches. | Set as a property. | Legacy namespace currently retained; no rename proposed. |
| `/_look/t-<aliases>` | STRING detail. Semicolon-separated names permit exact and partial matches. | Set as a property. | Legacy namespace currently retained; no rename proposed. |

Only direct entries in the detail namespaces are eligible. Lookup order,
matching, ambiguity, and permissions are described under
[`look`](builtin-commands.md#look). Unlike the observed legacy alias scan,
TinyMIRE detail matching is case-insensitive.

The remote-description choice is made **before** evaluation. If a nonempty
remote source evaluates to an empty string, it is not replaced by `/_/de`;
`look` presents `You see nothing special.` Evaluation errors remain errors.
TinyMIRE uses this remote source for contained objects in either a local
persona or thing, rather than reproducing every legacy `cmd-look` condition.
The [description method](objectmethods.md#implemented-first-slice-local-describe)
documents the current authority and behavior.

### Other message setters

These commands currently **store** messages; movement and look do not yet
evaluate or deliver them. The legacy paths are the same as the current
TinyMIRE paths. No rename is proposed.

| Path | Setter | Legacy purpose |
| --- | --- | --- |
| `/_/sc` | `@success` | Success message to the actor. |
| `/_/osc` | `@osuccess` | Success message to others. |
| `/_/fl` | `@fail` | Failure message to the actor. |
| `/_/ofl` | `@ofail` | Failure message to others. |
| `/_/dr` | `@drop` | Drop or arrival message to the actor. |
| `/_/odr` | `@odrop` | Drop or arrival message to others. |

The current message commands use the same value parsing and permissions as
`@set`: an empty value deletes the property **and its descendants**, and
`^42` stores an integer rather than a string. See
[message setters](builtin-commands.md#message-setters). Current `examine`
shows the ordinary description but does not yet show these outcome messages.
Future outcome evaluation, recipients, and look interactions remain part of
the [lock and outcome slice](look-command.md#slice-4-basic-lock-stub-and-room-outcomes).

### Registrations and pronouns

| Current path | Type and use | Migration or naming status |
| --- | --- | --- |
| `/_reg/<name>` | REFERENCE to a UUID. `$name` lookup uses eligible registration sources; `@register` normally writes here. An invalid or dangling selected entry is an error. | Legacy also uses `_reg/`, but values and lookup trust need conversion; do not treat a legacy dbref as a UUID. No rename proposed. |
| `/gender`, `/sex` | STRING values used by Lua pronoun helpers. `/sex` is consulted when `/gender` is absent or blank. | Existing names retained; no rename proposed. An unrecognized nonblank gender uses the default rather than trying sex. |
| `/%s`, `/%o`, `/%p`, `/%a`, `/%r` | STRING overrides for individual pronoun forms, including an explicitly empty value. | Existing names retained; no rename proposed. `/%n` is not used. |
| `/_pronoun_defaults` | ARRAY on the configured global environment; entries define aliases and five forms. An absent value uses built-in defaults; a malformed present value is an error. | TinyMIRE configuration, not a claimed legacy mapping. No rename proposed. |

An unrecognized property is still ordinary property data, not an error merely
because it is absent from this inventory. In particular, property grants,
envprop gates, MPI property reads, and Lua property operations may refer to
arbitrary paths; they do not make those paths reserved server properties.
See [registrations](builtin-commands.md#register) and
[pronouns](user/lua.md#pronouns).

### MPI property-list conventions

The current restricted description evaluator also recognizes list **shapes**
at a caller-supplied path, rather than a fixed reserved property name.
`{list:...}` and `{concat:...}` first accept an ARRAY at the base path;
otherwise they try count properties `<base>#` and `<base>/#`, and item paths
`<base>#/<N>`, `<base>/<N>`, and `<base><N>`. Lookup, inheritance, empty
values, permissions, and limits are documented in
[object methods](objectmethods.md#implemented-first-slice-local-describe).
Import must preserve these related paths and any MPI references, or report
the behavior change if converting a list to an ARRAY.

## Candidate remote-description standardization

**Proposal, not implemented:** Make `/_/rde` the canonical remote-description
property, add `@rdescribe <object>=<message>` as a normal message setter,
and show the raw remote description in `examine` when the viewer has property
read permission. Preserve the existing source-selection, evaluation,
authorization, and empty-result behavior. The proposed command should follow
the existing setter's value and deletion rules unless those are deliberately
changed for message setters generally.

For legacy import, a candidate strategy is to copy `/_remote_desc` to
`/_/rde` while retaining the legacy property as data. The importer must
detect and report conflicting values rather than silently overwrite them.
Direct MPI and rewritten scripts may still refer to the old path; copying a
value does not update those references. When this change is implemented,
provide a tested, explicit TinyMIRE data migration for existing worlds as
practice for future upgrades, even though the current test world does not
need one.

An import/data conversion without a permanent runtime fallback is the
preferred direction discussed so far, not an implemented decision. If runtime
fallback is considered instead, define precedence and clearing semantics:
otherwise clearing `/_/rde` could unexpectedly reactivate a stale
`/_remote_desc`. In particular, the existing rule that an empty selected
remote source falls back to the **ordinary description** must not be
silently changed.

## Legacy properties and workflows still to decide

These names are observed compatibility inputs, **not** TinyMIRE property
APIs. Unless a current name is explicitly identified below, no target name
or automatic conversion has been chosen.

| Legacy path or family | Legacy use and TinyMIRE status | Migration/design work |
| --- | --- | --- |
| `/_/lok` | Primary expression lock. TinyMIRE does not implement lock expressions or the proposed basic-lock stub. | Candidate interim behavior: BOOLEAN `false` means locked; otherwise unlocked. A legacy expression is not automatically equivalent to a boolean. See [locks](locks.md). |
| `/_/chlk`, `/_/clk`, `/@/flk`, `/@/olk`, `/@/rlk` | Legacy specialized locks shown by the inspected server's `examine`. They are not TinyMIRE lock services. | Determine each lock's use and representation separately. The proposed basic-lock stub does not apply to them. |
| `/_/ide` | Inside description used by legacy look when the viewer is inside the looked-at object. Not implemented in TinyMIRE. | Decide whether and when ordinary containment needs this workflow; do not recreate VEHICLE semantics implicitly. |
| `/_/do`, `/_/oecho`, `/_/pecho` | Legacy doing and echo-related messages. The inspected server's displays depend on configuration. TinyMIRE has no corresponding built-in behavior. | Investigate actual workflows and any messaging or presence equivalents before choosing names or conversion. |
| `/_remote_look?` | Legacy `cmd-look` container/target setting; its values use first-character tests. TinyMIRE instead uses the native `look.remote` policy, not this property. | Map relevant values to policy rules only after specifying precedence, ownership, auditing, and conflict handling; preserve/report unrecognized or dynamic values. See [remote-look policy](user/capabilities.md#remote-look-policy-prototype). |
| `/_look_transparent?`, `/_look_through?`, `/_show`, `/show` | Legacy transparent preview, look-through, and field selection. Not implemented in TinyMIRE. | Preview and traversal require separate authorization; target representation, names, and compatibility remain open. |
| `/_look/dark-sleepers?`, `/_look/notify-awake` | Legacy viewer/environment display and presence options. Not implemented in TinyMIRE. | Define presence disclosure and inheritance before selecting storage or conversion. |
| `/_look_debug?` | Legacy `cmd-look` checks this on the viewer to enable diagnostic output. Not recognized by TinyMIRE. | Determine whether any corresponding diagnostic workflow is useful; no target name is proposed. |
| `/_look/notify`, `/_look/notify-contents`, `/_look/notify-looker` | Legacy `cmd-look` notifications and templates. Not implemented in TinyMIRE. | Proposed look event with a default notification handler; names, bindings, and event semantics remain open. The default group-owned-object recipient is intended to be the group owner. |
| `/_lookq` | Legacy built-in look propqueue. Whether it fires on the deployed `cmd-look` path is unverified. | Do not assume it is equivalent to the proposed look event; inventory and report potential handlers. |
| `/_visible?`, `/_exit_name`, `/_exitlist_start`, `/_exitlist_end` | Inputs to the studied legacy room-success exit formatter. Not implemented as TinyMIRE server properties. | Preserve useful room-customizable exit-list workflows; the future method and any names remain open. |
| `/_arrive`, `/_depart`, `/_oarrive`, `/_odepart`, `/_connect`, `/_oconnect`, `/_disconnect`, `/_odisconnect`, `/_insecure_protocol`, `/_obsolete_crypto` and descendants | Legacy event propqueues; no TinyMIRE event service is implemented. | Inventory handlers and their source, inheritance, trigger, and authority. Do not silently turn MUF references into executable TinyMIRE handlers. |
| `/_listen`, `/~listen`, `/~olisten` and descendants | Legacy listener queues have distinct MUF/MPI and recipient behavior. TinyMIRE has no equivalent property-triggered listener service. | Define event visibility, matching, execution authority, and scheduling before converting. |
| `/_msgmacs/<name>`, `/~mpi_macros_ok` | Legacy MPI macro definitions and a legacy trust signal. Current live description MPI does not execute property macros. | Macro execution and source/consumer trust are future designs; preserve definitions and review trust mapping. |
| `/_defs/<name>` | Legacy MUF compiler definitions; not a TinyMIRE built-in property API. | Preserve or report as migration inputs; MUF source compatibility is not assumed. |

The legacy look and event inventories are described in more detail in
[look command](look-command.md) and [execution](execution.md). In particular,
legacy descriptions or messages can contain MPI and program references;
copying a string does not recreate a MUF runtime or guarantee equivalent
behavior.

## Migration checklist

For each future mapping, record its source and target names, applicable
object types, accepted value types, permission model, and exact absent, empty,
invalid, and conflict behavior. Preserve or report information that cannot be
converted; do not silently overwrite an existing target or discard an
unsupported value.

Review direct and embedded references in MPI, scripts, registrations, locks,
property grants, delegations, type defaults, and path-scoped policy rules.
Renaming a property does not automatically rename those references or
reproduce their authority. Check descendants and case-insensitive path
collisions, not only the value at the root path.

Treat **legacy import** and **upgrading an existing TinyMIRE world** as
separate operations, with fixtures for both where applicable. TinyMIRE
schema migrations are explicitly applied, transactional, and versioned as
described in [database migrations](database.md#schema-versioning); do not
rewrite an already released migration to change existing data. Decide whether
a particular property conversion belongs in a schema migration or a separate
explicit data migration, and document verification and conflict handling.
The importer and these property conversions are not implemented yet.
