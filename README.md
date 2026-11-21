# TinyMIRE

A Java 25+ starter for a shared-room MUD/MUCK server. Clients connect over
Telnet, receive a temporary player name, and can look around or chat. TLS
can be enabled on individual ports. There are no accounts, persistence, or
game world yet. PostgreSQL is the planned backend for persistent game data;
the current starter verifies its database connection but does not yet store
game data.

## Project goals

TinyMIRE is intended to remain maintainable for decades. Prefer established,
stable technologies and actively maintained dependencies with a strong
prospect of continued support over cutting-edge frameworks and libraries.
Keep dependencies and complexity modest, and consider long-term maintenance
and migration costs when making design choices.

## Build and run

Install JDK 25 (or newer) and Maven 3.6.3 (or newer). Set `JAVA_HOME` to
the JDK installation and check `mvn -version` to confirm Maven uses it.
The build targets Java 25, so running the resulting application requires
Java 25 or newer. Then:

```sh
# If database.properties does not exist:
cp database.properties.example database.properties
chmod 600 database.properties
# Edit database.properties with your PostgreSQL database and credentials.
mvn test
mvn package
java -jar target/tinymire-0.1.0-SNAPSHOT.jar
```

The packaged JAR requires the runtime dependencies in `target/lib/`; keep
that directory alongside the JAR when deploying it.

In another terminal, connect with `telnet 127.0.0.1 4000`. Type `help` for
commands. Multiple clients can connect and use `say <message>` to chat.
Stop the server with Ctrl+C.

The server reads `server.properties` from the working directory if present,
or uses the defaults shown in that file. Pass a path as the first argument to
load another server properties file; an explicitly supplied file must exist.
The existing `host` and `port` settings configure one plaintext listener.
The default bind address accepts local connections only.

## PostgreSQL

The server requires PostgreSQL to be reachable at startup. Configure
`database.properties` in the working directory; this local file is ignored by
Git. Copy `database.properties.example` if needed and replace the placeholders.
The file supplies
`host`, `port`, `database`, `user`, `password`, and `sslmode`. The example
uses `127.0.0.1:5432` for a local PostgreSQL 18 instance. Create the database
and a suitably restricted PostgreSQL user separately; the server does not
create roles, databases, or tables. Keep the properties file private, including
in backups, and do not commit credentials.

For remote connections use `sslmode=verify-full` and configure PostgreSQL and
the driver's trusted CA as described in the
[pgJDBC SSL documentation](https://jdbc.postgresql.org/documentation/ssl/).
The local example uses `sslmode=disable`; it does not encrypt database traffic.
If `sslmode` is omitted, it defaults to `verify-full`. The `password` property
must be present, but may be empty when the database's authentication permits it.
Java properties syntax applies, including escaping backslashes.

To select both configuration paths explicitly:

```sh
java -jar target/tinymire-0.1.0-SNAPSHOT.jar server.properties database.properties
```

Startup fails if database configuration is missing or invalid, or the database
cannot be reached and queried. The initial check uses a short-lived connection;
it does not monitor availability after startup or create a connection pool.

For an optional read-only integration test, copy
`database.test.properties.example` to the ignored `database.test.properties`,
fill it in for a separate test database and user, and run:

```sh
chmod 600 database.test.properties
TINYMIRE_TEST_DATABASE_CONFIG="$PWD/database.test.properties" mvn test
```

Without that environment variable, the PostgreSQL integration test is skipped.
Schema integration tests are separately opt-in via
`TINYMIRE_SCHEMA_TEST_DATABASE_CONFIG` and create and drop a temporary schema
and possibly the `citext` extension. Run them **only against a disposable test
database**, never an existing world or a shared database.

### Schema and imports

`src/main/resources/db/schema.sql` is a PostgreSQL 18 schema for a **new,
empty database or dedicated schema**. It is not a migration or an automatic
startup script. Apply it in one session with `psql -v ON_ERROR_STOP=1 -f ...`;
it creates its objects transactionally and requires permission to install
`citext`. Do not reapply it to an existing world.

For a new world only, `src/main/resources/db/seed-new-world.sql` creates #0
Global Environment, #1 Start/Limbo, #2 Wizard persona, #3 root user, and #4
Lost and Found. The user is locked and no authentication setup exists yet. The seed requires an
empty world. **Do not run it before a legacy import**: instead, import the
generated SQL into the unseeded schema, preserving legacy dbrefs and mapping
references to object UUIDs. Import each base object and its corresponding
detail row within the same transaction. Imported personas must have associated
USER objects, even for legacy accounts not yet claimed by their users; the
importer must define how those accounts are created and claimed. Populate
`world_settings` with UUIDs for the global, player-start, and lost-and-found
rooms. The schema does not yet include an importer.

Explicit dbrefs and automatic allocation share a transaction-level lock.
Explicit imports advance the allocation sequence and remove the imported
number from the free pool. Rolled-back imports can leave sequence gaps;
numbers are display identifiers, not internal references. Successful object
deletes return dbrefs to the free pool, but foreign keys block deletion while
references still require resolution. Directly modifying the sequence or free
pool bypasses these guarantees. Moving an object to a different location
automatically assigns a new arrival order. Reordering within the same location
requires an explicit new `location_order`.

Exit destinations use `destination_kind=HOME` with a null UUID for the
legacy special destination, or `OBJECT` with a UUID. The application must
resolve HOME against the mover when exit handling is implemented. JSON property
typing remains open; reusable numeric dbrefs should not be used as internal
object references in property values.

### Ownership and removal

USER objects have no owner. PERSONAs are owned by USERs, GROUPs by PERSONAs,
and ROOMs, THINGs, EXITs and SCRIPTs by PERSONAs or GROUPs. A persona's account
is its base object's `owner_id`; it is not duplicated in the persona table.
These type rules are checked at transaction commit.

The schema provides transactional storage operations:

- `deactivate_account_object(uuid)` marks a USER or PERSONA inactive.
- `remove_user(uuid)` requires an inactive USER with no remaining personas.
- `remove_empty_group(uuid)` removes a GROUP only after its assets are resolved.
- `remove_persona(uuid, 'TRANSFER', replacement_uuid)` requires an inactive
  PERSONA, transfers its owned world objects to an active persona or group,
  and removes the persona. A group's owning persona and user must be active.
  Exits attached to the removed persona are recycled, regardless of ownership.
- `remove_persona(uuid, 'RECYCLE')` recycles its owned world objects instead.
  Groups owned by the persona must first be reassigned to another persona or
  removed. Removal of protected world rooms fails and rolls back the operation.
- `recycle_world_object(uuid)` recycles a world object. It removes attached
  exits and incoming links, clears room drop-tos, resets persona homes to
  player start, and resets thing homes to their owner's persona's home or lost
  and found. Contents go home, nested rooms go to the global environment, and
  scripts go to their owner. The three configured world rooms are protected.

These are database primitives, **not player or administrator commands**. The
server does not yet enforce authentication or authorization, disconnect
deactivated accounts, stop running scripts, or execute movement hooks. Future
server code must enforce those policies and should restrict database access
accordingly. JSON property reference handling is not yet defined, so these
operations do not repair references embedded in JSON. They must not be used
on a real world until those lifecycle and reference-handling pieces exist.

## Multiple listeners and TLS

Replace `host` and `port` with a comma-separated list of listener names and
per-listener settings. For example:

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

Each listener requires a `port` from 1 to 65535. `host` defaults to
`127.0.0.1`, and `tls` defaults to `false`. TLS listeners require a keystore
containing a private key and its certificate chain. The keystore type defaults
to `PKCS12`; the environment variable named by `keyStorePasswordEnv` must
contain the keystore password, which is also used as the private-key password.
Relative keystore paths are resolved relative to the configuration file.
Use a certificate trusted by clients and matching the hostname they connect to.
For local development only, a self-signed certificate can be generated with
`keytool`; clients must explicitly trust it.

Set the password in the environment before launching the server. Connect to
the TLS listener using a Telnet client with **implicit TLS** support, or for
testing with a trusted certificate:

```sh
openssl s_client -connect localhost:4001 -servername localhost \
  -verify_hostname localhost -verify_return_error -CAfile server-cert.pem
```

TLS begins immediately on connection; STARTTLS is not supported. The server
uses enabled TLS 1.2/1.3 protocols and times out stalled TLS handshakes after
10 seconds. Plain and TLS clients share the same room and the global
`maxClients` limit, including handshakes in progress. At capacity, plaintext
connections receive a message; TLS connections are closed without a handshake.
If any listener cannot be initialized or bound, startup fails and the other
listeners are closed.

## Telnet behavior

The server uses the Telnet Network Virtual Terminal conventions for line
endings and handles IAC escaping, option negotiations, and subnegotiation.
It declines all optional Telnet features, relying on client-side echo. Command
input follows C/POSIX `isprint()` behavior: printable ASCII bytes (0x20–0x7E)
are accepted, Tab becomes one space, and Backspace (0x08) and Delete (0x7F)
remove the last accepted character, if any. Other bytes, including non-ASCII
UTF-8 input, are ignored. CR LF or LF ends a command; CR NUL is ignored.
Output is UTF-8. Commands are limited to 4096 accepted characters after
editing; an additional printable character disconnects the client.
This is a starter implementation, not a
complete implementation of every Telnet option.

Plain Telnet traffic is unencrypted, and neither listener type authenticates
players. Do not expose this starter to untrusted networks without appropriate
access controls. TLS protects transport only when clients verify the server
certificate and hostname.
