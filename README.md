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

**Testing only: do not expose TinyMIRE to untrusted connection sources or
use real or private world data.** There is no authentication: `connect`
ignores the supplied password, including for accounts with locked placeholder
passwords. Anyone who can reach a listener can act as any eligible persona.
The permissive jCasbin policy and lack of property privacy are **not
security**. Property and building commands can modify or delete data without
ownership checks, including protected-looking properties. Loopback-only
listeners do not protect against other users on the same machine.

The Java 25+ server accepts Telnet connections, optionally wrapped in TLS,
and supports looking at and moving through rooms, examining objects, and
editing properties and script drafts, building objects, and live room speech
in a PostgreSQL world. Multiple connections can select the same persona.
Script execution, an importer, and production-ready messaging services are
not implemented.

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
- [MPI research and design](docs/mpi.md) — legacy language behavior,
  compatibility concerns, and a proposed implementation.
- [JavaScript scripting plan](docs/javascript.md) — MUF capability research
  and proposed runtime and server APIs for rewritten programs.
- [Lock expressions](docs/locks.md) — legacy behavior and a plan for
  player-controlled game conditions.
- [Acceptance scenarios](docs/scenarios.md) — example behaviors and open
  questions for future tests.
- [Database](docs/database.md) — current schema, triggers, stored functions,
  and their limitations.

Design documents distinguish established direction from proposals and open
questions. They are intended for review, not a promise that every discussed
feature has been implemented.
