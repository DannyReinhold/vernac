---
title: Vernac 0.7.0 development plan
---

# 0.7.0 · Fast application builds and tests

This page records the design and verification work behind 0.7.0. Start with the
[release notes](../maintainers/releases/0.7.0.md) for shipped features and
[release operations](../maintainers/releasing.md) for publication.

**Release target.** A developer or agent edits an application, gets typed diagnostics, rebuilds its
runnable development version and executes the affected Vernac scenarios in a warm workspace. A fresh
checkout can also produce and run a complete Spring Boot artifact through the Vernac build tool. **0.7.0**
is the working version for the release after [0.6.0](release-0.6.0.md). The commands and budgets below are
proposed interfaces and acceptance targets.

The starting point is a Java-generating compiler, a strict whole-project resolver, an LSP with unsaved
overlays, a generated-source ownership manifest and Maven integration. The 0.6.0 test corpus supplies
expected outcomes independent of the new compiler. Use the existing Java 21 application target, JVM
provider contracts and Spring transaction boundaries when adding the interpreted execution path.
[Compiler architecture](compiler-architecture.md) · [Editor analysis](lsp-workspace-analysis.md) ·
[Generated output ownership](generated-output.md)

## Application migration checks

The Axiomant migration surfaced three gaps in Vernac 0.6.0. The 0.7.0 contracts cover
[named MVC redirects with path bindings](../contracts/inbound-mvc.md#successful-responses),
[identifier factories and signed long scenario values](../tutorials/domain-scenarios.md#ids-and-long-values-in-070),
and MVC response headers and named redirect assertions. Regression tests exercise generated POST routes returning 303 with
the created or existing ID, and a domain-only transition with an identifier reference and a
value above the `int` range.

Usecase scenarios still need a test Spring configuration that supplies the actual ports,
authorization and transaction behavior. The [Document Workspace fixture](../../examples/document-workspace-scenarios)
demonstrates that wiring. Domain scenarios can construct the aggregates and exercise behavior
without it. The [workflow example](../ai/test-usecase-fixtures.md) starts from an existing Spring
bean and checks exact business error codes. The release also includes adapter-qualified MVC
redirects, typed query parameters and opt-in HTMX navigation via `HX-Redirect`.
Uploads and other HTMX response modes have separate transport requirements.

## Implementation sequence

The critical path runs through B0, B1, B2, B3 and B4. B5 can begin CLI packaging against the clean
compiler during B1 and finish its warm path after B4. Both paths meet at B6.

| ID | Depends on | Deliverable | Proof at the milestone |
| --- | --- | --- | --- |
| B0 | 0.6.0 corpus and baseline | Pin the task board, document fixture, toolchains, real edit scripts and timing harness. Capture cold and warm Maven timings and independent expected results. | A second checkout reproduces the same fixture outcomes and reports input sizes, phase times and selected profiles. |
| B1 | B0, 0.6.0 expression contract | Complete the specification for keyword messages and shared expressions. Implement the opt-in form, type/effect checks, source locations and versioned executable representation. | Positive and invalid specimens cover a transition, port call, event, optional value and nested invariant. The original 0.6 test sources still parse and mean the same thing. [Behavior language decision](behavior-language-decision.md) |
| B2 | B1 | Implement the interpreter and JVM bridge. Run one scenario end to end, then port the task lifecycle and the document fixture's business rules. Use the same interpreter in tests and in the packaged application. | Fixed inputs yield the expected state, rejection, events and port calls through both development and Spring entry points. Read the same retained aggregate and child references after a rejected interpreted modification. |
| B3 | B2 for end-to-end proofs | Add an incremental query/dependency graph and conservative test selection. Validate edits against a clean compiler and full test oracle. | View-only, body-only, signature, role, module, schema and deletion edits produce correct results. Counts demonstrate reuse for local changes and widening for opaque inputs. |
| B4 | B3 | Host the compiler, interpreter and test runner in a per-workspace daemon. Implement atomic revisions, private client overlays, cancellation and restart. Connect CLI, LSP and a local MCP adapter. | Two independent clients edit and check concurrently. Each result names the requested revision. A stale edit, cancelled run, repeated batch and daemon restart all have reproducible outcomes. |
| B5 | B0 to start, B2–B4 to finish | Deliver the standalone build tool, its project configuration, launcher and distribution. Build warm runnable application updates and clean Boot artifacts. Share the build core with Maven integration. | A fresh generated project builds and starts using the Vernac CLI. A mixed Java/Vernac app and a module consumer build successfully. A running development instance observes a changed behavior and a changed view. |
| B6 | B2–B5 | Check parity, correctness and latency on pinned revisions. Exercise the installed CLI and IDE, document migration and package the release. | All required scenarios and clean-build checks pass. The reference benchmark meets the warm budgets with raw results attached. A degraded or partial run identifies the outstanding checks. |

## Execution model and interoperability

The compiler resolves names, types and effects into a versioned
**typed intermediate representation (IR)**. Keep source locations and stable declaration identities with
each operation. The 0.6 test runner already distinguishes fixtures, actions and observations. Lower its
expressions and the new behavior expressions through the same semantic rules. Distinguish the pure
operations allowed in assertions and view bindings from writes, port calls and event emission allowed in
business code.

The interpreter evaluates the new bodies directly in the warm JVM. Generated JVM APIs continue to expose
domain operations to Java callers. In the packaged application their bridge invokes the same IR through
the existing authorization, transaction and provider wiring. Store the IR with its format version in the
artifact. Check runtime/format compatibility before executing an operation. Errors and stack locations
must name the original Vernac declaration and source span.

Native behavior statements now lower to a versioned in-memory program executed by the runtime.
The generated method calls this interpreter for local bindings, requirements, assignments, sends,
statement branches and returns, within the existing JVM behavior boundary. The runtime rejects
an incompatible program version before execution. Expressions have explicit runtime nodes for literals,
operators, optional matches, accesses and calls. The generated JVM bridge still constructs those
nodes and supplies the host accessors and call targets. Boolean branches, integer-to-decimal
conversion, rounding, division with rounding, date and duration operations, and typed collection
queries, including projection into a declared collection, also have dedicated runtime nodes.
The scenario runner and Maven build write versioned statement positions under
`META-INF/vernac/native-sources/`. A runtime exception raised inside a native statement retains its
original type and carries the declaration, source-relative path, line and column as a suppressed
`SourceTrace`. Moving source lines in a native-only behavior refreshes that resource without
changing the generated Java. Copied Java continues to use the existing debug map. The same resource
directory now carries a versioned statement layout. At class initialization, the runtime loads that
layout and links each instruction slot to the generated JVM binding, checking the version, opcode
and slot inventory. Layout version 3 can supply arithmetic and Boolean operators and their
resource operands even when part of the expression uses a JVM access or call. The linker reconnects
each host operand to the corresponding generated expression and rejects an incompatible shape.
Layouts from versions 1 and 2 remain readable. The compiler still emits the fallback operands in
Java. A running application can replace a compatible layout and its matching view together.
Independent host bindings for a wider range of edits remain open.

For interpreted aggregate modifications, stage writes, validate at the outermost boundary, then publish
validated state to the existing object identities. Nested modifications and invariant reads see the
candidate. A rejected outer modification discards all staged changes, including child changes, timestamps
and buffered event intents. A nested failure that is handled inside the outer scope needs one documented
rule and a conformance case before the feature ships. Isolate effectful external calls outside candidate
mutation. Durable delivery follows the existing transaction/outbox contract. Already executed external I/O
needs its own failure policy. A later database commit failure and a rejected in-memory modification have
different observation points. [Candidate-state design](entity-behavior-and-change-contexts.md) ·
[Event contract](../contracts/events.md)

Keep unmarked inline Java bodies and `implemented by` delegates readable throughout migration. Compile
changed host code through the JVM toolchain and widen invalidation where its effects are opaque. Technical
providers can implement the supported JVM interfaces. A Kotlin/JVM provider can be checked in an interop
fixture using its normal build configuration. An embedded Kotlin compiler and direct bytecode emission are
possible follow-ups to a measured bottleneck. The required execution backend for this release is the
interpreter.

## How incremental compilation decides what to run

Start by splitting existing `VernacProjectLoader`, `ProjectTypeResolver`, `WebViews` and generation work
into repeatable queries over explicit inputs. Keep a clean evaluation mode as the reference. Key queries
by project/module, declaration identity and requested result, and record the queries they depend on.
Compute separate fingerprints for a public signature, executable body, relevant permission/policy,
projected view data, template and persistence schema. A recalculation with an identical result can stop
further propagation. Retain source ranges independently so a line move refreshes diagnostics and debugging
even when behavior stays identical.

Include name lookup scopes and failed lookups, source-root membership, imports, module descriptors and
selected provider bindings. Fingerprint compiler/IR versions, JVM release, application configuration,
classpath contents and relevant resources. A new symbol can resolve a formerly missing name or make a
wildcard import ambiguous. Use the old and new dependency edges for renames and deletions. Stage graph and
output changes by revision. Tolerant editor diagnostics may use an invalid snapshot. Publishing a runnable
revision or artifact requires successful strict compilation.

| Example change | Results that require reconsideration | Test-selection proof |
| --- | --- | --- |
| Edit a label in `TaskRow` | Component, including views, their template and resource output | The rendered row assertion reruns. Task persistence artifacts keep their fingerprints. |
| Change a business rule used by a command and a view projection | Rule body and transitive users including the projected action | Both the direct command and view cases rerun, even if the previous run never entered the changed branch. |
| Change a public field type or endpoint input | Signature, callers, form bindings, module consumers and generated JVM bridges | A wrong binding fails at its source span. A repaired multi-file edit yields the same new results as a clean build. |
| Change a role, provider, schema or module contract | Effective role grants, provider users, migration/schema inputs or affected module consumers | Run the corresponding authorization, integration or module group. Report pending PostgreSQL proofs when only the fast profile was requested. |
| Delete a declaration, change imports, rename a fixture or edit opaque Java | Old and new lookup scopes, test inventory, owned artifacts or the affected host module | Removed scenarios disappear, newly reachable cases run and obsolete classes/resources disappear from the next artifact. Unknown reach widens to the complete applicable suite. |

Select tests from a conservative **static** transitive closure over fixture setup, production calls,
assertions and their registered providers. Runtime observations can explain a selection or refine a proven
bound. Historical coverage alone misses newly reachable branches. Cache deterministic outcomes only with
complete inputs. An explicit full run executes the suite, including requested volatile or infrastructure
checks. For replayed patch sequences compare complete diagnostics, normalized artifacts and case outcomes
to a clean compile/full run. Inject a failing rule for a formerly untaken branch and demonstrate
detection.

For the first vertical slice, make one edit to the document rule and return its direct-command and view
results from the warm core. Capture the trace before adding more declaration kinds. Treat an unsupported
kind, a new dependency edge that cannot be bounded, or an unreadable cache as a reason to recompute the
enclosing unit and its consumers. Track such fallbacks by cause so the next optimization targets an
observed cost.

### Implemented parse reuse

The loader has an explicit parse session per source root and client. It reuses a file's parsed
unit and syntax diagnostics when its normalized path and effective text match the previous request.
Editor recovery and strict parsing keep separate entries. Each request rediscovers source membership,
rebuilds the symbol index, and resolves the project again. Removed files are dropped, and a renamed
file is parsed at its new path so diagnostics get the correct source coordinates.

The Language Server uses one session per active source root and drops it when the root is no longer
being analyzed. The clean loader remains available for comparison. Regression tests replay a changed
overlay, a syntax error, deletion and repair and compare the resulting diagnostics and generated
sources against the clean path. Parse counts show reuse at this stage. The warm 500 ms p95 release
gate covers the full patch-to-test result. The Document Workspace behavior workload has met
that budget in local measurements. Repeat it on the release candidate and record the runner.

### Maven baseline for view edits

`tools/benchmark-maven.py` measures Maven from a saved view edit until Surefire has reported the
result. It also records a clean checkout build, an unchanged repeat, and build times after restoring
the view. The default revision is the released `v0.6.0` commit. The runner rejects a sample unless
the expected scenarios were executed and produced the expected pass or failure.

- **Document Workspace** runs the same four scenarios on each revision. Changing the post-delete
  text fails only the editor's rendered-response assertion.
- **Task Board** takes a Spring Boot project generated by the 0.6.0 wizard. Changing the empty-board
  message fails both MVC scenarios. Use the same generated project for each version. The runner
  copies its sources and migrations into a temporary directory before every measurement series.

Use JDK 21 and Maven 3.9.16, run the measurements serially, and keep the dependency cache and JVM
settings fixed. For the Task Board comparison, preinstall the two sets of Vernac Maven artifacts
in that cache. Run this command in each source checkout, with `VERSION` set to that checkout's
release version.

```sh
mvn -B -ntp -Drevision="$VERSION" -DskipTests \
  -pl vernac-maven-plugin,vernac-runtime-http,vernac-runtime-json,vernac-jdbc-spring-boot-starter \
  -am install
```

Set `--maven-repository` if the benchmark should use a cache outside Maven's default location.

```sh
python3 tools/benchmark-maven.py --offline \
  --dependency-cache "Pre-populated Maven cache, offline" --output /tmp/vernac-documents-060
python3 tools/benchmark-maven.py --offline --task-board /path/to/0.6.0/task-board \
  --dependency-cache "Pre-populated Maven cache, offline" --output /tmp/vernac-tasks-060
```

Repeat each command with `--revision c1110d0e74972eb954094ad4ae4109daa09a1d9c --vernac-version 0.7.0`
and a new output directory. The runner writes the source hashes, toolchain, CPU information, wall
times, scenario statuses, Maven logs and Surefire XML to the output directory.

The 2026-11-28 reference run used one Linux x86-64 runner with an AMD EPYC 9V74, nine
available logical CPUs, OpenJDK 21.0.13.1 and Maven 3.9.16. The same populated dependency cache
was used offline. Each series has one clean build, one unchanged repeat and three edit and
restore pairs. All runs executed the expected scenarios.

| Workload | Vernac | Clean (s) | Unchanged (s) | View edits (s) | View restores (s) |
| --- | --- | ---: | ---: | --- | --- |
| Document Workspace | 0.6.0 | 13.89 | 5.72 | 6.44, 6.27, 6.48 | 6.65, 6.39, 6.45 |
| Document Workspace | 0.7.0 | 13.87 | 5.98 | 6.61, 6.37, 6.84 | 6.88, 6.80, 6.60 |
| Task Board | 0.6.0 | 8.53 | 4.95 | 8.18, 9.00, 8.37 | 8.28, 8.65, 8.19 |
| Task Board | 0.7.0 | 8.36 | 4.79 | 8.60, 8.26, 8.19 | 8.02, 8.08, 8.45 |

These samples measure the Maven path. The shared-daemon acceptance benchmark uses its own edit
corpus and reports p95 separately.

### Scenario selection

The compiler exposes scenario IDs, profiles, Java fixture usage and resolved direct references.
The selector can use source dependency graphs for the previous and current revisions. It follows
both graphs so that removal of an old edge cannot hide a dependency. Missing dependency information
and Java fixtures widen selection. An opaque change or the absence of a baseline selects the full
requested profile. Results include the reason for each selected case.

Graph construction now certifies plain ID and value declarations and follows resolved value field
types to their source files. Files with behavior, validation, collections or other opaque declarations
remain uncertified and trigger a conservative fallback when reached. The compiler test combines
two checked workspace revisions with the derived graph and verifies that an unrelated scenario is
excluded. A planning session now compares exact production and test source snapshots and returns
case IDs and reasons for the target revision. The caller supplies a verified baseline from the
same session and profile. A foreign or mismatched baseline selects the full profile. Broader
dependency extraction and the connection to the warm runner remain open. A plan can now
materialize its selected JUnit methods from the same checked scenario texts without parsing
the tests again. The regression suite compiles and executes both the affected and full lists
after a validation edit and checks that both expose the same failing scenario.

The execution session now passes the checked production model and selected JUnit bridge to one
executor call. It advances its comparison baseline only after the backend reports a pass for every
selected case. An incomplete report, a skipped test or a failed run cannot establish a new baseline.
Opaque input changes invalidate the old baseline even if the attempted run fails. The in-process
test backend exercises this contract. An optional in-process JUnit executor now compiles generated
Java with the Java 21 target, runs the selected Jupiter scenarios in the same process and isolates
each generated revision in a dedicated classloader. Its caller supplies the dependency classpath
and the Jupiter engine. The executor caches application and scenario bytecode separately. A test-only
edit can reuse the last application compilation. An application change also invalidates the test cache.
Every run still loads the classes in a fresh loader. The caller signals opaque input changes such as
replacement classpath entries to invalidate both caches. Host source builds, finer-grained reuse
within application builds, and integration-profile acceptance remain open.

## Daemon, editor and agent protocol

Use a local daemon per isolated workspace/worktree and compatible toolchain. Reuse the existing LSP
overlay behavior and UTF-16 positions. A request names the workspace, client session, base revision and
operation. Apply a batch of file creates, edits, renames or deletions atomically. A stale base revision
returns the current revision and a conflict. Replaying the same batch with its request ID returns its
original outcome. Keep private editor and agent overlays distinct from the shared saved tree. A build
requested against saved files sees only the saved revision.

Provide operations to open a snapshot, apply edits, check, test, inspect selection reasons and retrieve or
cancel results. Publish diagnostics and outputs only for their matching revision. Bound concurrent work,
retain a limited number of old snapshots, release them when idle and recover by rebuilding from saved
inputs after cache loss or an incompatible upgrade. Test workspace isolation, interrupted publication,
retry and recovery in a fresh process. Keep per-case fixture state out of the daemon's shared caches.

The CLI and LSP are clients of the same service. Expose snapshot edits, check, affected tests and
structured results through a thin **MCP adapter** over local stdio. Bind agent edits to its own
workspace/session. Return request and snapshot IDs, diagnostics with ranges, selection reasons, profile,
cases executed or reused, skips, phase timings and outstanding checks. Long-running database or package
checks should provide a run ID so a CPU runner can finish them between model calls. The integration proof
compares equivalent CLI, IDE and MCP requests and disconnects an agent mid-run before retrieving its
result.

The compiler now has an in-memory source revision store for atomic create, replace, move and
delete batches. A stale base reports the current revision. A retained snapshot can be parsed
independently of later changes on disk or in the client. Daemon transport, retention limits
and request replay are separate milestones.

The in-process scenario workspace now uses one revision for production and test sources.
A client can update both sets in one atomic batch. A run captures the requested revision before
it enters the executor, so concurrent edits do not change its inputs. New requests against
a stale revision receive the current revision. This entry point uses the conventional Maven
Vernac source roots and keeps captured inputs in memory. A client overlay opens on a specific
shared revision and starts its own revision sequence, parser session and test baseline. Later
edits to the shared or a sibling workspace do not change it. An embeddable local transport now
accepts one JSON request per line and returns a correlated response. It serves shared revision
queries and opening, editing, checking, running and closing overlays. The transport handles requests
sequentially and reports stale revisions and validation diagnostics. A fresh JVM can start
`org.vernac.compiler.pipeline.ScenarioDaemonLauncher <workspace> [domain|mvc|postgres]`
with the compiler, Jupiter engine and project dependencies on its Java classpath. It captures the
saved Vernac sources, module descriptors and build-generated module index at startup, and uses UTF-8
stdin/stdout for the protocol. Test output goes to stderr. A restart captures the saved tree again.
The distribution exposes the same session as `vernac daemon [workspace [domain|mvc|postgres]]`.
A client keeps the process open, sends one UTF-8 JSON object per line and reads each correlated
reply from stdout. `{"id":1,"op":"hello"}` returns `protocolVersion` and the current saved
`revision` in the reply's `result`. Closing stdin ends the session.
The launcher includes the project's Maven `target/test-classes` and `target/classes` outputs.
Handwritten fixtures and application classes there share a classloader with the new generated classes,
so Spring and the scenario bridge use the same type identities. Compile Java fixtures and prepare
their resources before running the daemon.
Scenario runs load generated HTML from the requested Vernac revision. Project build outputs
cannot shadow those templates or supply an old local template after its declaration is removed.
Ordinary resources and templates from dependencies keep their normal lookup behavior.
The `refresh` request takes the expected shared `revision` and scans both saved Vernac source roots.
It publishes additions, changes and deletions in one shared revision. If the sources are unchanged,
it returns the same revision. Open overlays retain their snapshots and new overlays can open on
the refreshed revision. Changed configuration or module index data requires a daemon restart.
`checkSaved` takes the expected shared `revision`, refreshes the saved sources and returns
revisioned type and scenario diagnostics. It uses the same analysis as overlay `check` and does
not execute tests.
`runSaved` takes the expected shared `revision` and combines that refresh with an affected test run
in the same request. The shared workspace retains its compilation cache and its last passing baseline
across requests. An optional `opaqueChange: true` requests conservative execution after changes outside
Vernac source files. When source validation fails, `sharedRevision` reports the revision already
captured from disk, so the client can retry after repairing the sources.
The daemon also accepts `startRunSaved` and `startRun` for background runs. Each captures
one revision and returns a run ID. `runStatus` returns the revision, state and the final result
or diagnostics when available. `cancelRun` interrupts the worker and tells JUnit to stop
starting further tests. Cancellation is cooperative. The runner waits for a fixture that is
still executing before accepting the next run. A cancelled result cannot become a passing
baseline. The optional `requestKey` makes retries of background-run submissions idempotent
for the 32 most recent runs in that server process.
The edit operations `apply` and `applyChecked` also accept a request key scoped to the overlay.
The server keeps the latest 32 keyed edit responses and rejects reuse of a key for a different edit.

The CLI daemon archives saved-source background reports under `target/vernac-scenario-runs-v1`.
A new session can retrieve the original result and historical revision by run ID. If a daemon
exited before publishing a result, lookup reports `INTERRUPTED` once no worker owns the run.
The archive keeps the latest 32 terminal reports and can be removed with the build output.
Private overlays, request replay keys and the passing test baseline stay in memory.
Automatic file watching remains open.

The IntelliJ compatibility workflow checks a model edit that invalidates a dependent scenario.
The language server reports the error from the unsaved editor buffer while `vernac check`
still sees the saved version. After saving, `vernac check` and MCP `check_saved` agree with
the editor on the source, severity, message and starting position. The test also repairs the
editor buffer and closes it to verify that diagnostics follow the saved sources again.
The language server now uses the daemon's revision store to capture production and scenario
sources together for each workspace. Open buffers take precedence over disk, and obsolete LSP
document versions cannot replace them. Parsing, scenario diagnostics and source positions use
that capture. With a matching CLI installed and `VERNAC_HOME` configured, IntelliJ starts
the language server session inside the shared workspace daemon. Each editor connection has
its own buffers, error recovery and typed references. Closing an editor releases that session.

### Structured model operations for agents

See the [0.7.0 model inspection implementation plan](model-inspection-0.7.0.md) and the
[short agent guide](../ai/inspect-model.md) for saved-source and private overlay queries.

Use the compiler's resolved model for `describe_type`. Address declarations by qualified Vernac
identity and return fields, declared methods, access mode, parameter and return types, and source
locations. A read should use an existing resolved snapshot. It should identify that snapshot and
surface unresolved types when the snapshot is partial. It needs no file reload or compile by itself.

Start with `describe_type`, `preview_add_value_field`, and `preview_create_aggregate`.
The aggregate operation proposes a declaration and, when requested, its ID declaration. It takes
the namespace and target source explicitly. The field operation proposes one insertion and preserves
surrounding text. The local daemon exposes the compiler's model operations on private overlays:

| Operation | Parameters in addition to `client` and `revision` | Result |
| --- | --- | --- |
| `describeType` | `type` with the qualified Vernac name | Revision and type description |
| `previewAddValueField` | `path`, `type`, `name`, `fieldType`, optional `optional` | Revision and standard edit batch |
| `previewCreateAggregate` | `path`, `namespace`, `name`, `idType`, optional `declareId` and `fields` | Revision and standard edit batch |
| `applyChecked` | `edits` from one or more previews or ordinary text edits | Current revision, `applied` flag and diagnostics |

An aggregate field specifies `name`, `type` and optionally `optional` and `mutable`. Preview paths
refer to production Vernac sources and the previews leave the overlay unchanged. A checked batch
advances the overlay only if the candidate passes type and scenario validation. A stale revision
returns a conflict. The installed `vernac mcp` command exposes these operations using the same
daemon behind one stdio session. The MCP tool names are listed in the
[AI Tools Reference](../ai-tools-reference.md#connect-the-07-development-cli-over-mcp).

Structured changes should produce the same versioned source edit batch as direct editor changes.
Return the preview with the base revision, reject conflicts, and apply related edits atomically.
Run the same diagnostics, invalidation and affected-test selection regardless of which operation
created the patch. Keep ordinary text patches available for operations that span multiple constructs.
A field insertion changes the value type's signature and may affect constructors, validations,
serialized forms, schemas and consumers. Selection must widen to those dependents where applicable.
Batch several intended changes before checking to avoid repeated semantic work.

Cover arbitrary source constructs through a small shared interface: inspect or navigate by
semantic identity where one exists, locate syntax by revision and range otherwise, and submit
versioned source edits. Add typed refactorings where the compiler can maintain references or
enforce a useful contract. Common operations can use convenience tools. Avoid one transport
tool per grammar production: some constructs have no stable semantic ID, and an internal AST
should be free to evolve independently of the tool contract.

Measure model-read round trips separately from preview and from patch-to-test latency. A quick
symbol lookup or a cheap edit preview does not establish the 500 ms p95 target for the full workflow.

### Versioned language help

The CLI bundles the [AI Language Reference](../ai-language-reference.md), task examples, native
behavior reference and [FAQ](../faq/index.md) as read-only MCP resources. The search tool returns
section resource URIs and the bundled Vernac version. Search and resource reads do not compile
the workspace.

The stdio adapter exposes background-run submission, status and cancellation in addition to
the existing synchronous operations. The server keeps at most one active scenario run.
Saved-source background reports survive process exit. Parity across installed MCP, CLI and IDE
entry points remains open.

## Standalone build tool

Build the CLI ZIP from the repository with JDK 21.

```sh
mvn -pl vernac-compiler -am -Pcli-distribution package
```

Extract `vernac-compiler/target/vernac-<version>-cli.zip` and add its `bin` directory to `PATH`.
The ZIP includes `vernac` for POSIX shells, `vernac.cmd` for Windows and the base runtime
dependencies. The launchers use `JAVA_HOME` or `java` from `PATH`. The check, test and daemon
commands require a JDK. The current directory is the default workspace.

```sh
vernac check
vernac check --warm
vernac test --scenario app.Checks.counter
vernac test --warm /path/to/project domain --scenario app.Checks.counter
vernac test --warm /path/to/project domain
vernac test /path/to/project mvc
vernac daemon /path/to/project mvc
vernac build /path/to/project
```

The CLI reads saved sources and writes one JSON result to stdout. Status 0 indicates success, 1 a
source error or a non-passing test outcome, and 2 an invalid invocation or execution error.
`--scenario` selects one fully qualified scenario ID in the chosen profile. For scenarios using
external libraries, supply their Java classpath via `VERNAC_PROJECT_CLASSPATH` using the platform's
classpath separator. The runner picks up precompiled project fixtures from `target/test-classes`
and `target/classes`. The daemon's `runScenario` offers equivalent selection on an overlay
revision without advancing its affected-test baseline. The one-shot commands open a fresh workspace
by default. `vernac check --warm [workspace [domain|mvc|postgres]]` starts a local background process
on demand and reuses it for later checks with the same workspace, profile and toolchain. It reads
saved sources, retains its parser cache between calls and exits after five minutes without a request.
The next check starts a fresh process after a crash or idle exit. Discovery files live in
`~/.vernac-workspaces`. The process accepts authenticated requests over loopback.

`vernac daemon` and `vernac mcp` provide client-owned stdio sessions. The MCP tools
`check_shared_saved`, `test_shared_scenario` and `test_shared_affected` use the same
automatically started process as the warm CLI check and test. Omitting `--scenario` runs
the affected scenarios against the process's last successful affected run. The first run
checks the full profile. Precompiled output changes invalidate the compiler cache and
widen affected selection. Use `--opaque-change` or MCP's `opaqueChange: true` for other
untracked inputs. Prepare fixtures and resources in the same way as for other CLI tests.

IntelliJ offers **Tools → Vernac → Run Warm Tests**. Set `VERNAC_HOME` to the extracted
CLI distribution before launching IntelliJ. Optionally set `VERNAC_TEST_PROFILE` and use
the same profile when launching the CLI and MCP. Match the JDK and optional
`VERNAC_PROJECT_CLASSPATH` across clients to share their process. The action saves documents
and runs the named scenario or the affected scenarios. The same configuration routes
live diagnostics, completion and navigation through a private editor session in the daemon.
Without `VERNAC_HOME`, IntelliJ starts its bundled language server directly.
Running the packaged application does not require the workspace daemon. The opt-in
`vernac build --dev` path talks to the running development application.

For an existing Maven project, `vernac build [workspace]` runs `clean package` using the project's
Maven Wrapper or Maven from `PATH`. Maven owns dependency resolution, plugin execution and output
paths. A project with Spring Boot repackaging configured produces its executable JAR through that
same lifecycle. Build logs go to stderr. The JSON on stdout reports the workspace, build backend
and outcome. A Maven failure exits with status 1 and includes `mavenExitCode`. Configuration and
launcher errors exit with status 2. This is the cold path for Maven-backed applications.

To use the JDK-only build, put `vernac-build.json` beside `src/main/vernac` instead of
`pom.xml`. A runnable project specifies `{"mainClass":"app.Main"}`. Add `dependencies`
with exact Maven coordinates to resolve the runtime classpath, including transitive dependencies,
from the local Maven repository or Maven Central. Add `jars` for project-relative JAR
files, including modules that have not been installed or published. The installed
CLI compiles Vernac and handwritten Java for Java 21 and packages resources into
`target/vernac-standalone.jar`. Keep the sibling `target/vernac-libs` directory when
moving the artifact. Run it with `java -jar target/vernac-standalone.jar`.

To publish a type module, provide `vernac-module.vmodule` and `groupId`, `artifactId`
and `version` in the build descriptor. Supply the resulting module JAR and its dependency
JARs in the consumer's `jars` list. For a persistent module, place reviewed history in
`src/main/vernac-schema/history` and module migrations in `src/main/vernac-schema/migration`.
The build verifies and packages them under the module's identity. An activating
application supplies the JDBC starter and the modules' runtime dependencies.

| Proposed command | Contract to implement and test |
| --- | --- |
| `vernac check` | Strict type and effect analysis for the requested revision. Supports structured diagnostics and a nonzero exit on errors. |
| `vernac test --affected` | Compile the required inputs, run or explicitly reuse eligible scenario results, and explain selection. Default to the complete selected profile when there is no valid comparison revision. |
| `vernac test --all` | Run every case in the selected profiles and report required versus unselected integration checks. Support machine-readable output plus JUnit XML for CI. |
| `vernac build --dev` | Check saved sources and activate an eligible update in the running development application. The JSON result identifies both the requested revision and the revision currently served. |
| `vernac build` | Selects the Maven lifecycle or the JDK-only package build from the project descriptor. |

Vernac owns task ordering, invalidation and artifact assembly decisions for supported application inputs.
Reuse dependency resolution and Boot packaging libraries/tools as appropriate. A small edit to a
interpreted behavior or view should execute its required tasks inside the warm process. Capture the actual
processes started and regenerated files. The acceptance trace must show that a warm edit to an interpreted
body avoids a recursive Maven lifecycle, a fresh JVM compiler launch and a full Spring restart.

Activate a validated bundle of behavior IR, templates and bindings for a development revision as one unit.
Pin each in-flight request to its starting revision. Test an edit that changes both a component and its
behavior while one request is still running. Each response must match one complete revision. A JVM
signature or provider change can require rebuilding classes or restarting the application. Expose that
wider operation and its timing to the caller.

The runtime can publish a complete set of layout, source-map and template overrides after linking
every layout to its running JVM bridge. An invalid layout or stale base revision leaves the active
bundle unchanged. Spring Boot applications can import `DevelopmentWebConfiguration` for a
request-scoped revision and an uncached resolver for Vernac-generated Thymeleaf views. This
integration targets synchronous MVC requests.

`DevelopmentBundleCompiler` checks a candidate against the saved source snapshot used to build
the running application. It emits the complete set of template, layout and source-map overrides
relative to that packaged baseline, in memory. The first compatible edit set covers body changes
in existing views and components and same-type literal changes supplied by native layout operands.
It preserves the rest of the source when checking bridge compatibility, including Java blocks,
field accesses and method signatures. Invalid candidates return diagnostics. Edits outside this
set require rebuilding, even when a wider future compatibility check could accept them. Callers
must also rebuild the baseline after changes to host sources, external resources, configuration
or dependencies.

### Run a Maven application with live updates

The initial CLI path supports a single-module Maven application with conventional source roots and
no Vernac module dependencies. For the development build, add `org.vernac:vernac-compiler` at the
same Vernac version and import `DevelopmentWebConfiguration`. Register the following bean in a
Spring configuration class in the application. A Maven profile with its own development source
directory can keep this compiler dependency and bean out of production packaging.

```java
@Bean(destroyMethod = "close")
@Profile("vernac-dev")
DevelopmentBuildServer vernacDevelopmentBuildServer(DevelopmentRevisions revisions) throws IOException {
    return DevelopmentBuildServer.open(Path.of(System.getProperty("vernac.dev.workspace", ".")),
            revisions, getClass().getClassLoader());
}
```

`DevelopmentBuildServer` is in `org.vernac.compiler.pipeline`, `DevelopmentRevisions` is in
`org.vernac.runtime` and `DevelopmentWebConfiguration` is in
`org.vernac.runtime.http.development`.

```sh
mvn -Dvernac.development=true clean package
java -Dvernac.dev.workspace=. -jar target/application.jar --spring.profiles.active=vernac-dev
# In a second terminal after saving a Vernac edit:
vernac build --dev .
```

Use the application's actual JAR name and include any required application profile in the launch.
The opt-in Maven build writes the baseline into the packaged application. Start it against the
matching saved workspace before editing. The compiler stays warm in the application JVM. The CLI
sends a build request over an authenticated loopback connection using the workspace's
`.vernac-dev` directory. Exclude this local directory from version control.

For a standalone development package, set `"development":true` in `vernac-build.json`
and run `vernac build`. Use the same Spring configuration and launch the resulting
`target/vernac-standalone.jar` from the workspace. The package records the build
descriptor and resolved dependency files in the baseline fingerprint. Changes to their
contents require rebuilding. The live-update path supports single applications without Vernac
module dependencies.

`activated` exits with status 0. `invalid` and `rebuild_required` exit with status 1 and keep the
last valid revision live. Transport or execution errors exit with status 2. Changes to Java,
resources, the POM, Maven configuration or Vernac application configuration require a new
package and restart. The warm path only tracks conventional project inputs. Rebuild explicitly
after changing externally configured inputs, dependency installations or build profiles.

In B5 define one resolved project model for roots, versions, dependencies, profiles, JVM release and main
class. The wizard can import its existing POM. Prefer a small declarative YAML descriptor for standalone
projects that need one. Select one authoritative input per project and diagnose ambiguity. Specify
resolved dependency versions and supported Maven customizations. Report unsupported configuration before
packaging. Use an existing dependency resolver with pinned inputs and a reusable artifact cache. Verify
the distributable launcher on Windows and Linux with only the documented JDK/tool prerequisites. Record
tool and application JDK requirements separately.

Keep ownership and locking across generated sources, resources, IR, classes and final artifacts. A clean
rebuild and an incremental rebuild of the same inputs must contain equivalent normalized contents,
including absence of obsolete classes and templates. After a partial write or daemon crash, reconcile
owned outputs before exposing a new revision. Pass a hand-written Java delegate, an exported `.vmodule`,
an application `.vapplication` and a schema/migration resource through both Maven and CLI consumer builds.
Check that public signatures, observable HTTP behavior and migration inputs agree.

## Performance acceptance

Measure the interval seen by a local agent client, from submitting changed source until the complete
usable response. Include IPC, parsing, invalidation, execution and reporting. For a development build,
stop the clock after a probe observes the new revision in the running application. Also report individual
phases, including launcher time for a fresh CLI invocation. GPU scheduling and cloud inference are
independent of this CPU measurement.

| Operation on a warm reference workspace | p95 release target | Workload |
| --- | --- | --- |
| First complete type diagnostic | ≤100 ms | One typed view binding or interpreted body edit, including a deliberately invalid edit |
| Runnable incremental development build | ≤500 ms | Update one interpreted rule or template and observe its changed output |
| Patch through affected test results | ≤500 ms | One local edit and a small affected suite with a real command and a view assertion on the document fixture |
| Cold clean build, broad signature/schema change, full suite, browser and PostgreSQL | Measure and publish each separately | Fresh checkout with tool/dependency cache state declared, plus a wider module-consumer workload |

In B0 pin a reference runner (CPU model, allocated cores, memory, OS, JDK and power settings), the fixture
sizes, exact edit corpus and expected selection. Use the same machine class for the acceptance run. Start
three independent warm sessions per workload. Warm each with 20 edits, then time at least 100 distinct
effective patches per session. Include both passing and intentionally failing inputs and validate their
expected outcomes. Compute the nearest-rank p95 per workload and session. Retain raw samples, p50/p95,
selected/executed counts, cache-hit counts, memory and recreated processes. Publish cold starts and
first-use dependency downloads separately. Compare matched work with the 0.6 baseline. Repetitions served
entirely from cache do not establish changed-input latency.

The repository benchmark exercises the daemon's `runSaved` request on Document Workspace.
It copies the example and its prebuilt fixtures into a temporary workspace for each JVM session.
It measures from writing a changed source file through reading the JSON reply, and verifies the
selected cases and their outcomes. Every fifth edit intentionally fails the editor scenario while
the restricted reader scenario still passes. These workloads change the MVC assertion, the native
`DeleteDocument` body, or the generated post-delete HTML checked by the editor scenario. The
`view-diagnostics` workload edits a view heading and makes
every fifth edit an invalid typed form binding. It verifies the diagnostic message and location
or the repaired source's successful check. Run Maven preparation and measurement on the same JDK.

```sh
mvn -pl examples/document-workspace-scenarios -am \
  -Dtest=ScenarioDaemonTest,VernacScenariosTest -Dsurefire.failIfNoSpecifiedTests=false test
python3 tools/benchmark-saved-scenarios.py --max-p95-ms 500 > saved-mvc-assertion.json
python3 tools/benchmark-saved-scenarios.py --workload delete-behavior --max-p95-ms 500 > saved-delete-behavior.json
python3 tools/benchmark-saved-scenarios.py --workload view-diagnostics --max-p95-ms 100 > saved-view-diagnostics.json
python3 tools/benchmark-saved-scenarios.py --workload view-render --max-p95-ms 500 > saved-view-render.json
```

To repeat the workload through the installed CLI, package and extract the CLI ZIP, then supply its
launcher to the same benchmark. The background transport polls every 10 ms and includes polling
and result delivery in each sample. The JSON identifies the transport and the extracted compiler
JAR by SHA-256.

```sh
python3 tools/benchmark-saved-scenarios.py --workload delete-behavior --transport mcp \
  --launcher /path/to/bin/vernac --max-p95-ms 500 > mcp-sync.json
python3 tools/benchmark-saved-scenarios.py --workload delete-behavior --transport mcp-background \
  --launcher /path/to/bin/vernac --max-p95-ms 500 > mcp-background.json
```

The JSON includes cold start and first run, raw samples, selected cases, outcomes and per-session
percentiles. The diagnostic workload records validation results and compiler messages instead of
case selection. A threshold miss returns status 1 and still writes the report. The benchmark
requires prebuilt Java fixtures and Maven resources. Template activation and development builds
have their own acceptance workloads.

## Release evidence and migration

The release workflow packages the CLI ZIP from the same source commit and Maven revision as the
IntelliJ plugin. It checks both launcher files and the versioned Vernac libraries, then runs
`vernac check` and one targeted scenario from the extracted POSIX launcher. The workflow archives
the ZIP and a `release.json` with its SHA-256 checksum, source commit, run ID and attempt.
The `vernac-cli-<version>-<attempt>` artifact is available for release dry runs as well.
Pushes to the 0.7.0 release branch also build the candidate archives, run the shared MCP
diagnostic and affected-test benchmarks, and retain raw samples in the workflow.

The IntelliJ plugin's language server highlights keyword message selectors and offers native snippets
while a behavior body is still being typed. The shared formatter separates native statements and
indents branches. Go to Declaration uses lexical scope for native parameters, `let` bindings,
optional matches and collection block bindings. It also follows typed field paths and declared
keyword selectors in the current editor snapshots, including unsaved edits. The language server
offers typed field and keyword completions for native behavior and validation expressions. It uses
the compiler's receiver types and provides argument placeholders for declared keyword messages.
Acceptance in the installed plugin covers completion, navigation, live diagnostics and formatting.

1. Freeze the syntax decision and publish the behavior, test, effect and failure contracts. Check stack
   locations, completion, formatting, navigation and diagnostics using a packaged IntelliJ plugin. Show
   how to incrementally convert a Java behavior and how to keep a technical provider in Java. Document the
   CLI and MCP protocol, exit statuses, revision handling and profile selection in the AI tools reference.
2. Run the 0.6.0 corpus unchanged against its original Java fixtures. Compare converted behaviors with
   independent golden outcomes and the original implementation where the contracts agree. Give the
   stronger candidate-state contract its own cases. Verify nested changes, aliasing, authorization denial
   before writes, clock/ID determinism, events, port failures, database rollback and actual durable
   delivery in their proper profiles.
3. Replay valid, invalid and repaired edit sequences in both clean and incremental modes. Include
   interrupted output writes, a stale client, incompatible IR/cache versions and a removed module export.
   Require equal results and explain every safe fallback. A clean evaluator must remain available to
   diagnose a mismatch.
4. On a fresh machine, install the candidate distribution, build both wizard projects and the document
   fixture, run the Boot artifact and exercise a PostgreSQL-backed operation. Verify a separate JVM module
   consumer and a 0.6-to-0.7 application upgrade using reviewed migration inputs. Register the CLI/IR
   runtime artifacts and compatibility checks in the existing release inventory and fresh-consumer
   verification.
5. Attach the B0/B6 benchmark reports for the exact revisions. If a target misses, profile the dominant
   phase, correct it and repeat the same workload. Investigate direct JVM bytecode only if interpreter
   execution accounts for a meaningful share of the failing budget. Publish the measured scope alongside
   the release notes.
