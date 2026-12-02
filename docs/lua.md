# Lua as an extension language: preliminary evaluation

**Status:** Research and small local probes, not a runtime integration or a
decision to replace JavaScript. The only implemented script runtime remains
the [experimental GraalJS runtime](javascript.md). The language-neutral API
and authority requirements are in [extensions](extensions.md).

## Assessment

Lua is a plausible first language. Native Lua is designed as a small embeddable
library and its method-call syntax can support an object-oriented world API.
But the language does not by itself provide the execution boundary, resource
accounting or Java integration that TinyMIRE needs. Its pattern matching is
less expressive than JavaScript regular expressions, **not guaranteed
linear-time**. A Lua switch should be decided against an actual embedding,
not the language name alone.

Native Lua in a supervised worker, an in-process JNI binding such as
LuaJava, and the existing GraalJS Community isolate are plausible comparison
candidates. A native worker adds a protocol and platform packaging, much like
the QuickJS option. JNI or the Java foreign-function API could avoid a
separate protocol, but would put native execution in the server process and
need separate review. None of the Lua approaches has been implemented or
selected.

## Patterns and regular expressions

Lua's [patterns](https://www.lua.org/manual/5.4/manual.html#6.4.1) are
smaller than full regular expressions. They support, among other things,
character classes, repetition and captures, but not general regex alternation.
Lua's own [pattern guidance](https://www.lua.org/pil/20.4.html), written for
Lua 5.0, describes an unanchored failing search that takes quadratic time.
The Lua 5.4 experiment below confirms that the risk remains for that example.
Some other patterns can have different costs. Limiting input length helps but
does not make arbitrary patterns constant-time or make native calls preemptible.
Plain-text search via `string.find`'s plain option avoids pattern processing
when pattern semantics are not needed.

JavaScript regular expressions can also be expensive on certain engines and
patterns. Do not assume every engine backtracks on every expression:
[TRegex's upstream description](https://github.com/oracle/graal/blob/master/regex/README.md)
describes automaton-based matching for many cases and a backtracking fallback
for others. This is general upstream information, not a test of every pattern
in TinyMIRE's pinned GraalJS version. A subsequent targeted probe observed
CPU-limit cancellation of one expensive backreference pattern; see the
[JavaScript evaluation](javascript.md#targeted-regex-cancellation-probe).

An optional future server-provided matcher such as
[RE2/J](https://github.com/google/re2j) could offer linear-time matching for
its supported syntax in either language, subject to input, pattern, result
and aggregate limits. It does not support all JavaScript regex features, does
not remove an engine's built-in matcher, and has not been selected, installed,
or license-reviewed as a distribution dependency here.

## Local native Lua probes

On this machine, a disposable C harness used the installed Ubuntu x86-64
`liblua5.4-0` 5.4.8-1build1 with glibc 2.43. It created Lua states directly
in a standalone process, not in TinyMIRE and not via JNI or Java. It used the
standard libraries for fixed synthetic scripts; this was **not a sandbox**.
All experiments were run with external timeouts and used no database or world
data. The scratch harness is not part of the repository. Timings are
exploratory observations, not a benchmark suite.

| Probe | Observation |
|---|---|
| 1,000 fresh states, open standard libraries, compile and run `assert(6 * 7 == 42)`, then close | 48.5-52.9 ms in three process runs. This is a batch in an already running native process, not cold process or Java startup. |
| Ten separately compiled 200,000-iteration integer/modulo loops, count hook every 1,000 instructions | 55.0-59.7 ms in three runs, checking the result each time. This is not the identical workload or environment of the prior JavaScript experiments. |
| Counting allocator capped at 2 MiB; retain successive 100,000-byte strings | The tested allocation loop failed with Lua's `not enough memory` error; the allocator recorded a 2,023,037-byte peak. This is allocator-requested Lua memory, not process RSS or a total host-memory limit. |
| Count hook every 1,000 instructions, raising a Lua error on invocation | A simple infinite Lua loop returned `instruction budget` on the first hook. |
| Same hook, with the inner infinite loop repeatedly wrapped in `pcall` | The process had to be terminated by the five-second external timeout. In this example the script caught the hook error repeatedly; an ordinary catchable error alone was not a terminal budget. |
| After the first 1,000-instruction hook, change the hook interval to one instruction and raise on every hook | Separate repeated-`pcall`, nested-`pcall` and repeated-`xpcall` probes all returned an `instruction budget` error to the host before the two-second external timeout. They invoked the hook two, three and two times respectively. |

The last result supports retrying a terminal hook error on every instruction
after a budget is exhausted: nested protected calls need not by themselves
defeat that approach. It is not proof of terminal cancellation for every
script. Hooks are associated with Lua threads, so coroutine creation and
resumption need explicit accounting and tests. The guest must not be able to
disable or replace the hook. Cleanup and error handlers, already executing C
library functions, Java callbacks and blocked host operations also need
separate investigation and limits.

For the pattern probe, the harness prepared a string of `a` characters, then
timed compilation and execution of
`string.find(subject, "(.-)%$")`, asserting that there was no match. A
count hook set to every 1,000 instructions recorded **zero** hook calls during
each measured execution:

| Subject bytes | Elapsed time |
|---:|---:|
| 4,000 | 134 ms |
| 8,000 | 536 ms |
| 16,000 | 2,031 ms |
| 32,000 | 8,069 ms |

Each row is one observation in one run. The rough fourfold increase when
doubling input is consistent with the documented quadratic example, not a
universal complexity bound. The native pattern operation runs inside a C
library function, so the Lua instruction count did not meter its work.
The [Lua debug API](https://www.lua.org/manual/5.4/manual.html#lua_sethook)
describes count events while executing Lua functions. Wall-clock or process
supervision, or a separately bounded implementation of pattern operations,
is still necessary. This probe does not establish how LuaJ, Luau, or any
other implementation behaves.

The earlier [JavaScript measurements](javascript.md#javascript-runtime-evaluation)
include both fresh processes and warm-host tests, different versions and
different limits. They cannot be combined with these numbers into a fair
startup, memory, or throughput ranking. In particular, configured heap
ceilings are not measured memory usage. Compare fresh processes separately
from fresh contexts in a warm server, and include authorization and host-call
costs.

## Resource and isolation implications

* **CPU and cancellation:** Instruction hooks provide useful VM-level
  checkpoints, not a universal CPU or wall-time quota. Handle catchable
  errors, coroutines, expensive native functions, compilation, and blocked
  host calls explicitly. A worker deadline must actually terminate and reap
  the worker when needed; in-process cancellation requires its own evidence.
* **Memory:** Native Lua supports a custom allocator through
  [`lua_newstate`](https://www.lua.org/manual/5.4/manual.html#lua_newstate).
  A properly implemented accounting allocator can reject Lua-managed
  allocations, as the small probe illustrates. Native extensions, C stacks,
  host allocations, IPC buffers and process overhead need separate limits.
  An ordinary JVM heap is shared: a per-script LuaJ allocation ceiling is not
  established by these native results.
* **Capabilities:** Construct restricted globals and expose only deliberate
  services; do not assume standard library initialization is a sandbox.
  Filesystem, OS, debugging, arbitrary module loading, Java interop and
  binary chunks need explicit handling. World handles must not grant
  authority; each server operation checks the current principal and target.
  Bound input, output, concurrency, IPC and host calls independently.
* **Execution model:** Coroutines are useful for cooperative suspension, but
  they do not themselves provide scheduling, fairness, persistence or safe
  interruption of a blocked host function.

## Candidate runtimes and licensing

* **Reference Lua:** Native C, with an explicit C embedding API and the
  [MIT license](https://www.lua.org/license.html). The local experiment used
  5.4.8, not the current release. As of the upstream
  [version history](https://www.lua.org/versions.html), 5.5.1 is current and
  5.4.9 is the final 5.4 release; version changes are not ABI-compatible.
  Review the exact release and packaged native dependencies before adoption.
* **LuaJava:** The [`party.iroiro.luajava` JNI binding](#luajava) embeds
  native Lua directly in the JVM and is distinct from LuaJ. Its current
  release includes Lua 5.5, but does not directly expose the Lua allocator
  and instruction hook APIs needed for the controls explored above.
* **LuaJ:** Pure Java and direct JVM integration. Its
  [3.0.2 documentation](https://github.com/luaj/luaj/blob/v3.0.2/README.md)
  describes a Lua 5.2-based interpreter and standard globals that include
  Java interop; those defaults are not an appropriate restricted embedding.
  The [3.0.2 release](https://github.com/luaj/luaj/releases/tag/v3.0.2) dates
  from 2019. Current maintenance, Java 25 compatibility, cancellation,
  per-execution memory controls, actual artifacts and licenses remain to be
  checked; do not infer them from native Lua.
* **Cobalt:** A [Java fork of LuaJ](https://codeberg.org/cc-tweaked/Cobalt)
  with recent repository activity and re-entrant execution. Its compatibility,
  embedding API, limits, distribution and licenses need their own evaluation.
* **Luau:** A Lua-derived language with deliberate differences, used by
  Roblox. Its [sandbox design](https://luau.org/sandbox/) removes or restricts
  several standard facilities, but the upstream VM is native and explicitly
  warns about trusting compiler-produced bytecode. Java bindings, runtime
  limits, compatibility and distribution still need independent evaluation.

## LuaJava

[LuaJava](https://github.com/gudzpoz/luajava) is an in-process Java interface
to native Lua, not a pure-Java reimplementation. Java can create a state,
evaluate scripts and provide callbacks without a worker IPC protocol. A
script's native interpreter work can therefore use the C engine while world
calls cross the JNI boundary. This is a credible way to test the user's
object-oriented API preference, but its actual startup, callback cost, memory
and throughput have **not** been measured here. The native Lua probe above
cannot be presented as a LuaJava or GraalJS benchmark.

### Versions and packaging

The [4.1.0 release](https://github.com/gudzpoz/luajava/releases/tag/v4.1.0)
documents native Lua **5.5.0** and 5.4.8, among other engines. The project's
current main-branch README lists Lua 5.5.1, but that is not evidence that
the published 4.1.0 binary contains it. At the time of this investigation,
the [Maven `lua55` metadata](https://repo.maven.apache.org/maven2/party/iroiro/luajava/lua55/maven-metadata.xml)
lists 4.1.0 as its latest release, while upstream Lua lists 5.5.1 as current.
Review [Lua's reported bugs](https://www.lua.org/bugs.html) and the update
path for any chosen native binary.

For Lua 5.5, the published artifacts include `lua55:4.1.0`, its transitive
`luajava:4.1.0` Java API, and a separate `lua55-platform:4.1.0` native
artifact with the `natives-desktop` classifier. The latter is a
[roughly 1.5 MB compressed multi-platform JAR](https://repo.maven.apache.org/maven2/party/iroiro/luajava/lua55-platform/4.1.0/),
not measured process memory. Platform, loader and Java 25 compatibility
still need runtime testing. No dependency has been added to TinyMIRE.

### Boundaries and limits

* **Java exposure is a central concern.** The
  [Java API documentation](https://luajava.iroiro.party/java.html#open-libraries)
  says a new state initially has the `java` library. Its
  [Lua API](https://luajava.iroiro.party/api.html) documents class imports,
  reflection-like method access, constructors and Java-object access.
  The 4.1.0 Lua 5.5 [native initialization](https://github.com/gudzpoz/luajava/blob/v4.1.0/lua55/jni/mod/luacustom.h)
  also opens the [base library](https://github.com/gudzpoz/luajava/blob/v4.1.0/lua55/jni/mod/luacomp.h);
  the pinned Lua source includes `dofile` and `loadfile` in that library.
  This source inspection has not been verified against the published binary.
  Opening the `package` library also enables Java-side module loading.
  Selective library loading, eliminating all ways to recover the bridge,
  safe userdata and host callbacks must be demonstrated, not presumed.
  Simply hiding a global name has not been established as sufficient.
* **The documented bridge is not a resource sandbox.** In the 4.1.0
  [generated Lua 5.5 native wrappers](https://github.com/gudzpoz/luajava/blob/v4.1.0/lua55/src/main/java/party/iroiro/luajava/lua55/Lua55Natives.java),
  `lua_sethook` and `lua_setallocf` are listed among the omitted C functions.
  The [state constructor](https://github.com/gudzpoz/luajava/blob/v4.1.0/luajava/src/main/java/party/iroiro/luajava/AbstractLua.java)
  uses `luaL_newstate`, not a caller-supplied counting allocator.
  A fork, additional native code or another mechanism may be needed for
  per-state memory and instruction accounting. This does not rule out
  alternative extension points, but none has been validated here.
* **An in-process timeout is not equivalent to stopping native execution.**
  Java thread interruption, Lua hooks, pattern matching, host calls and
  cleanup need explicit tests. Terminating a separate worker can stop work
  the host cannot safely preempt; in-process native crashes or memory
  exhaustion can affect the whole JVM. GraalJS's current isolate also has
  important limits and is not an OS process boundary by default.
* **Concurrency:** LuaJava's [thread-safety guidance](https://luajava.iroiro.party/threadsafety.html)
  requires external synchronization for accesses sharing a main state; separate
  main states may be used on separate threads. Lua coroutines belonging to
  a state do not make that state independently thread-safe.

### Licensing and decision

The tagged [project license](https://github.com/gudzpoz/luajava/blob/v4.1.0/LICENSE)
includes MIT and Apache 2.0 notices for incorporated code, among other
notices; the project README says its example directory is GPL-3.0, unlike
the rest of the project. The published `lua55` and `luajava` POMs declare
MIT; the latter also declares JSpecify 1.0.0 and jnigen-loader 3.1.1, whose
POMs declare Apache 2.0, and the loader depends on jnigen-commons 3.1.1.
These source notices and metadata are preliminary evidence, not a completed
review of the exact native JARs, their bundled libraries, platform system
dependencies, notices and redistribution obligations.

LuaJava is worth a focused prototype, particularly for direct Java callbacks
and scripting ergonomics. It is not yet a demonstrated replacement for
GraalJS's configured isolation and per-execution controls. First establish
whether the required restrictions and cancellation can be implemented
without an unacceptable native fork; then compare both in-process and
supervised-worker configurations against the current runtime.

## Next comparison

Before switching the default language, prototype one concrete Lua embedding
alongside the existing GraalJS implementation. Use disposable fixtures and
the same host operations, output limits, concurrency and wall deadlines.
Measure cold process and warm invocation separately, real memory (including
worker and JVM), startup, repeated calls, property-read latency and
concurrent load. Test native pattern and other expensive library calls,
catchable errors, coroutines, allocation failures, denied host operations,
blocked calls, cancellation, worker cleanup and crash recovery. Inspect the
exact runtime and distribution licenses. Keep authority and the published
revision contract identical across language adapters.
