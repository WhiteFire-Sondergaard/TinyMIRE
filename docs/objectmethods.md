# Object methods

**Status:** An internal, fixed built-in room `describe` method is implemented
and used by `look`. General method dispatch, script bindings, user-defined
methods, guest-language calls, and MPI evaluation through methods are not
implemented. The broader design below remains proposals and open questions.

## Motivation

Callers should be able to request behavior from a world object without knowing
which properties contain its data or which language implements that behavior.
For example, `look` could request a description rather than execute or read a
description property itself. Properties remain useful as data: a default
description method could read `/_/de`, and later a method could evaluate
existing MPI or use other data.

Separate a **method contract** (name, arguments, result, and policies), an
**implementation** (built-in code or a script export), and a **binding**
that selects an implementation for a receiver. Not every operation must
be overridable: core services and fundamental authorization remain under
server control. Method calls are distinct from command dispatch and events,
although a command or event could eventually invoke a method.

## Definitions, resolution, and customization

**Direction for exploration:** Define standard system methods centrally and
allow a MUCK site to define additional methods as it learns what is useful.
Object owners may eventually select approved implementations for methods on
their own objects. How site methods are registered, who can define or change
their contracts, what metadata is stored, and whether contracts are versioned
are open questions. Their argument and result contracts should be discoverable
without requiring a caller to understand the implementation language.

One possible resolution order is an object-specific binding, followed by a
type default, then a system default. This is a proposal, not a decision to
inherit from an environment or to support every level initially. An explicit
way to call the default implementation could let an override extend rather
than replace it; its authorization, recursion behavior, and authority need
definition.

Fallback should distinguish an **absent binding** from a binding that is
disabled, unauthorized, invalid, or fails at runtime. The latter cases should
not silently fall back and potentially disclose information or disguise an
error. An implementation's explicit empty or absent result is also not a
missing binding.

## Three separate permissions

The following questions must not be collapsed into one permission:

1. **Calling:** May this requester invoke this method on this receiver in
   this context? A reference or method name alone is not permission.
2. **Binding and trust:** Who may select an implementation, and is that
   particular code approved for the authority it will receive? Publication,
   binding, and eligibility for a privileged execution mode are separate
   decisions.
3. **Execution:** Which principal and narrowly scoped capabilities does the
   implementation use for each operation it attempts?

The general direction is for a method to act with the receiver's authority
rather than the requester's. What that means for each object type and for
persona or group ownership needs a precise definition. Arbitrary code must
not gain that authority merely because an object points at it. Receiver-mode
eligibility, who can grant it, whether it applies to a revision or a script,
imports, updates, revocation, transfers, and active calls need design.
Existing `script.publish_delegated` eligibility concerns exit-owner
execution; it does not by itself approve a receiver-authority method.

The server must retain the requester, receiver, executing code, effective
principal, and origin independently of guest-supplied values. A
request-scoped relationship may eventually allow limited access to selected
requester attributes without granting the requester's authority or revealing
their location. Nested calls must not silently amplify authority or reset
resource limits. See [security](security.md#object-methods-and-request-scoped-relationships)
and [execution](execution.md).

## Calling convention and values

**Proposed API direction:** Expose standard methods as named operations on
object references, and site-defined methods through an explicit generic call,
so dynamic names cannot collide with the host API. For example, in Lua:

```lua
local description = object:describe()
local result = object:call("garden.water", arguments)
```

In JavaScript, the corresponding shape might be `object.describe()` and
`object.call("garden.water", arguments)`. These examples are illustrative:
neither method is available today. The API namespace for standard methods
still needs management as it grows. Dynamic methods might use namespacing,
but naming, registration, and compatibility rules are not settled.

Calls need explicit, language-neutral argument and result contracts, including
how absence, null, empty strings, errors, and multiple values are represented.
The existing Lua property table/JSON conversion is a promising starting point
for structured arguments and results, but reuse is a design option, not a
promise that every property rule is suitable for method calls. In particular:

- Lua uses tagged tables to distinguish empty arrays and dictionaries and
  `world.null` for JSON null; `nil` has a different meaning.
- A JSON string of `#` followed by a canonical UUID is interpreted as a
  reference. Such a handle grants no authority; embedded references can be
  dangling and are not tracked as database references.
- Integer range, floating-point precision, valid UTF-8, nested values, cycles,
  unsupported values, and size/depth limits need an agreed cross-language
  contract. JavaScript numbers cannot exactly represent every 64-bit integer.

See [Lua values and collections](user/lua.md#values-and-collections) and
[extension-language planning](extensions.md#entry-points-libraries-and-ergonomics).
Conversion must not be used to manufacture a trusted caller or permission.
Whether to serialize through JSON on every call, or use a shared typed value
model with equivalent conversion rules, remains open.

A returned value and a response stream serve different needs. A simple
description may return a string; large or incrementally produced descriptions
and MPI migration may require a bounded response stream. Ordinary script
output must not accidentally become the method result or unrestricted
messaging. Delivery and recipient selection belong to the relevant server
service, not automatically to a formatting method.

## Implemented first slice: room `describe`

**Current behavior:** `look` displays the active persona's current room,
its `STRING` property `/_/de`, and its exits. It obtains the description through
the internal built-in `ObjectMethods.describe(requester, receiver)` operation,
which checks the current `look` policy rather than granting direct property
access, and does not execute MPI or scripts. A
missing description is omitted; a non-`STRING` description is an error.
See [built-in commands](builtin-commands.md#look),
[property security](security.md#property-access), and
[design](design.md#descriptions-and-mpi-migration).

The server-defined `describe` contract has no explicit arguments beyond the
requester and receiver UUIDs. Its Java result is `Optional<String>`; it has no
response stream or guest-language return convention yet. The call proceeds as
follows:

1. `look` identifies the same current room and submits a request with the
   server-identified persona as requester and room as receiver.
2. The method-invocation boundary validates an active persona and account,
   requires the receiver to be that persona's current room, and checks
   the existing `look` policy using the database connection. This does not
   introduce a general method grant model. All paths to this first method
   go through the check; authorization to read the underlying property is
   not implied. The default `look` policy remains permissive; the explicit
   current-room restriction prevents it from authorizing remote descriptions.
3. The fixed implementation reads only that receiver's `/_/de` using the
   existing special description behavior. It returns an optional string:
   missing means no description, an empty string remains a present value,
   and a non-`STRING` property is an error. It does not evaluate the text.
4. `look` renders the returned value using the existing output handling and
   continues to show the same persona, room, and exits. A denied call or
   read failure is an error, not a reason to bypass the boundary or fall
   back to the property.

This establishes call authorization and a concrete result without delegating
receiver authority to a script. It does **not** test script trust, a guest
language return value, JSON translation, or user overrides. The implementation
is a fixed internal service, not a configurable script or a grant of the room
owner's general authority. Existing room presentation and property setters
are unchanged. No Lua `object:describe()` entry point is exposed; adding one
will need a caller/principal mapping and locality policy rather than allowing
guest code to choose a trusted requester identity.

### Next steps

A later implementation could use a trusted system script.
That would exercise a real script return path, but requires
designing its entry point, revision and execution authority, handling its
failure, and allowing exactly the intended protected description read. The
current exit-only execution and captured output are not a method-return API.
These choices should be explicit before implementing that alternative.

The static method is also the intended integration point for an initial MPI
description experiment. The [MPI interpreter](mpi.md#current-java-implementation-slice)
currently runs only in tests and must not be connected to the live world using
its in-memory legacy permission policy. Define the allowed evaluation
context, authorized world adapter, limits, and notification handling before
enabling MPI here. Static descriptions remain literal in this slice. Legacy
description, detail, and action-message dispatch distinctions are recorded as
[soft compatibility requirements](execution.md#legacy-property-execution-soft-compatibility-requirements);
their program-reference syntax does not automatically authorize a method or
script call.

Focused integration tests cover allowed and denied calls, current-room scope,
inactive requesters and accounts, missing/empty/non-string properties,
case-insensitive property lookup, literal MPI text, no direct-property access
granted by a successful call, and preserved room results. A later script-backed
slice should test typed results, failure without fallback, trust and revocation,
and nested-call budgets before offering object-owner overrides.

## Open questions

- Which methods can owners override, and how are site-specific contracts
  defined, named, changed, and retired?
- How do call permission, locality, locks, visibility, and container policy
  interact for each method? Remote `cinfo` and remote `look` differ; see
  [acceptance scenarios](scenarios.md).
- What exactly constitutes receiver authority, including group-owned objects,
  and how is code approved to receive it without granting caller authority?
- Are description methods read-only? Which side effects and requester
  attributes are appropriate, and how are nested calls constrained?
- How are results bounded, errors reported without leaking private data, and
  calls affected by cancellation, concurrent updates, and revocation?
- How should MPI descriptions, `{print}`, output streams, and other legacy
  behavior migrate without treating properties as executable by default?
