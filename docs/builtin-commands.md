# Built-in commands

This is a reference for commands implemented by the current proof of concept,
not a list of planned MUCK commands. See [usage and testing](usage.md) for
setup and connection instructions.

The default server has a temporary shared room and temporary player names.
The experimental persistent world is a separate, local-only mode with one
fixture persona and no authentication. It is unsafe for real data: its
authorization policy is permissive and `examine` has no property-level
privacy checks.

Command names are case-insensitive. An unambiguous prefix can be used
instead of the full name, for example `l` for `look` or `ex` for `examine`.
Exact names and explicit aliases take precedence; ambiguous prefixes request
more letters. All registered commands participate in matching, even when a
command is unavailable in the current mode. No current command requires
its full name, although future commands may do so.

| Command | Default server | Experimental world |
| --- | --- | --- |
| `help` | Available | Available |
| `look` | Available | Available |
| `go <exit>` | Unavailable | Available |
| `examine [<object>][=<properties>]` | Unavailable | Available |
| `who` | Available | Unavailable |
| `say <message>` | Available | Unavailable |
| `quit` | Available | Available |

## `help`

```text
help
```

Lists commands available in the current mode.

## `look`

```text
look
```

In the default server, displays the fixed starting-room message. In the
experimental world, displays the persona, current room, its description,
and its exits. Room descriptions come from the `STRING` property `/_/desc`;
MPI and scripts are not evaluated.

## `go`

```text
go <exit>
go north
```

**Experimental world only.** Moves through an exit in the current room and
displays the destination room. Exit names must match exactly, ignoring case;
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

**Experimental world only.** Aliases: `@examine`, `@ex`. Without a property
pattern, shows object details, including type, flags, UUID, description,
timestamps, and applicable contents, location, home, or exit destinations.
Omitting the object selects the current room.

An object can be selected by:

- `here`, for the current room, or `me`, for the fixture persona.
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

## `who`

```text
who
```

**Default server only.** Lists connected players by their temporary names.
The experimental world reports that this command is unavailable.

## `say`

```text
say <message>
say Hello!
```

**Default server only.** Displays the message to the sender and broadcasts
it to all other connected players. An empty message is rejected. Chat is
unavailable in the experimental world.

## `quit`

```text
quit
```

Sends a goodbye message and disconnects the client.
