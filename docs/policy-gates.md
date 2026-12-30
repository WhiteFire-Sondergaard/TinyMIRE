# Policy gates: shared rules and exploration

**Status:** Design under exploration. The first implementation covers the
remote-look object setting and object-type defaults only. Environment
properties, MPI macros, general path-scoped rules, mandatory site rules,
and cross-owner trust are design cases, not implemented policy gates.
Existing capability and property-grant behavior is unchanged.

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
[extensions](extensions.md#properties-locks-and-mpi). No new gate is
necessary to preserve that behavior. If consumer trust and source
permission are added, they must be distinct from ordinary per-path read
permission and evaluated for each candidate. Denial may mean skip that
candidate, not abort the search; actual errors do not silently fall back.

The first object-only rule store cannot yet express consumer versus source,
path/subtree restrictions, or relationships across owners. Design those
selectors and their lifecycle before migrating envprop behavior.

For example, consider a lookup starting at object A, then searching its
parent rooms B and C:

| Candidate | Ordinary read permission | Current result |
|---|---|---|
| A has the property | Denied | Skip A without revealing its value |
| B has the property | Allowed | Return B's value; do not inspect C |
| B's read fails with a database error | Unknown | Report the error; do not silently try C |

A future gate could independently deny use of B as an environment source,
even when B's property is readable. If that denial means "skip", C may
still be considered; the gate must not itself grant read access. Whether
every proposed denial should skip, or some site restrictions should abort
the whole lookup, remains a design question. The current store cannot
describe A trusting B for a particular path and cannot represent B permitting
A's use separately. No envprop behavior changes in this slice.

### MPI macro execution

The direction in [MPI macros](mpi.md#variables-macros-and-lists) needs
separate consumer trust and source-side execution permission, with
case-insensitive component-bounded path scopes, same-owner defaults,
owner-scoped rules, and site policy. Any applicable deny on either side
overrides allows on that side, including broader site trust, and source
execution permission need not confer property-read access. These are
different semantics from an object rule overriding a type default.

The initial object/type store does not represent these selectors or deny
composition. It must not be presented as an MPI implementation. Model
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
