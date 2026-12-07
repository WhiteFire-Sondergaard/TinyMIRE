# TinyMIRE project context

- Read `README.md` and the relevant design documents in `docs/` before making
  design decisions. They distinguish current behavior from proposed features
  and unresolved questions; update them when related behavior changes.
- TinyMIRE is an experimental design and testbed for the Java 25/PostgreSQL MUCK server with the goal of settling on a feature set for a potential
  successor to TinyMUCK-Tapestries. Preserve useful world workflows, but do
  not assume bug-for-bug or MUF source compatibility. MPI compatibility is
  a separate goal; no MPI runtime is currently implemented.
- The project is for testing only, not a production security boundary. Do not
  use real or private world data or touch an existing server or database for
  experiments; use clearly identified disposable fixtures and database
  instances. Never place credentials or private data in the repository.
- User is aware of and does not need to be reminded that this system is experimental and that it should not:
  - Be relied upon for production use.
  - Handle real or sensitive data.
  - Have access granted to non-trusted users.
  - Be exposed to public networks.
  - Expect complete security guarantees.
  - Assume any form of long-term data persistence.
  - That any changes to the above require a complete review of the entire system's security and stability.
- Prefer maintained open-source dependencies and avoid proprietary Oracle
  licensing. Verify the licenses of the exact artifacts and their
  distribution dependencies; dependency metadata alone is not a complete
  license review.
- Script execution currently uses experimental GraalJS Community, limited
  to unquelled WIZARDs invoking a published script through a single-script
  room exit. It runs with script-owner authority, not caller or exit-owner
  authority. Additional languages, cross-language calls, events and a
  scheduler are design possibilities, not implemented services.
- `docs/extensions.md` covers language-neutral capability and migration
  planning; `docs/javascript.md` documents the current API and evaluated
  runtime behavior; `docs/user/lua.md` documents the current Lua scripting API
  and workflows, while `docs/lua.md` retains development and runtime research;
  `docs/mpi.md`, `docs/execution.md`, `docs/security.md`,
  and `docs/database.md` cover their respective designs and limitations.
- Local reference material, if available on this machine:
  - Preferred current legacy source: `/home/wfire/Tap/Code/muck_master/`.
  - In-game MUF manual: `/home/wfire/Tap/Ingame_Documentation/man.txt`.
  - In-game MPI help: `/home/wfire/Tap/Ingame_Documentation/mpihelp.txt`.
  - Historical Telnet help:
    `/home/wfire/Code/muck_source/tools/data/telnet_help.txt`.
  - Some research cites the historical `/home/wfire/Code/muck_source/`
    checkout at commit `39c2f73d6921b38e87028f0a38fcfd732717eb46`; preserve
    that evidence and compare the current tree when checking deployed behavior.
  These paths are outside the repository and may not exist on other machines.
  The manual, source, configuration, libraries and deployed world may differ;
  identify the evidence used rather than treating help text as authoritative.
  The current legacy tree has reportedly required an explicit 32-bit build on
  64-bit systems; verify its build requirements before attempting one.
- `database.test.properties` is local, Git-ignored configuration for the
  disposable `tinymire_dev_scratch` database. It is explicitly intended for
  database-backed tests, including integration and schema-migration tests. Use
  `TINYMIRE_SCHEMA_TEST_DATABASE_CONFIG="$PWD/database.test.properties"` for
  tests that create and drop temporary schemas, and
  `TINYMIRE_TEST_DATABASE_CONFIG="$PWD/database.test.properties"` for the
  optional read-only JDBC tests. The configured account may create additional
  disposable databases when test setup requires it. Do not use this account
  or these test commands against any other existing database; confirm the
  configured target before running database operations.
## Dependency Rules
- NEVER add new `<dependency>` or `<plugin>` entries to `pom.xml` without explicit user approval first.
- If a task requires a new library, stop and propose the exact `groupId`, `artifactId`, and `version` in chat, explaining why it is needed, and wait for confirmation before editing `pom.xml`.
- Only use well-established, standard libraries from verified namespaces.
- Run mvn with the -o flag to ensure offline mode and avoid unintended dependency downloads. Inform user if they need to manually run maven to fetch dependencies.