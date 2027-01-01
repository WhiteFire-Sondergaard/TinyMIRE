# Security, authorization, and execution

**Status:** Design direction and proposals for review, with the experimental
capability grant mechanism described below. The local world still has the
permissive authorization experiment noted below; the complete security policy,
execution context, and scripting described here are not fully implemented.
The JavaScript and opt-in Lua experiments are exposed only through
administrator-tested exits.

## Goals and trust boundaries

The existing MUCK relies heavily on MUF programs, including wizard-bit
programs whose checks vary from one program to another. TinyMIRE aims to
replace those ad hoc checks with a consistent model that can cover real
exceptions without granting broad unintended power. Some existing code may
break where it depended on accidental privileges; this is an acceptable
possibility, not a completed migration plan.

USER accounts authenticate out of character; PERSONAs act in-world. One user
may control multiple personas, and the relationship between them is private.
GROUP membership and ownership operate through personas rather than exposing
the underlying user. A user's control of a persona is not automatically
permission for others to learn that user's identity or other personas.

Authentication, authorization, session management, database access, and
untrusted scripts are separate boundaries. A SQL function or an object flag
does not itself establish that an actor is authorized. The current schema's
removal functions are database primitives only; see [database](database.md).

## Authentication and login abuse

`connect <persona> <password>` checks the owning USER's
password first and, if it does not match, the PERSONA's legacy password.
Imported `$2a$` bcrypt hashes are supported, as are `$2b$` and `$2y$` hashes
with cost 4–16. New locally provisioned passwords use bcrypt cost 12.
The local account utility can set or clear USER and PERSONA credentials
independently; clearing one does not invalidate the other. See
[usage](usage.md) for provisioning and activation controls.
Optional migration to Argon2id is disabled by default; it upgrades only the
matched hash and never claims ownership or replaces a USER hash after a
PERSONA match. Argon2id hashes use version 19, 19,456 KiB, two iterations,
one lane and 32 output bytes; only that profile is accepted to bound the
password library's cached memory. Integrations such as a future web portal
must support this profile before enabling migration. Existing hashes are not
reverted by disabling migration; rollback requires a compatible verifier or a
password reset. Bcrypt accepts only the first 72 bytes: successful logins
with longer inputs are not migrated, because the verified prefix does not
establish the remainder of the password.

Plain Telnet remains available for clients without TLS support, despite
exposing passwords in transit. Verified TLS is preferable. Clients may also
echo or retain commands locally. Use only synthetic credentials with this
prototype; its other authorization remains permissive.

By default, five failed attempts from one IP within ten minutes block that
IP for 15 minutes and lock only the personas unsuccessfully attempted by that
IP within the window. Unknown names count toward the IP limit. An existing
persona lock is not extended. The owning USER and its other personas are not
locked. Blocks and locks persist across restarts, and authenticated sessions
remain connected. Existing unauthenticated sessions cannot log in from a
blocked IP. This still permits denial of service against targeted personas
and affects users sharing an IP. Database errors fail closed. Use the actual
client IP directly; no proxy-forwarded address is trusted. Thresholds and
verification concurrency are configurable; see [usage](usage.md).

### Future network access and wizard login protections

**Required before public-network exposure; not implemented.** Add in-game
management of an IP access list with an `@ip` command. Entries must support
individual IPv4 and IPv6 addresses and subnets, with actions to allow wizard
access, allow all access, or deny access. Provide configurable default
policies: block all, block wizards while allowing other access, or allow all.
The access list must be able to make exceptions to the selected default.

Wizard accounts must not be able to log in over an unencrypted socket. If a
correct wizard password is submitted over such a socket, reject the login and
invalidate the exposed password; the account holder must contact an
administrator for a password reset before using that credential again.
An incorrect password must not invalidate a credential. Never record the
submitted password in logs or notifications.

The design still needs to settle rule precedence for overlapping subnets,
administrative permissions and recovery from an access-list lockout, and
when rules are enforced against existing connections. It must also define
how wizard status and credential invalidation apply to the shared USER and
legacy PERSONA password paths, including a USER that owns both wizard and
non-wizard personas. Consider denial of service from invalidation when a
correct credential is known, and avoid revealing whether a submitted
password was correct in unauthenticated responses. If proxies are ever
supported, both client IP and transport security must come from a trusted
source rather than unverified forwarding information.

## Authorization service

**Direction:** Centralize permission decisions rather than letting each
command or program invent its own rules. A TinyMIRE-owned interface should
accept domain concepts such as an actor, action, target, and trusted context;
commands and scripts should use that interface, not a particular policy
engine's API. Unspecified access should be denied rather than inferred from
absence of a rule.

**Evaluation dependency:** [jCasbin](https://github.com/apache/casbin-jcasbin)
is included in the Maven build for evaluation of flexible role-,
relationship-, and attribute-based policy. The local world prototype calls it
through a TinyMIRE interface for room look, exit movement, and examine. Those
base actions remain permissive; examine applies additional object-control
checks described below. This is not a complete security policy. Capability,
building, flag, script-editing, and property-access
decisions also go through jCasbin, using current database facts in their rules.
Retaining jCasbin is not a final architectural decision. The
current Apache jCasbin project is incubating, and the dependency brings
additional runtime libraries; both should be considered during the
long-term-maintenance evaluation. An adapter
could allow replacement with another
engine or a custom solution. Keeping only an API wrapper is insufficient if
policy storage, semantics, or domain code are tightly coupled to one engine;
how portable policy data must be remains open.

Prototype with real cases from existing privileged programs as well as
ordinary ownership and group scenarios. Include shared conformance tests
independent of the engine. Evaluate operational complexity and maintenance
as well as flexibility.

Decisions must use trusted, sufficiently current world state. Ownership,
membership, activity status, locality, and policies can change between a
check and a write; the implementation needs an explicit consistency and
transaction strategy. Failure to obtain required facts should not become a
grant. Direct database access must be appropriately restricted, since SQL
operations do not check in-world permissions.

The `@name` built-in requires object control (or unquelled wizard authority)
and excludes USER accounts and personas. `@chown` is restricted to unquelled
wizards, excludes USER/PERSONA targets, and accepts only active persona owners
with active accounts. It uses the same transaction locks as grant mutations
and invokes the existing ownership-transfer revocation and authority-reset
triggers. It does not expose a non-wizard transfer permission.

### Object-information visibility

**Current experimental behavior:** The following matrix summarizes
the Lua object-information reads. Columns describe the object being
queried; situations can overlap, and an applicable grant can add access.
See [extension object information](extensions.md#object-information-read-policy)
and the [Lua guide](user/lua.md#object-information) for operations and limits.
The `inventory` and `@exits` built-ins use these same visibility checks.
`@exits` marks destinations hidden unless the caller controls the exit or
has its `object.read_relationships` grant; permission to list a room's exits
alone does not reveal their destinations.

The advanced searches `@find`, `@owned`, `@contents`, and `@entrances` use
the same visibility-aware object displays and columns. `@find` is restricted
to persona-owned and owned-group objects unless the caller is an unquelled
wizard. Selecting an owner with `@owned`, or a source/target with `@contents`
or `@entrances`, requires control. Account ownership and ordinary group
membership do not expand search scope. USER accounts are excluded. Search
filters also require permission to read the attributes they inspect, so
counts cannot disclose hidden types, flags, or link state. See the
[search reference](builtin-commands.md#object-searches-find-owned-contents-and-entrances)
for scope, output, and work limits.

| Attribute | Controlled object | Local, uncontrolled | Inside controlled container | Target of controlled object's link | Other remote object |
|---|---|---|---|---|---|
| UUID, dbref | Yes | Yes | Yes | Yes | Yes |
| Name, type | Yes | Yes | Yes | Yes | No |
| Non-USER owner | Yes | Yes | Yes | Yes | Yes |
| Flags | Yes | Grant required | Grant required | Grant required | Grant required |
| Location | Yes | Yes* | Yes* | Grant required* | Grant required* |
| Contents, exits | Yes | Local room only* | Grant required | Grant required | Grant required |
| Destinations, home, drop-to | Yes | Grant required | Grant required | Grant required | Grant required |

UUID and dbref reads assume a valid non-USER object handle. USER accounts are
never returned as owners or other related objects. If a contents listing is
allowed, it returns non-USER object handles without generally filtering them
by identity permission, except that invisible DARK things and exits are
omitted. The explicit links that confer identity are exit
destinations, homes, drop-tos, and room parents of controlled objects; ordinary
location is not such a link.

*A DARK room or independently hidden container restricts contents and the
locations of objects inside it. Control of the container or an explicit
relationship-read grant on it bypasses hiding; control of an object also
permits its location. Other relationship-read requirements still apply.
Looking from inside a DARK room shows the room name, description, and exits.

The DARK-room behavior is for roleplay and presentation, not a
privacy screen. It can represent a dark room where occupants are discovered
through interaction, or avoid displaying a long occupant list on entry; a
separate command to list occupants is a possible workflow, not an implemented
service. Local identity remains readable except for the DARK-object rule below,
so probing an object handle can reveal proximity even when its location and
the room's contents are hidden.

**Current behavior:** DARK on a THING or EXIT restricts that
object's identity, listings, and look access to its owner or an unquelled
wizard. For a group-owned object, the group owner counts as its owner;
explicit grants do not bypass the restriction. Contents and exit lists omit
invisible DARK objects, including their UUID handles. Specific addressing may
still yield a UUID without granting identity or look access. No legacy
DARK-on-persona effects are planned. This object-level rule is distinct from
DARK on a room or a container's hide-contents setting. The latter hides
listings but is not itself a veto on an otherwise authorized direct look at a
named object. See the [look plan](look-command.md#slice-3-containers-and-remote-descriptions-implemented).

Unparse returns a dbref-only representation without identity access. With
identity access, it returns the name; control, a flag-read grant, or
link-destination, exit-destination, or room-parent permission also permits
the dbref and flags in that display. These display rules do not limit direct
dbref reads. `examine` of an uncontrolled object shows only its non-USER
owner. Lua invocation-location snapshots and `%n`/`%N` pronoun substitution
use the checks described in the extension design.

### Object matching and registration trust

**Current experimental behavior:** Matching identifies an object; it does
not grant permission to examine, edit, link, execute, or otherwise use it.
Each operation must still authorize its own action. Do not treat possession of
a UUID, dbref, registration, or Lua object handle as authority.

The shared selector used by `examine`, property and building commands, and
other object-taking commands distinguishes:

- `me` and `here`, a `#dbref`, or `#` plus a canonical UUID. Account objects
  are excluded. Numeric dbref display suffixes are ignored; a bare UUID is
  an ordinary name, not a reference.
- `$name` for a registration, or `$#<group>:name` for an explicitly selected
  group registry. Registration lookup has the separate trust rules below.
- `*name` for a persona, restricted to an unquelled WIZARD principal.
- Ordinary names: exact local non-exit names first, then exact exit aliases
  attached to the subject, nearby things, or environment ancestors, then
  word-prefix local non-exit names. Prefixes compare against the remaining name
  at the start or an alphanumeric word boundary, preserving punctuation and
  spaces; exits still require exact aliases. Exit priority precedes distance; a tie at
  the winning priority and distance is ambiguous. Other ambiguous matches
  fail rather than granting authority over an arbitrary object.

This selector is distinct from exit **command dispatch** and is not a full
legacy matcher. In particular, ordinary name matching can find an inherited
exit without trusting its room as a registration source. Command dispatch
has its own precedence and invocation rules; see
[built-in commands](builtin-commands.md) and [execution](execution.md).

Callers may restrict the selector to an allowed set of object types. Filtering
precedes ordinary-name precedence and ambiguity checks. Explicit references
to an excluded type are not found, without trying another registration source
or falling back to name matching. Type filters do not change scope, registration
trust, permissions, or the exclusion of USER objects.

Registrations normally live at `/_reg/<name>` as typed `REFERENCE` properties
containing stable object UUIDs. Paths are matched case-insensitively and
names may contain subdirectories, such as `lib/parser`, but not whitespace,
colons, empty path components, or leading or trailing slashes. The first
existing registration wins. A wrong type, recycled or missing target, or USER
target is an error; lookup must not fall through to a different registration.
UUID-backed references do not redirect to a new object when a dbref is reused.

For ordinary `$name` matching, the search is:

1. The subject itself.
2. Its owner for ordinary objects. A persona does **not** search its USER
   account, and a GROUP does not search its owning persona. A group-owned
   object searches its GROUP, not the group's owner or members.
3. Rooms and things in the subject's location chain, nearest first, only when
   their owner is the applicable owner (or the subject itself for a persona
   or GROUP), or they have a public `registration.environment` policy.
   Untrusted ancestors are skipped, not treated as a stop. Traversal stops at
   a cycle or after 256 ancestors.

The configured global environment is not a separate unconditional fallback
for ordinary matching: it is considered only if reached in that chain and
eligible under the same rules. New-world seeding initially approves it. Only
a grant manager or unquelled WIZARD can manage a public
`registration.environment` policy on a room or thing; owning the object is
not sufficient. An ownership change revokes that object's approval in the
same transaction, including for the global environment. It must be explicitly
approved again, although ordinary matching may still use an ancestor that
shares the subject's applicable owner.

An explicit `$#42:name` or `$#<UUID>:name` searches **only** the selected
group. The group itself, its owning persona, current members, an unquelled
WIZARD, and principals with global `grant.manage` may select it. A persona's
memberships are not searched automatically, and membership does not itself
grant control of group-owned objects. Group-owned scripts use their group as
their owner rather than inheriting a member's or the group owner's registry.

`@register` writes UUID references using normal property-write authorization.
Without a prefix it selects the configured global environment; `#me` selects
the persona, and `#prop` selects an object and optionally another property
directory. A different directory is useful for property management but is
not searched by `$name`. Property commands can also create or remove
registration values. See [`@register`](builtin-commands.md#register) for
syntax and aliases.

**Disclosure limitation:** Registration resolution reads the selected
`/_reg` entry directly after the source and group checks; it does **not**
apply the per-property read checks described below to that entry or its
individual path components. The default global `@register` listing also
lists matching paths and target dbrefs without those checks; `#me` and
`#prop` listings do apply property-read checks. Therefore protected-looking
components under a registry must not be assumed confidential from someone
allowed to resolve that registry, and global registrations must not be
assumed private. This exception matters when changing property visibility,
registration APIs, or registry trust.

#### Lua matching and library imports

`world:match` and `world:match_filtered` normally use the invoking persona as
their matching subject, but
checks privileges against the script's effective principal. `$` lookup in
that default context requires the principal to be allowed to read the
invoker's `/_reg`; an explicit origin UUID requires that permission on the
origin for any match. The group and `*name` checks also use the principal,
not the invoker. After the origin check, registration entries have the
disclosure limitation above. MPI has no runtime yet; a future implementation
must preserve these distinctions rather than assuming an invoker's authority.

Lua `require` uses a stricter, separate lookup profile. A canonical UUID
without `#` identifies a library directly. `require("$parser")` looks up
`/_reg/lib/parser` in this order:

1. The **top-level script** object.
2. Its owner captured at invocation, a persona or GROUP.
3. The configured global environment, only while its public
   `registration.environment` policy is present.

This is the same context for nested imports: neither the invoking persona,
the room chain, the exit owner, nor a nested library's registry or owner is
searched. The script's current owner must still equal its captured owner
for named lookup; a change fails the lookup rather than adopting the new
owner. A bare library name, dbref, or filesystem path is not a substitute
for the registered-name or UUID form.

Resolving a name is **not** library approval. On the first load of a UUID,
the object must be an enabled script with a published Lua revision and either
have the same owner as the selected top-level principal or have the public
`script.approved_library` policy and pass the authorization check. Invoker
mode requires that policy even for same-owner libraries, and also requires
`script.invoker_allowed` on each library. Library code runs with the
top-level script's authority, context, and limits. Approval is attached to
the script object, not a revision: it trusts future writers until revoked or
the script changes owner.

The module cache is per execution and keyed by resolved UUID. Aliases for the
same UUID share a module. A named lookup is resolved again before checking
the cache; if its registration changes it can resolve to a different UUID.
An already cached module is returned without reloading it. Approval and
wizard eligibility of imported code are rechecked on subsequent world
operations and before successful completion; a revoked approval does not unload
code, but prevents further use of execution authority. Name resolution and
library loading are separate database operations,
not a snapshot of the whole module graph. Preserve these boundaries when
adding languages, delegated authority, caching, or registry inheritance;
see [Lua libraries](user/lua.md#libraries) for operational details.

### Object control and building

The experimental policy grants control of a persona to itself, of an object
to its owning persona or group, and of a group-owned object to the group's
owning persona. Other group members do not automatically control it. An
unquelled WIZARD controls all objects. Group roles and delegated editing
permissions are not yet implemented.

Creating rooms, things, exits, actions, and scripts requires WIZARD, the
legacy BUILDER flag, or a global `build.create` grant. This authority alone
does not grant control over a source, target, or destination. Command-specific
checks and currently supported LINK_OK, ABODE, and JUMP_OK exceptions are
listed in [building commands](builtin-commands.md#building-commands).
This is not a full reproduction of legacy control, locks, or zone behavior.

Unmapped ordinary flags require control; MUCKER, ZONE, and WIZARD require an
unquelled WIZARD. For mapped flags, changing the flag requires authority to
grant or revoke every mapped effect. BUILDER requires grant management
authority; public object effects are manageable by controllers only for
capabilities explicitly marked owner-manageable. Grant managers and
unquelled wizards can manage all applicable object capabilities. A wizard can set or clear QUELL on themselves; while set,
wizard-derived authority is suppressed, though independent grants still
apply. WIZARD applies to personas and scripts; BUILDER and QUELL are
restricted to personas. A wizard cannot remove their own WIZARD flag.

Property, flag, building, and script editing operations serialize with
capability changes and building mutations in this process and other instances
using the same database. Direct database writes and future mutation paths
must use the same coordination; the database itself is not an authorization
boundary.

### Property access

The baseline rules use each path component's first character; the most
restrictive component governs the path:

| Prefix | Read | Write |
| --- | --- | --- |
| none | Any active principal | Controller or WIZARD |
| `.` / `_` / `%` | Controller or WIZARD | Controller or WIZARD |
| `~` | Any active principal | WIZARD only |
| `@` | WIZARD only | WIZARD only |

For example, `/public/_private` is private, and `/_private/~visible` is
private to read and wizard-only to write. The `.`, `_`, and `%` designations
are legacy conventions. Explicit property grants can add narrowly scoped
exceptions. Subtree deletion
or clearing is denied atomically if any affected property is not writable.
Listings filter inaccessible paths and counts. Local `look` intentionally
displays `/_/de` as a description without exposing it through direct
property access. JSON values are not separately filtered inside a visible
property. Lua directory queries use the same filtering: an implicit directory
is visible only through a readable descendant, and querying a specifically
denied directory raises an error.

These are prototype rules, not a complete security boundary. Look, movement,
object examination, and messaging remain permissive. The JavaScript and Lua
experiments delegate property reads to these same checks, and Lua property
writes and deletions use the same authorization and coordination as property
commands. Atomic increment and array append require both read and write
permission. Property copy requires source read and destination write access;
move additionally requires source write access. Wildcard transfers filter
unreadable sources and fail atomically if a selected path cannot be written.
Denials are exposed as script-visible errors. A separate jCasbin policy permits
script exit invocation by active personas.

**Implemented:** Property grants add read or write access for a named object
and an exact path or subtree, for a named recipient or everyone. Matching is
case-insensitive and uses complete path components. A grant to a script applies
in addition to its effective principal's permissions, including in approved Lua libraries;
it covers future published revisions until revoked. Every property operation
checks current permissions. A grant to a group applies to that group as
principal, not automatically to its members.

An invoker-scoped grant names a script rather than a fixed target: it applies
only when that script accesses the server-identified invoking persona object,
not any other persona or an object the invoker owns. It is checked on every
operation and does not confer the invoker's general authority. Approved Lua
libraries use the top-level script's grant. Only managers and delegates with
explicit invoker scope can issue or revoke these grants.

Controllers may issue grants on their own objects, but those grants exclude
`@` descendants and, for writes, `~` descendants. Grant managers and suitably
scoped delegates can issue grants including these protected paths. This can
allow a script to write an otherwise wizard-restricted property without giving
personas write access. An `_` prefix alone does not prevent a persona from
writing its own property. An explicit grant does not authorize onward granting.
Lua registered-name matching still requires baseline access to `/_reg`;
a narrow grant to that directory does not authorize unfiltered registrations.

The Lua pronoun service is a narrow exception to direct property reads. For
any available non-USER object it can use that object's `gender`, `sex`, and
five `/%s`, `/%o`, `/%p`, `/%a`, `/%r` overrides, plus the private global
`/_pronoun_defaults`. It exposes the resulting pronoun or substitution, not
general access to those properties. This deliberately allows callers to infer
pronoun information even when an override is not directly readable. The
object name comes from the object itself; a `/%n` property is never used.

### Grantable capabilities

**Direction:** Use explicit, grantable and revocable capabilities for new
permissions and where legacy compatibility is not required. Grants may apply
to personas or other appropriate principals; the authorization service
decides whether a principal has a capability for the action and context.
The capability definition specifies which scope types can be granted for it;
not every capability necessarily supports every scope. Intended scope types
include system-wide, a particular object, objects owned by a particular
group, and an area or zone. Zone semantics and compatibility are deferred;
zone-scoped grants must not be treated as supported before those rules are
defined. Exact target matching and area/zone inheritance still need
definition. In particular, a grant to a group is distinct from a grant
scoped to group-owned objects. Granting a capability to an object does not
itself make that object the effective principal of code executing on its
behalf.

Possessing a capability does not automatically permit granting it to someone
else. Granting and revoking require separate, appropriately scoped authority,
and those operations are themselves authorized. One expected use is allowing
trusted writers to publish revisions eligible for caller-context or
exit-owner execution.

**Implemented for property grants:** Grant managers can delegate issuance and
revocation within an exact path or subtree, operation, target object/type/global/invoker
scope, and recipient object/type/public/any scope. The delegation explicitly
includes or excludes wizard-restricted paths. Delegates may revoke any grant
within that scope, including another issuer's grant; they cannot re-delegate
without independent grant-management authority. Delegation confers neither
property access nor unrelated administrative powers. Revoking it leaves
issued grants active. Object, type, and global delegations do not include
invoker-scoped grants.

Managers can search property-grant and delegation history by issuer UUID,
including revoked grants and deleted issuers. History records grant and
revocation snapshots; a revocation caused by an ownership transfer or deletion
may lack a recorded actor. Retention and broader audit policy remain open.

**Implemented:** Grant managers can configure additive, live defaults by
principal type for capabilities, by target type for object policies, and by
target type for property access. They apply to existing and future objects and
are checked per operation. Individual objects cannot override a default.
Property defaults can name a recipient object or type, or be public, with
independent read/write, path, subtree, and protected-path scopes. Script
property operations match both the script and its effective principal.
Named property recipients lose their defaults on ownership transfer or
deletion; property default changes are included in the existing issuer audit.
Delegating management of type defaults is not implemented.
Library approval, invoker approval, and registration environment trust remain
individual-object decisions and are excluded from type defaults.
Property grants target named objects or the invoking persona; type defaults
are a separate source of authority. Ownership transfer of a target or named recipient revokes affected
grants and object-specific delegations; transferring the delegate revokes their
delegations. Transferring an invoker-granted script revokes its grants.
Deletion also removes affected grants.

The experimental capability check uses current grants, object policies, mapped
flag effects, and object ownership. A policy attached to an object can permit
one named principal or all eligible principals to use an object-scoped
capability. It does not grant that capability to the object as a principal.
Object policy management is distinct from possession of the capability.
Revoking a grant removes that source of authority; it does not necessarily
deny an action that another grant or compatibility rule permits. Applying
checks to future running processes, and the interactions among grants,
denials and general policy precedence, still need explicit
rules. Capability storage and administration exist, and Lua library approval
and delegated script-publishing eligibility are enforced as described below.

**Remote-look policy prototype:** Shared object-policy rules and live type
defaults supply a per-object `inherit`/`allow`/`deny` setting. An authorization
decision for local containers explores a
restriction distinct from additive grants. Container denial overrides an
ordinary relationship-read grant, but controllers and unquelled wizards
can bypass it. A target or container can opt an object into remote looks;
details are allowed by default. This check is not yet used by `look`, Lua,
or a description method and does not itself authorize those operations.
The [user guide](user/capabilities.md#remote-look-policy-prototype) describes
scope, administration, and transfer behavior. It does not establish a general
precedence rule for other permissions, MPI macros, or environment properties.
Future consumers must coordinate the check with relevant policy, ownership,
activity and location changes and recheck it before disclosure; the current
prototype alone does not provide a complete invocation or consistency boundary.
Lua envprop and inherited MPI description reads use a separate shared
source-eligibility and consumer-acceptance gate, not ordinary direct
property-read authority. See [policy gates](policy-gates.md) for their
management, audit, and precedence. Description property execution enforces
the separate `mpi.property` gate; property macro execution is not implemented.

Store principal and object-scope references using stable object UUIDs, not
reusable dbrefs. Recycling a referenced object must never transfer a grant to
the new holder of its dbref, or turn a missing object scope into a broader
scope. Personas may see grants on themselves and on objects they own. For a
group-owned object, the group's owning persona and members authorized by
group policy may see its grants. Someone authorized to grant a capability
may check whether an object has that capability; this need not reveal
unrelated grants.

The experimental [`@capability`](builtin-commands.md#capability) command
distinguishes granting, revoking, listing direct grants, and checking
effective permissions. The command asks the authorization interface about
each action; the experimental implementation passes capability, activity,
ownership, membership, and WIZARD facts to jCasbin. The rules, not the command
or the SQL fact lookup, decide access. They default to deny and include
separate policies for each catalogued capability's effective check; adding a
capability also requires a policy for it. Fact lookup errors propagate rather
than granting access.

The system-wide `grant.manage` capability is independent of the capability
being granted. As a temporary bootstrap, an active persona with the legacy
WIZARD flag also manages grants.
`grant.view` grants visibility to current members of a specified group for
that group's owned objects. Group role strings do not confer this permission.
Other group authorization, grant-history visibility, and future
context-sensitive check rules remain open.

jCasbin's current INFO logging includes authorization request identifiers and
the capability and relationship facts supplied to its rules. Treat server logs
as sensitive; this diagnostic logging is not a complete grant audit.

General capability audit records changes to principal grants, object policies,
type defaults, and capability-affecting flags, including WIZARD and QUELL.
Snapshots retain stable issuer and actor UUIDs where known, including after
persona deletion. Automatic changes and migration baselines may lack actor
or issuer attribution; baselines are not historical grant events. Grant
managers can search by issuer, actor, capability, or referenced object.
Capability checks and changes in effective permission caused by ownership,
membership, or activity are not recorded as grant events. Property grants
have a separate history described above. No automatic history retention limit
is implemented; broader logging, retention, and privacy policy remain open.

## Server-managed execution context

**Direction:** Processes, events, and script/method calls have context held by
the server, outside user-supplied code. JavaScript and MPI share this context
and may call each other without losing the relevant identities or acquiring
authority merely by changing language.

The context needs to distinguish at least:

- **Invoker:** the persona or process that caused the request.
- **Effective principal:** whose permissions are evaluated for this execution.
- **Script or executing code:** its identity and owner.
- **Trigger:** the exit or other object that initiated the work, if any.
- **Receiver and method:** for an object method call.
- **Origin and request relationship:** trusted facts needed for locality and
  request-scoped checks, as applicable.

### Script and exit authority

**Implemented:** A script runs with its object's owner as the effective
principal by default. An exit controller can instead select its exit owner.
That mode requires a revision explicitly published for delegated execution
by someone with both normal publication permission and
`script.publish_delegated` for the script. WIZARDs need that capability too.
Ordinary publication creates an ineligible revision, and an ineligible
revision on an exit-owner exit is unavailable rather than falling back.
Removing the publisher's capability does not revoke already-published
eligibility. Invoker mode selects the invoking persona and requires separate
script and exit approval, described below. Transferring an exit resets its
mode to script-owner; an already-running execution retains its selected
principal, but invoker-mode executions lose authorization if the mode changes.
See [commands](builtin-commands.md#program).
The revision retains its publisher UUID, but publication and exit-mode changes
are not recorded in the capability grant history.
The initiating persona remains distinct from the effective principal, and
every world operation still goes through the normal authorization API.

For example, an area owner who owns an exit can choose exit-owner authority
for a trusted command that changes the area, without treating the visiting
persona as the area owner. An ordinary script cannot obtain that authority
merely because someone links it to an exit. The exit owner's authority is
not necessarily the area's or zone's owner.

Execution can combine the selected principal with narrowly scoped
additional authority over the server-identified invoker, without conferring
the invoker's general authority. For example, a rename script could be
authorized to rename the invoker and maintain a protected last-rename time,
while implementing a site-specific cooldown. The server must still enforce
fundamental name validity and uniqueness. To make the cooldown reliable,
other rename paths must not bypass it, and checking the cooldown, renaming and
recording the time require an atomic operation or equivalent coordination.
Script trust and the precise authority model need further design. A property
grant to a script trusts that script object and its future published
revisions until the grant is revoked, rather than requiring approval of each
revision. Approved Lua libraries share the top-level script's grants. This
also makes control of script editing, publication and library approval
significant.

The effective principal selected when an execution starts remains the same
for that execution, including while suspended. Changing the owner of the
script, exit, or another triggering object must not silently switch an
already-running execution to the new owner. A separately authorized nested
invocation may have its own principal without changing its caller's.

The principal is fixed, not a snapshot of all permissions: each operation
uses current policy and current object ownership. Revoked access can therefore
fail mid-run, and newly granted access can become available mid-run. If an
object changes from group A to group B, a running process acting as group A
does not become group B and may lose access to that object. If its selected
principal is no longer valid, it must not silently adopt a different principal.

A group-owned script or exit selects the group as principal when using owner
authority. Group permissions govern operations on group-owned objects; the
group does not automatically inherit the individual privileges of its members
or the invoking persona. Access to other objects and public services still
depends on the applicable policy.

Module imports and nested calls must not bypass these boundaries. In
particular, importing a library must not make an untrusted author's code run
under someone else's authority. The experimental Lua loader permits the
effective principal's libraries or explicitly approved scripts in owner modes;
invoker mode requires both approvals for every library, including nested
imports. See [Lua](user/lua.md#libraries). Approval trusts future writers and
revisions of the whole script until it is revoked or ownership changes. Trust
and invocation checks for other module graphs, explicit calls, callbacks,
and language bridges need further design. This is not a commitment to
reproduce legacy SETUID/HARDUID flag behavior.

#### Invoker authority and wizard execution

**Implemented strategy:** Treat a wizard persona much like a Unix
root account: administrators should use mortal personas for ordinary work and
reserve wizard authority for operations that actually need it. Provide narrow
server-enforced grants for ordinary workflows rather than giving a mortal a
program that runs with wizard-derived authority. If a workflow seems to need
that authority, identify the missing operation and design an appropriately
scoped grant instead. Grants are additive and can themselves be powerful;
granting broad administrative capabilities is not least privilege merely
because they are not derived from WIZARD.

Invoker execution mode uses the invoking persona as the
effective principal. This is not safe merely because the invoker is a mortal:
the program can exercise that persona's permissions. It requires both:

1. The public `script.invoker_allowed` object policy on the script, managed by
   grant managers or personas holding `script.approve_invoker` for it.
2. Explicit selection of invoker mode on each exit, by a grant manager or a
   persona holding `exit.manage_invoker` for that exit.

This approval is separate from the existing revision-level eligibility for
exit-owner execution and from library approval. Approval trusts the people
who can edit and publish future revisions, not just the current author. For
Lua invoker executions, every library, including one owned by the invoker, must
have both library approval and invoker-execution approval. Apply this to
transitive imports too. Libraries execute in the importing execution's
environment with its effective authority and script grants; a library's owner
does not supply additional authority. The library and importing code can
affect one another in that environment, so Lua-level separation is not an
authority boundary. People who can approve, edit, publish, or redirect shared
libraries, including global libraries, must be trusted accordingly.

Suppress wizard-derived authority in script-owner and exit-owner modes, even
when the selected owner is a wizard and the program has W set. For invoker
mode, wizard-derived authority is available only when:

- The invoker is an unquelled wizard.
- The top-level script is wizard-owned and has the program W bit set.
- Every library used by the execution is wizard-owned, has W set, and passes
  the required library and invoker approvals.

The program W bit is an opt-in gate, not a source of wizard authority; only
an authorized wizard may enable it. In an otherwise permitted invocation
without wizard eligibility, suppress wizard-derived authority as if the
principal were quelled, without changing the persona's actual QUELL flag.
Independent principal and script grants still apply. In particular, a
wizard-owned W program invoked by a mortal does not run as a wizard. A
wizard can run a W-enabled administrative program such as `lsedit` with
wizard authority through an approved invoker-mode exit.

If a wizard-authority execution attempts to import a library that does not
meet the wizard requirements, reject the import rather than letting it run
with wizard authority or silently changing the execution's principal. More
generally, when the script no longer supports an exit's selected mode, leave
the exit linked and its mode unchanged, but fail the invocation with an
actionable error; do not silently fall back to another mode. A missing program
W bit alone suppresses wizard authority and does not make an otherwise
approved invoker-mode invocation unavailable.

On any script ownership transfer, remove its library and invoker approvals;
on exit ownership transfer, reset its authority mode. Do not automatically
unlink or reset other exits pointing at a transferred script: invoker-mode
invocations fail until the script obtains the necessary approval again.
Preserve a program's W bit on a wizard-to-wizard transfer, but clear it on
transfer to a non-wizard so it cannot become effective again through a later
transfer. These are separate decisions: even a wizard-to-wizard transfer
removes library and invoker approvals.

The server checks required invoker and library approvals and wizard
eligibility before world operations, on interactive input, and before
successful completion. Once a loss is observed, the execution cannot regain
authority even if approval is restored. This includes libraries whose
initialization was attempted: they may have modified shared Lua state before
failing. Checks are coordinated with in-game authorization changes; they
cannot undo already committed operations or immediately interrupt blocked
host work. Wizard eligibility is fixed at invocation: adding W later does
not elevate a running execution. A wizard-owned script or library means one
owned by a PERSONA with WIZARD, not a GROUP; losing that owner flag makes a
wizard execution ineligible.

Details of group permissions and authority for scheduled jobs remain open.
An initial context, authorized property-read path, GraalJS runtime
and in-process Lua experiment exist. Single-script exit invocation is open
to active personas; nested delegation is not implemented. See
[execution](execution.md).

## Object methods and request-scoped relationships

**Implemented slice:** `look` calls an internal fixed built-in
`describe` method. It validates an active persona and account, restricts the
receiver to that persona, the current room, an object directly in the room
or carried by the persona, or an authorized child of a local container, and
checks the existing `look` policy before reading `/_/de`, `/_/rde`,
or a selected detail in an approved namespace. For contained objects and
details on local personas and things, it also checks and rechecks the
remote-look gate; current-room details do not use that gate. This intentional
disclosure does not grant direct property access
or permit arbitrary property paths. A restricted MPI evaluator uses the
receiver's persona or group owner, or the persona receiver itself, without
wizard-derived authority; it exposes selected internal functions, buffered
output, requester/receiver identity, and
authorized property reads. Property decisions include grants to the receiver,
and are rechecked before output is returned. The `look`
policy remains permissive; there is no general method-call grant model yet.
See [object methods](objectmethods.md#implemented-first-slice-local-describe)
for the contract and next steps.

**Direction:** A request for another object's information, such as `look` or
`cinfo` (similar to a finger operation), can invoke a method with its own
server-managed execution context. For descriptions, the receiver owner's
ordinary authority applies, with grants to the receiver; a persona uses its
own authority rather than its USER account. WIZARD-derived authority is
excluded from descriptions and similar event execution, without a blessing
mechanism; explicitly grant needed capabilities instead. The caller must be
authorized to invoke the method, and the method must not transfer its
authority to the caller. This is future design, not a change to current exit
invoker-mode execution.

A request-scoped relationship is **separate from physical locality and
visibility**. While responding, the receiver may need narrowly scoped access
to certain requester attributes, such as species or gender, that normally
require being local. This relationship must not imply access to the
requester's location: revealing a remote `cinfo` requester's location is an
explicitly undesirable existing behavior. The intended relationship permits
selected calls to methods on the requester, not blanket access to requester
properties or authority. The site defines defaults and runtime extensions;
individuals may allow or restrict their own method access relative to the
defaults, subject to site-wide constraints. Fine-grained policies, nested
calls, and precedence need implementation design.

Future descriptions may perform individually authorized side effects; completed
effects survive a later failure. The implemented `{print:...}` response buffer
is separate from notifications and is discarded on description failure.
Limits and the operations available by default remain open. See
[executable descriptions](objectmethods.md#direction-for-executable-descriptions)
for identity, live authorization, output, and macro-trust decisions.

## Locality, zones, and event interception

**Direction:** Locality and the ability to see another object matter to some
checks; the acting object is often, but not always, a persona. The server
should supply trusted origin information and evaluate location and visibility
from authoritative world state rather than accept claims from user code.
The precise rules for locality, visibility, inheritance, and non-persona
actors remain to be designed.

One desired exception is allowing code triggered by an object owned by the
owner of the target's zone to read selected information about that target,
such as species, gender, or idle time, that would otherwise require
locality. This is a separate relationship and should be scoped by action and
attribute, not an automatic grant to every script merely because an
attacker can trigger a zone-owned exit. Zone determination, ownership,
inheritance, allowed attributes, and delegation are open design questions.

Room listeners should receive public room messages, not whispers or private
conversations. Exit priority and built-in interception are modeled with
`exit.dispatch_priority` and `exit.override_builtin` capabilities, not MUCKER
level bits. An exact built-in name or explicit alias can be intercepted only
when the built-in permits it and the matching exit has `exit.override_builtin`.
Protected built-ins also reserve their prefixes. For an eligible built-in,
an exact exit-name or alias match takes precedence over a prefix-only built-in
match without needing that capability. This precedence does not grant
authority to inspect or disclose the command's contents. Permission to
intercept a command is distinct from permission to observe its contents. See
[messaging](messaging.md).

## Flags, locks, and blocking

**Direction:** New permissions should use grantable capabilities instead of
adding flags. The server-maintained `capability_flag_effects` map associates a
flag and object type with principal or public-object capability effects.
Unmapped behavior such as ABODE's automatic parent selection remains separate.
Which legacy behaviors should survive remains open. A flag by itself is not a
complete authorization grant.

Lock expressions are intended to be reimplemented primarily for game and
roleplay restrictions rather than as a replacement for core security policy.
Their legacy behavior and proposed implementation are described in
[lock expressions](locks.md). Compatibility, evaluation context and the
precise boundary between locks and authorization remain open; the starter
implements neither.

Blocking and banning need a coherent design rather than separate MUF-managed
lists for each function. Desired cases include preventing a persona from
entering rooms or zones, or sending messages to personas and their objects.
Scope, administration, precedence, inheritance, interactions with group
conversations, exceptions, and what information a blocked party can infer
are undecided. The related presence permissions are covered in
[messaging](messaging.md).

## Policy-enforcement logging

**Direction:** Consider command and messaging logging for policy-enforcement
review. The current MUCK uses log files that require operating-system access;
TinyMIRE needs a considered way for authorized reviewers to access relevant
records without treating general OS access as the only review interface.

What is logged is not yet decided. Private messages, identity and alternate
relationships, and presence data are sensitive: access controls, purpose,
retention, redaction, audit of access, and safeguards against unauthorized
disclosure must be designed before implementation. Logging should not be
assumed to mean blanket recording of every private message.

A newly committed IP block emits the `AUTH_IP_BLOCK ip=<address>` Java logging
message for possible fail2ban integration. It contains neither passwords nor
untrusted text. OS-level blocking is not configured by the server; log
retention, access controls, and a complete audit design remain open.

## Initial review scenarios

These are test cases for a future model, not already enforced rules:

1. A user selects an active persona without revealing their other personas.
2. A group member modifies a group-owned object only when their role permits it.
3. An exit-invoked script uses its specified invoker or author authority,
   including across JavaScript/MPI calls, without forging either identity.
4. A description method reads a permitted requester attribute but cannot
   discover a remote requester's location or act with the requester's powers.
5. Zone-owner code gets only the explicitly granted target attributes.
6. A room listener observes public speech but not a whisper or private DM.
7. Deactivation or ownership changes take effect according to defined
   session and transaction rules, including already-running work.
8. A room or zone restriction and a messaging block apply to their intended
   scopes without inadvertently revealing private information.
9. A flag or lock affects only the behaviors explicitly assigned to it,
   without bypassing core authorization.

Open questions include administrator authority, group roles and delegation,
policy persistence and administration, script identity and sandboxing,
attribute disclosure, revocation of running work, audit/privacy tradeoffs,
and failure behavior. These need decisions before authorization is exposed to
players or privileged scripts.

## Security implementation status and pending work

This section tracks what has been nailed down versus what remains permissive,
unimplemented, or handled outside the shared authorization interface. Update it
when tightening existing features or adding new systems that need policy review.

### Implemented / enforced areas

- **Authentication and login abuse:** `USER` and legacy `PERSONA` bcrypt/Argon2id
  verification, per-IP failure blocks, and per-IP/persona locks.
- **Core authorization & capabilities:** `WorldAuthorization` / jCasbin policy
  evaluation, `@capability` grants, object policies, live type defaults,
  capability audit history, and `grant.manage` / `grant.view` / `policy.manage`.
- **Property access & gates:** Prefix-based read/write rules, property grants,
  invoker-scoped script grants, delegations, issuer audit, `envprop` and
  `mpi.property` policy gates.
- **Building, flags, searches, and ownership:** `@name`, `@chown`, mapped
  flags (`WIZARD`, `QUELL`, `BUILDER`, `DARK`, `LINK_OK`, `ABODE`, `JUMP_OK`),
  and visibility-filtered `@find` / `@owned` / `@contents` / `@entrances`.
- **Script, library, and exit authority:** `SCRIPT_OWNER`, `EXIT_OWNER`, and
  `INVOKER` modes, `script.publish_delegated`, `script.approved_library`,
  `script.invoker_allowed`, `exit.manage_invoker`, program `W` suppression, and
  re-checks during execution.
- **Object-information visibility & `DARK`:** `ObjectInformation` matrix for
  Lua, `inventory`, `@exits`, and `look`, plus `allowsRemoteLook` and
  `ObjectMethods` local `describe` MPI restrictions.

### Remaining permissive actions and pending systems

- **Base actions still hardcoded to `"any"` or `"active"` in `DatabaseAuthorization`:**
  `"look"`, `"move"`, `"examine"`, `"send_room_message"`,
  `"receive_room_message"`, `"notify"`, and `"receive_notification"` all use
  `"any"` (not even requiring `active` or `targetValid`), and `"invoke_script"`
  uses `"active"`. Callers in `DatabaseWorld` (`roomAudience`, `goHome`,
  `authorizeNotification`, `move`) and `ObjectExamination.examine` still invoke
  the no-`Connection` `allows(actor, target, action)` overload, which passes all
  `false` facts and only succeeds because `"any"` ignores facts. Tightening
  these actions requires passing `Connection` at those call sites.
- **Movement and `@lock` expressions:** `go <exit>`, `home`, and script exit
  invocation have no lock evaluation, room entry restrictions, or bans; `@lock`
  parsing, storage, and evaluation are not implemented.
- **Messaging, notifications, and presence:** `say`, `pose`, `home`
  announcements, and internal notifications have no blocking/ignoring, `HAVEN`
  enforcement, whisper/DM privacy boundaries, or presence controls.
- **`look` and `examine` base policies:** Local `look` layers `DARK`,
  `allowsRemoteLook`, and property/MPI gates on top, but the base `"look"` and
  `"examine"` actions remain `"any"`.
- **Unmapped legacy flags and zones:** `STICKY`, `CHOWN_OK`, `HAVEN`, `MUCKER`,
  and `ZONE` are accepted by `@set` but have no enforced permission semantics,
  and zone-scoped grants/inheritance are deferred.
- **General object methods:** Only the fixed built-in `describe` method exists;
  general method-call, binding, and receiver-authority grant policies are not
  implemented.
- **Network and wizard login protections:** Plaintext Telnet is still allowed
  for all accounts (including wizards), and `@ip` access-list management and
  plaintext wizard-password invalidation are not implemented.

### Built-ins and helpers with local or bypass security decisions

Built-ins should route authorization through shared, permission-checked APIs
rather than inventing ad hoc checks or privileged shortcuts. Known exceptions
and workarounds to review:

- **`ObjectExamination.examine`:** Calls the no-`Connection` `"examine"` check
  (`"any"`), then branches locally on `ObjectInformation.controls`
  (`flag.ordinary`) to decide between full details/properties and
  `Owner: <name>`. For uncontrolled objects, any active persona can resolve a
  remote non-`USER` `#dbref` or `#UUID` and read its owner without locality or
  `object.read_identity`.
- **`ObjectExamination.playerName` (`*name` lookup):** Checks `WIZARD` and
  `!QUELL` flags directly in SQL instead of asking `WorldAuthorization`.
- **`RegistrationLookup` (`$name`, `$#<group>:name`, `/_reg` trust):** Checks
  `group_members` and `WIZARD` / `!QUELL` flags directly in SQL, and reads
  `/_reg` entries without per-property `read_property` checks after source/group
  trust checks.
- **`RegistrationCommand` (global `@register` listing):** Skips
  `allowsProperty` checks when listing the global `/_reg` directory (`!global`
  guard).
- **`Building.dig` without a parent:** Skips the `"create_room"` (`room.parent`)
  authorization check when falling back to the nearest `ABODE` ancestor or
  `global_room_id`.
- **`PronounService` (intentional narrow exception):** Reads `gender`, `sex`,
  `/%s`, `/%o`, `/%p`, `/%a`, `/%r`, and `/_pronoun_defaults` without requiring
  direct property-read permission on those properties.
