# Built-in commands

This is a reference for commands implemented by the current proof of concept,
not a list of planned MUCK commands. See [usage and testing](usage.md) for
setup and connection instructions.

The server is a local-only prototype with password authentication.
It is unsafe for real or private data: several authorization policies remain
permissive, and locks and the complete security model are not implemented.

Command names are case-insensitive. An unambiguous prefix can be used
instead of the full name, for example `l` for `look` or `ex` for `examine`.
Within built-in matching, exact names and explicit aliases take precedence;
ambiguous prefixes request more letters. Exit-versus-built-in precedence is
described below. No current command requires its full name, although future
commands may do so.
The explicit alias `@c` continues to mean `@create`; `@ca` abbreviates
`@capability`.

After connecting, the input line is checked against exit names and aliases
in the current room, its parent rooms, and the global room. Matching priority
exits are searched first across that chain; within either priority class, the
longest matching name wins, then the nearest room. Same-room ties are
ambiguous by default. A room granted
`room.randomize_exit_ambiguity` instead chooses randomly among same-room ties.

An exit can intercept an exact built-in name or explicit alias only when that
command is marked overridable and the exit has `exit.override_builtin`. If an
input only prefix-matches an eligible built-in but exactly matches an exit
name or alias, the exit gets the first chance without an override grant; the
built-in prefix is used only if no exit matches. For example, `s` can invoke
an exit named `south;s` without a grant, while `s` still abbreviates `say`
when no exit matches. Protected built-ins reserve their exact names, explicit
aliases, and prefixes, even when a prefix is ambiguous.

The current overridable built-ins are `help`, `look`, `go`, `say`, `pose`,
`examine`, and `inventory`. The protected built-ins are `connect`, `home`, `@exits`,
`@name`, `@chown`, `@find`, `@owned`, `@contents`, `@entrances`, `@set`, `@propset`,
`@describe`, `@rdescribe`, `@success`, `@osuccess`, `@fail`, `@ofail`, `@drop`, `@odrop`,
`@action`, `@create`, `@dig`, `@open`, `@link`, `@unlink`, `@teleport`,
`@attach`, `@program`, `@capability`, `@register`, and `quit`. For maintainers, this policy
is declared by the `overridable` value in the command table in
[`MudServer.java`](../src/main/java/org/tinymire/MudServer.java). Set the
fourth `overridable` argument to `true` only for eligible commands; the
three-argument constructor in
[`CommandMatcher.java`](../src/main/java/org/tinymire/CommandMatcher.java)
defaults to `false` (protected). Keep the table and this list in sync.
Built-in protections are determined from the first input word, including for
multiword exit names. `go <exit>` remains available without an override grant.

| Command | Availability |
| --- | --- |
| `help` | Before and after connecting |
| `connect <persona> <password>` | Before connecting |
| `look` | After connecting |
| `go <exit>` | After connecting |
| `home` | After connecting |
| `say <text>` | After connecting |
| `pose <text>` | After connecting |
| `examine [<object>][=<properties>]` | After connecting |
| `inventory` | After connecting |
| `@exits [<object>]` | After connecting |
| `@find [<pattern>][=<filters>[=<output>]]` | After connecting |
| `@owned [<owner>][=<filters>[=<output>]]` | After connecting |
| `@contents [<object>][=<filters>[=<output>]]` | After connecting |
| `@entrances [<object>][=<filters>[=<output>]]` | After connecting |
| `@name <object>=<name>` | After connecting |
| `@chown <object>[=<player>]` | After connecting; unquelled WIZARD only |
| `@set <object>=<property>:<value>` | After connecting |
| `@propset <object>=<type>:<property>:<value>` | After connecting |
| `@describe <object>=<message>` | After connecting |
| `@rdescribe <object>=<message>` | After connecting |
| `@success <object>=<message>` | After connecting |
| `@osuccess <object>=<message>` | After connecting |
| `@fail <object>=<message>` | After connecting |
| `@ofail <object>=<message>` | After connecting |
| `@drop <object>=<message>` | After connecting |
| `@odrop <object>=<message>` | After connecting |
| `@action <name>[;<alias>...]=<source>` | After connecting |
| `@create <name>` | After connecting |
| `@dig <name>[=<parent>]` | After connecting |
| `@open <name>[;<alias>...][=<destinations>]` | After connecting |
| `@link <object>=<destinations>` | After connecting |
| `@unlink <object>` | After connecting |
| `@teleport [<object>=]<destination>` | After connecting |
| `@attach <action>=<source>` | After connecting |
| `@program #<option> ...` | After connecting |
| `@capability #<option> ...` | After connecting |
| `@register [#me\|#prop <object>[:<directory>]] [<object>=]<name>` | After connecting |
| `quit` | Before and after connecting |

## `help`

```text
help
```

Lists commands available before or after selecting a persona.

## `connect`

```text
connect <persona> <password>
connect Explorer <password>
```

Selects an existing persona by exact, case-insensitive name. Both the persona
and its owning user must be active, and the persona must be in a room.
Persona names are unique case-insensitively and cannot contain spaces.
The final space-separated word is the required password argument.

The owner's password is checked first, followed by the persona's legacy
password on mismatch. Locked placeholders cannot authenticate. Passwords
must use printable ASCII without spaces; malformed or truncated input is
rejected. Failed attempts can temporarily block the IP and lock the attempted
personas. See [authentication](security.md#authentication-and-login-abuse).
Multiple connections may select the same persona and share its location.
To select a different persona, disconnect and reconnect.

## `look`

```text
look
look [at] <local-object>
look [at] <room-detail>
look [at] <target> on <container>
look [at] <target> in <container>
look [at] <target>=<container>
look [at] <persona>'s <target>
look [at] <persona> <target>
look here
look me
lookat <local-object>
read <local-object>
```

`look`, `look here`, `look at`, and bare `lookat` display the current room.
`lookat`, `looat`, `loat`, `lat`, `read`, `rea`, and `re` use the same local
look behavior; they are overridable under the normal exit-dispatch rules.
The aliases have no distinct remote-description behavior.

The target may be the current room, the viewer, or a persona, thing, script,
or exit directly in the room or carried by the viewer. Names and exact exit
aliases use local matching; a direct reference or registration must still
identify a local target. A directly contained object can be selected with an
explicit local container. An inherited environment exit is not a local
target. Ambiguous names are reported rather than choosing a match.

`look` also searches details on the current room. For example, a room
controller can create a detail with two names:

```text
@set here=/_details/blue window;glass:A stained glass window.
look glass
```

Detail names and aliases are case-insensitive; partial names match the
beginning of an alias or a word after a space. An exact visible object wins
over an exact detail; an exact detail wins over a partial object match,
including an ambiguous or inaccessible partial match. Detail namespaces are
searched in order: exact `/_thing/<name>`, then `/_details/<aliases>`,
then `/_look/t-<aliases>`. In each alias namespace, exact matches beat
partial matches; multiple properties at the winning level are ambiguous.
When choosing among details, a higher-priority namespace takes precedence
even if its match is partial. Against a partial object match, an exact detail
in any namespace wins.
Only direct entries are details; slashes in detail names and reference,
registration, or `*player` syntax do not select a detail. A detail displays
its description without the room name or contents.

Details can also be selected on a local persona or thing, including one
carried by the viewer, or explicitly on `here`. For example:

```text
@set me=/_details/eyes;gaze:Bright green eyes.
look at Explorer's eyes
look eyes on Explorer
```

The whole argument is matched as a local object or room detail first;
an exact explicit-container detail can also beat a partial whole-argument
object match. `on`, `in`, `=`, and persona possessives act as separators;
multiple valid parses are ambiguous. A maximum of 64 separators is accepted.
A local persona name can also precede the target without a separator. A target
can be a detail or a directly contained object.

The [remote-look policy](user/capabilities.md#remote-look-policy-prototype)
applies to details on local personas and things and to objects inside them.
With no applicable rule or
type default, **their details are visible by default** to an otherwise
authorized local viewer. A controller can set
`@capability #remotelook me=deny` to deny such looks on their persona;
controllers and unquelled wizards bypass the denial. This setting covers
all details on the object, not individual names. Contained objects require
an allow on the container or target unless the viewer controls the container.
Current-room details and direct objects in the room or viewer's inventory
use ordinary local-look authorization instead.

The room display contains its name, description, and visible contents.
Ordinary objects show their description without a name prefix; if no
description is present, they show `You see nothing special.` An empty
description result displays the same message for any target, including a
room or detail. A missing room description is omitted. The `Contents:` header,
or `Carrying:` for a persona, appears only when there are visible entries.
The viewer is excluded from the room's contents. Existing collection and
identity permissions govern which names are shown; a DARK room can hide its
contents. DARK things and exits can be looked at or listed only by their owner
(including a group owner) or an unquelled wizard. A hidden container does not
itself prevent an otherwise authorized named look inside it. `look` does not
yet display room outcomes or obvious exits; use
`@exits` where permitted. Connection and movement use the same room
presentation.

The internal
[`describe` method](objectmethods.md#implemented-first-slice-local-describe)
checks the request and evaluates the `STRING` property `/_/de`, or the
matched detail, using restricted MPI. For an object inside another local
container, it instead selects a nonempty `/_/rde`, falling back to
`/_/de` if the remote source is missing or empty before evaluation.
This does not grant direct property
access. A missing description is omitted by the method; a non-`STRING`
description or MPI failure is an error. The method retains empty strings;
the fallback message is presentation. General MPI world operations and scripts
are not executed. Look events are not implemented.

## `home`

```text
home
```

Moves the selected persona directly to their configured home room, then
displays that room. It does not require teleport permissions on the source
or destination. Carried objects stay carried, nested contents stay in their
containers, and attached actions stay attached; objects are deliberately not
sent to their own homes.

Other connected personas in the departure room receive:

```text
Persona goes home.
```

`Persona` is replaced by the departing persona's name. All connections using
that persona receive these four lines in order:

```text
There's no place like home...
There's no place like home...
There's no place like home...
You wake up back home.
```

Other connected personas in the destination room receive:

```text
Persona has come home.
```

Messages are sent only after the movement commits, using departure and arrival
audiences captured with the move and the usual room-message permissions.
Delivery remains best-effort. When already home, other personas in the room
receive both announcements. An invalid home or denied movement or room
messaging leaves the persona in place and sends no home messages.

`home` accepts no arguments and cannot be intercepted by exits. `h` is
ambiguous between `help` and `home`; use `he` or `ho`.

## `go`

```text
go <exit> [arguments]
go north
```

Moves through a matching exit and displays the destination room. Exit names
and semicolon-separated aliases match case-insensitively as whole names,
including spaces; the next character must be a space or the end of input.
An exit linked to a script accepts trailing arguments automatically. Other
exits accept a suffix only if they have HAVEN or the `exit.accept_arguments`
public object policy. A suffix consisting only of spaces also requires this
behavior. Exactly one separating space is removed; any further spaces and
trailing spaces remain in the argument text. Without a suffix the arguments
are the empty string.

Exits are searched from the current room through its parent chain to the global
room. Priority beats ordinary exits, then the longest matching name wins,
then the nearest room. For example, `x y z` matches `x y` over `x` when both
are eligible and have equal priority. Multiple matches at the winning room
are ambiguous unless that room has the `room.randomize_exit_ambiguity`
capability. The `go` command remains available
for legacy command-line use. A selected exit that is denied or unavailable
does not fall back to a shorter match. Movement persists across reconnects.

Single links to rooms and `HOME` work. An active persona can also run a
single linked, enabled script with a published JavaScript or enabled Lua
revision; the persona remains in the current room. See the
[JavaScript](javascript.md#current-experimental-api) and
[Lua](user/lua.md) APIs.
Unlinked, multiple-destination, other non-room, and ambiguous exits are
rejected by default. Locks and other legacy movement rules are not enforced.

Grant these capabilities to an exit object using:

```text
@capability #grant <exit-ref>=exit.dispatch_priority global
@capability #grant <exit-ref>=exit.override_builtin global
```

`<exit-ref>` is an object reference to the exit. The room capability
`room.randomize_exit_ambiguity` opts a room into random selection for
same-room ties. These grants are managed by authorized capability managers;
they are not ordinary exit-owner settings.

An exit controller may enable argument matching without HAVEN:

```text
@capability #objectgrant <exit-ref>=exit.accept_arguments *
@capability #objectrevoke <exit-ref>=exit.accept_arguments *
```

Only the public `*` object policy is supported for this behavior. HAVEN and
the explicit policy are independent sources; clearing either leaves the other
effective. This setting changes matching, not permission to invoke a script.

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
examine here=/_/de
examine here=/_/*
examine here=/_/**
```

Aliases: `@examine`, `@ex`. For an object the caller controls, without a
property pattern this shows details including type, flags, UUID, description,
timestamps, and applicable contents, location, home, or exit destinations.
For an uncontrolled object it shows only the owner, even with a property
pattern. Omitting the object selects the current room.

An object can be selected by:

- `here`, for the current room, or `me`, for the selected persona.
- A case-insensitive local name for an object in the room or carried by the
  persona. Exact names take precedence over word-prefix matches.
- An exact exit alias on the persona, a nearby thing, or an environment room.
  Priority exits take precedence; ties at the same distance are ambiguous.
- `$name` or `$#group:name` as described under [`@register`](#register).
- `*name` for a persona anywhere, available to an unquelled WIZARD.
- `#` followed by a numeric dbref or a full, canonical UUID. Numeric dbrefs
  may include ignored trailing ASCII letters and digits, such as `#1RAL`.
  A bare UUID-shaped string is treated as a local name, not a reference.

Related-object displays follow the
[object visibility rules](security.md#object-information-visibility):
they may show only a name or dbref, or include the type and alphabetically
ordered flag initials, for example `Start/Limbo(#1RAL)`. Account objects and
account ownership are hidden. Controlled-object contents and exit-destination
listings are bounded at 4,096 entries and fail explicitly if exceeded. Locks
and several legacy fields are not implemented.

With a nonempty pattern after `=`, lists matching properties and a count.
An empty pattern shows object details instead. Property paths are
case-insensitive; a trailing slash lists that directory, and `*` matches
within one path component. A final `**` lists all descendants. Patterns
also support `?`, character classes such as `[a-z]` and `[^a-z]`, word
alternatives such as `{red|blue}`, and backslash escaping. Properties may
have both a value and children, or be directories without values. Listings
use type prefixes; newer property types use prototype-specific prefixes.

Property listings omit paths the caller cannot read; their counts include
only visible entries. See [property access](security.md#property-access).
`look` separately displays an authorized description even though its source
property is private.

## `inventory`

```text
inventory
inv
i
```

Lists objects directly carried by the selected persona, newest arrivals first.
Attached exits/actions, room children, and USER accounts are excluded. Objects
inside carried containers are not expanded. An empty inventory is reported
explicitly. This command does not accept arguments.

## `@exits`

```text
@exits
@exits here
@exits me
@exits Box
```

Lists exits/actions directly attached to the selected object, newest arrivals
first, with each exit's destinations in link order. Omitting the object selects
the current room. Inherited environment exits are not included. `HOME` and
unlinked exits are shown explicitly.

The existing object-information visibility rules apply. Listing exits requires
control, a relationship-read grant on the source, or the current room.
Destinations require control of or a relationship-read grant on each exit;
otherwise `Destination: (hidden)` is shown, even if the exit is unlinked.
Names and flags use the same visibility-aware display as `examine`.
Inventory and exit listings fail explicitly above 4,096 result lines
(excluding the heading), and normal response-output limits still apply.

`@e` is ambiguous between `@examine`, `@exits`, and `@entrances`. The explicit alias
`@ex` still means `examine`; use `@exi` to abbreviate `@exits`.

## Object searches: `@find`, `@owned`, `@contents`, and `@entrances`

```text
@find workshop
@find {red|blue} apple=T!D=owners
@owned
@owned Explorer=R=count
@contents here=E=links
@contents me==locations
@entrances here=E!U
```

These commands share a filter parser, output modes, visibility checks, and
limits. Every successful search, including an empty one or count-only output,
ends with `***End of List***` and `<number> objects found.`.

| Command | Search scope |
| --- | --- |
| `@find` | Objects owned by the selected persona or by groups that persona owns. An unquelled wizard searches all non-USER objects instead. The pattern is matched case-insensitively with implicit leading and trailing `*`; an empty pattern matches all objects in scope. |
| `@owned` | Objects owned by a selected persona or group, including objects owned by that persona's groups. Defaults to the invoking persona, even for wizards. Selecting another owner requires control of that owner; ordinary group membership is insufficient. Wizards may select a remote persona by name. Use `me`, an object reference, or a registration for other owner selectors. |
| `@contents` | Direct contents of a controlled object, defaulting to `here`. Includes child rooms and attached exits, unlike `inventory`; does not recurse into containers or inherited environment exits. |
| `@entrances` | Objects with explicit exit destinations, persona/thing homes, or room drop-tos referring to a controlled target, defaulting to `here`. Each referring object appears once, including exits with repeated links. Containment, room parents, property references, and symbolic `HOME` links are not entrances. |

`@contents` and `@entrances` require control, not just locality or a
relationship-read grant on the target. No search expands persona ownership
through its USER account or includes alternate personas' objects. USER
accounts are never candidates or selectable owners. An explicit unauthorized
owner is rejected rather than silently replaced with the caller.

Name patterns use the same wildcard syntax as property patterns: `*`, `?`,
character classes, word alternatives such as `{red|blue}` or `{^red|blue}`,
and backslash escaping. For object names, `/` is an ordinary character, not
a directory separator.

### Shared filters

Filters are case-insensitive, compact letters after the first `=`:

| Filter | Meaning |
| --- | --- |
| `R`, `T`, `E`, `P`, `F`, `G` | ROOM, THING, EXIT, PERSONA, SCRIPT, GROUP. `F` retains the legacy program selector; `S` is a flag. |
| `A`, `B`, `C`, `D`, `H`, `J`, `L`, `M`, `Q`, `S`, `W`, `Z` | Require ABODE, BUILDER, CHOWN_OK, DARK, HAVEN, JUMP_OK, LINK_OK, MUCKER, QUELL, STICKY, WIZARD, ZONE respectively. |
| `U` | Unlinked: a room without a drop-to, an exit without destinations, or a script/group. Personas and things are always linked through their homes. |
| `!` | Negate the next filter: exclude a type, require a flag clear, or use `!U` for linked objects. Whitespace is ignored, including after `!`; `!!` cancels the negation. |

Filters are conjoined. The last positive type selector wins, while excluded
types accumulate; `RT` therefore selects things, not rooms or things.
The last link selector wins. Contradictory flag requirements match nothing.
`M` checks the current boolean MUCKER flag, not a legacy privilege level;
`Z` checks ZONE, not the retired ZOMBIE feature.

Unknown filters and unsupported legacy options fail explicitly. Numeric
MUCKER levels (`0`–`3`), aging (`@`), memory-size filters (`~`, `^`),
KILL_OK (`K`), and VEHICLE (`V`) are not supported.

### Shared output modes and visibility

An optional second `=` selects `owners`, `locations`, `links`, or `count`.
Omitting it, or leaving it empty, lists objects without an extra column.
Mode names accept prefixes; as in the legacy parser, `l` means `locations`
and `li` means `links`. Use `==count` for count-only output without filters.
Unsupported modes, including legacy memory `size`, are errors.

`links` shows room drop-tos, persona/thing homes, or exit destinations.
Exits display `*UNLINKED*`, `*HOME*`, or `*METALINKED*` for no destination,
a single HOME destination, or multiple destinations respectively.
Absent references display `*NOTHING*`; other object types display `N/A`.

Names and flags use existing visibility-aware object displays. Unreadable
location/link columns display `(hidden)` and persona account owners display
`(account hidden)`. Type/name filters require identity access, flag filters
require flag-read access, and link-state filters require relationship-read
access on each candidate. Candidates lacking the required access are omitted,
including from counts; filters cannot be used to probe hidden metadata.

Results are ordered by dbref, except `@contents`, which lists direct contents
in newest-arrival order followed by attached exits in newest-arrival order.
Listings fail rather than truncate above 4,096 objects or 256 KiB of formatted
object lines. `count` is not limited to 4,096 matches. All modes have a
100,000-candidate work limit after database filters, a shared wildcard-work
budget, and a five-second timeout on the candidate database query. Normal
client response-output limits still apply.

`@f` is ambiguous between `@fail` and `@find`; use `@fa` or `@fi`.
The explicit alias `@c` still means `@create`.

### Legacy evidence and intentional differences

Behavior was checked against the local TinyMUCK-Tapestries checkout
`/home/wfire/Tap/Code/muck_master/` at commit
`2c08baef12b496bf14809cce4d2d71369a0d5e40`, with the inspected files unchanged:
`src/look.c:938–1554` defines the shared parser, formatter, and commands;
`src/smatch.c:111–278` defines wildcard semantics; `src/create.c:478–522`
confirms child rooms are in legacy contents. The defaults in
`include/defaults.h:52,75` are 90-day aging and zero lookup cost. This is
source evidence, not a claim about a deployed world's configuration.

TinyMIRE intentionally has no lookup currency charge or obsolete size/level
emulation, includes its owned-group model, hides account and unauthorized
metadata, rejects unknown options, and deduplicates entrances. No historical
checkout evidence elsewhere in these documents is replaced by this comparison.

## `@name`

```text
@name Box=Wooden box
@name north=archway;arch
```

Renames a controlled object without changing its identity, location, owner,
properties, or links. Unquelled wizards may rename other people's objects.
USER accounts and personas cannot be renamed, including by wizards.
Names use the same validation as building commands, including validation of
each semicolon-separated exit alias. Renaming an exit replaces all its aliases.

## `@chown`

```text
@chown Box
@chown Box=Explorer
@chown Box=*Explorer
@chown Box=#7
```

Only unquelled wizards may change ownership, including on their own objects.
Omitting `=<player>` selects the invoking wizard; an explicitly empty owner is
an error. A new owner must be an active persona with an active USER account.
Bare player names match globally and case-insensitively; persona references,
registrations, `*name`, and `me` are also accepted. GROUP and USER recipients
are not supported.

ROOM, THING, EXIT, SCRIPT, and GROUP targets are supported; USER and PERSONA
targets are not. Ownership changes preserve location, homes, and links, but
run the existing transfer rules: affected property grants and delegations are
revoked, registration environment approval is removed, script library/invoker
approvals are revoked, and transferred exits reset to script-owner authority.
A transferred script loses WIZARD when its new owner is not a wizard.
Grant revocations are audited with the invoking wizard as the actor.
Non-wizard transfer permissions remain unresolved.

## `@set`

```text
@set here=/_/de:A quiet room.
@set me=score:^42
@set me=score:^0
@set me=notes:
@set me=:clear
@set me=STICKY
@set me=!STICKY
```

Sets a string property, or an integer when the value is `^` followed by a
signed or unsigned decimal integer. `^0` stores integer zero. To store text
such as `^42` literally, use `@propset ...=string:...:^42`.

An empty value deletes the named property **and all its descendants**.
`:clear` deletes all properties on the object. Either operation is denied
without changing anything if any affected path is not writable.

Without a colon, `@set <object>=<flag>` sets a flag, and `!<flag>` clears it.
Names are case-insensitive and accept unambiguous prefixes. Unmapped ordinary
flags require control; MUCKER and ZONE require an unquelled WIZARD. For a
mapped flag, changing it requires authority to grant or revoke all of its
capability effects. BUILDER therefore requires grant management authority.
Controllers may manage the catalog's owner-manageable object capabilities;
grant managers and unquelled wizards may manage all object capabilities.
WIZARD remains restricted to unquelled wizards. A wizard can set or clear QUELL on themselves; QUELL
suppresses wizard-derived permissions. WIZARD applies to personas and scripts;
on a script it is only an opt-in gate for eligible invoker-mode wizard
execution, not a grant of authority. BUILDER and QUELL apply only to
personas. A wizard cannot clear their own WIZARD flag.

## Message setters

For an inventory of server-recognized properties and proposed legacy
migrations, see [server properties](server-properties.md).

```text
@describe here=A quiet room.
@rdescribe me=A distant view.
@success north=You head north.
@osuccess north=heads north.
@fail north=You cannot go that way.
@ofail north=cannot go that way.
@drop north=You arrive.
@odrop north=arrives.
```

These are shortcuts for `@set <object>=<property>:<message>`:

| Command | Property |
| --- | --- |
| `@describe` | `/_/de` |
| `@rdescribe` | `/_/rde` |
| `@success` | `/_/sc` |
| `@osuccess` | `/_/osc` |
| `@fail` | `/_/fl` |
| `@ofail` | `/_/ofl` |
| `@drop` | `/_/dr` |
| `@odrop` | `/_/odr` |

Object matching, permissions, value handling, and subtree deletion are the
same as `@set`. Text after `=` is preserved, including spaces, colons, and
additional equals signs. An empty message deletes the property and its
descendants; `^42` stores an integer, just as with `@set`.
Only descriptions are currently displayed; the other messages are stored
but not evaluated during movement. Descriptions use restricted MPI, not
scripts. Controlled-object `examine` displays the raw remote description
when the viewer may read `/_/rde`. `@r` is ambiguous between `@rdescribe`
and `@register`; use an unambiguous prefix such as `@rdes` or `@reg`.

Descriptions use `/_/de`, not the former `/_/desc`. Existing disposable
worlds must move descriptions to the corrected property explicitly; there is
no fallback to or automatic rename of the old property.

The new commands make `@s`, `@d`, and `@o` ambiguous. Use `@se`, `@di`, and
`@op` to abbreviate `@set`, `@dig`, and `@open`, respectively.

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
commands require property-write authority and obey protected-path rules; an
applicable property grant can supply that authority. Use disposable synthetic
data only.

## `@register`

```text
@register
@register #me #123=lib/parser
@register #prop #456 #123=lib/parser
@register #prop #456:/other-directory #123=example
@register #me lib/
```

Without a prefix, the configured global environment is the registry.
`#me` selects the persona; `#prop` selects a controlled object and optionally
a property directory (default `/_reg`). In `#prop`, `@` selects the global
environment and an empty object before `:` selects the persona. A name without `=` lists up to 100
matching entries. Setting requires property-write authority; references are
stored as UUIDs. Use `@propset <object>=clear:_reg/<name>` to remove a value.
The aliases `@reg`, `@regi`, `@regis`, `@regist`, and `@registe` are supported.

`$name` searches the persona's registry, then eligible environment ancestors
from nearest to farthest. An ancestor is eligible when it has the same owner
or has the public
`registration.environment` object policy. A grant manager can approve or
revoke this policy using `@capability #objectgrant` or `#objectrevoke`;
approval is removed when the object's owner changes. New-world setup
approves the configured global environment initially; after an owner
change it must be approved again. A selected invalid or
dangling reference is an error, not a reason to try a more distant registry.

`$#42:name` selects group #42 explicitly, as does `$#<UUID>:name`. The
group, its owner, members, and grant managers may use that registry. Group membership does not
automatically add it to ordinary lookup. Matching does not authorize an
operation on the result.

## Building commands

These commands use the same object selectors as `examine`; room names are not
matched locally, so refer to rooms with `here`, a registration, or `#dbref`.
Each selector is filtered to the types that argument accepts before name
precedence and ambiguity checks. For example, `@attach` selects only an exit
for its first argument and a room, thing, or persona for its source; an
unrelated script with the same name does not interfere. An explicit reference
of an excluded type is reported as not found, not replaced by another object.
New objects are owned by the selected persona. Creation and optional linking
are atomic. Creating rooms, things, exits, actions, and scripts requires
BUILDER, WIZARD, or the global `build.create` capability. A creation grant
does not grant control over other people's objects. Group-owned objects are
controlled by the group and its owning persona, not automatically by all
members. Locks and zones are not enforced.

Exit and action names may contain semicolon-separated aliases; each alias must
be nonempty. Names and aliases cannot start with `#`, `$`, `*`, or `!`, be
`me`, `here`, or `home`, contain `=`, `&`, `|`, or carriage return, or have
`!` at the start of a space-separated word. The database enforces the
legacy whole-name restrictions; command validation also applies them to each
exit alias. Registration arguments, object costs, and registered-name lookup
are not implemented.

### `@dig`

```text
@dig Workshop
@dig Workshop=#1
```

Creates a room. An explicit parent must be a room. Without one, the parent
is the nearest `ABODE` ancestor of the current room's parent, or the global
environment if none exists. Explicit parents require control, LINK_OK, or
ABODE; the automatically chosen parent is permitted.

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
or persona; link it separately. The source must be controlled by the caller.
The creation response includes its dbref.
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
room or `HOME` destination can currently be traversed. A single JavaScript or
enabled Lua script destination can be invoked by an active persona. Multiple destinations,
other non-room destinations, and exit chains are stored for inspection but
cannot be executed. Unlink an exit before replacing its links.
The caller must control the linked object; unlike legacy behavior, an
uncontrolled unlinked exit cannot be claimed by linking it. Exit destinations require control
or LINK_OK; other destinations require control, LINK_OK, or ABODE (ABODE
does not make a thing linkable). HOME links are permitted.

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
The caller must control the moved object. The destination must be controlled
or JUMP_OK; moving a persona also requires control of its source or JUMP_OK.

`@attach` moves an exit or action to a room, thing, or persona. Use it rather
than `@teleport` for exits. Both the exit and its new source must be
controlled. Inherited exits and actions attached to non-room
objects do not execute yet.

## `@program`

```text
@program #create <name>=<JS|LUA>
@program #edit <script>
@program #resume
@program #language <script>=<JS|LUA>
@program #list <script>[=<start> [<end>]]
@program #versions <script>[=<offset>]
@program #show <script>=<label-or-#uuid>[=<start> [<end>]]
@program #publish <script>[=<label>]
@program #publish-delegated <script>[=<label>]
@program #authority <exit>[=script-owner|exit-owner|invoker]
@program #restore <script>=<label-or-#uuid>
@program #drop <script>=<label-or-#uuid>
```

Creation requires a language (`JS` or `LUA`, case-insensitive) and makes an
unpublished script carried by the persona; it does not enter the editor. Object
matching uses the same scope and rules as `examine`, restricted to SCRIPT
objects before precedence and ambiguity checks. `#authority` instead selects
only EXIT objects. Edit opens
the saved draft in a persona-owned in-memory buffer; other connected clients
remain in normal command mode. If the editing connection disconnects, another
connection for that persona can use `#resume`. When the last connection
disconnects, unsaved changes are discarded. Only one connection at a time can
use a persona's editor. Different personas can edit the same script: **the
last save wins**, including after a restore.
`#language` changes the saved draft's language without changing its source or
published revision. It requires permission to edit the script. An already-open
editor retains its original language, so a later save can overwrite this change.

In the editor, ordinary input is inserted at the current position. Leading
spaces and trailing spaces are preserved, tabs expand as described in
[usage](usage.md#telnet-input), and leading `"` and `:` are literal.
Enter `..` to insert a literal leading `.`. Commands are:

| Editor command | Effect |
| --- | --- |
| `.h` | Show editor help. |
| `.i [line]` | Set insertion position before a line; `$` appends. |
| `.p [start [end]]` | List numbered lines; no arguments lists the first 100. |
| `.l [start [end]]` | List lines without numbers. |
| `.del [start [end]]` | Delete a range, or the current line. |
| `.save` | Save the draft and remain in the editor. |
| `.end` | Save the draft and exit. |
| `.abort` | Exit without saving changes since the last `.save`. |

Line numbers start at 1; `^` is the first line, `$` is the last line when
listing or deleting, and `.` is the current position. Listings are limited to
100 lines per request. Blank lines and the existing final newline are
preserved. Lines rejected for truncation or unsupported input do not change
the buffer. A save error leaves the editor open.

Draft source is limited to 1 MiB, counting line-feed separators, and 4096
printable ASCII characters per line. Existing source outside those limits or
containing unsupported characters cannot be edited or listed by this
prototype; it is not silently rewritten. The database itself does not enforce
these limits.

`#list` shows the saved draft; `#versions` lists 50 revisions per page with
each revision's language and accepts a zero-based offset. `#show` lists a
revision's source using a label or the full revision UUID prefixed with `#`.
Labels are case-sensitive,
unique within a script, and optional; command-created labels cannot contain
`=` or start with `#`. When no label is supplied for a Lua draft, both
publication commands inspect its first 30 lines for standalone `--@version`
or `---@version` comment lines (additional leading dashes are accepted) and
`_VERSION = "..."` (or single-quoted)
assignment/table-field lines. The assignment may start with `local` and end
with a comma or semicolon. Values must be plain, unescaped strings; comments
take the rest of the line as the label. If either declaration is present, its
value becomes the label. Multiple declarations must agree; empty, unsupported,
conflicting, invalid or already-used labels reject publication. If neither
is present, publication remains unlabeled. An explicit label bypasses
detection. Other languages remain unlabeled unless a label is supplied.
Both publication commands syntax-check the **saved** Lua draft without running
it, and reject publication on a syntax error or when the Lua runtime is
disabled or the check cannot complete. The error includes the source line
when available; the previous published revision remains selected. This check
does not validate imports or guarantee successful execution. JavaScript
publication does not currently check syntax. Both commands snapshot the saved
draft and report the revision UUID, language and label, or explicitly say that
no label was set. `#restore` copies a revision's language and source to the draft
without publishing. `#drop` permanently deletes a non-current revision; the
published revision cannot be dropped. A deleted
revision's label becomes available for reuse. An active persona can invoke a
published JavaScript or enabled Lua revision through a single-script room exit,
as described in the [JavaScript](javascript.md#current-experimental-api) and
[Lua](user/lua.md) APIs.

`#publish-delegated` explicitly marks the new immutable revision eligible for
exit-owner execution. The publisher must have normal publication permission
and `script.publish_delegated` for the script; even a WIZARD needs that
capability. Revoking it later does not change existing revisions. `#versions`
shows eligible revisions and their publisher UUID. The publisher is responsible
for the saved draft, even if another persona edited it.

An exit controller can inspect or change its authority using `#authority`.
The default is `script-owner`; `exit-owner` selects the exit's owner, which
may be a group. An exit-owner exit cannot run an ineligible revision.
`invoker` selects the invoking persona. It requires the public
`script.invoker_allowed` policy on the linked script, and can be selected
only by a grant manager or a persona with `exit.manage_invoker` for the exit.
Invoker-mode Lua libraries also need library and invoker approval; wizard
authority requires additional W and ownership checks. Transferring the exit
resets its mode to `script-owner`; running executions retain their original
principal but must still satisfy current authorization. An incompatible mode
fails with an error without unlinking or falling back. See
[invoker mode](user/capabilities.md#invoker-mode-and-wizard-authority).

For example:

```text
@capability #grant me=script.publish_delegated object:#42
@program #publish-delegated #42=reviewed
@program #authority #43=exit-owner
```

For invocation, the exit must link to the script. A later ordinary publication
makes the current revision ineligible until another delegated publication.

## `@capability`

For an introduction, worked examples, and the permissions needed to
administer grants, see the
[capabilities and property grants guide](user/capabilities.md).

```text
@capability #catalog
@capability #grant <principal>=<capability> <scope>
@capability #revoke <principal>=<capability> <scope>
@capability #list <principal>[=<offset>]
@capability #check <principal>=<capability> [<target>]
@capability #inspect <object>[=<capability|property|gate> [offset]]
@capability #objectgrant <object>=<capability> <principal|*>
@capability #objectrevoke <object>=<capability> <principal|*>
@capability #objectlist <object>[=<offset>]
@capability #remotelook <object>[=inherit|allow|deny]
@capability #policy <object>=<policy> [inherit|allow|deny]
@capability #policydefault <object-type>=<policy> [inherit|allow|deny]
@capability #gatecreate <envprop|mpi.macro|mpi.property>=<kind> <authority> <consumer> <source> <exact|tree> <path> <effect>
@capability #gatelist <object>[=<offset>]
@capability #gaterevoke <rule-id>
@capability #audit <issuer-uuid|persona>[=<offset>]
@capability #auditactor <actor-uuid|persona>[=<offset>]
@capability #auditcap <capability>[=<offset>]
@capability #auditobject <object-uuid|object>[=<offset>]
@capability #propgrant <object|invoker>=<read|write> <recipient|*> <exact|tree> <path>
@capability #proprevoke <grant-uuid>
@capability #proplist <object|invoker>[=<offset>]
@capability #propdelegate <persona>=<read|write> <target-scope> <recipient-scope> <exact|tree> <normal|restricted> <path>
@capability #propundelegate <delegation-uuid>
@capability #propdelegations <persona>[=<offset>]
@capability #propaudit <issuer-uuid|persona>[=<offset>]
@capability #typegrant <principal-type>=<capability> <scope>
@capability #typerevoke <principal-type>=<capability> <scope>
@capability #typelist <principal-type>[=<offset>]
@capability #typeobjectgrant <target-type>=<capability> <principal|*>
@capability #typeobjectrevoke <target-type>=<capability> <principal|*>
@capability #typeobjectlist <target-type>[=<offset>]
@capability #typepropgrant <target-type>=<read|write> <recipient-scope> <exact|tree> <normal|restricted> <path>
@capability #typeproprevoke <grant-uuid>
@capability #typeproplist <target-type>[=<offset>]
```

Object matching is the same as `examine`. Scopes are `global`,
`object:<object>`, and `group:<group>` (objects currently owned by that
group). Each capability supports only its catalogued scopes. Zone scopes
are not supported.

`#remotelook` manages the separate
[remote-look policy](user/capabilities.md#remote-look-policy-prototype),
currently used for details on local containers. It does not yet enable
looking at contained objects.

`#inspect` gives object controllers and grant managers a paginated,
visibility-aware listing of direct and potentially relevant indirect
permissions and policy defaults. It is not an access decision; see
[inspecting an object's permissions](user/capabilities.md#inspecting-an-objects-permissions)
for sections, visibility, and limitations. Controller-visible `examine`
includes a shorter selection of direct rules.

The initial catalog contains:

| Capability | Scopes | Purpose |
| --- | --- | --- |
| `grant.manage` | global | Administer grants system-wide. |
| `grant.view` | group | Allow a persona who is currently a member to view grants on objects owned by that group. |
| `policy.manage` | global, object, group | Manage object policy rules in scope, not type defaults. |
| `build.create` | global | Create world objects, subject to separate source and destination checks. |
| `script.publish_delegated` | global, object, group | Publish scripts eligible for exit-owner authority; object scope requires a script target. |
| `script.approve_library` | global, object, group | Permit a persona to manage library approval for scripts in scope. |
| `script.approved_library` | object | Mark a script as an approved Lua library through a public object policy. |
| `script.approve_invoker` | global, object, group | Permit a persona to manage invoker approval for scripts in scope. |
| `script.invoker_allowed` | object | Approve a script or Lua library for invoker execution through a public object policy. |
| `exit.manage_invoker` | global, object, group | Permit a persona to select invoker mode for exits in scope. |
| `registration.environment` | object | Trust a room or thing's registrations through a public object policy. |
| `exit.dispatch_priority` | global | Let an exit outrank ordinary matching exits at any depth. |
| `exit.override_builtin` | global | Permit an exit to intercept the exact name or explicit alias of an eligible built-in. |
| `exit.accept_arguments` | object | Allow an exit to match trailing arguments through a public object policy or HAVEN. |
| `room.randomize_exit_ambiguity` | global | Randomly select among same-room matching exits instead of reporting ambiguity. |
| `link.destination` | object | Permit a non-exit link to the object. |
| `exit.destination` | object | Permit an exit link to the object. |
| `room.parent` | object | Permit an explicit new room parent; target must be a room. |
| `teleport.destination` | object | Permit teleportation to or from the object. |

These command and effective-capability checks are evaluated by jCasbin rules
using database-backed facts; some other prototype commands remain permissive.
For example, `@capability #grant me=script.publish_delegated object:#42`
grants the capability for one script. An active WIZARD persona or a persona
with `grant.manage` may grant and revoke any catalogued capability. Possession
of another capability does not itself permit granting it.

Object policies attach an object-scoped permission to the target, for a named
principal or `*` (all eligible principals). Object controllers may grant and
revoke owner-manageable object capabilities above; grant managers and
unquelled wizards may manage object policies except for capabilities reserved
for principal grants. Other
authorization and type checks for the operation still apply. `#objectlist`
lists explicit object policies, not flag effects or direct principal grants;
its visibility and 50-item pagination follow the existing grant-list rules.
`#check` evaluates all
applicable sources. Removing one source does not remove another.

Grant managers can search general capability history by issuer, actor,
capability, or referenced object. UUID searches continue to work after an
object or persona is deleted. Results contain snapshots and are paginated in
50-entry pages. History covers direct grants, object policies, type defaults,
and mapped flags plus WIZARD and QUELL. Flag changes are `FLAG_SET` and
`FLAG_CLEAR`; setting a flag that is already set does not add an entry.
`BASELINE` records describe existing state at migration, not when it was
originally granted. `METADATA` records include changes such as removal of a
deleted issuer's active-grant reference. Automatic changes and older
baselines may have no known actor or issuer. A capability check itself, and
effective changes from membership, ownership, or activity, are not grant
history events.

Property grants apply to one target, a named non-USER recipient or `*`, one
operation, and either a value (`exact`) or its value and descendants (`tree`).
A tree path of `/` covers all paths. Matching is case-insensitive and uses
path-component boundaries. Property grants are additive; revocation does not
remove independent authority. Issuing a grant or delegation returns its UUID
for later revocation. Selectors in the argument fields are single tokens;
use dbrefs or UUID references for names containing spaces.

The `invoker` target is a separate scope: its recipient must be a named
script, selected with a SCRIPT-only type filter, and its grant applies only
while that script accesses the invoking
persona itself. It does not apply to other personas or objects the invoker
owns. Ordinary property commands cannot use it. Effective-principal permissions and
other grants remain independent.

An object controller can issue grants on that object that exclude `@` paths
and, for writes, `~` paths, even when they occur below a granted subtree.
A grant manager can issue grants including those paths. A manager can also
delegate property-grant issuance and revocation to a persona. Target scopes
are `object:<object>`, `type:<object-type>`, `global`, or `invoker`; recipient scopes are
`object:<object>`, `type:<object-type>`, `*` (public grants), or `any` (named
and public grants). Eligible types exclude USER. `normal` delegates only
non-restricted paths; `restricted` includes wizard-restricted paths. A delegate
may revoke grants in scope, including grants issued by others, but cannot
delegate further without independent grant-management authority.
Only grant managers and delegates explicitly given `invoker` scope can issue
or revoke invoker grants; existing `global` and `type:PERSONA` delegations do
not include them. Recipient and path limits still apply.

For example:

```text
@capability #propdelegate Explorer=read type:ROOM type:SCRIPT tree normal /_weather
@capability #propgrant #42=read #99 tree /_weather
@capability #proplist #42
@capability #propdelegate Explorer=write invoker object:#99 tree restricted /_script_data
@capability #propgrant invoker=write #99 tree /_script_data
@capability #proplist invoker
@capability #proprevoke 01234567-89ab-cdef-0123-456789abcdef
@capability #propaudit Explorer
```

Grant managers and controllers can list a target's grants; scoped delegates
see only grants they may revoke. Listing examines at most 4,096 grants and
returns at most 50 at a time. Managers can list delegations for a persona and
search audit history by issuing persona or stable UUID, including deleted
issuers. Personas can list their own delegations. Revoking a delegation leaves
existing grants intact. Target or named-recipient ownership transfer revokes
affected grants and object-specific delegations; transferring a delegate revokes
their delegations. Transferring an invoker-granted script revokes its grants.
Audit snapshots do not always identify the actor of automatic
revocations.

Grant managers can configure live, additive type defaults for PERSONA, GROUP,
ROOM, THING, EXIT, and SCRIPT. Principal defaults grant each principal of a
type a catalogued capability and its allowed global, object, or group scope.
Target defaults give a named principal or everyone an object policy on every
target of the specified type. The usual capability type and scope checks
apply. A principal default for SCRIPT applies when the script object itself
is checked as principal; it does not select a script's execution authority.
`script.approved_library`, `script.invoker_allowed`, and `registration.environment` remain
individual-object trust decisions and cannot be type defaults.

Property type defaults grant read or write access on targets of the specified
type. The recipient is `object:<object>`, `type:<object-type>`, or `*`; script
property operations check the selected principal and top-level script.
Exact/tree matching and normal/restricted protected-path rules are the same as
property grants. Managers choose whether a default includes restricted paths.
Changes affect existing and future objects on the next operation; individual
objects cannot opt out, and other grants remain effective after removal.
Named property recipients lose their type defaults on ownership transfer or
deletion. Property-default creation and revocation appear in `#propaudit`;
capability default changes appear in the general audit.

```text
@capability #typegrant PERSONA=build.create global
@capability #typeobjectgrant ROOM=room.parent *
@capability #typepropgrant ROOM=read type:SCRIPT tree normal /_weather
@capability #typeproplist ROOM
@capability #typeproprevoke 01234567-89ab-cdef-0123-456789abcdef
```

`script.approved_library` accepts only public (`*`) object policies, not
principal grants. A persona with `script.approve_library` for a script may
grant or revoke that policy; a grant manager or unquelled WIZARD may also
manage it. `script.approve_library` itself uses principal grants, not object
policies. Approval covers future published revisions until revoked or the
script changes owner. See
[Lua libraries](user/lua.md#libraries) for loading and trust rules.

`script.invoker_allowed` likewise requires a public individual-script policy.
A grant manager or persona holding `script.approve_invoker` for the script can
manage it. `script.approve_invoker` and `exit.manage_invoker` use principal
grants, not object policies.

The server-maintained flag map currently gives BUILDER `build.create`,
LINK_OK the applicable link and room-parent permissions, ABODE non-exit
linking and room-parent permission (except on things), and JUMP_OK
`teleport.destination`. ABODE also selects default room parents independently
of these permissions. This preserves current behavior pending a flag review.

Personas can list and check grants on themselves, their objects, and objects
owned by groups they own. Current group members with the group's `grant.view`
grant can do the same for group-owned objects. Grant managers may list and
check any visible principal. `#list` shows direct grants, 50 per page; the
optional offset is zero-based. `#check` includes applicable global and scoped
grants and the prototype WIZARD/ownership rules. Without a target it checks
only global authority. Revoking one grant does not remove access supplied by
another.

Zone semantics are not implemented;
these commands do not make the server safe for untrusted connections.

## `quit`

```text
quit
```

Sends a goodbye message and disconnects the client.
