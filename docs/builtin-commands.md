# Built-in commands

This is a reference for commands implemented by the current proof of concept,
not a list of planned MUCK commands. See [usage and testing](usage.md) for
setup and connection instructions.

The server is a local-only prototype with no authentication. Passwords are
ignored; anyone who can reach a listener can select any eligible persona.
It is unsafe for real or private data: its authorization policy is
permissive, `examine` has no property-level privacy checks, and property and
building commands can modify objects without ownership or protected-path
checks.

Command names are case-insensitive. An unambiguous prefix can be used
instead of the full name, for example `l` for `look` or `ex` for `examine`.
Exact names and explicit aliases take precedence; ambiguous prefixes request
more letters. No current command requires its full name, although future
commands may do so.

| Command | Availability |
| --- | --- |
| `help` | Before and after connecting |
| `connect <persona> <password>` | Before connecting |
| `look` | After connecting |
| `go <exit>` | After connecting |
| `say <text>` | After connecting |
| `pose <text>` | After connecting |
| `examine [<object>][=<properties>]` | After connecting |
| `@set <object>=<property>:<value>` | After connecting |
| `@propset <object>=<type>:<property>:<value>` | After connecting |
| `@action <name>[;<alias>...]=<source>` | After connecting |
| `@create <name>` | After connecting |
| `@dig <name>[=<parent>]` | After connecting |
| `@open <name>[;<alias>...][=<destinations>]` | After connecting |
| `@link <object>=<destinations>` | After connecting |
| `@unlink <object>` | After connecting |
| `@teleport [<object>=]<destination>` | After connecting |
| `@attach <action>=<source>` | After connecting |
| `quit` | Before and after connecting |

## `help`

```text
help
```

Lists commands available before or after selecting a persona.

## `connect`

```text
connect <persona> <password>
connect Explorer ignored
```

Selects an existing persona by exact, case-insensitive name. Both the persona
and its owning user must be active, and the persona must be in a room.
Ambiguous names are rejected. The final space-separated word is the required
password argument; the preceding text is the persona name, which may contain
spaces.

**The password is ignored, even for an account with a locked placeholder
password. This is not authentication.** Use a dummy value, not a real
password. Multiple connections may select the same persona and share its
location. To select a different persona, disconnect and reconnect.

## `look`

```text
look
```

Displays the persona, current room, its description, and its exits. Room
descriptions come from the `STRING` property `/_/desc`; MPI and scripts are
not evaluated.

## `go`

```text
go <exit>
go north
```

Moves through an exit in the current room and displays the destination room.
Exit names or any semicolon-separated aliases must match exactly, ignoring case;
the `go` command is currently required rather than entering the exit name
alone. Movement persists across reconnects.

Only a single link to a room, or a `HOME` link to the persona's home room,
is supported. Unlinked, multiple-destination, non-room, and ambiguous exits
are rejected. Locks and other legacy movement rules are not enforced.

## `say` and `pose`

```text
say Hello, everyone.
pose waves.
"Hello, everyone.
:waves.
```

The leading `"` and `:` shortcuts expand to `say` and `pose` respectively,
with or without a space after the punctuation. Other punctuation shortcuts
are not implemented yet.

Send a single-line message to connected personas in the current room. Other
recipients see `Explorer says, "Hello, everyone."` or `Explorer waves.`;
all connections using the sender's persona see `You say, "Hello, everyone."`
or `You waves.`. Pose text is appended as supplied; its grammar is not
adjusted. Custom formats, spoof, whispers, pages, and other conversations
are not implemented.

Delivery is live and best-effort: recipients are selected when the message
is sent, and a concurrent move or disconnect can race delivery. Offline
messages and history are not stored. Incoming messages may interrupt a
partially typed input. The prototype authorization policy permits
room speech and notifications and does not provide privacy or blocking.

## `examine`

```text
examine [<object>][=<properties>]
examine here
examine me
examine north
examine #1
examine here=/
examine here=/_/desc
examine here=/_/*
examine here=/_/**
```

Aliases: `@examine`, `@ex`. Without a property pattern, shows object details,
including type, flags, UUID, description,
timestamps, and applicable contents, location, home, or exit destinations.
Omitting the object selects the current room.

An object can be selected by:

- `here`, for the current room, or `me`, for the selected persona.
- An exact, case-insensitive local name for an object in the room or carried
  by the persona, including an exit alias. Ambiguous names are rejected.
- `#` followed by a numeric dbref or a full, canonical UUID. Numeric dbrefs
  may include ignored trailing ASCII letters and digits, such as `#1RAL`.
  A bare UUID-shaped string is treated as a local name, not a reference.

Displayed object identifiers include the type initial followed by
alphabetically ordered flag initials, for example `Start/Limbo(#1RAL)`.
Account objects and account ownership are hidden. Registered names, inherited
exits, locks, and several legacy fields are not implemented.

With a nonempty pattern after `=`, lists matching properties and a count.
An empty pattern shows object details instead. Property paths are
case-insensitive; a trailing slash lists that directory, and `*` matches
within one path component. A final `**` lists all descendants. Patterns
also support `?`, character classes such as `[a-z]` and `[^a-z]`, word
alternatives such as `{red|blue}`, and backslash escaping. Properties may
have both a value and children, or be directories without values. Listings
use type prefixes; newer property types use prototype-specific prefixes.

There are **no property-level privacy checks**: all properties on an
examinable object can be displayed, including data embedded in JSON.
Use synthetic data only.

## `@set`

```text
@set here=/_/desc:A quiet room.
@set me=score:^42
@set me=score:^0
@set me=notes:
@set me=:clear
```

Sets a string property, or an integer when the value is `^` followed by a
signed or unsigned decimal integer. `^0` stores integer zero. To store text
such as `^42` literally, use `@propset ...=string:...:^42`.

An empty value deletes the named property **and all its descendants**.
`:clear` deletes **all** properties on the object, including protected-looking
paths. Neither operation checks ownership or protected properties in the
current prototype. Flag setting with `@set` is not implemented.

## `@propset`

```text
@propset me=string:title:Explorer
@propset me=integer:score:0
@propset me=float:rate:1.5
@propset me=boolean:enabled:false
@propset me=dbref:target:#1
@propset me=array:items:[1, "two"]
@propset me=dictionary:settings:{"color":"blue"}
@propset me=clear:title
@propset me=erase:settings
```

Sets a property to the specified type:

| Type | Input |
| --- | --- |
| `string` | Text, including an empty string. |
| `integer` | Signed 64-bit decimal integer, including zero. |
| `float` | Finite floating-point number. |
| `boolean` | `true` or `false`, case-insensitive. |
| `dbref` or `reference` | An existing object selected like an `examine` target, including `here`, `me`, a local name, `#dbref`, or `#` plus a UUID. |
| `array` | A JSON array. |
| `dictionary` | A JSON object. |

Type names can be abbreviated. For compatibility, `d` means `dbref`;
`di` or `dict` selects `dictionary`. An empty type also means `string`.
Object references are stored as UUIDs, and may become dangling if their
target is recycled. References embedded in JSON are not tracked or validated.
Lock properties and special references such as `NOTHING` are not implemented.
Invalid values are rejected without changing the property.

`clear:<property>` removes only the value, leaving descendants intact.
`erase:<property>` removes the value and the entire subtree. Neither accepts
a value; an optional final colon is allowed. Unlike legacy `@propset`, zero
and empty strings are stored as values rather than clearing them.

Both property commands use the same object selectors as `examine`, but
require an explicit object. Paths are case-insensitive; leading, trailing,
and repeated slashes are normalized. Property names cannot contain `:`.
Values retain their spaces and any further `:` or `=` characters. These
commands currently use the permissive prototype policy: they do not enforce
ownership, protected paths, or legacy wizard restrictions. Use disposable
synthetic data only.

## Building commands

These commands use the same object selectors as `examine`; room names are not
matched locally, so refer to rooms with `here` or `#dbref`. An action attached
to a thing is not matched by name through that thing; use its `#dbref`.
New objects are owned by the selected persona. Creation and optional linking
are atomic. The prototype policy permits all building operations without
ownership, flag, lock, or legacy wizard checks. Do not rely on it for security.

Exit and action names may contain semicolon-separated aliases; each alias must
be nonempty. Names and aliases cannot start with `#`, `$`, `*`, or `!`, be
`me`, `here`, or `home`, or contain `&` or `|`. Registration arguments,
object costs, and registered-name lookup are not implemented.

### `@dig`

```text
@dig Workshop
@dig Workshop=#1
```

Creates a room. An explicit parent must be a room. Without one, the parent
is the nearest `ABODE` ancestor of the current room's parent, or the global
environment if none exists.

### `@create`

```text
@create Box
```

Creates a thing carried by the persona, with its initial home set to the
current room. Cost and registration arguments are not supported.

### `@open` and `@action`

```text
@open north;n=#42
@open door
@action press;p=Box
@link #43=#42
```

`@open` creates an exit in the current room, optionally linking it in the
same operation. `@action` creates an unlinked exit attached to a room, thing,
or persona; link it separately. The creation response includes its dbref.
Only room exits can currently be used with `go`; attached actions are stored
but are not executed.

### `@link` and `@unlink`

```text
@link north=#42
@link north=#42;HOME
@link me=here
@link Box=here
@link #42=here
@unlink north
```

An unlinked exit can be linked to semicolon-separated rooms, things, personas,
scripts, exits, or `HOME`. Exit-link cycles are rejected. Only a **single**
room or `HOME` destination can currently be traversed; multiple destinations,
non-room destinations, and exit chains are stored for inspection but cannot
be executed. Unlink an exit before replacing its links.

Linking a room sets its drop-to to another room; `HOME` drop-tos are not yet
supported. Linking a persona sets its home to a room. A thing's home can be
a room, thing, or persona. Drop-to behavior itself is not implemented.
`@unlink` removes exit links or a room's drop-to; it resets a persona's home
to the player start room and a thing's home to its owning persona (or the
owning group's owner). Unlike legacy MUCK, unlinking an exit does not clear
its `ZONE` flag.

### `@teleport` and `@attach`

```text
@teleport #42
@teleport HOME
@teleport Box=#42
@teleport #42=#1
@attach #43=here
```

`@teleport` without an object moves the selected persona. A persona can only
be moved to a room; a thing or script can be moved to a room, thing, or
persona; and a room can be reparented to another room. The global environment
cannot be moved. `HOME` selects the object's home (the global environment for
a room, or the owner for a script). Containment cycles are rejected.

`@attach` moves an exit or action to a room, thing, or persona. Use it rather
than `@teleport` for exits. Inherited exits and actions attached to non-room
objects do not execute yet.

## `quit`

```text
quit
```

Sends a goodbye message and disconnects the client.
