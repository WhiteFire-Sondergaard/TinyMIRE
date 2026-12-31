# Look command: legacy behavior and implementation slices

**Status:** Legacy source study and implementation plan. Slices 1 and 2 and
the explicit-container details portion of slice 3 are implemented; remaining
features are proposals, not a settled security or event API. Slices are
reviewable increments, not a commitment to reproduce every legacy detail.

## Evidence and scope

This study reads the supplied local files
`/home/wfire/Muck/muf/cmd-look/cmd-look` and `cmd-look.hlp`, referred to below
as **source** and **help**. The source identifies itself as revision 2.0
dated 1994-02-09, although it also contains later dated comments; the help
header says version 1.1.9. Line references refer to these supplied files, not
to a particular deployed revision. The source includes an external command
library and calls server matching, property, lock, and MPI primitives whose
complete behavior is not established by this study. This is not a runtime
comparison or evidence that the files exactly match the deployed world.

The source is an override for the server's `look`, not the built-in server
implementation. See also the separate legacy property-execution research in
[execution](execution.md#legacy-property-execution-soft-compatibility-requirements)
and [lock research](locks.md). Legacy observations below are distinct from
the proposed TinyMIRE behavior.

## Current TinyMIRE baseline

The built-in `look` displays the current room or a selected local object's
restricted-MPI description and visible contents. Rooms show their name;
ordinary objects do not. The same room presentation is used after movement.
Aliases are overridable under normal command dispatch. The internal `describe`
method is restricted to local receivers. See [built-in commands](builtin-commands.md#look),
[object methods](objectmethods.md#implemented-first-slice-local-describe),
and [design](design.md#command-dispatch).

## What the supplied `cmd-look` does

### Parsing and matching

The documented forms are `look [at] [<object> [on|in|= <object>]]`,
`look at <player>['s] <object>`, and `look #help [<subject>]` (help
lines 20-43). Source `main` also recognizes `#h` and `#v` prefixes for help
and version before ordinary parsing (source lines 1082-1105); help dispatch
itself is in an external library.

The user reports the existing look exit as `#1916EW`, owned by WhiteWizard,
with names `look;loo;lo;l;lookat;looat;loat;lat;read;rea;re`. This is a
reported deployed configuration, not something established from the supplied
program files. In particular, `read` and its aliases are additional
workflows, not merely prefixes of `look`.

An empty argument becomes `here`. The parser strips an initial `at `, then
tries `=`, ` in `, and ` on ` in that order. If no container was found and
the `at` flag is set, it tries possessive `'s ` or the first space as a
separator, swapping the resulting player/container and target. The flag can
also come from the invoked command name. Consequently names with spaces and
separator text have parsing ambiguities; this is not a general grammar with
escaping (source lines 224-273).

**`lookat` versus `look at`:** For nonempty target text, the program's
parser is expected to set the same `at` flag and parse the same target for
`lookat <text>` and `look at <text>`. It searches the invoked command name
for `at` if the argument did not start with `at `; this also applies to the
reported `looat`, `loat`, and `lat` aliases. The flag affects both
possessive/player-content parsing and remote-description selection. The
reported `read`, `rea`, and `re` aliases do not set it by themselves, but
an explicit `at ` argument does.

This conclusion assumes the listed exit actually dispatches to this program.
In the separately inspected `/home/wfire/Tap/Code/muck_master/` checkout at
revision `7b2210853a2bdbb8e73eb95bd313bb5beaec7f0b`, `src/match.c:364-387`
records the matched input command and remaining argument, `src/move.c:465-467`
invokes the destination program, and `src/interp.c:194-207` supplies those
as `COMMAND` and the initial argument. The local MUF manual describes
`INSTRING` as case-insensitive (`man.txt:1144-1147`). These observations
support the parser prediction, not a deployed runtime test or a guarantee
that all downstream MPI/program behavior is identical: the command strings
themselves differ. One edge case is also different: after stripping, bare
`look at` supplies `at` as the target rather than matching the `at ` prefix,
whereas bare `lookat` has an empty argument and defaults to `here`.

An explicit container is matched first using the server `match` primitive.
A transparent exit linked to a room is replaced with its destination for
target matching, while retaining the exit as the through-object. A target
inside an explicit non-exit container is looked up with `rmatch`. Otherwise
the source uses the server matcher, with a special absolute numeric-dbref
path. Server matching scope, exact-versus-prefix rules, and case handling
must be checked in the actual server and configuration rather than inferred
from this program alone (source lines 410-513).

If object matching fails, the program tries a detail on the specified
container, or the current location if there was none. No match and
ambiguity produce distinct errors; a missing target on a non-current
container gets an `on <container>` error. Matching is performed before the
separate access check (source lines 277-312, 410-513).

### Details

The lookup order is exact `_thing/<name>`, then `_details/`, then
`_look/t-`. Within the latter two directories the program first checks the
literal property name, then scans for semicolon-separated aliases and
partial matches at alias or word boundaries; multiple partial matches are
ambiguous. The exact collision, ordering, case, and directory behavior
depends in part on the property and string primitives. An object match wins
over a detail match. Details can be on rooms, people, or other objects; a
successful detail is displayed as a property-backed description (source
lines 317-408, 896-899; help lines 84-98).

The alias and partial-name scans use `instr` without case normalization
(source lines 335-346). The current legacy source implements `instr` with
case-sensitive `strncmp` (`muck_master/src/p_strings.c:460-491`), so these
scans can fail when the viewer's capitalization differs. The earlier direct
property lookup is a separate path and depends on property lookup behavior;
this is source evidence, not a deployed runtime test. TinyMIRE should treat
the case-sensitive matching as a bug rather than reproduce it.

`check-prop` also has a branch matching names against `[.@]*` that reports
success without selecting one of the detail directories. Its comment refers
to protected properties, but its exact implications depend on `smatch`
and the subsequent property parsing. Do not copy this shortcut as a detail
access rule; characterize it separately if compatibility requires it
(source lines 372-382).

### Access and remote looks

After matching, `look-ok?` permits targets whose containing object is the
current location or the viewer. For an explicit remote look in a container
located directly in the current location or viewer, `_remote_look?:no` on
the container denies the look; a detail otherwise passes, while an object
requires `_remote_look?:yes` on the container or target. Values are checked
by their first character, case-insensitively, not by a strict boolean parser.
The source then has a separate look-through branch, a matched-exit exception,
and an owner-or-wizard remote exception (source lines 110-120, 516-597).
These are observations, not TinyMIRE authorization decisions.

For a target whose containing object is a player, `do-thing` uses the
target's nonempty `_remote_desc` when that player is not the viewer or the
`at` flag is set. Otherwise it uses the ordinary description. Help describes
this as a remote description, but the code's condition is more specific
(source lines 901-917; help lines 100-113).

### Rendering and evaluation

For a room, `do-room` renders selected fields in order: name, description,
success/failure output, then contents. The ordinary room path selects
`ndsc`. A non-room equal to the viewer's location uses `ndc`: its name,
inside description `_/ide`, and contents,
without success/failure output. An ordinary player, thing, program, or
non-transparent exit **does not first print its own name**: it displays its
description and then visible contents. A missing ordinary description
produces `You see nothing special.` A detail likewise does not print a
separate name or contents. The room path directly parses its description
field rather than using the ordinary-object missing-description fallback
(source lines 697-705, 848-917, 965-981).

For `s`, a room's lock determines `_/sc` and `_/osc` or `_/fl` and `_/ofl`.
The other-facing field is prefixed with the viewer's name and sent to others
in the viewer's current location. This is observable output, not merely a
field lookup. The program lists no obvious exits: `Obvious Exits` is in its
TODO, not its own rendering path (source lines 38-48, 759-776, 848-888).
That does **not** mean the resulting room display lacks an exit list:
success-message code can generate one, as described below.

`show-field` uses `parseprop` and, if its evaluated result starts with `@`,
attempts to resolve a numeric or registered program reference and call an
eligible program. The code controls command/trigger context and handles
invalid or ineligible references differently from a successful call. This is
legacy MUF behavior, not an available TinyMIRE script binding. The precise
legacy server and program-library semantics need separate verification
(source lines 169-216, 611-695).

### Obvious exits through room success messages

The user reports that rooms currently generate obvious-exit lists through
custom code in `_/sc`, with several formats in use; the common formatter is
program `#9`. The supplied `/home/wfire/Muck/tap/muf/9.m` identifies itself
as a room success-message program. Its comments give `@suc here=@9` with
optional text as an installation example. This is a source study and a user
report, not a check of deployed room properties or a runtime comparison.

The formatter evaluates and prints optional text first, then examines the
trigger object's attached exits. It builds a comma-separated list and emits
it only if at least one entry is selected. `_exitlist_start` and
`_exitlist_end` are sought via an environment-property helper, with default
prefix `[Obvious exits: ` and suffix ` ]`. The exact helper semantics depend
on its library (9.m lines 87-112).

For each exit, the code normally includes a room link or `HOME`, excludes
other valid links unless the exit's `_visible?` starts with `y`, and excludes
any candidate whose `_visible?` starts with `n`. Other negative link values
are excluded before the visibility override is checked. A nonempty
`_exit_name` supplies the display name; otherwise the first semicolon-separated
exit name is used (9.m lines 19-24, 37-85). `HOME` is represented by `-3`
in the separately inspected legacy server's `include/db.h:283`. Link and
multi-destination behavior should be characterized against the actual
server before promising exact compatibility.

Because this is called via `_/sc`, it is part of the room's successful
outcome output, before contents in `cmd-look`; it is not an unconditional
command-generated list. Rooms may choose different success-message code,
names, and formatting. The relationship between that existing customization
and a future object method is a migration and design question.

### Contents and presence

The contents header appears only if at least one entry passes the filter.
It is `Carrying:` for a player unless the viewer is inside that player,
otherwise `Contents:`. The source excludes the viewer and rooms, but shows
the viewer's own objects before testing the other filters. It then filters
dark objects except when the containing object's owner is the viewer,
objects in dark rooms, non-linkable programs for non-wizards, and sleeping
players when sleeper hiding is active. These are legacy ownership/flag
checks, not TinyMIRE's visibility policy (source lines 781-846).

`_look/dark-sleepers?` on the viewer takes precedence when nonempty;
otherwise `envpropstr` searches from the looked-at object or detail's
container. A leading `y` hides sleepers. `_look/notify-awake` on the viewer
adds an awake/asleep suffix to players and, conditionally by build version,
zombie things. Name/dbref formatting depends on legacy viewer and object
flags and control (source lines 707-757, 951-963; help lines 65-82).

### Transparent exits and look-through

A room-linked exit with `_look_transparent?:yes` displays its own
description followed by destination-room fields unless the destination
has `_remote_look?:no`. `_show` selects `n`, `d`, `s`, and `c`; if empty,
the code tries `show`, then defaults to `ndsc`. Thus an empty value does
not select zero fields. The destination's `s` messages include the
other-facing output described above (source lines 919-949).

When resolving a target `on` a transparent exit, the destination room
becomes the matching container. A separate permission check requires
`_look_through?:yes` and no `_remote_look?:no` on the destination. A
denial uses `You can't see through that.` Transparent display and permission
to look through are distinct; the source's check order and earlier local
exceptions deserve tests rather than assumptions about every combination
(source lines 410-435, 516-597; help lines 115-137).

### Look notifications

After an allowed normal look is rendered, `main` calls `do-look-notify`
(source lines 1145-1164). `_look/notify` on an object notifies its owner;
`_look/notify-contents` on the target's location, or the detail's container,
notifies that container's owner. An object can cause both. Object `#0` is
excluded from the location-notification branch. The viewer's
`_look/notify-looker` optionally reports each notification. Message values
are parsed through MPI first: an empty or leading `n` disables, a leading
`y` selects the default, and other values are custom templates. `%name`,
`%obj`, and `%on` substitutions depend on the message, with details shown
in brackets and player objects/containers sometimes rendered as `you`
(source lines 983-1080; help lines 45-63).

The default object notice is `<%name just looked at %obj>`; the default
contents notice is `<%name just looked at %obj on %on>`. The default notice
to the viewer is `<%name has a look notify on %obj>`, with `%name` referring
to the notified object's or container's owner. Although help lists `%on`
for viewer notices, `notify-looker` substitutes only `%name` and `%obj`.
That discrepancy needs a compatibility decision rather than being presented
as working substitution.

The user reports that the legacy `_lookq` event may be non-functional on
Tapestries because `cmd-look` overrides the built-in. This has **not** been
verified here; do not assume either that it fires or that it does not.

## TinyMIRE direction and slice boundaries

The intent is to move toward `cmd-look` presentation and useful workflows,
not MUF source compatibility or automatic reproduction of legacy authority.
`PERSONA` and `SCRIPT` replace player and program in the model; USER
accounts are not in-world targets. ZOMBIE and VEHICLE are intentionally
retired. The existing UUID/dbref model, centralized authorization, object
methods, and explicit capability rules apply. See
[design](design.md#world-object-model), [security](security.md), and
[object methods](objectmethods.md). Legacy property names in this document
omit the leading slash; their corresponding TinyMIRE paths are rooted, for
example `_details/window` becomes `/_details/window`.

As an application of the project-wide
[shared-API direction](design.md#built-in-commands-and-shared-apis), `look`
should be a command parser and presentation layer that delegates permission
decisions and information retrieval to shared services and object methods.
The eventual aim is for a Lua override to perform the same look using the
invoking persona's ordinary permissions, without special grants for the look
operations. This does not bypass separate publication, invocation, or
override policy, and the required Lua APIs and execution model do not yet
exist.

Descriptions and other object/event behavior must not inherit WIZARD
authority from the object's owner. Grant necessary capabilities explicitly.
Do not treat a visible reference, a successful match, or permission to call a
method as permission to read its properties directly. General method
bindings, look events, and their authority are not implemented. Legacy `@`
MUF execution requires migration to an explicitly authorized replacement;
do not silently pretend it is already supported. Preserve or report such
content for migration review.

Each slice should update user-facing documentation and use focused tests
with synthetic objects. The suggested order is flexible; a slice must not
claim dependencies are implemented before they exist.

### Slice 1: Local look and presentation (implemented)

- Supports bare `look`, `look here`, and `look [at] <local target>`, including
  `me` and permitted references. Uses the shared matcher and visibility policy
  for names, aliases, ambiguity, and authorization.
- The reported `lookat` and `read` families are explicit overridable aliases.
  Bare `lookat` and `look at` both select the current room. There is no
  separate `at` behavior until remote descriptions are implemented.
- Renders room names, descriptions, and visible contents in the legacy order.
  Does not prepend a name for ordinary things, personas, scripts, or exits.
  Displays the ordinary-object missing-description fallback, and uses the
  same message for an empty description result on any target. Emits a
  contents header only when something is visible, using `Carrying:` for
  personas and `Contents:` otherwise.
- Replaces the prototype's `Persona:`, `Room:`, and `Exits:` presentation
  for explicit and automatic room looks. Legacy `cmd-look` does not itself
  build an obvious-exit list, but room success-message code can; preserve
  that workflow through the separate obvious-exits slice.
- Extends descriptions to the viewer and directly local personas, things,
  scripts, and exits. Caller, locality, authorization, property and ownership
  checks are revalidated. Contents require the existing collection permission,
  and entries without identity or location visibility are omitted. Outcome
  fields remain a later slice.
- Acceptance: bare look and automatic look render consistently; room and
  ordinary-object name behavior differs as above; missing, denied, ambiguous,
  hidden, empty-contents, and visible-contents cases are tested.

### Slice 2: Details (local rooms implemented)

- Local room details use exact `_thing/`, then `_details/`, then `_look/t-`
  precedence. The latter two support semicolon-separated aliases and
  case-insensitive exact, alias-prefix, and space-delimited word-prefix
  matches. Exact matches beat partial matches within each namespace;
  multiple matching properties at the winning level are ambiguous. Object
  matches and object ambiguity take precedence over details.
- Only direct entries in those namespaces are eligible, not arbitrary
  `[.@]*` paths. The room's existing `describe` authority, restricted MPI,
  permissions, and rechecks apply; displaying a detail does not grant direct
  property access. Rendering omits the room name and contents.
- Details on explicit local containers are also implemented in slice 3.
- Tests cover precedence, mixed-case and ambiguous matches, protected paths,
  evaluation and policy failures, gate use, and room rechecks.

### Slice 3: Containers and remote descriptions

- **Partially implemented:** `look` supports details on local personas and
  things using `<detail> in|on <container>`, `<detail>=<container>`, and
  `<persona>'s <detail>`. Whole-argument object and room-detail matches win;
  competing valid container parses are ambiguous. The native remote-look
  policy is checked and rechecked for these details. Explicit `here` uses
  ordinary room-detail authorization. See
  [remote-look policy](user/capabilities.md#remote-look-policy-prototype).
- Add contained-object matching and the unmarked
  `look at <persona> <object>` form. Persona names cannot contain spaces, so
  recognize a persona name at the start and treat the remainder as the target.
- An exact detail match should beat a partial object match, including an
  ambiguous or inaccessible partial object match. Slice 2 currently resolves
  objects first even when their match is partial; update that behavior and
  test it alongside explicit-container matching. A visible exact object match
  wins over an exact detail match; DARK objects invisible to the viewer do
  not block a detail or contribute to ambiguity.
- Preserve the useful `_remote_look?` and `_remote_desc` workflows where
  they fit explicit access policies. Define local-container, child, detail,
  remote-reference, and owner/control checks separately. A remote
  description does not imply access to ordinary description or inventory.
- A container's hidden-contents setting, including the DARK room effect,
  hides its contents listing but does not itself prevent an authorized
  direct look at a named object inside. Separately, DARK things and exits
  are intended to be visible in listings and lookable only by their owner
  or an unquelled wizard. This restriction also applies to identity through
  shared object-information APIs, and explicit grants do not bypass it.
  For a group-owned object, the group owner counts as its owner. Contents
  lists must omit such invisible objects even when returning UUID handles;
  specific addressing may still obtain a UUID without granting identity or
  look access. Do not implement legacy DARK-on-persona effects. These
  object-level rules are not yet implemented. A successful direct look at
  an object inside a hidden container necessarily reveals that association,
  but does not grant general inventory or relationship access.
- Proposed description selection: use the ordinary description when the
  target is directly in the viewer's inventory or current room. When the
  target is in any other container the viewer is authorized to look into,
  try `_remote_desc`, regardless of whether that container is a persona or
  thing and regardless of the command's `at` spelling. The meaning and
  interaction of container visibility and look authorization remain open.
- The future remote-description method selects and evaluates a nonempty
  `_remote_desc`, or falls back to evaluating `_/de` when that property is
  absent or empty before evaluation. Authorized invocation does not require
  the caller to read either property directly, and the caller need not know
  which source was used. The method returns its evaluated string unchanged;
  `look` displays `You see nothing special.` if that result is empty, without
  a second evaluation or fallback, as it does for other empty description
  results. Evaluation errors remain errors. Allowing owners to override method
  behavior is a future design goal, not an implemented service.
- Legacy inside-container presentation (`_/ide`, name and contents, no
  outcome) is a future case if the object model allows personas inside
  ordinary things. Do not reintroduce VEHICLE semantics implicitly.
- Acceptance: container deny versus child allow, detail versus object,
  remote-description selection and empty-result presentation, inaccessible
  references, and ambiguity.

### Slice 4: Basic lock stub and room outcomes

- For testing until expression locks exist, use one shared **basic lock**
  check across the operations that use that lock: boolean `false` in the
  primary lock property `/_/lok` means locked; otherwise it is unlocked.
  This is a temporary behavior for player-controlled conditions, not
  authorization. A database/read failure must remain an explicit error,
  not be interpreted as an unlocked value.
- Apply the shared check to the basic-lock operations as they are identified
  and implemented, including the room success/failure display and relevant
  movement/use checks. Inventory the actual call sites before changing them;
  document where the stub applies. Specialized locks such as `@chown`
  locks are a separate subject and deferred. Full lock expression parsing,
  storage, evaluation, and migration remain future work; see
  [locks](locks.md).
- Add self-facing `_/sc` or `_/fl` and other-facing `_/osc` or `_/ofl`
  with separately authorized evaluation and delivery. Define recipient
  timing and failure behavior before implementing public messages.
- Acceptance: absent, false, true, and non-boolean values; explicit read
  errors; common checks at each supported operation; correct output and
  recipients for both outcomes. Specialized locks remain unaffected.

### Slice 5: Transparent exits and look-through

- Add room-linked transparent previews and `_show` selection, including
  the legacy fallback to `show` and then `ndsc` if compatibility is chosen.
  Render exit description before selected room fields. `s` depends on the
  basic-lock and outcome slice; do not silently substitute success.
- Separately authorize previewing a destination and resolving a target
  through an exit. Preserve the `_look_transparent?`, `_look_through?`,
  and destination `_remote_look?` workflows subject to those checks.
  A link alone grants neither destination visibility nor method execution.
- Acceptance: field order and selection, non-room/unlinked destinations,
  destination denial, preview without look-through, denied look-through,
  visible detail/object, outcome recipients, and evaluation failures.

### Slice 6: Presence and contents options

- Support the viewer's `_look/notify-awake` and the viewer-first,
  environment-fallback `_look/dark-sleepers?` workflow, subject to
  presence-disclosure policy. An initial awake definition can be at least
  one active persona session, but session transitions and disclosure require
  an explicit contract. Do not display zombie status.
- Acceptance: viewer override, inherited setting, awake/asleep visibility,
  multiple sessions, and denied presence disclosure. Define how invisible
  entries interact with headers and what an unavailable status reveals.

### Slice 7: Look event and default notifications

- Queue a look event after the command's successful rendering rather than
  placing notifications inside the description method. This is a proposed
  event-service feature: no event system or scheduler exists yet. Event
  names, object/detail event shape, queue persistence, ordering, failure
  behavior, and whether automatic movement looks fire events remain open.
  Do not assume compatibility with legacy `_lookq`.
- Supply a default handler reproducing the useful `_look/notify`,
  `_look/notify-contents`, and `_look/notify-looker` workflows, including
  the distinct target and container notifications and their templates.
  Evaluate messages under explicit, bounded authority and deliver through
  the messaging boundary, with independent privacy and recipient checks.
- For a GROUP-owned object, the default recipient is the group's owning
  persona. An authorized custom event handler may instead notify the group.
  Define binding/override authority and account/persona privacy before
  exposing such customization.
- Acceptance: object and detail events, both notifications on one look,
  viewer notice, group-owner delivery, denied looks, multiple connections,
  policy changes, output/evaluation failures, and no authority amplification.

### Slice 8: Help and migration

- Provide in-game help for implemented features, and keep it synchronized
  as slices land. `#version` is optional; the legacy help library and its
  content need not be reproduced verbatim.
- Inventory legacy properties and executable descriptions during import.
  Preserve or report unsupported MUF references and ambiguous details;
  do not silently change their behavior. The importer is not implemented.

### Slice 9: Room-defined obvious exits

- Investigate an object method that lets the room determine which exits are
  presented and their display names. Preserve room-specific presentation
  choices, including the ability to vary the overall format, rather than
  requiring every room to use a single hard-coded list. Method naming,
  binding, result shape, and whether formatting is returned by the room or
  delegated to a separate presentation operation are open.
- Use `#9` as a compatibility input, including its link selection,
  `_visible?`, `_exit_name`, environment-derived prefix/suffix, optional
  success text, and empty-list behavior. Other success-message implementations
  may differ; inventory representative synthetic or otherwise authorized
  examples before deciding migration rules. Do not equate an exit's
  advertised name with permission to invoke it or reveal its destination.
- Coordinate with the basic-lock/outcome slice: legacy listing commonly
  occurs as successful `_/sc` output, whereas a dedicated method is a
  possible redesign. Decide when it runs, how its output is ordered with
  success/failure messages and contents, whether transparent previews invoke
  it, and how to avoid duplicate lists when migrated success messages already
  generate one. Preserve custom outcome text and report unsupported
  executable content rather than silently dropping it.
- Keep method calling, receiver execution, and each visibility decision
  separately authorized; do not grant WIZARD-derived authority or expose
  hidden exit identities or destinations just because a room requests a list.
  Make the eventual operation available through the same shared boundary
  for built-in and script commands.
- Acceptance: room- and HOME-linked exits, other and unlinked exits,
  visibility overrides, custom names and formats, empty lists, inherited
  formatting, outcome ordering, custom success output, duplicate suppression,
  denied visibility, and transparent-preview behavior.

## Design questions to resolve per slice

- How should TinyMIRE match local targets and detail aliases, especially
  separator-containing names, duplicate exact aliases, and direct references?
- Which reported look/read aliases should be built-ins, and should `lookat`
  and `look at` retain the legacy empty-argument and parsing differences?
- Which existing object-visibility and presence policies govern a contents
  listing without revealing hidden identity, location, or online status?
- Which operations use the basic lock, and how should the stub be retired
  without silently changing stored values or specialized locks?
- Which remote and transparent-preview requests can invoke descriptions,
  see contents, or send outcome messages? What happens on a mid-look policy
  or ownership change?
- How should room-defined obvious exits interact with success messages,
  alternate display formats, link visibility, and existing `#9`-style
  content without producing duplicate output?
- How are event handlers selected and authorized; what is delivered if
  rendering, queueing, or an asynchronous handler fails; and what may each
  recipient learn about the viewer?
