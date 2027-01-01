# MPI function implementation status

This inventory tracks the 128 legacy built-in names in TinyMIRE's
[`FunctionTable`](../src/main/java/org/tinymire/mpi/FunctionTable.java).
The list also matches the `include/mfunlist.h` in the locally supplied
`muck_master` source tree inspected for this document. It does not imply
that every detail has been compared with that tree or with deployed world data.
The inventory was checked on 2026-12-29. Names are case-insensitive; update
this table when the registry, function bodies or description allowlist change.

The columns distinguish two different execution paths:

- **Description** is the live, restricted MPI evaluator used by `look` for
  an authorized receiver's `/_/de`, `/_/rde`, or a local detail. `Yes` means the name
  is permitted; `Partial` highlights important restrictions or differences;
  `No` means it is not available in that evaluator. Permission checks and
  errors still apply.
- **Interpreter** indicates whether the standalone Java `MpiEngine` has a
  registered function body. `Yes` does **not** mean it is wired to the live
  world: world operations depend on a supplied `MpiWorld`, and the repository's
  emulator is for tests. `No` means the registry's placeholder aborts with
  “Not implemented.” The description evaluator has separate implementations
  for some functions, so the two columns can differ.

Availability is not a claim of full legacy compatibility. Common constraints
and known differences apply even where the table says `Yes`: arithmetic uses
32-bit integer conversion; text operations use Java strings; list and loop
work is bounded. Description evaluation has limits on source, output,
recursion, calls and property reads, and rejects unavailable built-ins before
evaluating their arguments. The ordinary interpreter has different fallback
and truncation behavior. See
[description execution](objectmethods.md#implemented-first-slice-local-describe)
and [MPI research](mpi.md) for authority, details and open questions.

## Legacy built-ins

| Function | Description | Interpreter | Notes |
|---|---|---|---|
| `abs` | Yes | Yes | Integer absolute value. |
| `add` | Yes | Yes | Integer addition. |
| `and` | Yes | Yes | Short-circuits. |
| `awake` | No | No | Presence query. |
| `center` | Yes | Yes | Width and fill are bounded. |
| `commas` | Yes | Yes | Formats a list; optionally evaluates a mapping expression. |
| `concat` | Partial | Yes | Description reads authorized legacy lists or ARRAYs, joins as prose; no implicit evaluation. |
| `contains` | No | No | Containment relationship. |
| `contents` | No | Yes | Interpreter object-store operation only; no live description access. |
| `controls` | No | Yes | Interpreter authority adapter only. |
| `convsecs` | Yes | Yes | Epoch seconds to server-local date and time. |
| `convtime` | Yes | Yes | Server-local date and time to epoch seconds. |
| `count` | Yes | Yes | Counts items in an MPI text list. |
| `created` | No | No | Object creation time. |
| `date` | Partial | Yes | Optional offset is in hours; legacy server timezone adjustment is not modeled. |
| `dbeq` | No | Yes | Interpreter object matching only. |
| `debug` | No | No | Diagnostic evaluation. |
| `debugif` | No | No | Conditional diagnostic evaluation. |
| `dec` | Yes | Yes | Changes an invocation-local variable. |
| `default` | Yes | Yes | Evaluates fallback only when needed. |
| `delay` | No | No | Scheduled execution is not implemented. |
| `delprop` | Partial | Yes | Atomic authorized subtree deletion; standalone stores must implement atomic deletion. |
| `dice` | Yes | Yes | Random rolls; at most 8,888 dice. |
| `dist` | Yes | Yes | Distance for 2, 3, 4, or 6 numeric arguments. |
| `div` | Yes | Yes | Integer division; division by zero returns `0`. |
| `eq` | Yes | Yes | Numeric or case-insensitive text comparison. |
| `eval` | Yes | Yes | Parses the evaluated argument again in the same invocation. |
| `exec` | Partial | Yes | Inherited property execution; descriptions enforce `mpi.property`. |
| `exec!` | Partial | Yes | Strict property execution; descriptions enforce `mpi.property`. |
| `exits` | No | Yes | Interpreter object-store operation only. |
| `filter` | Yes | Yes | Evaluates a predicate over a text list; bounded iterations. |
| `flags` | No | No | Object flags. |
| `fold` | Yes | Yes | Reduces a list using an evaluated expression and scoped variables. |
| `for` | Yes | Yes | Numeric iteration; bounded iterations. |
| `force` | No | No | Command execution as another object. |
| `foreach` | Yes | Yes | Iterates over a text list; bounded iterations. |
| `fox` | No | No | Legacy novelty function. |
| `ftime` | Partial | Yes | Supports legacy format codes; explicit offset uses seconds east of UTC. |
| `fullname` | No | Yes | Interpreter object-store name only. |
| `func` | Partial | Yes | Invocation-local functions work alongside separately authorized property macros. |
| `ge` | Yes | Yes | Numeric or case-insensitive text comparison. |
| `gt` | Yes | Yes | Numeric or case-insensitive text comparison. |
| `holds` | No | No | Direct containment relationship. |
| `idle` | No | No | Presence metadata. |
| `if` | Yes | Yes | Only the selected branch is evaluated. |
| `inc` | Yes | Yes | Changes an invocation-local variable. |
| `index` | Partial | Yes | In descriptions, environmental pointer read followed by gated execution. |
| `index!` | Partial | No | Strict direct pointer read and gated execution in descriptions. |
| `instr` | Yes | Yes | Case-insensitive text search. |
| `isdbref` | No | Yes | Interpreter object-store check only. |
| `isnum` | Yes | Yes | Uses the interpreter's legacy-style number predicate. |
| `istype` | No | Yes | Interpreter object-store type check only. |
| `kill` | No | No | Cancel scheduled work. |
| `lastused` | No | No | Object metadata. |
| `lcommon` | Yes | Yes | Case-insensitive intersection, in second-list order. |
| `le` | Yes | Yes | Numeric or case-insensitive text comparison. |
| `left` | Yes | Yes | Width and fill are bounded. |
| `lexec` | Partial | Yes | Executes a pinned property list; descriptions enforce `mpi.property`. |
| `links` | No | No | Object relationships. |
| `list` | Partial | Yes | Description reads authorized legacy lists or ARRAYs, joined with carriage returns; no implicit evaluation. |
| `listprops` | Partial | Yes | Direct, authorized immediate children; legacy wildcard matching and output limit. Standalone stores must support enumeration. |
| `lit` | Yes | Yes | Returns literal argument text. |
| `lmember` | Yes | Yes | Case-insensitive text-list membership. |
| `loc` | No | Yes | Interpreter object-store location only. |
| `locked` | No | No | Lock check. |
| `lrand` | Yes | Yes | Selects a random text-list item. |
| `lremove` | Yes | Yes | Case-insensitive list difference, removing duplicates. |
| `lsort` | Yes | Yes | Legacy alphanumeric order or an evaluated comparison expression. |
| `lt` | Yes | Yes | Numeric or case-insensitive text comparison. |
| `ltimestr` | Yes | Yes | Full duration breakdown; fixes the inspected legacy multi-unit bug. |
| `lunion` | Yes | Yes | Case-insensitive union, retaining first occurrences. |
| `lunique` | Yes | Yes | Case-insensitive list deduplication. |
| `max` | Yes | Yes | Uses numeric or case-insensitive text comparison. |
| `midstr` | Yes | Yes | Positions operate on Java string indices. |
| `min` | Yes | Yes | Uses numeric or case-insensitive text comparison. |
| `mklist` | Yes | Yes | Builds a carriage-return-separated text list. |
| `mod` | Yes | Yes | Integer remainder; modulo by zero returns `0`. |
| `modified` | No | No | Object modification time. |
| `money` | No | No | Legacy currency metadata. |
| `muckname` | No | Yes | Interpreter returns a fixed TinyMIRE name. |
| `muf` | No | No | TinyMIRE does not execute MUF. |
| `mult` | Yes | Yes | Integer multiplication. |
| `name` | Partial | Yes | Description accepts only `me` or `this`, subject to identity checks. |
| `ne` | Yes | Yes | Numeric or case-insensitive text comparison. |
| `nearby` | No | No | Proximity query. |
| `nl` | Yes | Yes | Returns a carriage return. |
| `not` | Yes | Yes | Legacy-style truth test. |
| `null` | Yes | Yes | Evaluates arguments and returns empty text. |
| `online` | No | No | Presence listing. |
| `ontime` | No | No | Presence metadata. |
| `or` | Yes | Yes | Short-circuits. |
| `otell` | No | Yes | Interpreter returns notifications separately; not connected to live messaging. |
| `owner` | No | Yes | Interpreter object-store owner only. |
| `parse` | Yes | Yes | Evaluates an expression over a text list; bounded iterations. |
| `pronouns` | No | No | MPI pronoun substitution is not wired to the live pronoun service. |
| `prop` | Partial | Yes | Authorized inherited description read; inaccessible ancestors are skipped. |
| `prop!` | Partial | Yes | Authorized strict description read; no inheritance. |
| `propdir` | Partial | Yes | Tests for authorized direct descendants; standalone stores must support enumeration. |
| `rand` | Partial | Yes | Selects a property-list entry randomly and parses it; not `lrand`. |
| `ref` | Partial | Yes | Description accepts only `me` or `this`, returning a dbref. |
| `right` | Yes | Yes | Width and fill are bounded. |
| `secs` | Yes | Yes | Current epoch seconds from the interpreter clock. |
| `select` | Partial | Yes | Searches downward for a nonempty property-list entry; returns data. |
| `set` | Yes | Yes | Changes an invocation-local variable, not a property. |
| `sign` | Yes | Yes | Integer sign. |
| `smatch` | Yes | Yes | Legacy-style wildcards with a shared matching-work limit. |
| `stimestr` | Yes | Yes | Most significant duration unit. |
| `store` | Partial | Yes | Authorized STRING write; empty value clears only the named value. |
| `strip` | Yes | Yes | Strips text using the current Java implementation. |
| `strlen` | Yes | Yes | Counts Java UTF-16 code units, not UTF-8 bytes. |
| `sublist` | Yes | Yes | Text-list selection; also used by `{&variable}` syntax. |
| `subst` | Yes | Yes | Description output is bounded. |
| `subt` | Yes | Yes | Integer subtraction. |
| `tell` | No | Yes | Interpreter returns notifications separately; not connected to live messaging. |
| `testlock` | No | No | Lock test; legacy polarity needs care. |
| `time` | Partial | Yes | Optional offset is in hours; legacy server timezone adjustment is not modeled. |
| `timestr` | Yes | Yes | Abbreviated duration. |
| `timesub` | Partial | Yes | Selects a property-list entry by time and parses it. |
| `tolower` | Yes | Yes | Uses Java case conversion. |
| `toupper` | Yes | Yes | Uses Java case conversion. |
| `type` | No | Yes | Interpreter object-store type only. |
| `tzoffset` | Yes | Yes | Server or named-zone offset in seconds east of UTC. |
| `usecount` | No | No | Object usage metadata. |
| `v` | Yes | Yes | Reads an invocation-local variable. |
| `version` | No | Yes | Interpreter returns a fixed MPI version string. |
| `while` | Yes | Yes | Conditional iteration; bounded iterations. |
| `with` | Yes | Yes | Defines an invocation-local variable. |
| `xor` | Yes | Yes | Legacy-style truth test. |

Description property operations use the receiver owner's ordinary authority
and applicable grants, not wizard-derived authority. They support selected
typed-property conversions, matching, inheritance and live authorization
rechecks, but not every legacy conversion or world operation. In particular,
`index` and `index!` automatically evaluate the second property's value.
See the [description contract](objectmethods.md#implemented-first-slice-local-describe)
for the exact list precedence, supported types, limits and failure behavior.
Description `rand` and `timesub` fail on missing or empty lists; `select`
does not require a count and searches at most 1000 positions, subject to the
property-read budget. Native ARRAYs use one-based element positions, including
elements containing carriage returns; an ARRAY takes precedence over numbered
properties on the selected source even for nonpositive `select` indices.
Numbered list operations, including standalone `lexec`, pin the nearest
eligible source and a single line format. Standalone execution uses its
reference permission policy rather than the live database gates.
`timesub` uses Java long arithmetic for epoch calculations; this need not
reproduce overflow in a legacy server's native `long`.

The time conversions use the engine clock's zone, normally the server's
local zone, with English names for legacy date formats. `{ftime:format}`
formats the current local time. `{ftime:format,tz[,secs]}` instead treats
`tz` as a fixed offset in **seconds east of UTC**, from -64800 through 64800,
and applies it to the current time or the supplied epoch seconds. `%Z`
therefore reports a GMT offset for explicit offsets rather than inferring a
named zone. `{tzoffset}` returns the server zone's current offset, including
daylight saving. `{tzoffset:zone[,secs]}` returns the offset for a Java
time-zone ID such as `America/New_York` at the current time or the supplied
epoch seconds. The timestamp must be a signed 64-bit integer; invalid zones,
invalid timestamps, and out-of-range instants fail. Zone rules include
historical and daylight-saving transitions from the installed Java time-zone
database. For example:

```text
{ftime:%Y-%m-%d %H:%M,{tzoffset:Asia/Kathmandu,1704067200},1704067200}
```

This returns `2024-01-01 05:45`. When formatting a different timestamp, pass
that same timestamp to `tzoffset`; a previously computed fixed offset does not
itself follow daylight-saving changes. `time` and `date` instead shift server
time by whole hours and do not accept these offsets directly.

`ftime` supports `%%`, `%a`, `%A`, `%b`, `%B`, `%c`, `%C`, `%d`, `%D`,
`%e`, `%h`, `%H`, `%I`, `%j`, `%k`, `%l`, `%m`, `%M`, `%p`, `%r`, `%R`,
`%S`, `%T`, `%U`, `%w`, `%W`, `%x`, `%X`, `%y`, `%Y`, and `%Z` as in the
legacy time-format manual. Unknown codes remain literal.
`convtime` accepts `HH:MM:SS MM/DD/YY` in the server zone, with years 70–99
mapping to 1970–1999 and 00–69 to 2000–2069. It normalizes days beyond the
end of a month; Java's zone rules move nonexistent local times forward and
choose the earlier offset for ambiguous local times. Seconds use 64-bit
conversion rather than a platform-dependent C `long` for `convsecs` and
the `ftime` timestamp; durations use the interpreter's 32-bit conversion.
Overflowing 64-bit values fail explicitly.

**Migration warning:** the inspected legacy `ftime` code treats the
two-argument timezone as hours with an additional server-zone adjustment,
and ignores the timezone entirely in the three-argument form. TinyMIRE
intentionally uses seconds east of UTC in both forms. Existing MPI using
`ftime` with a timezone may need changes. The inspected `ltimestr` code also
omits units after the first; TinyMIRE outputs the documented full breakdown.
The existing `{time:offset}` and `{date:offset}` behavior is unchanged:
they shift server-local time by an integer number of hours.

`commas`, `fold`, and custom `lsort` expressions run in the current
invocation, sharing its variables, authorization, output, and budgets.
The list operations abort at 512 iterations; for `fold` these exclude the
initial accumulator item. This also applies to `commas`, whose inspected
legacy implementation has no separate iteration limit. `smatch`
shares a one-million-step work limit across an invocation. Its character
matching uses Java characters and case conversion, not the legacy C byte and
locale model. It does not reproduce the legacy matcher's out-of-bounds read
when a negated character class is tested at the end of a string.

## Additional syntax and legacy macros

`{&name}` reads an invocation-local variable through `sublist`; it is parser
syntax rather than a separate registered function. `{func:...}` defines local
functions for one invocation. Description evaluation loads authorized
`_msgmacs/` property macros using the `mpi.macro` gate. The standalone
interpreter retains its legacy-style lookup against its supplied world.

The legacy world's reported `print` is a macro, not one of the 128 registered
built-ins. Description MPI supplies a special `{print:...}` that buffers
its argument as a prefix to the final result; it is not foreground messaging.
The standalone interpreter has no built-in `print`, although a supplied world
can define a property macro by that name. Other reported world macros such as
`gender`, `sex`, `species`, `minidle`, and `rpflag` are not currently supplied
by the description evaluator.

Description MPI also supplies `{exenv:field[,status]}` for read-only access
to its invocation snapshot. It is not a legacy built-in and is not available
in the standalone interpreter. See the [description contract](objectmethods.md#implemented-first-slice-local-describe)
for fields, status values, and disclosure rules.
