# Database design and current schema

**Status:** This describes the experimental PostgreSQL 18 schema in
[`schema.sql`](../src/main/resources/db/schema.sql) and its current behavior.
The SQL is the executable definition; the local prototype uses it for
synthetic world exploration and property editing. This document is not a
claim that the schema or its operations are ready for a real world.

The schema is a starting point for preserving a legacy MUCK world while
using normalized storage and UUID identities. It may change as the design is
explored. The intended domain and import goals are in [design](design.md);
authorization goals are in [security](security.md). Connection and test
instructions are in [usage](usage.md).

## Initialization and import boundaries

The application verifies PostgreSQL connectivity and checks core world
tables at startup. It does not apply
or migrate the schema. `schema.sql` is a transactional script for a
new, empty database or dedicated schema, not a migration or a safe reapply
mechanism. It creates `citext` if needed and requires the appropriate
privileges. Its `IF NOT EXISTS` clauses do not upgrade existing tables,
enums, or triggers. Do not run it against an existing world.

For a disposable empty target, apply it using a PostgreSQL client such as
`psql -v ON_ERROR_STOP=1 -f src/main/resources/db/schema.sql`, with connection
parameters and credentials supplied securely. `seed-new-world.sql` is a
separate optional transaction for a **new world only**. Never apply the seed
before importing a legacy world:

| Seed dbref | Object |
|---|---|
| #0 | Global Environment room |
| #1 | Start/Limbo room |
| #2 | Wizard persona |
| #3 | root user, with a locked placeholder password |
| #4 | Lost and Found room |

The seed requires empty `objects` and `recycled_dbrefs` tables and populates
`world_settings`. The seeded account must be provisioned locally before login.
The seed dbrefs are not a mapping for an imported world.

The separate `experimental-world.sql` fixture adds a synthetic account,
persona, rooms, and exits to an untouched seed. It is only for a disposable database; see
[usage](usage.md) for its restrictions and setup.

The intended importer would generate SQL for an unseeded schema, preserve
legacy display dbrefs, map relationships to UUIDs, create user accounts for
personas, and populate world settings. It does not exist yet. Base and detail
rows need to be created within the same transaction because of the deferred
checks described below. Legacy credential and account-claiming procedures,
import verification and rollback remain open.

### Schema versioning

The current schema is version 8. `tinymire_schema_version` stores a single
version row, and startup rejects a missing or unsupported version.
[`migrate-1-to-2.sql`](../src/main/resources/db/migrate-1-to-2.sql) upgrades
a version 1 schema transactionally, including baseline audit records for
existing DARK rooms. [`migrate-2-to-3.sql`](../src/main/resources/db/migrate-2-to-3.sql)
adds invoker authority schema and transfer rules. It rejects malformed existing
library approval grants or policies; revoke those explicitly before retrying,
so their removals are audited. [`migrate-3-to-4.sql`](../src/main/resources/db/migrate-3-to-4.sql)
adds requester-name policy and ownership-generation tracking for descriptions.
[`migrate-4-to-5.sql`](../src/main/resources/db/migrate-4-to-5.sql) adds
the experimental native remote-look policy and its transfer behavior.
[`migrate-5-to-6.sql`](../src/main/resources/db/migrate-5-to-6.sql) moves
explicit remote-look settings into shared object-policy rules, records
baseline audit entries, and adds policy type defaults and management. It
rejects non-inherited legacy settings on USER or GROUP objects, which the
old command did not support; review and resolve those before retrying.
[`migrate-6-to-7.sql`](../src/main/resources/db/migrate-6-to-7.sql) adds
envprop gate rule storage, audit, selector checks, and transfer revocation;
it preserves existing remote-look policies and history. Lua and inherited MPI
description reads use these rules.
[`migrate-7-to-8.sql`](../src/main/resources/db/migrate-7-to-8.sql) adds
independent MPI macro and property execution gate policies without changing
existing envprop rules. MPI operations do not yet enforce these new gates.
Earlier retired migrations are test fixtures only;
recreate older disposable databases.

Future schema migrations must each advance exactly one version and execute
entirely in one transaction. For example, a migration from 8 to 9 starts:

```sql
BEGIN;
SELECT advance_schema_version(8);
-- Apply the version 9 schema changes here.
COMMIT;
```

The function atomically checks and advances the version, locking the row
until transaction completion. A wrong or missing version raises an error;
failed changes roll back the version update too. Run scripts with
`psql -X -v ON_ERROR_STOP=1` and do not split the transaction. Migrations
must not use operations that cannot be completed in that transaction. Update
`schema.sql`, its initial version, and the server's expected version whenever
adding a migration. No migration runner is implemented.

### Remote-description data migration

The optional [`migrate-remote-descriptions.sql`](../src/main/resources/db/migrate-remote-descriptions.sql)
is an explicit data operation for an existing TinyMIRE world, not a schema
version change. Stop the server before running it:

```sh
psql -X -v ON_ERROR_STOP=1 -f src/main/resources/db/migrate-remote-descriptions.sql YOUR_DISPOSABLE_DATABASE
```

In one transaction, it locks `object_properties`, case-insensitively finds
each exact `/_remote_desc` root value, and copies its type and value to
`/_/rde`. It retains the old property and all descendants. A matching
destination value is accepted; a different value aborts the entire operation
and identifies a conflicting object. Resolve conflicts explicitly before
retrying. The operation can be repeated, but doing so after intentionally
removing a destination will recreate it from the retained legacy value.
Invalid references or other database constraint failures also abort it.

The script does not copy descendants, path-scoped grants or delegations, or
rewrite MPI and script references. Review those separately. It is not a
legacy importer; that remains unimplemented.

## Base objects and relationships

`objects` contains a UUID primary key defaulting to PostgreSQL `uuidv7()`, a
unique nonnegative `dbref`, type, name, owner and location UUIDs, location
order, flags, and timestamps/use count. UUIDs are intended for internal
references; dbrefs are reusable human-facing numbers. The update trigger
rejects changes to an object's UUID, dbref, or type.

Object names are subject to the legacy whole-name syntax restrictions
described in the [command reference](builtin-commands.md#building-commands).
Persona names must also be 1–16 printable ASCII bytes with no whitespace
and are unique case-insensitively across personas, including inactive ones.
User login names (`users.login_name`) already have a separate,
case-insensitive unique constraint; they may overlap persona names. The
`objects.name` of a USER is a separate display field, not the login name.
Room, thing, exit, script, group, and USER display names are not unique.
Command-created exit aliases are checked individually; the database checks
the whole stored name.

`object_type_enum` has ROOM, PERSONA, EXIT, THING, SCRIPT, GROUP, and USER.
Each has a corresponding detail table with a one-to-one `object_id` foreign
key. Deferred constraint triggers check, at constraint-check time, that an
existing object has exactly one matching detail row and a valid owner type:

| Object | Required owner |
|---|---|
| USER | None |
| PERSONA | USER |
| GROUP | PERSONA |
| ROOM, EXIT, THING, SCRIPT | PERSONA or GROUP |

`personas` stores home, activity status, optional legacy password hash, and
last-active time; the associated user is the base object's owner.
`users` stores login, email, password hash, activity status, and last login.
`citext` provides case-insensitive login and email columns. `groups` stores a
description; `group_members` associates personas and free-text roles with
groups. The schema does not define the meaning or authorization powers of
those roles.

`login_failures` stores recent source addresses and any resolved failed
personas; `login_ip_blocks` and `login_persona_locks` persist temporary
expirations. The server removes expired records periodically during login
attempts. These tables contain sensitive operational data; restrict access
and backups. See [authentication](security.md#authentication-and-login-abuse).

### Capability grants

`capability_definitions` and `capability_allowed_scopes` hold the
server-maintained catalog. `capability_grants` records active grants, their
principal, scope, granting persona, and time. A unique constraint prevents
duplicate grants, and constraints and a trigger enforce allowed scopes and
the catalog's object and principal types. Grants reference stable UUIDs:
deleting a principal or scope object removes the affected grant, while
deleting the granting persona clears its active metadata. Reusing a dbref cannot
transfer or widen a grant. Active-grant metadata alone is not an audit history.
Dispatch capabilities are attached to the relevant object as their principal:
`exit.dispatch_priority` and `exit.override_builtin` apply to EXIT objects,
while `room.randomize_exit_ambiguity` applies to ROOM objects. They are
server-managed global grants, not owner-manageable object policies.
`exit.accept_arguments` is instead an owner-manageable EXIT-targeted object
capability. HAVEN on an exit supplies its public-object effect; an explicit
public (`*`) object policy is an independent source. Direct principal grants
and named-principal object policies are not accepted for this behavior.

`capability_flag_effects` maps flag and object type to principal or
public-object capability effects. `object_capability_policies` records
object-scoped permissions for a named principal or everyone; references use
UUIDs and are removed when the object or named principal is deleted. Its
trigger enforces scope and type constraints. The catalog marks capabilities
that controllers may administer on their own objects; other object policies
require grant management authority.

The prototype serializes capability commands with a transaction advisory
lock. Its jCasbin adapter reads authorization facts in a single database
statement; group-owned scope matching uses current ownership, and `grant.view`
also requires current group membership. Current building, flag, and property
mutations coordinate with grant commands. Direct SQL and future writers of
ownership, membership, activity, or flags must coordinate too. Delegated script
publishing uses the revision eligibility described below. The global
`build.create` capability authorizes creation without granting control over
other objects. Zone scopes are deferred.
See [security](security.md) and the
[`@capability` command](builtin-commands.md#capability).

`property_access_grants` and `property_grant_delegations` store explicit
property access and grant-management scopes. The `property_grant_history` table
records insertions and deletions with UUID snapshots and issuer attribution,
including after grantor deletion. A transfer trigger removes grants and
object-specific delegations referencing the transferred target or recipient,
and delegations held by the transferred delegate;
foreign keys remove those referencing deleted objects. Grant and property
operations coordinate on the existing authorization lock. Direct SQL does not
perform authorization and must use the same coordination. See
[property access](security.md#property-access).
Invoker-scoped property grants reference a script and dynamically target only
the invoking persona. A script ownership transfer or deletion removes its
invoker-scoped grants; existing named-object grants remain separate.

`principal_capability_type_defaults`, `object_capability_type_defaults`, and
`property_type_defaults` store live additive defaults. Capability defaults
respect the catalog and exclude individual library, invoker, and registration trust.
Property defaults participate in grant history and remove named-recipient
entries on ownership transfer. Capability and property operations coordinate
with default changes using the same advisory authorization lock.

`capability_grant_history` records principal grants, object policies, type
defaults, and relevant flag changes, with stable source IDs, actor and issuer
UUIDs when known, and snapshots. Issuer deletion clears active metadata but
not history. Triggers record automatic removals and metadata changes; their
actor may be unknown. A retired migration recorded existing rows and flags as
baselines, without inventing their earlier history. Direct SQL writers must
set the transaction-local `tinymire.capability_actor` if actor attribution is
known, and coordinate using the authorization lock. History has no automatic
retention limit.

**Future review:** These global advisory locks also serialize otherwise
unrelated operations, including script property reads. Investigate narrower
locking or other approaches while preserving database consistency and clearly
defining authorization semantics. In particular, decide whether an update
may proceed using slightly stale authorization when a grant, ownership, or
activity changes concurrently. Do not remove the current coordination before
its replacement and concurrency tests are in place. Normalization can reduce
update anomalies and contention but does not by itself eliminate lock waits.

`rooms` has an optional drop-to reference. `things` and `personas` have home
references. These UUID foreign keys reference `objects`, but the schema does
not generally constrain a home, location, or drop-to to an appropriate object
type or prevent all containment cycles. `world_settings` has at most one row
holding global, player-start, and lost-and-found room UUIDs; each references
`rooms`. The settings row is not mandatory for all database use, but
recycling requires it.

`exit_links` stores ordered destinations. `OBJECT` requires an object UUID;
`HOME` requires a null destination and represents the legacy special
destination resolved against the mover. `(exit_id, link_order)` is unique.
For ordinary movement, the prototype traverses a single room destination or
`HOME` link. An active persona may instead invoke a single enabled, published
JavaScript or enabled Lua script destination through a room exit; the persona remains in
place. Multiple destinations and other destination types are not traversable.
A separate `NOTHING` destination for no-op links is a design direction, not a
supported link kind or reserved UUID.
See [design](design.md). `scripts.language` and `scripts.source_code` are the
editable draft; `is_enabled` remains a script-level flag. A script starts
unpublished. `publish_script(script_id, optional_label)` locks the draft row,
copies its language and source into a new immutable `script_revisions` row,
and atomically selects it as `published_revision_id`. Concurrent publications
and draft edits serialize on that row. The optional label is case-sensitive,
unique within the script, and must be nonempty without surrounding spaces; it
is an opaque label, not a version-resolution policy. A foreign key prevents a
script from selecting another script's revision. Revision rows cannot be
changed, but non-current revisions can be deleted; a foreign key prevents
deleting the current revision. Recycling the script deletes its history.
SQL callers can select an existing
revision of the same script by updating the pointer; no rollback interface or
authorization is implemented. Failed publication leaves the pointer and
history unchanged when its transaction is rolled back.

Lua library approval is represented by a public `script.approved_library`
object policy, managed by grant administrators or personas holding
`script.approve_library` for the target. It applies to the script rather than
individual revisions. At the first import in an execution the server
resolves the enabled script's current published Lua revision under the
existing authorization locks; later imports use the execution-local cache.
See [Lua](user/lua.md#libraries) for trust and revocation semantics.

The schema also defines public, individual SCRIPT policy `script.invoker_allowed`
and PERSONA principal capabilities `script.approve_invoker` (for SCRIPT) and
`exit.manage_invoker` (for EXIT), with global, object, and group-owned scopes.
Approval policies cannot be principal grants or type defaults; management
capabilities cannot be object policies or object type defaults. A script
ownership change revokes both approvals, even between wizard owners. It also
clears the script's WIZARD flag unless the new owner is a WIZARD persona
(including when group-owned). Revocations and flag clearing are audited.
No-op owner updates leave trust intact. The migration preserves existing valid
approvals and flags; it does not retroactively revoke them.

The prototype has an in-game editor and revision commands, described in
[built-in commands](builtin-commands.md#program). Access requires control of
the script or WIZARD authority. Lua syntax checks apply to command publication,
not direct SQL callers. Its source size limit is enforced by the
application rather than the database, and there is no scheduler or
version-history quota. Direct database access must be trusted. The JS, LUA,
MPI, and MUF enum values do not themselves implement a runtime; the experimental
execution paths are described in [execution](execution.md).

`exits.authority_mode` accepts `SCRIPT_OWNER`, `EXIT_OWNER`, and `INVOKER`,
defaults to script-owner, and resets on exit ownership transfer. Transferring
a destination script does not reset or unlink exits. The schema alone does
not implement invoker execution or authorize selection of these modes.
`script_revisions.delegated_publisher` records the stable UUID of
the authorized publisher for an eligible revision; existing and ordinary
revisions have no eligibility. The three-argument `publish_script` snapshots
that UUID along with the source. Direct SQL writers must enforce publication
authorization and coordinate with the authorization lock. See
[script and exit authority](security.md#script-and-exit-authority).

`object_properties` stores one typed value per object and property path:

| Property type | Value column | PostgreSQL type |
|---|---|---|
| `STRING` | `prop_text` | `text` |
| `INTEGER` | `prop_integer` | `bigint` |
| `FLOAT` | `prop_float` | `double precision` |
| `BOOLEAN` | `prop_boolean` | `boolean` |
| `REFERENCE` | `prop_reference_id` | `uuid` |
| `ARRAY` | `prop_json` | JSONB array |
| `DICTIONARY` | `prop_json` | JSONB object |

Exactly one value column must be non-null and match `prop_type`; JSON values
must have the indicated top-level shape. Empty strings, zero, and false are
valid values. A missing row means an absent property; there is no top-level
null property value. JSON arrays and dictionaries may contain JSON nulls.
There are path, JSONB, and reference indexes; scalar values do not currently
have dedicated indexes.

Paths have one leading slash, no repeated or trailing slashes, no colon, and
at least one component. A unique index enforces case-insensitive full-path
identity per object. Command input normalizes slashes and matches names
case-insensitively while retaining stored spelling.

A `REFERENCE` stores a target UUID, not a reusable dbref. A trigger checks
that a newly assigned target exists and locks it until the transaction ends.
Writing a reference therefore requires the database privileges needed to
lock the target object row.
It is intentionally not a foreign key: recycling the target preserves the
UUID as a dangling reference. Reading code must check whether the target
still exists; unchanged dangling references may remain when the property is
updated. Reusing the old dbref does not redirect the reference. UUIDs must
not be deliberately reused for different objects, although the schema does
not keep a history to enforce that after deletion.

Registrations use `REFERENCE` properties under `/_reg`; an invalid or dangling
entry blocks fallback to another registry. The public
`registration.environment` policy marks an approved environment registry.
An object-owner update removes that policy in the same transaction. New-world
seeding initially approves the configured global environment.

References embedded in JSON are not checked or tracked, and numeric dbrefs
inside JSON must not be treated as stable internal identities. Legacy
property conversion, locks, special references such as `NOTHING`, and
language interoperability remain undecided.

New-world seeding places the editable pronoun defaults array at
`/_pronoun_defaults` on the global environment. Existing worlds without this
property use built-in defaults; see [Lua](user/lua.md#pronouns). An optional
[data operation](usage.md#installing-pronoun-defaults) installs the current
defaults on an existing world's global environment, replacing that property.

## Dbref allocation and movement order

`object_dbref_seq` starts at zero; `recycled_dbrefs` is a free pool of
deleted numbers. The `lock_dbref_allocator` statement trigger takes a
transaction-level advisory lock on object insert or delete. For each insert,
`trg_allocate_object_dbref` takes the lowest number from the pool when dbref
is null, otherwise obtains the next sequence value. An explicit dbref removes
that number from the pool and advances the sequence when needed.
`trg_recycle_object_dbref` returns a successfully deleted number to the pool.

Sequence advancement is not transactional, so rolled-back transactions may
leave gaps. The unique constraint is a final collision safeguard. Avoid
modifying the allocator sequence or recycle pool directly; doing so bypasses
the allocation protocol. The shared lock serializes participating allocations
and deletions and can limit concurrency. It is an implementation choice, not
an authorization boundary.

`object_move_seq` supplies initial `location_order`. `trg_object_update`
assigns a new value when `location_id` changes, including changes to or from
null. Sorting by descending order is intended to reproduce most-recent-first
arrival behavior without legacy linked lists. An update that keeps the same
location does not reorder; an explicit new order is currently required.
`updated_at`, `last_used_at`, and `use_count` are columns with initial
defaults; this schema does not automatically maintain them on every change.

## Triggers and consistency checks

In addition to allocation and movement triggers:

- `check_object_details(uuid)` checks the matching detail row and owner
  type. `trg_check_object_details` invokes it through deferred constraint
  triggers on the base and detail tables. Incomplete construction can exist
  within a transaction, but must be resolved by constraint-check time.
- `trg_guard_account_deletion` blocks deletion of an active USER or PERSONA
  base row when its matching detail row is present.
- Foreign keys and cascades enforce particular references and clean up
  detail rows, group membership, properties, and exit links as defined in
  the SQL. Other references may block deletion.

These are data-integrity checks, not a complete authorization system. They
do not establish actor identity, enforce group permissions, make a USER
active during login, verify all location types, or enforce general world
invariants. Direct SQL can bypass intended lifecycle procedures where no
constraint prohibits it.

## Stored operations

These functions execute inside the caller's transaction; a failure aborts
the statement and normal transaction rollback rules apply. They acquire a
`SHARE ROW EXCLUSIVE` lock on `objects`, which serializes conflicting world
writes and may affect concurrency. They do **not** authenticate the caller,
check in-world permissions, notify clients, stop scripts, run movement
hooks, or repair references embedded in JSON. Do not use them against a
real world until those missing lifecycle and security pieces are addressed.

| Function | Current purpose and behavior |
|---|---|
| `deactivate_account_object(id)` | Sets `users.is_active` or `personas.is_active` false. It does not disconnect sessions or cascade deactivation to other accounts/personas. |
| `remove_user(id)` | Deletes an inactive USER only if no objects still reference it as owner; associated personas must be removed or reassigned first. |
| `remove_empty_group(id)` | Deletes a GROUP only if it owns no objects. Membership rows cascade on deletion. |
| `remove_persona(id, disposition, new_owner)` | Requires an inactive PERSONA with no owned GROUPs. `TRANSFER` reassigns its owned objects to a different active PERSONA or a GROUP whose owning persona and user are active. `RECYCLE` instead recycles owned world objects and rejects a replacement owner. It then recycles the persona. Owned groups must first be reassigned or removed. |
| `recycle_world_object(id)` | Requires world settings and accepts ROOM, THING, EXIT, SCRIPT, or an inactive PERSONA that no longer owns objects. Configured global, start, and lost-and-found rooms are protected by this function. |

`recycle_world_object` recursively recycles exits attached to the target,
regardless of their owner. It resets persona homes pointing at the target to
player start, and thing homes pointing at it to the owning persona's home
(including a group's owning persona), or lost-and-found when that lookup
cannot supply a suitable home. It relocates contents: personas and things to
their homes, rooms to the global environment, and scripts to their owner.
It checks for certain containment loops and tries a fallback location, failing
if it cannot find a safe fallback. The delete cascades incoming exit links
and clears room drop-to references as defined by foreign keys; properties
belonging to the deleted object cascade as well.

These operations are the **intended storage paths for their respective
lifecycle actions**, not a substitute for application-level orchestration.
For example, persona removal in TRANSFER mode still recycles exits attached
to the persona, regardless of exit ownership. Privileged direct `DELETE`s can
skip relocation, group/ownership policies, and function-level protected-room
checks when foreign keys happen to allow them. Restrict database privileges
and make future services authorize and coordinate operations before invoking
them; no such protection is currently wired into the starter.

## Known gaps and review topics

- No complete application object repository, importer, schema migration runner,
  authorization policy, event system, or script lifecycle exists.
- The prototype checks persona and owner activity during selection and world
  commands, but deactivation does not disconnect sessions, stop work, or
  notify users. The `@chown` command authorizes individual world-object and
  group transfers for unquelled wizards only, with active persona recipients;
  non-wizard transfer permissions and recycling authorization are not implemented.
- Stored functions do not inspect or repair references inside JSON.
  Dedicated reference properties remain dangling when their target is recycled.
- Foreign keys do not provide all desired locality, home, type, cycle, or
  protected-object rules; direct SQL is not a safe replacement for a complete
  world service.
- The new-world seed and existing lifecycle rules are experimental and may
  change. Backup, recovery, concurrent policy checks,
  and real-world import verification need a separate design.
