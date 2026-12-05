# Incremental builds and affected scenarios for Vernac 0.9.0

## Goal and scope

Make the warm path proportional to the affected parts of a project, while
preserving clean-build results, source diagnostics and scenario selection.
Keep the frozen language, CLI and MCP response contracts. Start with the shared
workspace daemon used by CLI and MCP, and prove parity with Maven. Evaluate
incremental Maven and standalone packaging after the warm changes. Use separate
PRs so each optimization can be reviewed and measured on its own.

## Implementation status

The test-only and resource-only warm paths are implemented. The executor
reuses application classes across scenario edits and verified changes to
native literals and view bodies. See the [before/after measurements](release-0.9.0-performance.md#warm-application-reuse).
Owner-local generation, partial javac and incremental Maven packaging remain
follow-up work. The structural behavior benchmark covers the full fallback
on consecutive source revisions.

## Pipeline at the baseline

| Stage | What is already incremental | Remaining work |
| --- | --- | --- |
| Saved inputs | A source revision advances only when content changes. Overlays carry explicit changes and independent revisions. | Each saved request walks the source roots, reads files and checks module/configuration metadata. Warm execution also walks compiled project outputs. |
| Parsing and resolution | The parser session can reuse parsed files. An identical main snapshot can reuse the checked project. | The checked snapshot includes a revision. Verify and remove avoidable invalidation when a test-only edit advances it. A changed main snapshot currently runs whole-model resolution. |
| Scenario planning | The daemon compares scenario dependencies against the last successful baseline. | Cataloging, graph derivation and generation of the test bridge still do broad work on changed inputs. Execution selection and build invalidation require separate decisions. |
| Application generation and javac | The executor compares generated Java sources to reuse compiled application or bridge classes. | Generation of the whole application precedes that comparison. A source change causes whole-application compilation and drops the bridge cache. Fresh temp directories receive restored classes, templates and native resources. |
| Development bundle | `DevelopmentBundleCompiler` checks resource-only patches against a packaged baseline. | Only edits proved compatible with that Java bridge are eligible. Native changes to operations, bindings or statement shape can require a different bridge. The warm executor does not use this proof today. |
| Maven and standalone | Maven tracks generated ownership and reconciles stale outputs. | Model generation, composition and resource generation remain distinct from that reconciliation. Maven invokes javac through its normal compiler plugin. Standalone build stages a full application package. |

See the [measured phase costs](release-0.9.0-performance.md). In the current
probe, the unchanged application costs about 1.13 s to generate, a behavior
edit adds about 0.56 s of application compilation, and scenario execution
itself is about 0.09 s.

## PR 1 · Reuse the application for test-only edits

- Separate main build identity from the workspace revision. Derive it from
  verified main sources plus effective configuration, module artifacts, compiler
  options, schema inputs where applicable and the classpath or build-output
  generation. Keep diagnostics and replies attached to the requested revision.
  Reuse the existing checked main model when only scenario text changes.
- Check application identity before any application generation, template
  rendering or native layout writing. Cache the verified application outputs,
  including source maps and resources, as a unit. Track bridge source and its
  application dependencies separately. A scenario-only edit may recompile the
  bridge without rebuilding the application. Keep a fresh execution classloader
  and scenario isolation semantics.
- Add phase counters for analysis, generation, javac, restored artifacts,
  scenario planning and execution to benchmark or developer diagnostics.
  No new mandatory fields in tool payloads.
- Exit criteria. Repeated no-op runs and test-only edits perform zero
  application generations and zero application compilations after the baseline.
  Run the existing MVC assertion workload and a fixture with alternating pass
  and fail outcomes. Compare diagnostic positions and results with fresh runs.

## PR 2 · Resource-only edits and conservative incremental generation

- Extract or reuse the existing Development Bundle compatibility check for
  native layouts, source maps and templates. Keep the compatibility check tied
  to the exact compiled bridge. Use the same proof in the warm executor. Apply
  patches as a complete candidate revision, including removed or restored
  overrides. Validate edited source and regenerate debug positions before use.
- For structural native or Java body edits, identify the owning declaration and
  generated JVM units. Build a reverse dependency index for generation inputs,
  including imports, types, declared operation contracts, generated access
  classes, event mappings and provenance. Start with a conservative set of
  supported owner-local edits. Reuse artifacts for unchanged units and use
  whole-project generation when the affected set cannot be proved.
- Measure method-body-only changes separately from literal-only changes.
  The agreed delete-behavior workload adds a native `require` statement and
  is not covered by the existing literal-only proof. Retain it unchanged and
  test the optimized route against it.
- Exit criteria. An eligible literal or template edit updates the changed
  resources without application javac. An eligible owner-local structural edit
  avoids generating unrelated units. Unsupported edits take the full path and
  retain expected results and source positions.

## PR 3 · Compile changed units and verified dependents

- Use the existing fresh javac path as the oracle. Separate generated units
  from their emitted class files, including nested, anonymous and synthetic
  classes. Invalidate and remove all owned bytecode for replaced or removed
  units. Verify JVM-visible linkage, constants and changed signatures when
  reusing unaffected class files. Treat opaque Java, module edges and uncertain
  compiler effects conservatively.
- Compile a changed companion against a staged view of verified retained
  outputs and the effective dependency classpath. Include dependent units and
  the scenario bridge when their linkage or inputs change. Commit only after
  successful compilation, and expose no mix of candidate and last-good
  revisions. Never present old bytecode as the output of a failed edit.
- Exercise add/delete/move, signature, imports, constants, private helpers,
  usecase dependencies, cross-file references, authorization and invariant
  changes. Test rolling back a source edit, failed and cancelled compilation,
  dependency JAR replacement, and interleaved overlays and saved requests.
- Exit criteria. The unchanged delete-behavior benchmark performs a bounded
  compilation of the changed Java units, with the same test outcomes as a
  clean build. Show generation and compilation counts as well as latency.

## PR 4 · Profile the rest of the hot path and evaluate Maven

- Measure source scans, effective classpath and output checks, resolution,
  scenario catalog and graph construction, bridge generation, temporary
  materialization and execution separately. Use the observed phase costs
  to choose follow-up work. Candidates include a main-model graph reused
  across test edits, parsed scenario reuse and targeted saved-file discovery.
- File watches may supply hints. Recover deterministically after overflow,
  replacement, rename, lost events and uncertain metadata. Verify deletions and
  same-size edits, and preserve the authoritative saved/overlay boundary.
  Do not base correctness solely on timestamps.
- For Maven, measure generator and javac separately. Preserve handwritten Java,
  annotation processing, reactor modules, resource and source reconciliation,
  schema history, role and application manifests, module exports and generated
  diagnostics. Start by avoiding writes for byte-identical owned resources and
  verifying unchanged inputs before generation. Add no new incremental javac
  policy until the normal Maven lifecycle and clean-build equivalence are proven.
  Apply the same reasoning to staged CLI packages. Keep database migration
  verification and publication outside transient scenario caches.

## Correctness and measurement gates

- Classify every edit by verified input changes, never by file extension or
  textual heuristics alone. Maintain separate application, bridge and runtime
  resource identities. Include classpath, module provenance, generator version,
  native program layout and all applicable build options.
- Share immutable outputs only across compatible project snapshots. Do not
  share mutable runtime state between overlay and saved runs. Keep temporary
  artifacts bounded and discard incomplete candidates. Preserve transactions,
  authorization, tenant scope, scenario dependency selection and failure
  diagnostics on fast and fallback paths.
- On the same commit and JDK, compare a cold and warm run, direct daemon and
  shared MCP, with a GitHub runner as a separate environment. Use the existing
  three-session benchmark with 20 warm-ups and 100 measured edits per session.
  Keep targets at 100 ms p95 for view diagnostics and 500 ms p95 for
  delete-behavior and delivery-invariant. Add assertion-only, literal-only,
  unchanged, signature-change and classpath-change controls. Record selected
  tests, outcomes, class counts, cache decisions and fallback frequency.
- Separate a latency miss from an equivalence or invalidation failure. A
  correctness failure blocks that fast path. Review remaining measured latency
  before deciding what must ship in 0.9.0.

Recommended release sequence: implement and measure PR 1 and the resource-only
path first. Decide from the resulting phase costs and the structural behavior
workload whether PR 2's narrower generation and PR 3's incremental javac are
needed before the release. PR 4's Maven and packaging changes can be reviewed
separately. This plan does not alter the release acceptance or syntax freeze.
