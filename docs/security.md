# Security, authorization, and execution

**Status:** Design direction and proposals for review. The optional local
world prototype has only the permissive authorization experiment noted below;
the security policy, execution context, and scripting described here are
not implemented.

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
through a TinyMIRE interface for room look, exit movement, and examine, but
its policy permits those actions for everyone and is not a security policy.
The experimental examine command has no property-level privacy checks.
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

Legacy scripts may execute either with the author's permissions or those of
the person invoking them through an exit; the latter is more common.
TinyMIRE needs explicit execution modes rather than an implicit wizard bit.
The representation and exact delegation rules are open. Nested calls,
callbacks, queued events, and spawned processes must define what is inherited,
what changes, and how authority is bounded. User code must not be able to
forge any of these identities or relationships.

## Object methods and request-scoped relationships

**Direction:** A request for another object's information, such as `look` or
`cinfo` (similar to a finger operation), can invoke a method with its own
execution context. Initially, methods such as description are to be defined
at wizard level and call the object's user-provided MPI as appropriate.
The context retains who asked, but the method runs with the receiver's
authority rather than the invoker's. Running the method must not transfer
the receiver's authority to the invoker.

A request-scoped relationship is **separate from physical locality and
visibility**. While responding, the receiver may need narrowly scoped access
to certain requester attributes, such as species or gender, that normally
require being local. This relationship must not imply access to the
requester's location: revealing a remote `cinfo` requester's location is an
explicitly undesirable existing behavior. Which attributes and operations
are granted, how long the relationship lasts, and what nested code can use
it need explicit policy.

The proposed `{print:...}` response channel for descriptions is discussed
in [design](design.md). Its purpose is response output, not unrestricted
messaging. Whether description methods are read-only, what side effects are
allowed, and the limits on time, recursion, memory, and output remain open.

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
conversations. Historically exits could intercept commands based on MUCKER
level bits; the intent is to move override and interception authority into the
security model. Permission to intercept a command is distinct from permission
to observe its contents. See [messaging](messaging.md).

## Flags, locks, and blocking

**Direction:** Authorization checks need access to relevant object flags so
that selected existing flag behaviors can continue. The current schema has a
flag enum, but which legacy flags and behaviors should survive, and how they
interact with the new policy model, are not decided. A flag by itself is not
a complete authorization grant.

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
