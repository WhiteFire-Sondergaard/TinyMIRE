# Built-in commands

This is a reference for commands implemented by the current proof of concept,
not a list of planned MUCK commands. See [usage and testing](usage.md) for
setup and connection instructions.

The server is a local-only prototype with no authentication. Passwords are
ignored; anyone who can reach a listener can select any eligible persona.
It is unsafe for real or private data: its authorization policy is
permissive, `examine` has no property-level privacy checks, and property
commands can change or delete properties without ownership or protected-path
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
| `examine [<object>][=<properties>]` | After connecting |
| `@set <object>=<property>:<value>` | After connecting |
| `@propset <object>=<type>:<property>:<value>` | After connecting |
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
Exit names must match exactly, ignoring case;
the `go` command is currently required rather than entering the exit name
alone. Movement persists across reconnects.

Only a single link to a room, or a `HOME` link to the persona's home room,
is supported. Unlinked, multiple-destination, non-room, and ambiguous exits
are rejected. Locks and other legacy movement rules are not enforced.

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
  by the persona. Ambiguous names are rejected.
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

## `quit`

```text
quit
```

Sends a goodbye message and disconnects the client.
