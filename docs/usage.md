# Usage and testing

This document describes the **current proof of concept**, not the planned
MUCK. The starter has no real authentication, persistent game world,
scripting, or authorization. Do not expose it to untrusted networks.

## Requirements

- JDK 25 or newer. The build targets Java 25.
- Maven 3.6.3 or newer.
- An existing PostgreSQL database and account. The experimental schema
  targets PostgreSQL 18; the server currently only checks the connection.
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

The application requires a successful PostgreSQL connection and `SELECT 1`
before opening listeners. It uses a short-lived connection for that check; it
does not monitor the database thereafter, pool connections, or persist the
starter room. Invalid or missing configuration and connection failures cause
startup to fail.

## Build, run, and connect

From the project root:

```sh
mvn test
mvn package
java -jar target/tinymire-0.1.0-SNAPSHOT.jar
```

The packaged JAR requires the runtime dependencies in `target/lib/`; keep
that directory alongside the JAR when deploying it. The default listener is
`127.0.0.1:4000`. In another terminal:

```sh
telnet 127.0.0.1 4000
```

Each connection receives a temporary player name. `help`, `look`, `who`,
`say <message>`, and `quit` are available; `say` broadcasts to connected
clients. Names and the room are not persisted. Stop the server with Ctrl+C.

The server reads `server.properties` in the working directory if it exists,
otherwise it uses defaults. Pass an alternate server configuration as the
first argument and an alternate database configuration as the second:

```sh
java -jar target/tinymire-0.1.0-SNAPSHOT.jar server.properties database.properties
```

An explicitly supplied server configuration and the selected database
configuration must exist. Without a second argument, the database path is
`database.properties` in the working directory.

## Listener configuration

The single-listener form uses `host`, `port`, and `maxClients`. `host`
defaults to `127.0.0.1`, `port` to `4000`, and `maxClients` to `100`.
Ports must be 1–65535 and `maxClients` positive. The default host accepts
local connections only.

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
verifies the server certificate and hostname. Neither listener type currently
authenticates players.

## Telnet input

The server handles Telnet IAC escaping, option negotiations, and
subnegotiation, declining optional features and relying on client-side echo.
It is not a complete implementation of every Telnet option.

Command input follows C/POSIX `isprint()` behavior: printable ASCII bytes
`0x20`–`0x7E` are accepted; Tab becomes one space; Backspace (`0x08`) and
Delete (`0x7F`) remove the last accepted character, if any. Other bytes,
including non-ASCII UTF-8 input, are ignored. CR LF or LF ends a command;
CR NUL is ignored. Output is UTF-8. A command may contain at most 4096
accepted characters after editing; an additional printable character
disconnects the client.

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
See [database](database.md) before applying the experimental schema or seed.
