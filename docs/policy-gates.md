# Policy gates: shared rules and exploration

**Status:** Design under exploration. Remote-look object settings and
object-type defaults use the shared decision logic. Envprop path-scoped
publication, source, and acceptance rules can be stored, inspected, audited,
and revoked, but are **not evaluated by Lua**. MPI macro gates and envprop
resolution behavior remain design cases. Existing capability and
property-grant behavior is unchanged.

## Purpose and boundaries

Capabilities grant positive authority to principals. A policy gate is a
separate decision about a particular operation or relationship, including
cases where an object may restrict a site default. Managing a policy,
possessing a capability, calling an object method, and being allowed to use
that method's result are separate decisions. Built-ins and scripts should
eventually use the same permission-checked services; a policy setting does
not itself expose a new command or Lua API.

Policy types are defined by the server, not arbitrary expressions supplied
by players. A type specifies its valid subjects, selectors, management
authority, default, conflict resolution, bypasses, and lifecycle. The storage
mechanism must not impose one universal precedence on all gates. Errors and
unavailable facts are not a grant. A decision needs trusted actor, effective
principal, receiver, source and origin as appropriate, not caller-supplied
claims. Do not grant WIZARD-derived authority to a description or event
because its owner is a wizard.

## Inherited-source eligibility and acceptance

When an operation resolves a value or definition from an ordered set of
sources, evaluate whether it fits this common pattern:

1. **Eligibility:** Is the source authorized to supply this kind of value
   for this use? A grant, site approval, or an applicable default might
   establish eligibility. Approval is specific to its scope and operation;
   it does not mean the source is universally safe or grant unrelated access.
2. **Acceptance:** Does the consumer accept this eligible source? Consumer,
   owner, or site policy may allow or reject it within the operation's
   defined rules.

In the intended model, both decisions must pass for a candidate to be used.
Acceptance alone does not grant eligibility, and source approval does not
force a consumer to accept it. Where an operation permits, an appropriate
same-owner relationship may supply a default rather than requiring an
explicit grant. Management of either decision is separate from permission
to perform the operation.

Use consistent concepts, naming, administration, inspection, and audit where
practical, so users can recognize the pattern across the system. Do not
assume identical defaults, scope, precedence, or resolution behavior:

- **Registrations:** Existing ordinary lookup uses same-owner sources or
  administrator-approved `registration.environment` sources. This is a
  simpler eligibility mechanism, not the complete two-decision model; a
  separate consumer acceptance gate is not implemented. Review its fit
  before changing it.
- **Envprops:** Source permission to supply a value and consumer acceptance
  are separate future decisions; returning the value does not require
  ordinary direct property-read permission.
- **MPI macros:** The proposed model separates source execution permission
  from consumer trust and has explicit denial and transfer rules. Macro
  execution does not require ordinary property-read permission.

These are not a promise that the current implementations already share a
common engine or commands. In particular, a source approval for one use
does not approve it for another. See the worked cases below and
[registration lookup](security.md#object-matching-and-registration-trust).

For each new candidate use, specify:

- The trusted consumer, source, operation, and any owner or path selectors;
  do not let caller-supplied identities assert authority.
- Who can approve sources, manage acceptance, or delegate those powers;
  what defaults apply; and how applicable allows and denies combine.
- What happens to approvals and denials on ownership transfer or deletion,
  and how policy changes are inspected and audited.
- The traversal order and whether an ineligible or rejected candidate is
  skipped. Define missing, invalid, and error behavior separately: for
  example, existing registration lookup skips an untrusted ancestor but
  stops on an invalid registration in an eligible source.
- What access the result actually grants, how decisions are rechecked when
  needed, and what explanations can be shown without revealing hidden data.

### Ownership changes and trust

The general design direction for ownership changes is to revoke affected
positive grants and approvals while retaining applicable denies. A deny
should not disappear merely because a source, consumer, or group changes
owner and thereby cause a previously rejected source to be picked up.
Each policy must define which relationships and scopes are affected; do not
revoke unrelated grants or treat a no-op owner update as a transfer.

Approving a group as a source expresses trust in the group's owner to manage
who may edit the group's builds. A change of group owner changes that trust
relationship, even though the group UUID and ownership of its objects may
remain unchanged. Future group-scoped envprop approvals must therefore account
for group-owner transfers: revoke affected positive approvals and preserve
applicable denies. Group membership alone does not grant editing, protected
property access, or policy-management authority. Protected writes and
delegation remain separate permissions.

Removing an explicit approval does not necessarily mean the operation is
denied: an independently applicable grant, same-owner rule, or live site
default may still allow it. Each policy must state how these interact with
surviving denies and mandatory restrictions. Record transfer-driven changes
in the applicable audit history.

Future ownership-change workflows should warn about permissions or approvals
the transfer will revoke, or report what was actually revoked after it
succeeds, so affected users know to seek new approvals. Reports must respect
the recipient's authority to inspect policy details and reflect the outcome
of the transfer. These are design directions, not a claim that every current
transfer or command implements them; see the individual policy contracts.

## First implemented shape

An object rule associates a registered policy with an object UUID and an
`allow` or `deny` effect. Absence means inherit, not an unconditional allow.
A separately stored type default associates that policy with an object type
and an effect. The effective value is the object rule if present, otherwise
the type default if present, otherwise the policy's built-in fallback. Type
defaults are live and affect existing and future objects. They are
overrideable defaults, not mandatory site restrictions. Neither lookup
walks environment parents.

The shared storage records rules, type defaults and their audit events; the
specific authorization service defines how each effective value is used.
The shared gate decision code now evaluates the existing remote-look
decision and defines the intended envprop acceptance precedence. Envprop
rules are stored but are not yet consulted by Lua.
The first policy is `look.remote`. Its object is the container when deciding
whether a look is restricted, or the target when looking for its opt-in. The
same setting's target-side `deny` is not a veto on an allowing container:
this preserves the original prototype. Type defaults use the type of the
object in the respective role; they do not establish independently
configurable container and target defaults.

| Container effective value | Detail | Contained object |
|---|---|---|
| `deny` | Deny | Deny, including when target allows |
| `allow` | Allow | Allow |
| no object or type rule | Allow | Allow only if target effective value is `allow` |

The existing local-container, direct-target, active-persona checks and
controller/unquelled-wizard bypass remain prerequisites and exceptions.
The gate is only one decision: it grants no property, relationship, identity
or method access. There is no remote-look command or script API yet.
The built-in fallback is a neutral setting, not a stored `inherit` row.

## Management and audit

Object controllers, grant managers, and unquelled wizards may manage a rule. A separate
`policy.manage` capability permits a persona to manage object rules within
its granted global, object, or group-owned scope. Managing a rule does not
grant the action that the rule governs or permission to manage capabilities.
Grant managers and unquelled wizards may manage type defaults; ordinary
`policy.manage` does not permit changing a type default. Later policy types
may restrict management further. A controller or policy manager can inspect
the object rule and its effective type default; only a grant manager may
inspect a type default directly.

Create, replace, revoke, transfer-driven removal, and deletion are audited
using the capability audit boundary, with stable rule, object and actor
identities where available. Migration creates baseline audit entries with an
unknown actor. The original prototype did not audit its changes; migration
cannot reconstruct that history. Audit access remains restricted.

The policy type declares transfer behavior. For `look.remote`, an explicit
`allow` is removed on ownership change and an explicit `deny` remains; the
new owner may inherit a live type default. A no-op owner update changes
nothing. Object deletion removes its rule without broadening its scope;
dbref reuse must not transfer a rule to another UUID.

## Design cases before broader implementation

### Environment-property reads

Current Lua lookup checks candidate property reads in order, skips
inaccessible candidates, and reports invalid requests or database errors;
it does not disclose skipped values. See
[extensions](extensions.md#properties-locks-and-mpi). It does not check
whether the consumer trusts a source, so a readable nearer property can
shadow a desired ancestor's value.

**Future direction:** Each candidate needs two separate decisions:

1. A source-side grant or equivalent authority permits use of the particular
   property through envprop.
2. A consumer-side gate decides whether the consumer wants to use that
   source, including the ability to allow or reject it.

Both decisions are required. Envprop permission authorizes returning the
value; it does not require an additional ordinary property-read grant or
grant general direct read access. Consumer trust alone does not grant
source-side permission. An appropriate same-owner source is intended to be
eligible by default on the consumer side; explicit trust can also authorize
sources such as a site's global environment. The source-side defaults,
delegation, and precise trust and denial precedence remain to be designed.

For the first envprop implementation, use the execution principal as the
consumer. A group principal may match its owning persona's persona-scoped
acceptance rules without inheriting that persona's authority. Selecting a
starting object does not select a different principal. A script that needs
the invoking persona's viewpoint can use invoker execution when authorized.

Administrators may approve cross-owner sources directly, or designate
specific paths and subtrees in which source controllers may grant cross-owner
envprop use. Paths outside those designated areas remain administrator
managed; the site might, for example, designate `/_userenv` as a subtree.
An owner may authorize publication of wizard-write, user-readable
properties within an opened subtree, but may not authorize publication of
wizard-read properties. This distinction applies to every path component,
including protected descendants beneath the subtree root; an administrator
may manage publication of wizard-read properties separately.
Ownership alone also does not authorize an envprop lookup of a wizard-read
property, even for the source owner; administrator approval is required.
An owner's publication grant still requires consumer acceptance, but opening
a path to owner publication also makes published values on that path accepted
by default. A consumer may reject such a source. Site approval may also
supply default acceptance, while an administrator's mandatory acceptance
overrides persona rejection without itself granting source eligibility or
changing nearest-first resolution. For overlapping ordinary acceptance
rules, any matching reject wins. Missing rules inherit the policy's applicable
default rather than storing an `inherit` effect.

The intended management interface follows `@capability`: it must support
creating, inspecting, and revoking the applicable rules. A detailed view
should identify both rules that directly mention an object and indirect
effects such as owner-scoped rules or defaults. `examine` should show a
concise section for rules directly involving the object. Both views must
respect policy visibility and avoid disclosing hidden identities or paths.
The first inspection views now expose potentially relevant stored rules;
they do not evaluate eligibility, acceptance, or defaults.

For an unapproved group-owned source, the intended ownership-based defaults
also cover objects owned by that group and the group's owning persona.
Ordinary group members do not gain those defaults merely through membership.
These defaults remain subject to applicable denies and other authorization;
they do not grant editing or general property-read access. How an operation
identifies an object consumer or a persona consumer must be specified without
letting a caller assert that identity. These envprop defaults are not implemented.

Registrations may need a different treatment: a member editing a group
area may want a group registration such as `$parentroom`. Today a member can
explicitly select the group registry using `$#42:parentroom`, but group
membership does not make ordinary `$parentroom` lookup search that registry
or automatically trust group-owned ancestors. Whether and how to support
that workflow without an explicit selector remains a future design question;
it must not imply broader envprop or macro access.

For example, a lookup from A searches nearer room B before ancestor room C:

| Candidate | Future decision |
|---|---|
| B is readable and permits envprop use, but A does not trust B | Skip B; consider C |
| C is trusted and permits envprop use, but ordinary direct read is not granted | Return C's value |
| C is trusted, but its source-side permission is absent | Skip C |
| Checking a candidate fails due to a database error | Report the error; do not silently try another candidate |

Authorization-denied candidates are skipped without disclosing their
values; invalid requests and actual errors are not treated as missing.
The source handle returned by Lua does not grant further access. As with
[registration environment trust](builtin-commands.md#register), this
distinction prevents an unwanted nearer source from shadowing a desired
ancestor. Registration trust is implemented for registrations only; it is
not an envprop grant or gate.

The design must support appropriately scoped source and consumer rules,
including property paths or subtrees, without letting a caller-chosen start
object assert its own trust or authority. Specify the trusted consumer
identity, path matching, ownership-transfer lifecycle, type defaults, and
administration before lookup integration. The newer envprop store expresses
these selectors, but does not yet evaluate them. Current Lua behavior is
unchanged; MPI envprop remains unimplemented.

### MPI macro execution

The direction in [MPI macros](mpi.md#variables-macros-and-lists) needs
separate consumer trust and source-side execution permission, with
case-insensitive component-bounded path scopes, same-owner defaults,
owner-scoped rules, and site policy. Any applicable deny on either side
overrides allows on that side, including broader site trust, and source
execution permission need not confer property-read access. These are
different semantics from an object rule overriding a type default.

The envprop rule store is restricted to that policy and does not implement
MPI macro decisions or deny composition. It must not be presented as an MPI implementation. Model
cross-owner transfers, active-expansion rechecks, and candidate skipping
before choosing how to extend it. Preserve receiver execution authority and
existing notification and output boundaries.

Example decisions for a proposed macro source (not implemented):

| Consumer/source relationship and rules | Result |
|---|---|
| Same owner; no applicable deny | Eligible by default |
| Different owners; consumer trusts source, but source has not permitted execution | Deny |
| Different owners; consumer trusts source and source permits execution | Eligible, subject to all other checks |
| Broad site trust and source permission, but an applicable consumer deny | Deny |
| Consumer trust and broad source permission, but an applicable source deny | Deny |
| A site denial of one source's macro | Deny that source, not a same-named local function |

For these decisions the model needs independent consumer-side and
source-side rules, source object or current-owner selectors, and
case-insensitive component-bounded path/subtree selectors. Thus a rule for
`_msgmacs/weather` does not match `_msgmacs/weatherball`. Ownership
transfers must use the revocation and surviving-deny rules in
[MPI macros](mpi.md#variables-macros-and-lists); a decision must also be
rechecked as specified there during expansion. Those requirements cannot be
implemented safely by treating `look.remote`'s object-overrides-default
precedence as universal. How to represent these rules and which management
capabilities may edit each side remain open.

## Consistency and open questions

Each operation must coordinate policy, ownership, activity, relationship and
location checks with concurrent changes and recheck when necessary before
disclosure or side effects. Do not hold database locks across arbitrary guest
code or interactive waits. The current remote-look policy decision has no
consumer yet and is not by itself a complete invocation boundary.

Questions for later slices:

- Should policies support independently configured defaults for the same
  object in different roles, such as consumer and source?
- Which policies need non-overrideable site restrictions, and how are those
  expressed without changing MPI's explicitly documented deny rules?
- How should managers delegate policy administration by policy and scope
  without granting broad `policy.manage`?
- How should consumers observe or explain a denial without learning hidden
  object, path, or policy details?
- Which scope selectors and lifecycle rules are actually needed for envprops
  and macros, and how should they share storage without flattening their
  separate semantics?
