# TinyMIRE

TinyMIRE is an experimental Java MUD/MUCK server intended to explore a
replacement for [TinyMUCK-Tapestries](https://github.com/WhiteFire-Sondergaard/TinyMUCK-Tapestries/).
The aim is to preserve and import the familiar world built over more than
35 years, while improving its flexibility, security, and maintainability.
Existing MUF programs will need to be rewritten in JavaScript; exact
behavioral compatibility is not the goal where a safer or clearer design is
desirable.

The project is a proof of concept without a live userbase. Experiments,
dead ends, and refactoring are expected. Nevertheless, the intended lifetime
is long: prefer established, actively maintained technologies, modest
dependencies, and designs that can evolve without tying the world to one
implementation.

## Current status

The Java 25+ starter accepts Telnet connections, optionally wrapped in TLS,
and offers a temporary shared room with basic chat. An opt-in, local-only
prototype can also look at and move through rooms and examine objects in a
synthetic PostgreSQL world. It has no authentication and uses an explicitly permissive jCasbin
policy; it is **not security**. Scripting, an importer, and production-ready
messaging services are not implemented. Do not expose this starter to
untrusted networks or use its experimental database operations on a real world.

## Documentation

- [Usage and testing](docs/usage.md) — current setup, configuration, and tests.
- [Built-in commands](docs/builtin-commands.md) — currently implemented
  commands, syntax, and availability.
- [Design](docs/design.md) — goals, object model, migration, and open questions.
- [Execution and events](docs/execution.md) — processes, scheduling, events,
  periodic work, and command dispatch.
- [Security and execution](docs/security.md) — identities, execution context,
  authorization, and privacy.
- [Messaging and presence](docs/messaging.md) — proposed conversation types
  and their security boundaries.
- [Acceptance scenarios](docs/scenarios.md) — example behaviors and open
  questions for future tests.
- [Database](docs/database.md) — current schema, triggers, stored functions,
  and their limitations.

Design documents distinguish established direction from proposals and open
questions. They are intended for review, not a promise that every discussed
feature has been implemented.
