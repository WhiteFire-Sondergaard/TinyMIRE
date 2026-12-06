# Usage and testing

This document describes the **current proof of concept**, not the planned
MUCK. **Do not expose it to untrusted connection sources or use real or
private world data.** Password authentication and experimental administrator
script execution exist, but a complete security policy does not. Listeners
are loopback-only, but other users
on the same machine may still reach them.

## Requirements

- JDK 25 or newer. The build targets Java 25.
- Maven 3.6.3 or newer.
- A disposable PostgreSQL 18 database and account, initialized with the
  experimental world schema and synthetic data.
- A Telnet client for plaintext testing, or an implicit-TLS-capable client
  for a TLS listener.

Set `JAVA_HOME` to the intended JDK and check `mvn -version`: Maven can use
a different Java installation from the `java` command on your path.

## Configure PostgreSQL

If needed, copy the example and restrict access to the local file:

```sh
cp database.properties.example database.properties
chmod 600 database.properties
```

Edit `database.properties` to supply the `host`, `port`, `database`, `user`,
`password`, and `sslmode`. The example points at `127.0.0.1:5432` and uses
placeholders for the account. The file is Git-ignored; keep it and backups
private. Create the database and an appropriately restricted account
separately. The starter does not create roles, databases, or tables.

Java properties syntax applies, including escaping backslashes. `password`
must be present, but may be empty if server authentication permits it.
If `sslmode` is omitted, the application defaults to `verify-full`. The
example uses `disable` for a local connection, which does not encrypt database
traffic. For remote connections, use `verify-full`, set up a trusted CA and
matching server hostname, and consult the
[pgJDBC SSL documentation](https://jdbc.postgresql.org/documentation/ssl/).

The application verifies the PostgreSQL connection and core world tables
before opening listeners. It uses short-lived connections and does not pool
them. Invalid or missing configuration, connection failures, and missing core
tables cause startup to fail.

## Build, run, and connect

From the project root:

```sh
mvn test
mvn package
```

Initialize a disposable world as described below, then start the server:

```sh
java -jar target/tinymire-0.1.0-SNAPSHOT.jar
```

The packaged JAR requires the runtime dependencies in `target/lib/`; keep
that directory alongside the JAR when deploying it. The temporary
`slf4j-simple` provider writes SLF4J messages at INFO level and above to
standard error. The server's existing `java.util.logging` remains separately
configured; this is not yet a unified logging strategy. Logs may contain
sensitive information, so protect access to them.

The server does not display a command prompt. The default listener is
`127.0.0.1:4000`. In another terminal:

```sh
telnet 127.0.0.1 4000
```

Each connection must select an existing active persona before interacting
with the world. Set a synthetic test password as described below, then enter
it in place of `<password>`:

```text
connect Explorer <password>
look
go north
```

The selected persona's owner must also be active, and the persona must be
in a room. Persona names are unique case-insensitively.
Multiple connections may select the same persona and share its persistent
location. `say` and `pose` provide live room speech; `who` is not currently
implemented. Stop the server with
Ctrl+C. See the [built-in command reference](builtin-commands.md) for syntax.

Built-in command names are case-insensitive and can be shortened to an
unambiguous prefix, such as `l` for `look` or `ex` for `examine`. Exact
names and explicit aliases take precedence within built-in matching.
Otherwise, ambiguous prefixes request more letters. Exit-versus-built-in
precedence for exit-name matches is described in the
[built-in command reference](builtin-commands.md). Future built-ins can
require their full name; they still count when checking whether a prefix is
ambiguous. No current command is marked full-name-only.

The server reads `server.properties` in the working directory if it exists,
otherwise it uses defaults. Pass an alternate server configuration as the
first argument and an alternate database configuration as the second:

```sh
java -jar target/tinymire-0.1.0-SNAPSHOT.jar server.properties database.properties
```

An explicitly supplied server configuration and the selected database
configuration must exist. Without a second argument, the database path is
`database.properties` in the working directory.

## Setting up a disposable world

This is a small, deliberately unsafe prototype, not a way to host a real
world. **Use a separate disposable PostgreSQL database and synthetic data
only. Never apply the following scripts to an imported or existing world.**
The seed and fixture accounts have locked placeholder passwords.

Create an empty disposable PostgreSQL 18 database and a separate account with
the required privileges. Configure a separate database properties file for
it as described above; do not overwrite the configuration for a real world.
The typed-property schema replaces the earlier JSON-only schema and there is
no migration from the JSON-only schema. Such a database must be recreated or
replaced with a new empty disposable database; do not apply `schema.sql`
over it. Earlier typed-property databases can instead use the migration below.
With `psql` connected to that disposable database, run from the project root:

```sh
psql -X -v ON_ERROR_STOP=1 -f src/main/resources/db/schema.sql YOUR_DISPOSABLE_DATABASE
psql -X -v ON_ERROR_STOP=1 -f src/main/resources/db/seed-new-world.sql YOUR_DISPOSABLE_DATABASE
psql -X -v ON_ERROR_STOP=1 -f src/main/resources/db/experimental-world.sql YOUR_DISPOSABLE_DATABASE
```

Use the appropriate connection options for your test database; `psql` does
not read Java properties files. The final script checks for five objects and
the expected seed room and Wizard, then creates a synthetic Explorer and two
connected rooms. These checks do not prove a database is disposable. The
final script is optional if the seeded world is sufficient for testing.

After `mvn package`, set a synthetic password for the fixture's `test` user
(or `root` for the seeded Wizard) using a local terminal:

```sh
java -cp 'target/tinymire-0.1.0-SNAPSHOT.jar:target/lib/*' \
  org.tinymire.PasswordTool test /path/to/disposable-database.properties
```

The utility prompts twice without echo and writes a bcrypt hash; it does not
accept passwords as command-line arguments. Passwords must be 1–72 printable
ASCII characters without spaces. Use separate synthetic passwords only.
Existing imported bcrypt passwords may be longer, but bcrypt verifies only
their first 72 bytes. The local console utility sets USER passwords only.

Run the packaged application with the chosen server and disposable database
properties files as arguments, then connect as above. Selecting Explorer
shows the persona's current room, plain-text description, and exits. Try
`look`, `go north`, `look`, and `go south`; disconnecting and reconnecting
keeps the persona's location. `help` lists available commands.

The old `experimentalWorld` server setting is no longer used and must be
removed from existing configuration files; the database-backed world is now
the only mode. `maxClients` can be greater than one.

### Existing typed-property test databases

Property paths now require a leading slash, no repeated or trailing slashes
or colons, and case-insensitive uniqueness per object. For an existing
disposable database created with the earlier **typed-property** schema,
either recreate it with the current scripts above, or apply this migration
once before using the property commands:

```sh
psql -X -v ON_ERROR_STOP=1 -f src/main/resources/db/property-path-migration.sql YOUR_DISPOSABLE_DATABASE
```

The migration does not rewrite data: it fails and rolls back if any path is
invalid or two paths on an object differ only by case. Resolve such conflicts
deliberately before retrying. It does not migrate the older JSON-only schema.
Never apply it to a real world or shared database.

Earlier disposable databases without script revision storage also need the
following one-time migration, independently of the property-path migration:

```sh
psql -X -v ON_ERROR_STOP=1 -f src/main/resources/db/script-revisions-migration.sql YOUR_DISPOSABLE_DATABASE
```

It preserves existing script source and language as drafts and leaves every
script unpublished. After applying it, or if your disposable database already
has the earlier revision storage, apply this additional migration once:

```sh
psql -X -v ON_ERROR_STOP=1 -f src/main/resources/db/script-revision-deletion-migration.sql YOUR_DISPOSABLE_DATABASE
```

The second migration permits deletion of non-current revisions while
protecting the published revision. Neither migration runs automatically.
Do not apply them to a real world or shared database.

Existing disposable databases also need the Lua language value before enabling
Lua. Run this separately from transactions that use the new enum value:

```sh
psql -X -v ON_ERROR_STOP=1 -f src/main/resources/db/lua-language-migration.sql YOUR_DISPOSABLE_DATABASE
```

Earlier disposable databases also need the one-time capability migration:

```sh
psql -X -v ON_ERROR_STOP=1 -f src/main/resources/db/capability-grants-migration.sql YOUR_DISPOSABLE_DATABASE
```

This adds the capability catalog and active-grant tables; it does not run
automatically. Do not apply it to a real world or shared database.
See [`@capability`](builtin-commands.md#capability) for administration.

Existing disposable databases also need property grant storage:

```sh
psql -X -v ON_ERROR_STOP=1 -f src/main/resources/db/property-grants-migration.sql YOUR_DISPOSABLE_DATABASE
```

Apply it after the capability and object-policy migrations. New schemas include
it. The migration adds grant, delegation, audit, and ownership-transfer
handling; it does not run automatically.

Databases that already have property grant storage also need:

```sh
psql -X -v ON_ERROR_STOP=1 -f src/main/resources/db/invoker-property-grants-migration.sql YOUR_DISPOSABLE_DATABASE
```

Apply this after the property grant migration. It preserves existing grants,
delegations and history; new schemas already include invoker-scoped grants.

Existing disposable databases also need type-default storage:

```sh
psql -X -v ON_ERROR_STOP=1 -f src/main/resources/db/object-type-defaults-migration.sql YOUR_DISPOSABLE_DATABASE
```

Apply it after the invoker property-grant migration. It preserves existing
grants and policies and creates no defaults.

Existing disposable databases also need general capability auditing:

```sh
psql -X -v ON_ERROR_STOP=1 -f src/main/resources/db/capability-audit-migration.sql YOUR_DISPOSABLE_DATABASE
```

Apply it after the object-type defaults migration. Existing grants, policies,
defaults, and relevant flags are recorded as baseline snapshots, not as
newly issued grants.

Existing disposable databases also need exit-owner execution storage:

```sh
psql -X -v ON_ERROR_STOP=1 -f src/main/resources/db/exit-owner-execution-migration.sql YOUR_DISPOSABLE_DATABASE
```

Apply it after the capability audit migration. Existing exits remain in
script-owner mode and existing revisions are not eligible for exit-owner mode.

Earlier typed-property test databases also need the login-lockout tables:

```sh
psql -X -v ON_ERROR_STOP=1 -f src/main/resources/db/login-lockouts-migration.sql YOUR_DISPOSABLE_DATABASE
```

This migration does not set passwords and does not run automatically.

Databases that already have capability grants also need the builder capability
migration before starting this version:

```sh
psql -X -v ON_ERROR_STOP=1 -f src/main/resources/db/build-capability-migration.sql YOUR_DISPOSABLE_DATABASE
```

New schemas include it. To allow Explorer to build in a disposable fixture,
connect as Wizard and use `@capability #grant Explorer=build.create global`
or `@set Explorer=BUILDER`; neither permits editing other people's objects.

After the builder migration, earlier disposable databases also need the
object policy and flag mapping migration:

```sh
psql -X -v ON_ERROR_STOP=1 -f src/main/resources/db/object-capability-policies-migration.sql YOUR_DISPOSABLE_DATABASE
```

New schemas include it; the server checks for the required tables at startup.

Existing databases also need the exit-dispatch capabilities migration:

```sh
psql -X -v ON_ERROR_STOP=1 -f src/main/resources/db/exit-dispatch-capabilities-migration.sql YOUR_DISPOSABLE_DATABASE
```

Apply it after the object policy migration. It adds exit priority, built-in
override, and room ambiguity capabilities; it does not change existing grants.
New schemas already include these capability definitions.

Existing databases also need the exit-arguments migration, applied after the
object policy migration:

```sh
psql -X -v ON_ERROR_STOP=1 -f src/main/resources/db/exit-arguments-migration.sql YOUR_DISPOSABLE_DATABASE
```

It adds the owner-manageable exit argument policy and HAVEN mapping; it does
not run automatically. New schemas include both, and startup verifies them.

Existing disposable databases need the Lua library capability migration before
enabling Lua, applied after the object policy migration:

```sh
psql -X -v ON_ERROR_STOP=1 -f src/main/resources/db/lua-library-capabilities-migration.sql YOUR_DISPOSABLE_DATABASE
```

New schemas include these capabilities. Rebuild the native Lua shim after
updating the server so its module callback is available.

Existing databases also need the registration policy migration, applied after
the object policy migration:

```sh
psql -X -v ON_ERROR_STOP=1 -f src/main/resources/db/registration-environment-migration.sql YOUR_DISPOSABLE_DATABASE
```

New schemas include the policy and ownership-transfer trigger. Rebuild the
Lua shim after updating to use named library imports and object matching.

Existing databases also need the object-name migration:

```sh
psql -X -v ON_ERROR_STOP=1 -f src/main/resources/db/object-names-migration.sql YOUR_DISPOSABLE_DATABASE
```

It fails atomically if existing names violate the legacy syntax or persona
name rules, or if persona names collide case-insensitively. Inspect and
resolve such names before applying it; it does not rename imported objects.
New schemas already include these constraints. The server verifies their
presence at startup.

To install the current pronoun defaults on an existing disposable world:

```sh
psql -X -v ON_ERROR_STOP=1 -f src/main/resources/db/pronoun-defaults-migration.sql YOUR_DISPOSABLE_DATABASE
```

This optional migration replaces any existing `/_pronoun_defaults` property
on the configured global environment, including customized values of any
type (path matching is case-insensitive). Save customizations first if needed.
It creates the property if absent and fails if the global environment is not
configured. It does not alter properties on other objects or run automatically;
reapplying it replaces subsequent edits again. Without the property, the
server uses the same built-in defaults.

The read-only `examine` command shows object details, or lists properties
using TinyMUCK-style patterns:

```text
examine here
examine me
examine north
examine #1
examine here=/
examine here=/_/desc
examine here=/_/*
examine here=/_/**
```

An object can be selected by `here`, `me`, a local name, `$registration`,
`#dbref`, or `#` followed by its full UUID. An unquelled WIZARD can also
select a persona with `*name`. A bare UUID-shaped string is treated as a local
object name. A numeric dbref may include trailing letters and digits, such as
`#1RAL`; the suffix is ignored, not checked against the object's flags. Other
malformed `#` references are rejected rather than matched by name.
A bare `examine` selects the current room. `@examine` and
`@ex` also work. Displayed object identifiers include the type initial and
alphabetically ordered flag initials, for example `Start/Limbo(#1RAL)`.
A slash at the end of a pattern lists that directory, as
does `*`; `**` as the final path component lists all descendants. A node may
have both a value and children, or be a directory without a value. Matching
is case-insensitive and also supports `?`, character classes such as
`[a-z]` and `[^a-z]`, word alternatives such as `{red|blue}`, and backslash
escaping. Listings use legacy-style type prefixes and counts; newer property
types have prototype-specific prefixes.

Local non-exit names also match prefixes at word boundaries; exact matches
take precedence. Actions on nearby things and exits in parent environments
can be selected by exact alias. See [registrations](builtin-commands.md#register)
for lookup trust and explicit group selection.

This is not a full implementation of legacy matching or examine output:
locks and several legacy object fields are not implemented. Account objects and
account ownership are hidden. Property listings are filtered by path
permissions, but values of visible JSON properties are displayed in full.
Use synthetic data only.

Exit names and semicolon-separated aliases match case-insensitively in the
current room and its parent chain through the global room. Eligible exits can
accept arguments, including after multiword names; see the
[command reference](builtin-commands.md#go) for precedence and spacing.
Single links to rooms and `HOME` links to the persona's home room work.
Active personas can also invoke a single JavaScript or enabled Lua script destination.
Unlinked, multiple-destination, other non-room, and ambiguous exits are rejected.
Descriptions are read as `STRING` properties from `/_/desc`; MPI and scripts
are not evaluated. jCasbin is called through a small server interface, but
the prototype policy permits every `look`, `move`, and `examine`: it does **not** enforce
locks, zone restrictions, blocking, events, arrival/departure messages,
or the acceptance scenarios. Property access and building use the partial
ownership, flag, and capability rules described in the command reference;
these do not make the prototype safe for real data or users.
See the [command reference](builtin-commands.md) for property and building
syntax, stored-but-not-executable links, and differences from legacy behavior.

Room speech is delivered only to personas in the room selected at send time,
and to every connected session of each recipient. Delivery is best-effort,
not stored or replayed; a concurrent move or disconnect can race it.
Incoming messages can interrupt partially typed input. Custom speech formats,
spoof, whispers, pages, message history, and presence are not implemented.
The internal direct-notification boundary is for later server features; it
does not yet expose a user command or a scripting interface. The prototype
policy permits messages and does not enforce blocking or privacy. A slow
client whose bounded output queue fills is disconnected; an oversized command
response is rejected with a warning instead.

## Script execution limits

The server configuration accepts these positive integers:

```properties
script.maxConcurrent=128
script.wallSeconds=16
```

These are the defaults. The limit is shared across the world; once reached,
new script executions are rejected rather than queued. `script.wallSeconds`
must be at most 86400. The deadline begins after exit resolution and
authorization; on timeout, cancellation is requested and the slot remains
occupied until the execution finishes. Lua pauses the deadline while waiting
for interactive input, retaining the slot until the read ends; see
[Lua interactive input](lua.md#interactive-input). See the [JavaScript API](javascript.md#current-experimental-api)
for database timeouts and limitations. The default concurrency is not a
memory reservation or a guarantee that 128 scripts fit on a particular
host; lower it to match available resources.

### Enable experimental Lua

Lua is disabled unless `script.luaLibrary` is configured. On Linux x86-64,
build the verified Lua source and shim from the project root (this needs
`make`, a C compiler, `curl`, `sha256sum`, `tar`, and `patch`):

```sh
make -C native/lua shim
```

Set `script.luaLibrary` in the **server configuration used to launch the
server**, not the database configuration. For a server configuration in the
project root, the built library can be selected with:

```properties
script.luaLibrary=target/lua-probe/libtinymire-lua.so
```

By default the server reads `server.properties` in its working directory;
an alternate server configuration is the first launch argument, as described
above. Relative library paths are resolved relative to that server
configuration file, not the working directory. Restart the server after
changing the setting. Existing disposable databases created before Lua was
added also need the [Lua language migration](#setting-up-a-disposable-world).
Keep the generated `LUA-LICENSE` beside the native library when distributing it.
An invalid or missing configured library fails startup; omitting the setting
leaves JavaScript available. The executable JAR enables native access through
its manifest; classpath-based launches need
`--enable-native-access=ALL-UNNAMED`. See [Lua](lua.md) for its restricted API,
limits and remaining native-operation risks.

If a Lua exit reports `That exit has no supported destination.`, check that
Lua is enabled in the running server's configuration. The same message can
also mean that the exit has no single supported destination, the script is
disabled or has no published revision, the selected principal is unavailable,
or an exit-owner exit points to a revision not eligible for delegated execution.
Use `examine <exit>` to inspect its destinations and
`@program #versions <script>` to check the published revision.

For native and Java Lua tests:

```sh
make -C native/lua test
mvn -Dtinymire.lua.testLibrary=target/lua-probe/libtinymire-lua.so test
```

Rebuild the Lua shim after updating the server to provide current callbacks
and traceback reporting; older shims are rejected.

The Java Lua tests are skipped if that property is absent. PostgreSQL
integration tests also require the separately configured disposable database
described below. Surefire enables native access for its test JVM.

## Listener configuration

The single-listener form uses `host`, `port`, and `maxClients`. `host`
defaults to `127.0.0.1`, `port` to `4000`, and `maxClients` to `100`.
Ports must be 1–65535 and `maxClients` positive. All listeners must bind to
loopback addresses. This does not prevent other local users from connecting.

For multiple ports, remove the top-level `host` and `port` settings and list
named listeners:

```properties
maxClients=100
listeners=plain,secure
listener.plain.host=127.0.0.1
listener.plain.port=4000
listener.secure.host=127.0.0.1
listener.secure.port=4001
listener.secure.tls=true
listener.secure.keyStore=server.p12
listener.secure.keyStorePasswordEnv=TINYMIRE_KEYSTORE_PASSWORD
listener.secure.keyStoreType=PKCS12
```

Every named listener requires a port. Its host defaults to `127.0.0.1` and
`tls` to `false`. A TLS listener requires a keystore containing a private key
and certificate chain. `keyStoreType` defaults to `PKCS12`. Set the
environment variable named by `keyStorePasswordEnv` before starting the
server; its value is used as both the keystore and private-key password.
Relative keystore paths are resolved relative to the server configuration
file. Use a certificate trusted by clients and matching the hostname they
connect to. For local development, a self-signed certificate can be generated
with `keytool`, but clients must explicitly trust it.

TLS begins immediately on connection; STARTTLS is not supported. Connect
with an implicit-TLS Telnet client, or test with OpenSSL using a trusted
certificate:

```sh
openssl s_client -connect localhost:4001 -servername localhost \
  -verify_hostname localhost -verify_return_error -CAfile server-cert.pem
```

Enabled TLS 1.2/1.3 protocols are used; stalled handshakes time out after
10 seconds. Plain and TLS connections share the global `maxClients` limit,
including handshakes in progress. At capacity, plaintext clients receive a
message; TLS connections are closed without a handshake. If any listener
cannot initialize or bind, startup fails and the other listeners are closed.

Plain Telnet is unencrypted. TLS protects transport only when the client
verifies the server certificate and hostname. Plain connections receive a
warning that traffic, including passwords, can be monitored. Neither listener
type changes the authentication procedure.

## Authentication configuration

These optional `server.properties` settings show the defaults:

```properties
auth.failureLimit=5
auth.windowSeconds=600
auth.lockSeconds=900
auth.maxConcurrentChecks=4
auth.migrateToArgon2id=false
```

The threshold, window, lock duration, and maximum concurrent password checks
must be positive integers. The migration setting must be `true` or `false`.
At capacity, a login fails with an operational error rather than queueing an
unbounded number of expensive checks. The limits are per IP across
connections; block and persona-lock state is shared in PostgreSQL. All server
instances sharing a database should use the same settings. See
[security](security.md#authentication-and-login-abuse) before enabling
Argon2id migration or integrating an external account manager.

## Telnet input

The server handles Telnet IAC escaping, option negotiations, and
subnegotiation, declining optional features and relying on client-side echo.
It is not a complete implementation of every Telnet option.

Command input follows C/POSIX `isprint()` behavior: printable ASCII bytes
`0x20`–`0x7E` are accepted; Tab expands to spaces up to the next four-column
stop, counting accepted characters from the start of the line. Backspace
(`0x08`) and Delete (`0x7F`) remove the last accepted character, if any.
Other bytes, including non-ASCII UTF-8 input, are ignored. CR LF or LF ends a command;
CR NUL is ignored. Output is UTF-8. A command may contain at most 4096
accepted characters after editing, including spaces produced by tabs.
Additional characters are discarded until editing makes space; the completed
line is executed and the client receives a truncation warning if any characters
were discarded. For `connect`, a truncated line, an ignored input byte, or a
tab rejects the entire login instead of authenticating transformed input.
The connection remains open.

## Tests

`mvn test` runs the regular tests. A read-only JDBC integration test is
optional. Copy `database.test.properties.example` to the Git-ignored
`database.test.properties`, fill in a separate test account and database,
and run:

```sh
chmod 600 database.test.properties
TINYMIRE_TEST_DATABASE_CONFIG="$PWD/database.test.properties" mvn test
```

Without that variable the JDBC integration test is skipped.

Schema integration tests are a separate opt-in. They create and drop a
temporary schema and may install `citext`. **Use only a disposable test
database, never a real world or shared database.** Point
`TINYMIRE_SCHEMA_TEST_DATABASE_CONFIG` at a properties file for that
database; without it those tests are skipped:

```sh
TINYMIRE_SCHEMA_TEST_DATABASE_CONFIG="$PWD/database.test.properties" mvn test
```

The test account must have the necessary schema and extension privileges.
The world integration tests use synthetic data in their own temporary
schemas. They check Telnet interaction, movement and building persistence,
rejected operations, the prototype authorization boundary, the experimental
JavaScript sandbox and the loopback restriction. GraalJS Community isolate
dependencies include platform-specific native resources; the runtime extracts
them into its user cache on first use. GraalVM 25.6.5.1 provides resources
for Linux x86-64/AArch64, macOS AArch64 and Windows x86-64. For just the
world and existing server tests:

```sh
TINYMIRE_SCHEMA_TEST_DATABASE_CONFIG="$PWD/database.test.properties" \
  mvn -Dtest=ExperimentalWorldIntegrationTest,ServerConfigTest,MudServerTest test
```

See [database](database.md) before applying the experimental schema or seed.
