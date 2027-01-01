# Capabilities and property grants

This guide is for people building and administering a TinyMIRE world. It
describes the permissions currently available through `@capability`, how to
grant and inspect them, and how to review changes. For the complete command
reference, see [built-in commands](../builtin-commands.md#capability).

## The basic idea

A **capability** is permission for a particular kind of action, sometimes
limited to a particular target. A **principal** is the persona, group, or
other object whose authority is being checked. The **target** is the object
the action concerns. For example, a persona might have permission to publish
one particular script for delegated execution.

Property grants are related but separate: they grant `read` or `write` access
to specific property paths. Delegations let someone issue or revoke certain
property grants; they do not themselves give access to those properties.

Permissions are **additive**. A direct grant, an object policy, a type default,
a mapped flag, control of an object, or wizard authority may independently
allow an action. Revoking one source does not deny access supplied by another.
Actions can also have separate requirements: permission to create an exit,
for example, does not by itself permit linking it to someone else's room.

An unquelled active WIZARD or a persona with global `grant.manage` is a
**grant manager**. Managers can administer principal grants and defaults
system-wide. Holding a capability does not normally let you grant it to
someone else. `script.approve_library` and scoped property delegations are
specific exceptions described below. An object controller can also manage
some object policies and ordinary property grants.

For these checks a persona controls itself, its own objects, and objects
owned by a group it owns. The group itself also controls its objects; other
group members do not automatically control them. An unquelled WIZARD controls
all objects.

QUELL suppresses wizard-derived authority, but does not suppress independent
grants. A quelled wizard can unset their own QUELL flag. In this guide,
“wizard” means an active, unquelled WIZARD unless otherwise stated.

## Requester-name policy

Room descriptions can use `{name:me}` for the requester. A persona controls
its own request-relationship permission:

```text
@capability #requestname me
@capability #requestname me=inherit
@capability #requestname me=allow
@capability #requestname me=deny
```

`inherit` follows the live site default, initially `allow`. Grant managers
can inspect or change that default:

```text
@capability #requestdefault name
@capability #requestdefault name=allow
@capability #requestdefault name=deny
```

An explicit persona choice overrides the default. Denying the relationship
permission does not remove independent identity access: the requester is
local to the receiver in the current description slice, so its
name can still be readable under the existing locality policy. These settings
are separate from additive capability grants and their audit history.

## Remote-look policy prototype

The `look` command uses this policy for details on a local persona or thing
and for looking at their directly contained objects. A Lua API for remote
look is not implemented.

```text
@capability #remotelook <object>
@capability #remotelook <object>=inherit
@capability #remotelook <object>=allow
@capability #remotelook <object>=deny
@capability #policy <object>=look.remote [inherit|allow|deny]
@capability #policydefault <object-type>=look.remote [inherit|allow|deny]
```

An object controller, grant manager, unquelled wizard, or persona with
`policy.manage` scoped to the object may inspect or change its setting.
Only a grant manager or unquelled wizard can list type defaults by type or
change them. Object inspection can also show defaults relevant to that object.
`#policy` and `#remotelook` manage the same rule; omit the effect to inspect
it. `inherit` removes that rule, exposing the live type default; removing
the type default exposes the built-in fallback. Type defaults apply to both
container and target roles and are not environment inheritance.

The policy applies to in-world objects other than groups. For a container
directly in the viewer's room or carried by the viewer, `deny` rejects
detail inspection even if another object has `allow` or the viewer has a
relationship-read grant. A container controller or unquelled wizard bypasses
that restriction. Otherwise `inherit` permits details but requires `allow`
on the container or directly contained target object; `allow` permits both.
A target object's `deny` does not veto an allowing container: its setting
applies when it is itself the container. These rules use the effective
object setting after resolving the type default.

For example, `@capability #remotelook me=deny` blocks other ordinary viewers
from looking at details on your persona. With no object rule or type default,
local viewers may look at those details by default. This is separate from
their ability to read the underlying properties; a controller or unquelled
wizard still bypasses the remote-look denial. There is no per-detail setting.
Looking at a detail on the current room does not use this gate.

The check requires an active persona and, for an object target, verifies
that the target is directly in the container. It does not grant direct
property, general identity, or relationship access. An ownership transfer resets
an explicit `allow` but keeps `deny`; any type default still applies.
Existing legacy properties do not change this setting; import and
compatibility mapping remain future work. Changes are recorded in the
capability audit under `policy:look.remote`; migration creates baseline
records without reconstructing the prototype's earlier history.

## Environment-property gate rules

These rules govern Lua `prop_env` and inherited MPI property reads in room
descriptions. They are separate from ordinary property-read permissions:
an envprop result does not grant direct reads, and an ordinary read grant,
script grant, type default, or wizard authority alone does not grant envprop
access. Existing lookups that relied on those grants can therefore change
when these gates are enabled.

```text
@capability #gatecreate envprop=<kind> <authority> <consumer> <source> <exact|tree> <path> <effect>
@capability #gatelist <object>[=<offset>]
@capability #gaterevoke <rule-id>
```

Selectors are `*`, `object:<target>`, or `owner:<persona-or-group>`.
Use single-token targets such as `object:#42` or `owner:me`. An owner
selector covers that owner and objects currently owned by them; group
ownership is distinct from membership. `exact` selects one path and `tree`
selects its component-bounded subtree. Paths are case-insensitive; `/` is
valid only as a tree. The same kind, authority, selectors, and path/scope
identify one rule: creating it again changes its effect.

| Kind | Authority | Meaning | Permitted effects |
| --- | --- | --- | --- |
| `publish` | `site` | Site opens or closes paths to source-owner publication; both selectors must be `*`. | `allow`, `deny` |
| `source` | `site` or `source` | Site or source manager approves or rejects a source for a consumer. Source authority requires a non-`*` source. | `allow`, `deny` |
| `accept` | `site` or `consumer` | Site or consumer manager accepts or rejects a source. Consumer authority requires a non-`*` consumer. | `allow`, `deny`; site may also use `mandatory_allow` |

For example:

```text
@capability #gatecreate envprop=publish site * * tree /_userenv allow
@capability #gatecreate envprop=source source * owner:me tree /_userenv/weather allow
@capability #gatecreate envprop=accept consumer object:me object:#42 tree /_userenv/weather deny
@capability #gatelist me
@capability #gaterevoke <rule-id>
```

Only a grant manager or unquelled wizard manages site rules, including
mandatory acceptance. A source or consumer controller, or a persona with
`policy.manage` scoped to that selector, can manage the corresponding
source- or consumer-authority rule. Managing rules is separate from changing
properties or granting capabilities. A source-authority `allow` must fit
entirely within a site `publish` allow and must not overlap a site `publish`
deny, even at a descendant of a requested tree. The site may later change
these openings. Source managers cannot
approve a path with an `@` component, although `~` components are allowed.
An allowed tree can contain `@` descendants, which lookup cannot authorize
merely from that owner rule. The lookup rechecks the site opening
for the candidate path, so later closing it immediately affects publication.

Each candidate must pass both source eligibility and consumer acceptance:

- A source owned by the execution principal, the principal itself, or a
  group-owned source whose group is owned by that principal is eligible by
  default, except for paths with an `@` component. Group membership alone
  is not ownership.
- A matching site `source allow`, or a source-owner `source allow` on a
  currently opened path, makes that source eligible and accepted by default.
  A site `publish deny` closes owner publication, but does not itself block
  same-owner defaults or an independent site source approval.
- Any matching `source deny` defeats all source eligibility, including
  same-owner defaults and site approval. A consumer's `allow`, including
  `mandatory_allow`, cannot make an ineligible source eligible.
- Any matching ordinary consumer `deny` defeats ordinary acceptance,
  including its default. Site `mandatory_allow` overrides those consumer
  denials, but not a source denial.

`@` in any path component always requires a site source approval, even for
the source owner; source-owner publication cannot supply that approval.
These rules do not give a description WIZARD-derived authority.

`#gatelist` is available to an object's controller, a scoped policy manager,
or a grant manager. It lists potentially relevant direct, owner-scoped,
wildcard, and site-wide rules, including a group owner's consumer rules,
not an evaluated result or all live defaults.
`examine` shows up to five directly related gate rules to a controller. Both
views hide inaccessible identities and paths; site managers can see all
details. The returned rule ID is used to revoke a rule; revocation requires
authority over that rule. Grant managers can inspect changes through the
capability audit, including `#auditcap policy:envprop` and `#auditobject`.

Changing an object's owner removes positive rules that directly select it,
including mandatory acceptance, but preserves denials. Changing a group's
owner also removes positive rules selecting the group or its owned objects;
denials survive. No-op transfers do nothing. Live defaults and unrelated
rules may still apply, and a new owner may need to seek new approvals.
Changes, including transfer-driven revocations, are audited. Warnings during
ownership changes are not yet implemented.

Mandatory acceptance does not change nearest-first resolution. Lua uses the
server-selected execution principal, not the caller-chosen starting object,
as consumer. Scripts normally run as their owner; approved invoker-mode
execution instead selects the invoker. An MPI description matches rules for
both its receiver and the receiver-owner execution principal. If a principal
is a group, its owning persona's consumer rules also match, without granting
that persona's authority. These are server-selected identities; an MPI
property target does not select a different consumer.

## MPI execution gate rules

`mpi.macro` governs property macros and `mpi.property` governs direct
property execution. These are separate from each other and from `envprop`.
Their rules can be created, inspected, revoked, and audited now, but **MPI
functions do not enforce them yet**. They do not change current execution
or property-read behavior.

The commands, selectors, management authorities, case-insensitive paths,
and component-bounded scopes are the same as for envprop:

```text
@capability #gatecreate mpi.property=publish site * * tree /_shared allow
@capability #gatecreate mpi.property=source source * owner:me tree /_shared allow
@capability #gatecreate mpi.property=accept consumer object:me object:#42 tree /_shared allow
@capability #gatelist me
@capability #gaterevoke <rule-id>
```

For these execution policies, a consumer `object:` selector matches that
consuming object, not every object owned by it; use `owner:` for an owner's
objects. A group principal also matches its owning persona's `owner:` rules.
Site managers must open paths for owner-issued source allows; each policy
has its own openings. A live site closure disables owner publication on the
closed path. It does not remove a same-owner default or a separate site source
allow. For a cross-owner source, a source allow and a consumer allow are both
required; neither alone supplies the other. Any matching deny on either side
defeats allows on that side, including site allows. `mandatory_allow` is not
available for these execution policies.

The same-owner default includes `@` paths. Owners may also grant execution
on `@` paths when the site opens them, unlike envprop. Opening such paths
may allow protected information to be disclosed through execution, even
without general read access. Execution permission does not grant arbitrary
property reads or enumeration, but output and errors can reveal content or
its source. Applicable group ownership, transfers, audit, and redaction use
the gate rules described above. Audit filters are `policy:mpi.macro` and
`policy:mpi.property`.

### References and command notation

Examples use fictional dbrefs such as `#42`; replace them with objects in
your world. `me` means your persona and `here` your current room. Use
`examine` to identify objects; the same object matching rules apply to
`@capability`. A reference can also be a full object UUID prefixed with `#`,
such as `#01234567-89ab-cdef-0123-456789abcdef`. Property grant and delegation
IDs are instead passed as **bare UUIDs**, without `#`.

In the syntax below, `<...>` is a value to replace, `[=...]` is optional,
and `*` is the literal public recipient. Selectors inside a property-grant
argument are single tokens: use a dbref or UUID if an object's name contains
spaces. Grant and audit lists use zero-based offsets, normally returning up
to 50 entries; follow the displayed continuation offset for the next page.

## Inspecting an object's permissions

```text
@capability #inspect <object>
@capability #inspect <object>=capability [offset]
@capability #inspect <object>=property [offset]
@capability #inspect <object>=gate [offset]
```

For example, `@capability #inspect #42` shows an overview;
`@capability #inspect #42=property 50` continues the property section.
The overview shows the first five stored entries in each section. A selected
section shows up to 50, starting at its zero-based offset. Follow each
section's continuation message; gate offsets count gate rules, not the
separately displayed policy and default descriptions.

The view covers principal and object capability grants, mapped flags,
capability type defaults, property grants and delegations, property type
defaults, remote-look settings, and envprop and MPI execution gate rules and
defaults. `direct`
means a rule names the object, or a displayed flag is set on it. `indirect`
means a scope, type, wildcard, or current ownership relationship may include
it. For example, a group-scoped grant is indirect for an object currently
owned by that group. A group principal may also match its owner's envprop
consumer rules. Changing ownership or a type default changes what the next
inspection shows.

The listing is **not an access decision**. It does not evaluate a particular
principal, operation, path, source, receiver, or execution context, and
matching entries need not apply to every operation. It omits arbitrary other
principals' global capability grants unless the viewer is a grant manager;
your own global grants are included. Wizard authority, ownership and group
membership, activity, and other operation-specific requirements may also
matter. Use `#check` for a capability decision with a principal and optional
target; it does not check property access or envprop gates.

An object controller or grant manager can use `#inspect`. A scoped
`policy.manage` or group `grant.view` grant alone does not give access to
this combined view; the narrower `#gatelist` and `#list` commands have their
own visibility rules. Inaccessible identities and property paths are shown
as `(hidden)`; grant managers can see their details. Requester-name policy is
shown only to that persona or a grant manager. Applicable type-default
details may appear here even though listing defaults by type is reserved to
grant managers. A controller's `examine` also shows a short selection of
direct capability, property, and policy rules; use `#inspect` for more.

## Principal capabilities

A direct grant attaches a capability to a principal:

```text
@capability #catalog
@capability #grant <principal>=<capability> <scope>
@capability #revoke <principal>=<capability> <scope>
@capability #list <principal>[=<offset>]
@capability #check <principal>=<capability> [<target>]
```

Only a grant manager may grant or revoke direct capabilities. `#catalog` is
available to active personas. A persona can list and check itself, objects it
controls, and objects owned by groups it owns; current group members with the
appropriate `grant.view` can also inspect that group's objects. A manager can
inspect any principal.

The allowed scopes depend on the capability:

| Scope | Meaning |
| --- | --- |
| `global` | Applies without restricting the target. |
| `object:<object>` | Applies to that one target object. |
| `group:<group>` | Applies to objects currently owned by that group. It does not grant the capability to group members. |

Zone scopes are not implemented. A group used as the **principal** is
different from `group:<group>` used as the **scope**. A capability granted to
a group does not automatically grant it to its individual members.

For example, a manager can allow Explorer to create objects:

```text
@capability #grant Explorer=build.create global
@capability #list Explorer
@capability #check Explorer=build.create
@capability #revoke Explorer=build.create global
```

To authorize publication of just script `#42`:

```text
@capability #grant Explorer=script.publish_delegated object:#42
@capability #check Explorer=script.publish_delegated #42
@capability #revoke Explorer=script.publish_delegated object:#42
```

`#list` shows only direct principal grants, not every source of authority.
`#check` evaluates applicable capability sources and current authorization
rules. Without a target it checks only global authority, so a negative result
does not rule out a scoped grant. A positive capability check does not
guarantee that all other requirements of an action are met. Property access
is separate and cannot be tested with `#check`.

## Object policies

For an object-scoped capability, a policy on the **target** can permit a
named principal or all eligible principals (`*`). This is distinct from a
direct grant on the principal:

```text
@capability #objectgrant <target>=<capability> <principal|*>
@capability #objectrevoke <target>=<capability> <principal|*>
@capability #objectlist <target>[=<offset>]
```

Grant managers can manage object policies. Controllers can manage only
owner-manageable policies, identified in the catalog below. A persona with
`script.approve_library` for a script can also manage that script's library
approval. These permissions do not allow granting unrelated capabilities.
Object-policy listings follow the same visibility rules as `#list` and show
explicit policies, not direct grants, defaults, or flag effects.

For example, the controller of room `#42` can let Explorer link an exit to
it, without allowing everyone to do so:

```text
@capability #objectgrant #42=exit.destination Explorer
@capability #objectlist #42
@capability #check Explorer=exit.destination #42
@capability #objectrevoke #42=exit.destination Explorer
```

Use `*` in place of `Explorer` to make the policy public. Public does not
remove other requirements, such as control of the exit being linked.

## Capability catalog

Run `@capability #catalog` for the installed catalog. The table describes
the currently implemented capabilities. “Manager” means a grant manager;
“controller” means a controller of the target. For object policies, the
capability must allow object scope.

| Capability | Where and how it is used | Allowed grants and administration |
| --- | --- | --- |
| `grant.manage` | Manage capability grants and defaults, property delegations, and grant history system-wide. This is broad administrative authority. | Principal `global`; manager only. An unquelled WIZARD also has it without a grant. |
| `policy.manage` | Manage object policy rules in scope, not type defaults or the governed operation itself. | Principal `global`, `object:<object>`, or `group:<group>`; manager only. |
| `grant.view` | A **current group member** may list and check grants on objects owned by that group. It does not grant control or membership. | PERSONA principal, `group:<group>`; manager only. |
| `build.create` | Create rooms, things, exits, actions, and scripts. Source, destination, and other command checks still apply. | Principal `global`; manager only. WIZARD and the PERSONA BUILDER flag also allow creation. |
| `script.publish_delegated` | Publish an eligible script revision using `@program #publish-delegated`, allowing an exit to select exit-owner authority. Normal publication permission is also required, even for a WIZARD. | Principal `global`, `object:<script>`, or `group:<group>`, or script object policy/default; manager only. |
| `script.approve_library` | Let a persona grant or revoke public library approval for scripts in scope. It does not itself approve a library. | PERSONA principal, `global`, `object:<script>`, or `group:<group>`; manager only. |
| `script.approved_library` | Approve a script as a Lua library. Invoker mode requires this even for a same-owner library. Approval is for the script object, not a particular revision. | Public `*` policy on an individual SCRIPT only; managed by a manager or a persona with `script.approve_library` for it. No type default or direct principal grant. |
| `script.approve_invoker` | Let a persona grant or revoke invoker-execution approval for scripts in scope. | PERSONA principal, `global`, `object:<script>`, or `group:<group>`; manager only. |
| `script.invoker_allowed` | Approve a script or Lua library to run with invoker authority. | Public `*` policy on an individual SCRIPT only; managed by a manager or a persona with `script.approve_invoker` for it. No type default or direct principal grant. |
| `exit.manage_invoker` | Let a persona select invoker mode for exits in scope. | PERSONA principal, `global`, `object:<exit>`, or `group:<group>`; manager only. |
| `registration.environment` | Trust registrations on an environment room or thing owned by someone else when matching registered names. Same-owner ancestors are eligible independently for ordinary matching; Lua library lookup has a separate context. | Public `*` policy on an individual ROOM or THING only; manager only. No type default or direct principal grant. |
| `exit.dispatch_priority` | Let an EXIT outrank ordinary matching exits during command dispatch, even from a more distant environment. | EXIT principal, `global`; manager only. |
| `exit.override_builtin` | Let an EXIT intercept the exact name or explicit alias of an eligible built-in. Protected built-ins remain protected. | EXIT principal, `global`; manager only. |
| `room.randomize_exit_ambiguity` | Randomly choose among otherwise tied matching exits in the same ROOM instead of reporting ambiguity. | ROOM principal, `global`; manager only. |
| `exit.accept_arguments` | Let an EXIT match trailing arguments. Script-linked exits accept arguments independently. | Public `*` policy on an EXIT or an EXIT type default; manager or exit controller for an individual policy. The EXIT HAVEN flag is another source. No direct principal grant. |
| `link.destination` | Permit a non-exit link to the target, such as a persona or thing's home or a room's drop-to. Other link rules still apply. | Principal `object:<target>` or target object policy/default; individual policy is owner-manageable. |
| `exit.destination` | Permit an exit link to the target. This does not make every stored destination executable. | Principal `object:<target>` or target object policy/default; individual policy is owner-manageable. |
| `room.parent` | Permit a newly created room to use the target ROOM as an explicit parent. Automatically selected parents follow separate rules. | Principal `object:<room>` or room object policy/default; individual policy is owner-manageable. |
| `teleport.destination` | Permit use of the target as a teleport destination, or as the source when moving a persona. Control and object-type restrictions still apply. | Principal `object:<target>` or target object policy/default; individual policy is owner-manageable. |
| `object.read_identity` | Read a target's name and type through Lua object information. | Principal `object:<target>` or target object policy/default; individual policy is owner-manageable. |
| `object.read_relationships` | Read a target's relationships and contents; on a container it also bypasses its hide-contents policy. | Principal `object:<target>` or target object policy/default; individual policy is owner-manageable. |
| `object.read_flags` | Read a target's flags through Lua object information. | Principal `object:<target>` or target object policy/default; individual policy is owner-manageable. |
| `object.hide_contents` | Hide contents and their locations from ordinary relationship reads; this is a restriction, not an ordinary read grant. | Public `*` policy on an individual ROOM, THING, or PERSONA; manager or controller. No type default or direct principal grant. |

Managers may also configure applicable principal and object-policy **type
defaults**, as described below. Capability-specific principal and target
types, allowed scopes, and public-only restrictions still apply. Object
policies are not available for `script.approve_library`.

For example, a manager can give a current member permission to inspect
objects owned by group `#50`, prioritize exit `#43`, and trust registrations
on environment room `#42`:

```text
@capability #grant Explorer=grant.view group:#50
@capability #grant #43=exit.dispatch_priority global
@capability #objectgrant #42=registration.environment *
```

Explorer must also be a current member of `#50` for the view grant to apply.
See [`@register`](../builtin-commands.md#register) and
[Lua libraries](lua.md#libraries) for the different registration contexts.

### Flags and other independent sources

The current flag mappings are additive; changing a mapped flag requires
authority to grant or revoke all of its effects. In particular, changing
BUILDER requires grant-management authority.

| Flag on object type | Capability effect |
| --- | --- |
| BUILDER on PERSONA | `build.create` for that persona. |
| HAVEN on EXIT | Public `exit.accept_arguments`. |
| DARK on ROOM | Public `object.hide_contents`. |
| LINK_OK on ROOM | Public `link.destination`, `room.parent`, and `exit.destination`. |
| LINK_OK on THING or PERSONA | Public `link.destination` and `exit.destination`. |
| LINK_OK on EXIT or SCRIPT | Public `exit.destination`. |
| ABODE on ROOM | Public `link.destination` and `room.parent`; ABODE also affects automatic parent selection separately. |
| ABODE on PERSONA | Public `link.destination`. |
| JUMP_OK on ROOM, THING, or PERSONA | Public `teleport.destination`. |

For example, removing an `exit.destination` policy does not remove LINK_OK.
Inspect both the object's flags and its explicit policies when troubleshooting.
WIZARD and object control also supply authority in some contexts.
Similarly, removing a hide-contents policy does not remove a room's DARK
effect. A controller can set or clear DARK on a controlled room. DARK on a
persona has no new hide-contents effect.

### Script authority and library trust

Scripts normally run as their **script owner**, not the invoking persona.
An exit controller can select the exit owner instead, but the selected
published revision must have been explicitly published for delegated execution:

```text
@capability #grant Explorer=script.publish_delegated object:#42
@program #publish-delegated #42=reviewed
@program #authority #43=exit-owner
@program #versions #42
```

Here Explorer publishes script `#42`, and the controller of linked exit
`#43` sets its authority. A later ordinary publication is not eligible.
Revoking the publisher's capability does not undo eligibility already
recorded on published revisions. Transferring an exit resets its mode to
`script-owner`; a running invocation keeps its selected principal. Every
world operation still checks current permissions. See
[`@program`](../builtin-commands.md#program) for the full workflow.
Invoker execution has separate requirements described below.

For Lua, a library owned by the selected principal can be loaded without
public approval. Otherwise a manager or authorized approver can approve it:

```text
@capability #grant Explorer=script.approve_library object:#99
@capability #objectgrant #99=script.approved_library *
@capability #objectrevoke #99=script.approved_library *
```

Approval remains across future publications but is cleared on ownership change. It
allows approved code to run with importing scripts' authority, so consider
who can change the library. Revocation does not unload a library already
imported, but the next authority check prevents further authorized use.
See [Lua libraries](lua.md#libraries).
Registration environment approval, by contrast, is removed on ownership
change.

#### Invoker mode and wizard authority

The intended strategy is to use mortal personas and narrowly scoped grants
for ordinary work, reserving wizard personas for administrative operations.
Invoker mode requires separate authorization for the script, the exit, and
every library. Wizard-derived authority additionally requires
an unquelled wizard invoker and wizard-owned, W-enabled code throughout the
execution. An exit whose script is no longer eligible stays linked but
fails with an error instead of silently changing authority. Script ownership
transfers clear library and invoker approvals.

For example, a grant manager can approve script `#42`, enable invoker mode on
exit `#43`, and approve library `#99` for both roles:

```text
@capability #objectgrant #42=script.invoker_allowed *
@program #authority #43=invoker
@capability #objectgrant #99=script.approved_library *
@capability #objectgrant #99=script.invoker_allowed *
```

The manager can instead delegate scoped `script.approve_invoker` and
`exit.manage_invoker` permissions. To permit wizard authority, an unquelled
wizard must also set `@set #42=WIZARD` and `@set #99=WIZARD`; each script
and library must be owned by a wizard persona. W does not grant wizard
authority to a mortal invoker or to an owner-mode execution. An invocation
without W runs without wizard-derived authority, but retains independent
grants. See [security](../security.md#invoker-authority-and-wizard-execution)
for details and revocation behavior.

## Property access grants

Property permissions apply to a target, an operation, a recipient, and a
path. They are separate from the catalogued capabilities above.

```text
@capability #propgrant <object|invoker>=<read|write> <recipient|*> <exact|tree> <path>
@capability #proplist <object|invoker>[=<offset>]
@capability #proprevoke <grant-uuid>
```

The recipient is a named non-USER object or `*` for public access. A named
script grant applies to the top-level script across future published
revisions, including code loaded from approved Lua libraries. It adds to the
effective principal's authority; it does not change who the script runs as.
Granting a group access applies to the group as principal, not automatically
to its members.

`exact` covers one value; `tree` covers the named value and its descendants.
`tree /` covers all paths. Matching is case-insensitive and uses complete
path components: `/weather` includes `/weather/today`, not `/weathered`.
Read and write are separate. An atomic increment or array append needs both;
copy and move operations have additional source and destination requirements.
Each operation checks current permissions.

For example, the controller of room `#42` can grant script `#99` read access
to its weather subtree:

```text
@capability #propgrant #42=read #99 tree /_weather
@capability #proplist #42
@capability #proprevoke <grant-uuid>
```

The creation response contains the UUID to use for revocation. A controller
or manager can list the target's grants; a delegate sees only grants they are
authorized to revoke. Listing examines at most 4,096 grants and can report
an error instead of a partial result if that limit is exceeded.

### Protected paths

Every component matters: `/public/@data` is protected even though its first
component is not. Baseline access is:

| Component prefix | Baseline read | Baseline write |
| --- | --- | --- |
| none | Any active principal | Controller or wizard |
| `.`, `_`, `%` | Controller or wizard | Controller or wizard |
| `~` | Any active principal | Wizard |
| `@` | Wizard | Wizard |

The most restrictive component applies. Explicit grants can add access.
Controller-issued grants exclude `@` paths and, for writes, `~` paths,
including protected descendants beneath a tree grant. Grant managers and
appropriately **restricted** delegates can issue grants that include them.
In particular, `_` alone does not prevent a persona writing its own property.

For example, a manager can reserve `@` data from ordinary persona writes and
give a script narrow access:

```text
@capability #propgrant #42=read #99 tree /@script_data
@capability #propgrant #42=write #99 tree /@script_data
```

Manager-issued property grants include restricted paths; check the `normal`
or `restricted` marker when listing them. A `restricted` tree grant can include
protected descendants even if the tree's starting path is ordinary. Other
authority may still allow access. Lua registration-name matching deliberately
uses baseline `/_reg` access rather than treating a narrow grant there as
permission to enumerate registrations.

### Invoker-scoped property grants

The special target `invoker` means the server-identified invoking persona,
not any other persona or an object that persona owns. The recipient must be
one named SCRIPT, not `*`. Only a manager or a delegate explicitly authorized
for `invoker` can issue or revoke these grants:

```text
@capability #propgrant invoker=read #99 tree /@script_data
@capability #propgrant invoker=write #99 tree /@script_data
@capability #proplist invoker
```

These grants apply to that script's property operations on its current
invoker; ordinary property commands cannot use them. They do not give the
script the invoker's general authority. Approved Lua libraries use the
top-level script's grant. A script ownership transfer or deletion removes
its invoker-scoped grants.

### Delegating property-grant administration

Only a grant manager may create or revoke a delegation. The delegate must be
a persona:

```text
@capability #propdelegate <persona>=<read|write> <target-scope> <recipient-scope> <exact|tree> <normal|restricted> <path>
@capability #propdelegations <persona>[=<offset>]
@capability #propundelegate <delegation-uuid>
```

Target scopes are `object:<object>`, `type:<object-type>`, `global` (named
targets of any eligible type), or `invoker`. Recipient scopes are
`object:<object>`, `type:<object-type>`, `*` (public grants only), or `any`
(named or public grants). Eligible types are `PERSONA`, `GROUP`, `ROOM`,
`THING`, `EXIT`, and `SCRIPT`; USER is excluded. `normal` excludes protected
paths as above; `restricted` permits them. Operation, path, exact/tree,
target, and recipient restrictions must **all** cover the proposed grant.
A tree delegation can authorize narrower paths; an exact delegation cannot
authorize a subtree.

For example, a manager can allow Explorer to issue read grants for scripts
on room weather trees, and separately allow restricted writes to one
script's invoker:

```text
@capability #propdelegate Explorer=read type:ROOM type:SCRIPT tree normal /_weather
@capability #propdelegate Explorer=write invoker object:#99 tree restricted /@script_data
@capability #propdelegations Explorer
@capability #propundelegate <delegation-uuid>
```

Explorer can now issue matching grants, and revoke any grant within the
delegated scope, even one issued by someone else. The delegation does not
grant Explorer property access or authority to delegate further. Removing
the delegation **does not remove grants already issued**. `global` and
`type:PERSONA` target scopes do not include `invoker`.

Personas may list their own delegations; managers may list anyone's. The
creation response supplies the delegation UUID. Ownership transfer of a
named target or recipient removes affected property grants and object-specific
delegations; transferring a delegate removes their delegations. Deletion also
removes affected entries. These automatic removals may lack an audit actor.

### Lua environment lookup

Lua `object:prop_env(path)` searches the starting object and then ancestor
rooms, skipping intermediate non-room containers, for the first value allowed
by the envprop gate. Ineligible or rejected candidates are skipped. The call
returns the value and source object, or `nil, nil` if none qualifies. Errors
such as database failure do not become “not found.” See
[Lua property access](lua.md#properties).

```lua
local room = world:object("01234567-89ab-cdef-0123-456789abcdef")
local weather, source = room:prop_env("/_weather")
if source then
    print("Weather: " .. tostring(weather))
end
```

Replace the example UUID with the starting object's UUID. A source handle
identifies where the value was found; it does not grant further access.

## Live defaults by object type

Only grant managers can manage or list type defaults. These defaults are
additive and apply to existing and future objects of the selected type on
the next check; individual objects cannot opt out. Valid types are
`PERSONA`, `GROUP`, `ROOM`, `THING`, `EXIT`, and `SCRIPT`, not USER.

### Principal capability defaults

```text
@capability #typegrant <principal-type>=<capability> <scope>
@capability #typerevoke <principal-type>=<capability> <scope>
@capability #typelist <principal-type>[=<offset>]
```

For example, a manager can allow every persona to create objects:

```text
@capability #typegrant PERSONA=build.create global
@capability #typelist PERSONA
@capability #typerevoke PERSONA=build.create global
```

The capability's allowed principal type and scope still apply. A SCRIPT
principal default applies when the script object itself is checked as
principal; it does **not** make a script run as itself or select its owner.

### Target object-policy defaults

```text
@capability #typeobjectgrant <target-type>=<capability> <principal|*>
@capability #typeobjectrevoke <target-type>=<capability> <principal|*>
@capability #typeobjectlist <target-type>[=<offset>]
```

For example, this permits all eligible principals to use any room as an
explicit new-room parent:

```text
@capability #typeobjectgrant ROOM=room.parent *
@capability #typeobjectlist ROOM
@capability #typeobjectrevoke ROOM=room.parent *
```

The capability must support object scope and the target type. The public-only
rule for `exit.accept_arguments` still applies. `script.approved_library`,
`script.invoker_allowed`, and `registration.environment` are individual trust decisions and cannot be
configured as type defaults.

### Property defaults

```text
@capability #typepropgrant <target-type>=<read|write> <recipient-scope> <exact|tree> <normal|restricted> <path>
@capability #typeproplist <target-type>[=<offset>]
@capability #typeproprevoke <grant-uuid>
```

The recipient scope is `object:<object>`, `type:<object-type>`, or `*`;
`any` is not accepted here. These are defaults for targets of the specified
type, not invoker-scoped grants. Script property operations match both the
effective principal and the top-level script against the recipient.

```text
@capability #typepropgrant ROOM=read type:SCRIPT tree normal /_weather
@capability #typeproplist ROOM
@capability #typeproprevoke <grant-uuid>
```

The response gives the UUID for revocation. `normal` and `restricted` have
the same protected-path meaning as for delegations. Named-recipient property
defaults are removed if that recipient is transferred or deleted. Removing a
default does not remove independent grants or baseline authority.

## Inspecting and auditing changes

Use lists to inspect individual **current** sources, and `#check` for an
effective catalogued capability in a particular context. `#check` includes
applicable capability defaults, but property grants, property delegations,
and property defaults have their own lists and are not included. A missing
entry in one list does not prove access is absent.

Grant managers can search general capability history:

```text
@capability #audit <issuer-uuid|persona>[=<offset>]
@capability #auditactor <actor-uuid|persona>[=<offset>]
@capability #auditcap <capability>[=<offset>]
@capability #auditobject <object-uuid|object>[=<offset>]
```

`#audit` searches the original issuer; `#auditactor` searches the person
recorded as performing the change. `#auditobject` searches referenced
objects, principals, and scopes. Use a bare UUID to find history after a
persona or object has been deleted. History covers direct grants, object
policies, capability type defaults, mapped flags, WIZARD, and QUELL.
`GRANT`, `REVOKE`, `FLAG_SET`, and `FLAG_CLEAR` describe changes;
`METADATA` records metadata changes. A `BASELINE` is a migration snapshot,
not proof of when a permission was originally granted. Automatic changes and
older baselines may have no known actor or issuer.

For example:

```text
@capability #audit Explorer
@capability #auditactor Explorer
@capability #auditactor Explorer=50
@capability #auditcap script.publish_delegated
@capability #auditobject #42
```

Property grants, delegations, and property defaults have a separate
issuer-based history:

```text
@capability #propaudit <issuer-uuid|persona>[=<offset>]
```

For example, `@capability #propaudit Explorer` searches property changes
associated with Explorer as the original issuer.

It includes creation and revocation snapshots, including grants that remain
after the issuer's delegation was removed. It does not offer the general
history's actor, capability, or object search options. Neither history records
every capability check or every effective-access change caused by ownership,
group membership, or activity. Histories currently have no automatic
retention limit.

## Troubleshooting

- **A revoked permission still works:** check direct grants, object policies,
  type defaults, flags, control, and wizard authority. These are independent.
- **A scoped grant appears absent:** supply the target to `#check`; a
  targetless check tests global authority only.
- **A property grant is denied:** check the target, recipient, operation,
  exact/tree scope, every path component, and whether the issuer has a
  suitable delegation. A grant to a script is not a grant to its invoker.
- **An exit-owner script is unavailable:** check the exit's authority mode,
  link, and current published revision's delegated eligibility. Granting
  publication permission does not retroactively mark an ordinary revision.
- **A Lua library is unavailable:** check its enabled published Lua revision,
  selected principal, ownership, and individual approval. See
  [Lua libraries](lua.md#libraries).

See [usage and testing](../usage.md) for setup and applicable database
migrations, and [security and execution](../security.md) for the underlying
authorization design and limitations.
