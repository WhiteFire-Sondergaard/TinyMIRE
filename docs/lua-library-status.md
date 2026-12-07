# Lua standard-library status

This inventory records the Lua 5.5.1 standard-library functions available to
scripts in TinyMIRE's current native runtime. The version is pinned in
[`native/lua/source.mk`](../native/lua/source.mk); the restricted environment
is assembled in [`shim.c`](../native/lua/shim.c). “Available” describes the
fresh environment provided to an enabled Lua script, not whether a script can
choose to overwrite a global during its execution.

The shim opens the base, string, math, and table libraries. It does not open
the OS library. The base `require` is replaced with TinyMIRE's UUID and registered-name,
authorized script-library loader; it is available in the server runtime
because the server installs a module reader. The shim's standalone test state
has no `require` unless a module reader is installed.

“Shim treatment” distinguishes ordinary Lua functions from functions replaced
or wrapped by the shim. The patched matcher is a separate native change in
[`pattern-budget.patch`](../native/lua/pattern-budget.patch): those functions
remain their Lua library functions, but selected matching and searching work
is charged to TinyMIRE's shared budget.

## Base library (`_G`)

| Function/global | Available? | Shim treatment |
| --- | --- | --- |
| `assert` | Yes | Unchanged |
| `collectgarbage` | No | Removed |
| `dofile` | No | Removed |
| `error` | Yes | Unchanged |
| `getmetatable` | Yes | Unchanged |
| `ipairs` | Yes | Unchanged |
| `load` | No | Removed |
| `loadfile` | No | Removed |
| `next` | Yes | Unchanged |
| `pairs` | Yes | Unchanged |
| `pcall` | Yes | Unchanged |
| `print` | Yes | Replaced with bounded output capture; arguments are tab-separated and end with a newline |
| `rawequal` | Yes | Unchanged |
| `rawget` | Yes | Unchanged |
| `rawlen` | Yes | Unchanged |
| `rawset` | Yes | Unchanged |
| `require` | Yes | Replaced with TinyMIRE's authorized script-library loader; not Lua's package searcher |
| `select` | Yes | Unchanged |
| `setmetatable` | No | Removed |
| `tonumber` | Yes | Unchanged |
| `tostring` | Yes | Unchanged |
| `type` | Yes | Unchanged |
| `warn` | No | Removed |
| `xpcall` | Yes | Unchanged |

`_G` is available as Lua's global environment table, and `_VERSION` is
available as a string. They are values, not functions. The global table is not
made read-only by the shim.

## Table library (`table`)

All Lua 5.5.1 table functions are available. The shim wraps each function to
charge an approximate work or allocation cost to the execution budget.

| Function | Available? | Shim treatment |
| --- | --- | --- |
| `table.concat` | Yes | Wrapped; charges for the selected range and string results |
| `table.create` | Yes | Wrapped; charges for requested array and hash capacities |
| `table.insert` | Yes | Wrapped; charges for the affected range |
| `table.move` | Yes | Wrapped; charges for the affected range |
| `table.pack` | Yes | Wrapped; charges for argument count |
| `table.remove` | Yes | Wrapped; charges for the affected range |
| `table.sort` | Yes | Wrapped; charges comparisons and string comparison work |
| `table.unpack` | Yes | Wrapped; charges for the selected range and string results |

## Math library (`math`)

All listed functions are available. None are wrapped or separately budgeted by
the shim.

| Function | Available? | Shim treatment |
| --- | --- | --- |
| `math.abs` | Yes | Unchanged |
| `math.acos` | Yes | Unchanged |
| `math.asin` | Yes | Unchanged |
| `math.atan` | Yes | Unchanged |
| `math.ceil` | Yes | Unchanged |
| `math.cos` | Yes | Unchanged |
| `math.deg` | Yes | Unchanged |
| `math.exp` | Yes | Unchanged |
| `math.floor` | Yes | Unchanged |
| `math.fmod` | Yes | Unchanged |
| `math.frexp` | Yes | Unchanged |
| `math.ldexp` | Yes | Unchanged |
| `math.log` | Yes | Unchanged |
| `math.max` | Yes | Unchanged |
| `math.min` | Yes | Unchanged |
| `math.modf` | Yes | Unchanged |
| `math.rad` | Yes | Unchanged |
| `math.random` | Yes | Unchanged |
| `math.randomseed` | Yes | Unchanged |
| `math.sin` | Yes | Unchanged |
| `math.sqrt` | Yes | Unchanged |
| `math.tan` | Yes | Unchanged |
| `math.tointeger` | Yes | Unchanged |
| `math.type` | Yes | Unchanged |
| `math.ult` | Yes | Unchanged |

The non-function math values `math.huge`, `math.maxinteger`,
`math.mininteger`, and `math.pi` are also available and unchanged.

## String library (`string`)

| Function | Available? | Shim treatment |
| --- | --- | --- |
| `string.byte` | Yes | Wrapped; charges result size rather than the whole input |
| `string.char` | Yes | Wrapped; charges input and result sizes |
| `string.dump` | No | Removed |
| `string.find` | Yes | Native matcher patch charges pattern scans and plain-search work |
| `string.format` | Yes | Wrapped; charges input and result sizes |
| `string.gmatch` | Yes | Native matcher patch charges pattern-matching work |
| `string.gsub` | Yes | Native matcher patch charges matching and replacement/capture-copying work |
| `string.len` | Yes | Unchanged |
| `string.lower` | Yes | Wrapped; charges input and result sizes |
| `string.match` | Yes | Native matcher patch charges pattern-matching work |
| `string.pack` | Yes | Wrapped; charges input and result sizes |
| `string.packsize` | Yes | Wrapped |
| `string.rep` | Yes | Replaced with a bounded wrapper that charges for output size and repetitions |
| `string.reverse` | Yes | Wrapped; charges input and result sizes |
| `string.sub` | Yes | Wrapped; charges result size rather than the whole input |
| `string.unpack` | Yes | Wrapped; charges input and result sizes |
| `string.upper` | Yes | Wrapped; charges input and result sizes |

The pattern patch is in the vendored Lua source build, not a Lua-level
replacement installed by `shim.c`. Its accounting is approximate and does
not make every native operation preemptible.

## OS library (`os`)

The shim does not open the OS library, so none of its functions are available
and the global `os` is `nil`.

| Function | Available? | Shim treatment |
| --- | --- | --- |
| `os.clock` | No | Library not opened |
| `os.date` | No | Library not opened |
| `os.difftime` | No | Library not opened |
| `os.execute` | No | Library not opened |
| `os.exit` | No | Library not opened |
| `os.getenv` | No | Library not opened |
| `os.remove` | No | Library not opened |
| `os.rename` | No | Library not opened |
| `os.setlocale` | No | Library not opened |
| `os.time` | No | Library not opened |
| `os.tmpname` | No | Library not opened |

## Other standard libraries

The shim also leaves `coroutine`, `debug`, `io`, `package`, and `utf8`
unavailable. The custom `require` does not expose `package` or filesystem
searchers. See [Lua scripting](user/lua.md) for module authorization, resource
limits, and runtime restrictions, and [Lua development](lua.md) for known
implementation limitations.

For the complete upstream API descriptions, see the
[Lua 5.5 Reference Manual](https://www.lua.org/manual/5.5/), especially its
[basic functions](https://www.lua.org/manual/5.5/manual.html#6.1),
[string manipulation](https://www.lua.org/manual/5.5/manual.html#6.5),
[table manipulation](https://www.lua.org/manual/5.5/manual.html#6.7),
[mathematical functions](https://www.lua.org/manual/5.5/manual.html#6.8),
and [OS facilities](https://www.lua.org/manual/5.5/manual.html#6.10). TinyMIRE
availability and modifications are determined by its pinned runtime and shim,
not by the upstream manual alone.
