# TinyMIRE

TinyMIRE is an experimental Java MUD/MUCK server intended to explore a
replacement for [TinyMUCK-Tapestries](https://github.com/WhiteFire-Sondergaard/TinyMUCK-Tapestries/).

The aim of this system is experimental to test new features, database designs, and strike a balance between compatibility and fixing many of TinyMuck's holes and flaws. It may eventually be developed into a replacer for Tapestries TinyMUCK, or the lessons learned here may be used to generate a specification for a second clean start.

It should preserve and import the familiar world built over more than 35 years,
while improving its flexibility, security, and maintainability. Existing MUF
programs will need rewriting, currently intended primarily in JavaScript; the
extension design can accommodate other languages. Exact behavioral compatibility
is not the goal where a safer or clearer design is desirable.

Many features developed over the years in the MUF scripting language that have
become core to the Muck's experience such as messaging and presence should be
backed by server supported services while still being able to write the
interface to those services in the scripting language.

The project is a proof of concept without a live user base. Experiments, dead
ends, and refactoring are expected. Nevertheless, the intended lifetime of the
eventual production system is long: prefer established, actively maintained
technologies, modest dependencies, and designs that can evolve without tying the
world to one implementation.

## Current status

**Testing only: do not expose TinyMIRE to untrusted connection sources or
use real or private world data.** `connect` checks passwords, and selected
editing and property operations have authorization rules, but other policies
remain permissive and the server is **not secure**. Loopback-only listeners
do not protect against other users on the same machine.

The Java 25+ server accepts Telnet connections, optionally wrapped in TLS,
and supports looking at and moving through rooms, examining objects, and
editing properties and script drafts, building objects, and live room speech
in a PostgreSQL world. Multiple connections can select the same persona.
An active persona can invoke a published JavaScript or opt-in Lua script through
a single-destination room exit. An importer and production-ready messaging
services are not implemented. Object descriptions run a restricted
MPI slice with authorized property access; general MPI world access and
script execution are not implemented.

## Documentation

### User and administrator guides

- [Lua scripting](docs/user/lua.md) — creating and running scripts, the current
  world API, libraries, permissions, and execution limits.
- [Capabilities and property grants](docs/user/capabilities.md) — a practical
  guide to permissions, delegation, defaults, and auditing.

### Existing reference and design documentation

- [Usage and testing](docs/usage.md) — current setup, configuration, and tests.
- [Built-in commands](docs/builtin-commands.md) — currently implemented
  commands, syntax, and availability.
- [Server-recognized properties](docs/server-properties.md) — current
  property meanings, legacy migration inputs, and proposed changes.
- [Look command research and plan](docs/look-command.md) — legacy `cmd-look`
  behavior and proposed implementation slices.
- [Design](docs/design.md) — goals, object model, migration, and open questions.
- [Object methods](docs/objectmethods.md) — the built-in local description method
  and proposed authority, customization, and calling conventions.
- [Execution and events](docs/execution.md) — processes, scheduling, events,
  periodic work, and command dispatch.
- [Security and execution](docs/security.md) — identities, execution context,
  authorization, and privacy.
- [Policy gates](docs/policy-gates.md) — shared policy rules, defaults, and
  exploration of remote look, environment properties, and MPI macro trust.
- [Messaging and presence](docs/messaging.md) — proposed conversation types
  and their security boundaries.
- [MPI research and design](docs/mpi.md) — legacy behavior, compatibility
  concerns, and the initial Java interpreter slice.
- [MPI function status](docs/mpi-function-status.md) — per-function availability
  in local descriptions and the standalone interpreter.
- [Extension languages](docs/extensions.md) — shared scripting requirements,
  MUF capability research, and migration planning.
- [JavaScript evaluation and API](docs/javascript.md) — current experimental
  API, GraalJS and QuickJS comparison, security, and sandbox maturity.
- [Lua development and runtime evaluation](docs/lua.md) — implementation,
  pattern-matching and embedding research, licensing, and remaining work.
- [Lua standard-library status](docs/lua-library-status.md) — function-level
  availability and shim modifications for the exposed Lua libraries.
- [Lock expressions](docs/locks.md) — legacy behavior and a plan for
  player-controlled game conditions.
- [Acceptance scenarios](docs/scenarios.md) — example behaviors and open
  questions for future tests.
- [Database](docs/database.md) — current schema, triggers, stored functions,
  and their limitations.

Design documents distinguish established direction from proposals and open
questions. They are intended for review, not a promise that every discussed
feature has been implemented. [Copilot project instructions](.github/copilot-instructions.md)
provide a short orientation and local legacy-reference paths for new chats.

## AI Research and Code Generation

This project makes heavy use of large language models (LLMs) for both research and code generation. The models most frequently used include (but are not limited to):

- **Google Gemini:** Primarily used for research and initial schema generation during design discussions.
- **OpenAI GPT models (via VS Code and GitHub Copilot):** Primary tools for design review and code implementation.
- **Anthropic Claude models (via VS Code and GitHub Copilot):** Used as a secondary option for design review and implementation when GPT falls short.

**Project Policy on AI Discussions:**  
Using AI tools is a deliberate choice for this repository. If you strongly object to AI-assisted development, this project is likely not for you. Debates, lectures, or harassment regarding the ethics of AI are off-topic here; any threatening or abusive comments will be blocked and reported.
