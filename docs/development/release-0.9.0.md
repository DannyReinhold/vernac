---
title: Vernac 0.9.0 development plan
---

# 0.9.0 · Vernac as the default language for executable logic

**Release plan, 30 November 2026.** The candidate branch starts from tag
`v0.8.0` at `2e1534adc1d8c499136e258f40da22f5a011e495`. The release combines
one deliberate language breaking change with the MVC and tooling findings
from the Axiomant 0.8.0 upgrade.

## Release contract

Every executable or evaluated construct authored in Vernac defaults to the
Vernac language. This covers statements, expressions, predicates, and
computed mappings wherever the DSL allows them. Java and any other supported
implementation language require explicit opt-in at the implementation site.
Explicit external implementations retain their existing contract. Imports,
surrounding declarations, and the shape of a body never select Java implicitly.
An invalid Vernac body produces a Vernac diagnostic without a second parse in Java.

Declarative constructs keep their purpose and execution constraints. For
example, a repository predicate still has to translate to SQL, and a view
condition still has to use its permitted model bindings. Existing native
declarative assignments and path bindings are already Vernac. Each construct
that interprets an expression needs an explicit entry in the coverage inventory,
including constructs whose existing form can be kept. Embedded foreign
expressions, if supported, must have an explicit language boundary. External
Thymeleaf files and Java source files remain independently authored artifacts.

## M0 · Inventory and 0.8.0 baseline

- Inventory grammar, AST, validators, generators, interpreter, scenario
  runner, and tooling. Start with `Vernac.g4` rules for raw Java, native
  statements, keyword expressions, legacy expressions, and mapping assignments.
  Record source syntax, language resolution, available symbols, expected type,
  allowed effects, execution backend, and migration for each row.
- Cover value object and collection methods, entities, aggregates, domain
  services, use-case execution and helpers, event/value validation, aggregate
  invariants, generated and inline adapter mappers, DTO/ACL/port transformations,
  endpoint arguments and conditions, REST policies, repository predicates and
  persistence mappings, view expressions, and scenario actions and assertions.
  Check templates and examples for expression surfaces outside the main grammar.
- 0.8.0 grammar already distinguishes bare Java method and execute bodies,
  explicit native bodies, legacy and native validation expressions, and
  explicit Java adapter mappings. Audit the additional raw-body production
  independently. Do not infer one migration rule for every grammar production.
- Capture baseline builds for the wizard output, Dispatch, the document
  workspace, and an agreed Axiomant checkout. Record the reference planning
  flow and its request/response behavior before replacing its MVC glue.
- **Exit:** Review the inventory as a release checklist. Each row has a
  compatible 0.9.0 spelling and a test owner. Prototype the default and explicit
  Java forms for one method, one invariant, and one computed adapter mapper.
  Resolve any expression or code-generation gaps found by the prototype before
  freezing syntax.

## M1 · Language resolution, native coverage, and migration

The [language freeze and diagnostic parity plan](release-0.9.0-language-freeze.md)
adds the pre-release audit findings as required 0.9.0 work. It defines four
implementation and acceptance PRs and extends M1, M5c and M6.

- Use a single language-resolution contract across parser, semantic model,
  generators and editor consumers. Target bare native bodies, explicit
  `vernac` as a compatible spelling, and explicit `java` where Java is
  supported. Preserve explicit `implemented by` delegation. Define concrete
  syntax per construct in M0, including expression-only locations.
- Share native expression parsing and type rules across contexts. Supply
  context-specific bindings, expected types, and effect restrictions.
  Invariants and validation predicates must be pure and cannot bypass aggregate
  staging, rollback, or event suppression. Adapters need typed local
  computation and target construction with access to their declared inputs.
  Restricted evaluators must report unsupported operations at the expression.
- Provide a dry-run and apply migration command. Resolve the original
  syntax with 0.8.0 rules, add opt-in markers to legacy Java bodies, and migrate
  legacy native expression syntax where required. Preserve comments, line
  endings, explicit markers, imports, and external bindings. Flag ambiguous
  or unconvertible files with source locations. Compute the edits before
  writing, detect intervening changes, and make repeated application idempotent.
  Support reviewing the patch before changing the working tree.
- Teach Maven, CLI, daemon, warm build/test caches, LSP, IntelliJ, formatter,
  navigation/debugger, wizard, and MCP source operations about the same
  semantics. Invalidate old parsed/generated artifacts when language rules
  change. Document the opt-in escape hatch and migration in the release
  notes, contracts, and AI references. Use native defaults in examples.
- **Exit:** Every M0 row has acceptance tests for default Vernac and explicit
  opt-in where available. Old bare Java gets a migration diagnostic.
  Migrated 0.8.0 baselines build and retain their behavior under 0.9.0.
  Verify no-op reruns and an intentionally unmigratable fixture. Re-run
  invariant rollback tests with rejected parent/child changes and queued
  events, and check cold/warm and CLI/editor diagnostic parity.

### M1 acceptance gate · Optional mutable fields

Axiomant reported 17 assignment errors affecting 15 commands during its
0.8.0 migration. `NativeValidationCompiler.compileBlock` rejects every
assignment to an optional field before compiling the right-hand side.
Treat native writes to `mut T?` as a release blocker for the new language default.

- Support setting a present value from a compatible `T` expression,
  assigning a compatible `T?` expression with presence preserved, and
  explicitly clearing the field. Specify the clearing syntax with the
  native optional-expression contract. Require explicit handling of absence
  when assigning an optional expression to a required field.
- Separately check optional native method parameters and results. Command
  signatures that need an optional parameter must work natively when
  migrating the Axiomant cases. Keep immutable fields and read behaviors
  protected, and report incompatible types at the assignment.
- Use the generated setter and existing aggregate change staging. Test
  absent → present, present → present, present → absent, and copying an
  optional value in both states. Confirm invariants see the candidate value.
  A rejected write must restore the previous state and suppress queued events.
- Exercise representative cases through the generated command and include
  compiler diagnostics and editor parity. Re-run the 15 affected Axiomant
  commands against 0.9.0. Record the result for each command and require
  that optional field assignments no longer force Java opt-in.

## M2 · MVC diagnostics and form model

- **(a)** In MVC binding validation, report the field and unsupported VO
  type and show `form String` plus a conversion through its factory.
  Keep the conversion in the typed adapter/application boundary.
- **(d)** Report a reserved identifier at its declaration or offending use,
  with an actionable rename. Map diagnostics from generated Java back to
  Vernac when applicable. Cover Axiomant's former `from` field and valid
  contextual keyword uses.
- **(4)** Validate each redirect branch against its own destination and
  arguments. Report the branch, destination argument, offending expression
  and allowed sources (`path`, `query`, `result`) at that argument.
  Keep supported form references in conditions. Test both branches, a
  wrong destination parameter, and a rejected `form.origin` argument.
- **(f), (1), (3)** Establish an empty immutable `inputs` map on normal
  generated form views and populate it with permitted submitted values on
  redisplay. Verify index access in a rendered Thymeleaf page and retain
  filtering of sensitive fields and safe escaping. Document `page` and
  explicitly named loader models independently of `inputs`. Document
  `${inputs?.get('x')}` for 0.8.0 and the new null-to-empty migration
  effect for 0.9.0 templates.
- **Exit:** Snapshot the actionable diagnostics with their source locations.
  Render GET and redisplay with missing keys, submitted values, a custom
  loader attribute, and sensitive fields. Confirm current error bindings,
  repeated fields and row redisplay still work.

## M3 · MVC request and domain error policies

- **(b)** Extend the existing `when invalid request` policy to opted-in
  form endpoints whose missing Content-Type currently fails Spring's
  generated mapping `consumes` check before the handler. Design the
  transport path in `InboundMvcGenerator` and runtime HTTP together.
  Detect the absence before form capture and before running the command.
  Keep 415 for explicitly unsupported media types and preserve the current
  default for routes without the policy. Preserve multipart handling and
  mapping specificity. Validate malformed, empty, duplicate and required
  form inputs separately, preserving valid empty forms where permitted.
- **(c)** Reuse typed `when rejection` for existing native rejections.
  Add a common exact-code matching contract for HTTP rules and scenario
  assertions. Lower `is error "CODE"` or the equivalent HTTP selector to
  that contract. Prefer structured codes. Support exact full-message
  equality on `IllegalStateException` for an explicitly declared code
  as the legacy Axiomant bridge. Document code precedence versus generic
  validation/domain rejection rules and reject ambiguous policy declarations.
- **(e)** Retain existing safe rule code and literal public message support.
  Add an optional message key using the web layer's message resolution.
  Define a deterministic public fallback when the key is absent or cannot
  resolve. Add a narrowly scoped resolver for role-specific text if the
  Axiomant fixture demonstrates a single code needs different wording.
  Use the authenticated context and existing role rules. Keep exception
  messages and causes out of responses. Preserve field errors and redisplay.
- **Exit:** Spring integration tests hit a real mapping with missing,
  supported and unsupported Content-Type, confirm the command is never
  invoked for invalid requests, and verify that unknown exceptions still
  take the technical path. Match `BUDGET_EXHAUSTED` exactly, reject a
  substring match, and cover typed rejection, localized text, fallback and
  distinct authorized role presentations where required.

## M4 · Declarative HTML fragments

- **(5)** Add a declarative fragment response for successful endpoints
  and error policies. Target `respond fragment "view" status 200` or an
  equivalent extension consistent with existing MVC grammar.
  Use typed references and model validation for Vernac-owned fragments.
  Define how explicitly named external templates and fragments are resolved.
- Reuse render and redisplay model assembly so the response carries the
  declared model, allowed inputs, and public error details as applicable.
  Return fragment HTML with its intended status. Define whether an endpoint
  always returns a fragment or has an explicit full-page alternative.
  Preserve existing full renders, ordinary redirects, and htmx redirects.
- **Exit:** Browser-test the Axiomant planning form for success and
  `BUDGET_EXHAUSTED` using the production htmx response handling. Verify
  the actual swap and status, preserved input and message, and the missing
  Content-Type rule. Verify the fragment flow works via a generated MVC
  adapter without the corresponding handwritten controller and exception
  translation. Test a bad fragment reference and an incompatible model.

## M5 · Route checks and MCP operation metadata

- **(2)** Validate generated routes at compile time. Distinguish ambiguous
  mappings from deterministic overlaps using method, path patterns and
  applicable mapping conditions. Add an opt-in mixed-controller check over
  effective Spring registrations in a build integration test, including
  prefixes and inherited or dynamically registered mappings. For
  `/{pid}/tickets/new` and `/{pid}/tickets/{tid}`, report why the literal
  path wins as an informational overlap. Report indistinguishable mappings
  as errors or surface the equivalent Spring startup failure.
- **(6)** Publish machine-readable no-model-call metadata for warm
  `check` and `test` through `VernacMcpServer` or its operation
  descriptors. A CLI invocation by a runner and the corresponding MCP
  operation must describe the same budget semantics. Scope the assertion
  to Vernac's own execution. Project test code can have independent
  side effects, so execution policy stays with the harness. Older clients
  can ignore the optional metadata.
- **Exit:** Cover static/variable overlaps, equivalent variable patterns,
  distinct methods and media types, and mixed Spring controllers. Verify
  metadata with the bundled MCP client tests and a runner consuming it
  for both commands, including workspace authorization on test execution.

## M5b · PostgreSQL storage verification and migration reconciliation

The Axiomant 0.8.0 upgrade exposed independent gaps in preflight, migration
history, and diagnostics. Keep producer and worker checks fail-closed.

- **Build/CI gate.** Derive expected event storage and delivery requirements
  from the resolved PostgreSQL application model, including participating
  modules and configured migration locations. Reuse the contract in a
  dedicated CI gate built on `vernac:schema-check` and Flyway replay on a
  disposable PostgreSQL instance. Surface source-level requirements and
  available history evidence in the PostgreSQL check profile without a live
  database. Report separately when a catalog check has not been run. A domain
  profile or application without deferred listeners must not acquire an
  unconditional delivery-table dependency.
- **Reconcile adopted migrations.** Add a preview-first reconciliation path
  that replays the configured migration chain in a disposable database,
  inspects the catalog and maps owned objects to stable Vernac identities.
  Use an explicit, reviewed baseline carrying the covered migration
  provenance and history parent fingerprint. Register it without rewriting
  historical SQL or applying SQL to application databases. Verify that
  subsequent candidate generation uses the reconciled state, not the current
  model as a presumed baseline. Reject ambiguous identities, unsupported
  owned drift, or changes to the covered migration chain. Preserve real
  backfill, conversion and destructive-change review requirements.
- **Complete diagnostics.** Inventory independently detectable storage
  mismatches and missing transformation inputs before producing candidates.
  Report a missing table once, and report missing or incompatible columns
  on existing tables. Keep planner policy errors distinct from replayed
  catalog findings. Allow replay inspection even when model and snapshot
  differ, so a failed precondition does not hide catalog differences.
  Include stable identity, physical name, expected/observed contract, and
  remediation in deterministic output. Redact connection details and data.
- **Runtime diagnostics.** Replace generic origin-migration messages with
  the failed capability when the catalog evidence is available. Distinguish
  missing tables, missing columns, wrong type/nullability, incompatible
  RLS and catalog access failures. Verify delivery keys and claim/lease
  requirements against the current JDBC contract. Preserve producer/worker
  fail-closed behavior and claim/lease semantics.

**Exit:** Replay a fixture containing handwritten Flyway SQL without Vernac
history entries. Show that reconciliation removes a false backfill demand
for existing Budget columns and still requires an expression for a genuinely
new required column on an existing table. In a combined failure report, show
a missing Budget column, `@event:RunStateChanged`, and `@delivery` together.
Cover incompatible delivery tenant ID/RLS, an already valid handwritten
delivery table, edited migrations after reconciliation, and a rejected
reconciliation that leaves the history intact. Verify the gate catches the
storage failure before first event persistence. Run equivalent checks against
the Axiomant migration fixture where available.

## M5c · Scenario build parity across Maven, CLI and MCP

- Distinguish model diagnostics, generated-Java compilation failure and
  scenario assertion outcomes. Return a structured compilation failure
  with the selected profile, generated source and javac diagnostics in
  CLI and MCP. Explain likely dependency issues and the explicit classpath
  override. A model check can succeed even when a scenario cannot compile.
- Derive the effective source roots, resources, output directories, Maven
  test dependencies and reactor/module artifacts from the same project
  build configuration Maven uses. Avoid inferring dependency versions
  directly from a raw POM or assuming default paths for custom layouts.
  Keep explicit overrides for unusual setups. A normal Maven project
  should require no separate connector-only classpath configuration.
- Share build inputs across warm and cold CLI checks and tests, MCP saved
  and overlay execution, and the editor integration where applicable.
  Refresh warm artifacts when effective dependencies, outputs or build
  inputs change. Report an unavailable build context with a concrete next
  step. Keep model-only analysis available without executing Maven.
- **Exit:** Use a Maven fixture with a generated MVC adapter and a domain
  scenario. Exercise custom paths, test-only dependencies, stale warm
  inputs and a missing Spring dependency. Verify Maven, CLI and MCP
  produce matching scenario outcomes with the same build inputs and
  require no explicit classpath override in the conventional fixture.

## M5d · Move the full release baseline to Java 25

- Start after the previously scheduled 0.9.0 implementation work. Require
  JDK 25 for builds and Java 25 for released tooling, runtime artifacts and
  generated JVM applications. Remove Java 21 as a supported release target.
- Align Maven compiler settings, scenario compilation, the standalone runner,
  wizard templates, example projects, consumer checks and publish workflows.
  Update the contributor, migration and AI documentation to use one baseline.
- **Exit:** Verify Java 25 class files through Maven plugin descriptor
  generation, clean and warm builds, scenario tests through Maven, CLI and
  MCP, and a generated application's build and startup. Verify the IntelliJ
  plugin, example projects and release artifact smoke tests on JDK 25.

## M5e · Typed read models

Reuse typed report rows and declared repository references across read usecases.
Verify query results and presentation mappings independently. Add an executable
local persisted projection with refresh, deduplication and rebuild.
See the [read-model and interactive MVC plan](release-0.9.0-read-models-and-ui.md)
for scope and acceptance.

## M5f · Interactive MVC

Complete draft, autosave and resume flows, durable action progress, and
fragment composition across contexts. Extend the existing Vernac forms and
htmx fragment contracts before considering new syntax. Verify each feature
with real browser tests, including concurrency and partial failure. The
[detail plan](release-0.9.0-read-models-and-ui.md) defines the PR sequence.
Quibrix Next integration through a Vernac SDK is planned for 1.0.

## M6 · Release candidate verification

- M1 starts after M0. M2 and the independent parts of M5 can proceed once
  the 0.8.0 baseline is captured. M3 builds on the MVC model contract.
  M4 depends on M2 and M3. Verify the integrated Axiomant flow and the M5b storage gate before
  candidate sign-off. Complete M5e and M5f before the final freeze and include
  their PostgreSQL and browser evidence on the candidate.
- Run the repository build and regression suite, wizard builds, editor
  compatibility checks, example smoke tests, and published-artifact
  dependency checks. Compare cold and warm check/test results with the
  0.8.0 baseline and repeat the established warm-path p95 benchmark against
  its existing target using comparable fixtures and environment. See the
  [warm-path measurement](release-0.9.0-performance.md).
- Publish the migration guide with before/after examples for behaviors,
  invariants and mappers, plus the MVC and MCP contract changes. Validate
  AI reference examples and update release notes and plugin What's New.
- Record the grammar inventory, migration diff, Axiomant browser evidence,
  build/benchmark results and any release blockers on the candidate.
  Obtain acceptance before merge and perform signing/publication checks
  through the established Maven Central, GitHub and Marketplace workflows.

The largest uncertainty is native expression coverage across all existing
evaluators. M0 determines the implementation estimate and the required
language work. A missing default or migration path in any inventoried
expression surface blocks release. Mixed-route checking is scoped to
registrations visible in the Spring context under test.
