# JavaScript: experimental API and runtime evaluation

**Status:** GraalJS Community is integrated experimentally. An active
persona can invoke a published JavaScript revision through a single-script
room exit. This is a test feature, not a production security boundary.
For language-neutral requirements and migration planning, see
[extension languages](extensions.md); for MPI, see [MPI research](mpi.md).

## Current experimental API

On a disposable test world, connect as an unquelled WIZARD and enter:

```text
@program #create demo=JS
@program #edit demo
print("Hello from JavaScript!");
.end
@program #publish demo
@open run=demo
go run
```

`.end` saves the draft and exits the editor. Publishing snapshots it;
later edits do not run until published again. If a name is ambiguous, use
the `#dbref` returned when the script or exit was created. To change an
exit's destination, `@unlink` it first. Only one enabled script with a
published JS revision can be invoked this way. Multiple destinations and
exit chains do not execute.
The invoking persona stays in the room. Invocation records that persona and
the exit internally, but neither identity is exposed to JavaScript yet.

The only world API currently provided is:

```js
const prop = world.readProperty("01234567-89ab-cdef-0123-456789abcdef", "/example");
if (prop !== null) print(prop.type + ": " + prop.value);
```

The first argument is a canonical object UUID string, **not** a `#dbref`;
`examine` of a controlled object displays its UUID. The second is a property path. Lookup is
case-insensitive, repeated slashes are collapsed, and a leading slash is
optional. A missing property returns `null`. Otherwise `type` and `value`
are read-only strings. Types are `STRING`, `INTEGER`, `FLOAT`, `BOOLEAN`,
`REFERENCE`, `ARRAY`, and `DICTIONARY`. Numbers and booleans are textual,
references are UUID strings, and arrays and dictionaries are PostgreSQL JSON
text. In particular, do not convert large integers to JavaScript `Number`
when exactness matters.

The script runs as its owner by default, or as the exit owner or invoker when
explicitly configured and authorized. Wizard-derived authority is available
only in eligible invoker executions; see
[invoker mode](user/capabilities.md#invoker-mode-and-wizard-authority).
Each read checks the selected principal's current activity and property
permissions, including grants to the script.
Private and hidden property access may therefore be denied even to a script
invoked by a WIZARD. Denial and invalid arguments throw catchable exceptions;
database failures are logged and exposed as `Unable to read property.`
Invoker-scoped grants apply only to the invoking persona object and their
specified property paths. Configured property type defaults can match the
script or its effective principal as recipient. There are no property writes,
object lookup, messaging, interactive input, module imports, or nested script calls yet.

`print(...)` and `console.log(...)` write to captured standard output;
`console.error(...)` writes to captured standard error. Output goes only to
the invoking connection after successful completion, with standard error
lines prefixed `[script stderr] `. Line endings are normalized and control
characters removed. An empty successful execution reports `Script completed.`
On an uncaught exception or resource limit, captured output is discarded,
the player receives a generic failure, and details are logged on the server.
When the server is at script capacity, invocation is rejected; it is not
queued. A wall-clock deadline produces a distinct timeout message.

Each invocation uses a fresh `UNTRUSTED` isolate. Provisional limits include
128 MB isolate memory, 16 MB guest heap, one second CPU, 100,000 statements,
one guest thread, AST depth 100 and 16 KB per output stream. The configurable
defaults allow 128 concurrent script executions and 16 seconds of wall time;
128 was chosen for testing and may be far too high for production.
The deadline starts after exit resolution and invocation authorization, and
includes isolate creation and host calls. On timeout, the client receives an
error and cancellation is requested; the slot remains occupied until the
execution actually stops. Cancellation cannot guarantee immediate interruption
of a blocked Java host call. Property reads use a three-second PostgreSQL lock
timeout, five-second statement timeout, and ten-second network read timeout.
These are capped at the configured wall limit minus 200 ms, minus 100 ms, and
the wall limit itself, respectively. A connection attempt has its
own existing five-second timeout; the caller's wall deadline still applies.

The concurrency limit is global to the server's world, not per persona. A
high limit can still consume substantial native and JVM memory: 128 isolates
each have a 128 MB isolate-memory ceiling, which is not a total-process
memory limit. Tune `script.maxConcurrent` to the host before enabling wider
access. There is no reviewed OS isolation. This is a test feature, **not** a
production security boundary; see
[execution](execution.md).

## JavaScript runtime evaluation

These are exploratory measurements and security probes, not a certification.
The evaluated versions and conditions are stated in each section. Results
must not be extrapolated to other releases, machines, deployments, or
workloads without retesting.

The original probes were disposable and their harnesses and traces were not
retained in this repository. The figures below document the observations,
not a committed benchmark suite; repeatable performance and security
regression tests remain work to do.

**Assessment:** GraalJS Community's Java integration and tested sandbox
features make it a practical experimental choice, particularly because
this low-traffic social MUCK values maintainability and adequate performance
over benchmark leadership. QuickJS is a credible alternative if a separate
native worker becomes preferable. Neither has been established as a safe
production boundary here, and JavaScript is not the only possible future
extension language.

### Preliminary engine comparison

An exploratory comparison used upstream [QuickJS 2026-06-04](https://bellard.org/quickjs/)
embedded through its C API and GraalJS 25.0.5 embedded through the Polyglot
API on Ubuntu x86-64 with OpenJDK 25.0.5.1. Neither was integrated into
TinyMIRE. The GraalJS Maven dependency tree for this experiment used
`org.graalvm.polyglot:polyglot` and `org.graalvm.polyglot:js`, both at
25.0.5. Its resolved artifact POMs declared UPL, MIT, or Unicode/ICU
licenses, with no `js-isolate` or `truffle-enterprise` artifact. POM
metadata is not a substitute for a complete distribution license review.
The [25.0.5 `js-community` POM](https://repo.maven.apache.org/maven2/org/graalvm/polyglot/js-community/25.0.5/js-community-25.0.5.pom)
marks that coordinate deprecated in favor of `js`; the
[25.0.5 `js` dependency tree](https://repo.maven.apache.org/maven2/org/graalvm/js/js/25.0.5/js-25.0.5.pom)
differs from documentation that describes `js` as proprietary.
Always inspect the actual pinned version and transitive artifacts.
QuickJS is MIT-licensed. The
[JDK 25 documentation](https://www.graalvm.org/jdk25/security-guide/sandboxing/)
states that GraalVM Community does not provide sandboxing, but the
[current documentation](https://www.graalvm.org/latest/security-guide/sandboxing/#compatibility-and-limitations)
states that Community supports it starting with GraalVM 25.1 using
`js-isolate-community`. The comparison below tested 25.0.5 without that
artifact, not the newer Community sandbox. The 25.1.3 Community isolate
POMs declare MIT and UPL; the complete dependency and distribution licenses
still need review.

Disposable processes ran in a basic Linux bubblewrap namespace with no
network namespace sharing, a cleared environment, read-only runtime and
synthetic fixture mounts, CPU and virtual-address-space limits, and a
12-second external timeout. In ten fresh-process evaluations of `6 * 7`,
including namespace and process startup, QuickJS had a median of 14.3 ms
(13.3-16.8 ms) and GraalJS 866.3 ms (836.9-918.5 ms). These are small,
machine-specific samples, not representative throughput benchmarks.
GraalJS on a stock JDK ran without the Graal compiler. A single warm-context
run of 1,000 trivial evaluations took 3.8 ms for QuickJS and 27.2 ms for
GraalJS, excluding initial evaluation; GraalJS reused a cached source while
QuickJS reparsed it, so these numbers are not a controlled throughput
comparison.

Both experiments imported an allowed synthetic module and rejected a
different one; QuickJS used a custom module loader and GraalJS a restricted
filesystem selector. QuickJS's bare C context did not expose `Java`,
`process`, `require`, or `fetch`; GraalJS exposed a `Java` object but
denied a `Java.type` lookup with host lookup disabled, and did not expose
the other three. This is a narrow probe, not proof of isolation. In
particular, QuickJS's standard command-line library includes powerful
`std` and `os` modules and is not an appropriate untrusted-script host.

Both interrupted a synchronous infinite loop: QuickJS through its interrupt
handler and GraalJS through cross-thread `Context.close(true)` after the
loop began. GraalJS also stopped that loop with a 10,000-statement limit.
A 200 MiB `ArrayBuffer` failed under QuickJS's 16 MiB runtime memory limit
and in a GraalJS worker with a 96 MiB JVM heap. The latter is a
**worker-wide JVM heap limit**, not a per-context memory guarantee; neither
limit covers all process memory or every host operation. A toy cumulative
1 KiB host-output limit rejected excess output in each prototype. These
isolated cases do not establish coverage for regexes, microtasks, blocking
host calls, native memory, races, or recovery. Production output and IPC
need independently enforced bounds.

QuickJS favors small, fast-starting worker processes and provides explicit
runtime memory and interrupt APIs, at the cost of a native build, platform
packaging and a Java-to-worker protocol. GraalJS has a direct Java API and
may benefit from a long-lived worker and compilation, but needs a robust
external boundary and has significant cold-start overhead in this test.
Either approach needs a controlled module registry, authorized host calls,
process supervision, quotas and a reviewed OS isolation design. Suspended
executions would retain worker state and consume resources; neither test
established safe preemption, durable suspension, or restart recovery.
These results initially favored QuickJS for an isolated-worker prototype.
The subsequent Community sandbox experiment below changes that assessment.

### Community sandbox experiment

The separate experiment used `org.graalvm.polyglot:polyglot` and
`org.graalvm.polyglot:js-isolate-linux-amd64-community` 25.6.5.1 on
Ubuntu x86-64 and OpenJDK 25.0.5.1; see the
[25.6 release notes](https://www.graalvm.org/release-notes/25.6/) and
[versioned sandbox guide](https://www.graalvm.org/jdk25.6/security-guide/sandboxing/).
All nine resolved POMs declared UPL or
MIT/UPL, and the dependency tree did not contain the non-Community
`org.graalvm.polyglot:js-isolate` or `truffle-enterprise`. This is a
metadata check, not a complete license or native-binary distribution
review. The platform-specific isolate JAR was
about 59 MiB compressed and its extracted runtime cache about 140 MiB.
Other platforms need their corresponding isolate artifacts.

Using `SandboxPolicy.UNTRUSTED`, both the default in-process native isolate
and the experimental `engine.IsolateMode=external` ran on the installed
OpenJDK. The latter created a separate launcher process. The host supplied
an in-memory module filesystem; the policy rejected an earlier filesystem
that delegated to the real host filesystem. A permitted module loaded and
a different module was denied. An explicitly exported synthetic Java
property method returned an allowed value; a denied access raised a host
exception, which JavaScript could catch or allow to propagate. The example
did **not** call TinyMIRE's actual authorization code. Unexported methods,
host class lookup, `process`, `require`, and `fetch` were unavailable in
the tested context.

The sandbox guide describes ECMAScript 2022 as the default supported
version, while the 25.1 release notes say ECMAScript 2026 is enabled by
default. In this 25.6 sandbox, `Array.fromAsync` and `Set.prototype.union`
were present, but `Temporal` was absent. These presence checks do not
establish conformance; the supported language version needs clarification
and targeted compatibility testing.

In both modes, the configured 10,000-statement limit stopped an infinite
loop, a 200 ms CPU limit stopped a loop and a self-replenishing Promise
microtask, a 16 MiB guest heap limit stopped an allocation loop, and a
1 KiB output limit stopped excess output. Explicit cancellation after
entering a loop also worked. A script could not catch the terminal
CPU-limit cancellation as an ordinary JavaScript exception. A tested
regular expression completed rather than triggering the limit; this did
not establish regex cancellation coverage. These are isolated probes, not
proof that all workloads or host calls are bounded. The documented guest
heap accounting limit is soft; the isolate heap limit is a separate,
engine-wide ceiling. Neither replaces limits on total process memory, host
operations, wall time, or concurrent executions.

The tests used bubblewrap, a cleared environment, CPU and wall-clock
limits, a 96 MiB host JVM heap, a 128 MiB isolate heap ceiling, and a
64 GiB virtual-address-space limit. Isolate creation failed with a 16 GiB
virtual-address limit in this environment; reservation is not the same as
physical memory consumption, and the requirement may vary by platform.
These controls were experimental, not a validated production sandbox.

With the native resource cache already populated, ten fresh host processes
running `6 * 7` had median startup-to-result times of 521 ms in-process
(492-544 ms) and 578 ms external (553-603 ms). With a fresh empty cache for
each process, the corresponding medians were 1,222 ms and 1,192 ms,
respectively, including repeated extraction. These include namespace and
JVM startup and are small, machine-specific samples. The previous QuickJS
cold-start measurement was 14.3 ms under a different setup and is not a
controlled head-to-head throughput benchmark.

In single exploratory warm-host runs with a populated cache, creating and
closing five fresh engines after one warm-up took 26 ms in-process or
80 ms external. Thirty fresh contexts sharing one engine, each importing
a module and observing its own counter starting at one, took 48 ms
in-process or 180 ms external after one warm-up. These tiny workloads do
not include actual database calls or concurrent load. A separate
1,000-call loop to a trivial exported Java method took 26 ms in-process
or 86 ms external after an initial run. The documentation says engines
must not be shared between different trust domains; the shared-engine
probe is therefore relevant only within one such domain.

For a small matched computation, both engines compiled the same JavaScript
function once, called it 30 times for warm-up, then timed ten calls. Each
call ran a 200,000-iteration integer/modulo loop and returned 840003.
Across three separate processes, QuickJS took 51-54 ms for the timed calls,
the in-process GraalJS sandbox 266-275 ms, and the external sandbox
278-290 ms. QuickJS used its 16 MiB runtime limit and an interrupt handler;
GraalJS used the sandbox limits above. Their limit mechanisms and Java/C
call overhead differ, and this one loop does not represent real scripts,
database work, or sustained throughput. It does show that the GraalJS
sandbox should not be assumed faster without workload-specific testing.

#### Targeted regex cancellation probe

A later disposable standalone probe used the pinned 25.6.5.1 Community
isolate on OpenJDK 25.0.5.1, with the current runtime's in-process
`UNTRUSTED` limits, including a one-second CPU limit and 100,000 statements.
Each synthetic case ran in a separate host process with a 12-second external
timeout; it did not use TinyMIRE's world API or a database. The harness
created the regex and subject before timing a separate guest evaluation that
called `test` inside JavaScript `try`/`catch`. Context creation and setup are
excluded from the wall timings, though they can consume the context CPU budget.

An unanchored `/(.*?)\$/` search on 32,000 `a` characters returned no match
in 11.5 ms. The backreference pattern `/^(a+)+\1b$/`, tested on `a` characters
followed by `c`, returned no match with 20 `a` characters in 229 ms. With
30 and 60 `a` characters, it instead raised a host `PolyglotException`
reporting the 1,000 ms CPU limit and both resource exhaustion and cancellation,
after 1,026 ms and 1,038 ms wall time respectively. Guest `catch` did not
handle that cancellation. Closing those cancelled contexts also raised a
resource-exhaustion exception in the standalone harness.

These are individual observations, not a complexity proof or a comprehensive
regex-cancellation guarantee. The patterns have different semantics and
neither this experiment nor the native Lua probe is a controlled comparison
of engine performance. TRegex's [upstream description](https://github.com/oracle/graal/blob/master/regex/README.md)
describes automaton-based matching for many expressions and a backtracking
fallback for others, including backreferences; it is not evidence that a
particular expression selected a specific path in this pinned version.
Other patterns, construction costs, memory use, host calls and wall-clock
behavior remain to be tested.

#### External isolate boundary probe

In a separate Linux x86-64 experiment with 25.6.5.1, the external isolate
ran as a native child process. With the default launcher it inherited the
host's environment, standard streams, user identity, and user, network,
mount, and PID namespaces. Java callbacks ran in the host JVM. Closing the
context normally terminated the child.

The internal, experimental `engine.IsolateLauncher` option accepted a
custom launcher. A bubblewrap launcher failed because bubblewrap forked:
Graal's bridge checks that the isolate's immediate parent is the host JVM.
An `exec`-based launcher preserved that relationship and successfully used
separate user, network, and mount namespaces, a cleared environment, a
restricted filesystem view, and Graal's existing Unix-socket bridge.
Synthetic allowed and denied Java callbacks worked. In a disposable
PostgreSQL cluster, two existing integration tests also passed with a
temporary external-mode copy of the runtime: the real property-read
authorization and the script-exit owner/invoker checks, including tested
script and resource failures. The application's runtime was not changed
to external mode.

This is not a production sandbox. The prototype retained the host PID
namespace, inherited standard streams, and a host `/proc` view; its IPC
directory was shared with the host. A synthetic file outside the mounted
view was not readable directly or through the tested host `/proc` root
link, and a helper in the isolated network namespace could not connect
to the disposable host-loopback database. Those checks do not prove that
the filesystem, IPC, process information, or network are secure. The
launcher did not install seccomp or `no_new_privs`, and per-invocation IPC
isolation, inherited descriptors, process privileges, and OS-level resource
limits require further design and adversarial testing. Writable cgroups
were not available to the test user.

Killing the isolate while an exported Java callback was blocked did not
unblock that callback; evaluation failed only after the callback was
released. When the disposable host JVM was forcibly killed in a separate
test, its isolate child exited. These observations do not guarantee
cleanup or cancellation in every failure mode. Host calls still need their
own deadlines, and production supervision and aggregate limits remain
unresolved.

The Community sandbox is now a strong candidate: the Java API, scoped
host access, built-in limits and optional external isolate could avoid
implementing a separate QuickJS IPC protocol. External mode is explicitly
experimental, and neither mode is a substitute for reviewed operating
system isolation. Further tests should cover module revision pinning,
resource accounting across nested calls, concurrency, blocked host calls,
suspended executions, crash recovery, platform packaging and realistic
server workloads. Confirm the full license and security-support story for
the exact release.

### Sandboxing maturity and upgrade considerations

The [25.6 sandbox guide](https://www.graalvm.org/jdk25.6/security-guide/sandboxing/)
describes `UNTRUSTED` as intended for untrusted code and specifies required
restrictions, resource controls, and runtime mitigations. The same guide
states that Community support began with 25.1 and explicitly labels the
separate-process mode experimental. Do not equate that experimental status
with a claim that the entire `UNTRUSTED` policy is labeled experimental.
Nor do these statements establish a security track record or guarantee
that this particular embedding is safe.

Important concerns for this project:

- **A relatively new Community combination:** the Community isolate
  artifacts became available for sandboxing in 25.1. We have not established
  their independent audit history, vulnerability track record, maintenance
  commitments, or security support period. Treat these as unknown, not as
  evidence of a defect.
- **Evolving interface:** external mode is experimental and the launcher
  option we tested is internal. Either may change or disappear. The guide
  also warns sandbox policies can change incompatibly across major releases.
  The [25.1 release notes](https://www.graalvm.org/release-notes/25.1/)
  describe frequent feature releases and supersession; verify support and
  fixes for the exact release instead of assuming a long-lived patch line.
- **Defense in depth:** the guide recommends external isolation for operating
  environment risks. The current in-process isolate is a distinct VM-level
  fault domain, not an OS process boundary. External mode adds a separate
  address space and signal domain, but the prototype's inherited resources,
  host callbacks, and shared IPC require additional containment and review.
- **Limits have gaps:** the guide says guest heap accounting is soft,
  excludes host-callback allocations, and does not prevent all out-of-memory
  failures. CPU accounting generally excludes time waiting on IO or locks,
  and individual statements can have variable cost. Host calls, aggregate
  memory, wall time, concurrency and output need independent controls.
- **Embedding is part of the boundary:** exposed host methods and custom
  filesystems are trusted by Graal; authorization, validation, reentrancy,
  bounded allocation, safe errors and privacy remain TinyMIRE's
  responsibility. Restricting Java interop does not validate an exposed API.
- **Compatibility and packaging:** supported languages, ECMAScript features,
  host platforms, policy options and isolated artifacts vary by version.
  Verify actual binaries, transitive licenses, and the behavior of the
  deployed environment; POM metadata is not a full license review.

Before any wider rollout, establish an explicit threat model, independent
OS controls and supervision, and a dependency/advisory monitoring and
upgrade process. Re-run adversarial isolation, resource exhaustion,
blocked-host-call, concurrency, crash-recovery, and representative workload
tests on each runtime or configuration change. Require a reviewed release
and support/licensing decision; successful probes alone are insufficient.
