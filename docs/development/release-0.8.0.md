---
title: Vernac 0.8.0 development plan
---

# 0.8.0 · Guaranteed aggregate invariants

**Release proposal, 29 November 2026.** A developer can keep a reference to a stop, attempt a delivery
change, handle a rejection and continue with the same tour and stop. Every accepted command satisfies
the state rules of the tour and all its contained entities. A rejected command leaves the previously
published graph reusable with its original relationships and timestamps. No domain event from the
rejected command reaches delivery.

This is feasible for 0.8.0. The main engineering work is enforcing aggregate membership across all
generated entry points. Field staging already ships on the 0.7.0 candidate. Budget **23–34 engineering
days plus 4–6 days of contingency**, subject to the graph and mixed-version prototype in M0.
[Acceptance scenarios and release gates](release-0.8.0-tests.md)

## Release highlight

**Guaranteed aggregate invariants** lets application code handle a rejected domain command and
continue with the same aggregate and child references. The planned guarantee applies to declared
state rules over the complete graph, including shared children and intermediate entities. The
implementation status and evidence are recorded in [M0 feasibility](#m0-feasibility).
[Draft release notes](../maintainers/releases/0.8.0.md)

## What changed since the original design

The [October design record](entity-behavior-and-change-contexts.md) deliberately accepted direct mutation
at the time. It proposed candidate values, stable child instances, an outer modification boundary and
a separate, persistent sense of membership. The [original 0.7.0 source baseline](https://github.com/DannyReinhold/vernac/commit/8468df402e960bb717d196c03a3d1ca3cf6321fa)
includes the model-inspection changes in [PR 167](https://github.com/DannyReinhold/vernac/pull/167).
It is a development revision preceding publication. Before cutting a candidate, incorporate any subsequent
0.7.0 release fixes and rerun the comparison.

| October question | Finding on the pinned 0.7.0 revision | 0.8.0 decision |
| --- | --- | --- |
| Can we reject a multi-field change and keep the receiver? | Generated setters stage by Java object identity and field. Getters see proposals. Only the outermost successful validation publishes writes to the existing instances. | Keep the runtime and generated interfaces. Use the same mechanism for changes to containment and membership. |
| What happens on nested failure, timestamps and events? | An exception from inside a nested modify body poisons the scope even when caught. Event intents wait for publication. Changed aggregate callbacks share one timestamp. A required argument can fail before the nested scope is entered. | Keep the first nested cause. Move entry checks inside the failure boundary. Validate the exact timestamp that will be published. Specify post-publication failures separately. |
| Which objects get validated? | The runtime walks registered receivers in reverse registration order. A containing entity whose method was never invoked is absent. A retained child has no link to its aggregate. | Make containment determine the validation set. Require a command on the owning root to change a bound child. |
| Are getters and validations read-only? | A read facade lacks setters on its own receiver. Its child getter exposes the real child. An inline or external Java read method can invoke that child's modify facade. Factory validation also needs a read-only phase. | Preserve child identity and JVM getter signatures. Guard generated mutation throughout read behavior and validation, including calls made inside an authorized root command. |
| Can we assume one parent or clone the root? | PostgreSQL already supports a shared acyclic graph, repeated list entries, per-root identity maps and reachability-based deletion. A shallow copy would still share the mutable child. | Preserve those graph shapes and identities. Specify an owner per aggregate **instance**, independent of the persistence key and tenant provenance. |
| Can we exercise the design in Vernac? | Native state rules, rejection codes, scenario assertions and Java bridges exist. Domain keyword sends in `NativeValidationCompiler.call` require `self`. Nested field reads in `readValueType` resolve value objects. A collection block over an entity therefore cannot freely read its fields. | Support typed reads over contained entities in predicates and typed modifying sends inside root commands. Express the reference example and its business tests in Vernac. |
| Do agents need another rule language? | CLI and MCP can list and describe declared validations by owner. They distinguish state, input and operation-input scopes, opaque Java and unavailable dependency rule bodies. Checked source edits already exist. | Extend the shared resolver and relationship data for containment/child sends. Reuse inspection and edits. A catalog entry alone cannot certify execution. |

The [entity contract](../contracts/entities-and-aggregates.md#failure-semantics), the
[storage contract](../contracts/postgresql-persistence.md#entities-and-shared-containment) and the
[model-inspection guide](../ai/inspect-model.md#read-and-change-terms-and-validation-rules) describe
the corresponding 0.7.0 capabilities. The [language reference](../language-reference.md#validation-failures-and-object-state)
also describes candidate discard. At the baseline, the FAQ, consolidation status, DDD roadmap and a
comment in `DomainBehaviorAccessTest` still describe retained writes. Reconcile them during M5 and
keep the October record dated.

The main implementation entry points are the
[modification scope](https://github.com/DannyReinhold/vernac/blob/8468df402e960bb717d196c03a3d1ca3cf6321fa/vernac-runtime/src/main/java/org/vernac/runtime/BehaviorModification.java),
[generated access wrappers](https://github.com/DannyReinhold/vernac/blob/8468df402e960bb717d196c03a3d1ca3cf6321fa/vernac-compiler/src/main/java/org/vernac/compiler/generator/DomainAccessGenerator.java),
[native expression and effect compiler](https://github.com/DannyReinhold/vernac/blob/8468df402e960bb717d196c03a3d1ca3cf6321fa/vernac-compiler/src/main/java/org/vernac/compiler/generator/NativeValidationCompiler.java)
and [JDBC graph store](https://github.com/DannyReinhold/vernac/blob/8468df402e960bb717d196c03a3d1ca3cf6321fa/vernac-runtime-jdbc/src/main/java/org/vernac/runtime/jdbc/JdbcAggregateStore.java).

### Observations from generated Java

On that revision, 41 targeted tests passed on JDK 25 with Maven 3.9.16. The four runtime/compiler
suites (`BehaviorModificationTest`, `DomainBehaviorAccessTest`, `EntityAggregateContractTest` and
`BehaviorContractTest`) account for 34. `ScenarioDaemonTest` accounts for seven. An additional local
probe compiled a Vernac model and called its generated public Java methods. These observed outcomes
are the starting regression cases for M0.

| Probe | Observed on 0.7.0 |
| --- | --- |
| A stop starts at 30, its leg limit is 55 and tour capacity is 40. Request 50 through the tour, then through a retained stop. | The tour rejects and retains 30. The direct child call succeeds, leaving 50 against capacity 40, with the old tour timestamp. |
| Set the leg limit to 40, tour capacity to 100 and request 50 from the root by calling the grandchild directly. | Stop and tour pass. The unchanged intermediate leg is never asked to validate. It contains 50 against its limit of 40. |
| A Java `read` behavior calls a modify method on the child returned from its getter. | The call writes 50 against tour capacity 40. |
| A root stages capacity 60 and catches the required-null failure from a nested stop command. | The argument check runs before `BehaviorModification.execute` for the child. The outer scope commits 60. |

## Proposed public contract

**Observation point.** After successful construction, reconstruction or return from an outermost
generated synchronous modification, every declared state invariant on the published aggregate graph
holds. A failure before publication restores the previous observable state by discarding the candidate.
Inside the command, behavior sees the candidate and may pass through invalid intermediate states.
A caller observes the outcome through the same root, child, collection element, ID and technical state
handles it already held. Old immutable collections retain their previous membership.

**Which rules qualify.** A state invariant is a deterministic predicate over the owner's modeled
state and its reachable children, including immutable values and exposed domain metadata. Native
`validates` rules qualify under those semantics. Java validators and read helpers participate under
the same purity contract. Native predicates that call opaque Java inherit that dependency. A predicate
that checks the clock, a service, a database row or mutable Java globals can change without any domain
command. Model such conditions as eligibility checks at the appropriate usecase. Existing VO/event
construction checks, input checks and native body guards retain their respective timing and error
semantics. Database uniqueness and optimistic locking still apply at persistence.

| Situation | Proposed behavior observable to the caller |
| --- | --- |
| Valid root command, even with temporary inconsistency | Publish the validated fields, actual membership and timestamp once. All retained references to a shared child see the same final state. |
| Rejected body, null input/result, failed validator, unexpected exception before publication | Discard every staged owner/field/edge/timestamp/event. Preserve the original error and source location. A handled nested modify failure prevents outer publication and retains its first cause. A subsequent valid command can succeed on the same instances. |
| Call a bound child's modify method through a getter, parameter, collection, returned reference or external Java delegate | Outside the owning root command it fails before the child's body, even for a locally valid or no-op request. This preserves the preconditions expressed by the root command. Within that command, a same-graph member can participate. Read behavior and validation take precedence over write authority. |
| Two roots or two loads of the same database ID | Each instance has its own boundary. Reject a second root command nested inside the first, and reject attaching the same live child to two roots. Separate commands in one application transaction remain possible. |
| Successful publication followed by a listener, outbox, optimistic-lock or SQL commit failure | The already published Java graph remains valid and reflects the accepted change. SQL commit, durable delivery and Java publication have separate observation points. A listener may start a fresh modification after publication. |

The supported execution model is synchronous, with exclusive application use of a live graph during
a command. A write capability expires on exit, cannot cross threads and cannot re-enter during validation.
Independent graphs can execute concurrently. Atomic visibility to unsynchronised readers of the same
Java objects, arbitrary Java side effects, reflection, process failure and cross-aggregate business
invariants fall outside this guarantee.

**Errors.** Keep `NativeValidation.Rejection` and its declared code for native business rules, and
`DomainValidationException` with the declared message for Java validations. Report missing root
authority, competing owners and writes in a read phase as distinct technical contract errors with a
machine-readable reason, the receiver type, and relevant containment paths. A caller handling a
business rejection can then distinguish a modeling error at its call site. Preserve the first nested
cause and Vernac source trace when a handled error invalidates the outer command.

### Membership and graph lifetime

1. **Construction and attachment.** A newly created standalone entity is usable after its own successful
   validation. A valid root factory or a staged containment assignment claims its final reachable entities.
   Creation by itself grants no membership. A root may create a child, insert it and then change it in the
   same command. A failed insert or factory leaves pre-existing objects and their owners intact.
2. **Actual edges.** Include direct and optional entity fields, including fields without `mut`, and
   entity list/set elements at every depth. IDs and references held by application code are not containment
   edges. Shared paths and repeated references to the **same** entity instance are legal. Distinct instances
   with the same qualified entity type and ID in one final root graph are rejected before publication.
   Replacing the sole old instance by a new one with the same ID remains possible. Set semantics resolve
   equal elements before graph inspection.
3. **Removal.** Removing one occurrence leaves ownership in place while any path from the root remains.
   After its last path is removed successfully, a wholly disconnected child/subgraph is usable as
   standalone. A saved reference into it remains readable. Failed removal restores the old membership.
   A detached entity may join another root in a later operation, subject to existing tenant provenance.
   There is no implicit atomic move between roots.
4. **A shared descendant at the cut.** If a removed leg still contains a stop held by the tour through
   another leg, blindly freeing that leg would give a detached graph a live edge into an owned graph.
   Reject the split with both paths unless the same command removes the crossing edge or keeps the leg
   in the root. Apply the same rule when adopting only part of a standalone containment graph.
   An application retaining a stop or an old immutable list makes no such edge.
5. **Standalone graphs.** A child edit in an unattached entity graph must also validate its containing
   standalone entities, including both parents of a shared child. Track actual incoming containment
   by instance so the affected standalone ancestors can be found. When a root is active, mutation
   authority covers its candidate members. An arbitrary unattached parameter must first be attached.
   A node edited before removal still requires validation if it leaves the final root graph.
6. **Identity and lifetime.** No process-wide owner registry. Instance-local membership is distinct
   from `TenantOwnership` and `PersistenceState`. Ownership remains enforceable while a caller retains
   a bound child. Successful detachment removes obsolete links. Rejected constructions/commands and
   completed daemon sessions must leave no stale registrations.

### Implementation sequence for one command

Use the existing `BehaviorModification` candidate store and generated `Read`/`Write`/`Access`
forwarders. Generate a technical graph visitor for each mutable domain type from resolved field
descriptors. It must also work on aggregates with no repository and on imported entities across packages.
Keep this protocol out of the public domain access views.

1. Enter the receiver boundary, register failure handling, then check arguments and authority. A nested
   check failure marks the active scope even if the body catches it. Bracket generated read methods,
   external read delegates and validation, including factory validation, with a read-only phase.
2. Stage fields and edge changes. Resolve membership against the effective candidate when entering a
   child call. Use a prepared ownership/edge delta for attachment, removal and construction nested
   inside a command. An unpublished construction can never install an edge on a previously live object.
3. Prepare the proposed published graph, including removed-but-changed nodes and affected free
   ancestors. Check cycles and conflicting identities with an active path and a visited-by-instance
   set. Resolve graph ambiguities before domain validation. Validate children before all containing
   parents, including both arms of a diamond. Within one owner retain declaration order and first
   failure. Traverse fields in declaration order, lists by position and sets in their materialized
   iteration order. Across fresh loads, set iteration can differ. Any claim about the first failing
   set member must account for that. Evaluate each participant at most once during final validation.
   Start with the complete reachable aggregate. A dependency shortcut needs evidence for the same oracles, including
   opaque Java validators. The traversal cost target is linear in visited vertices and edge occurrences,
   excluding the model's own predicate cost.
4. Preserve the established dirty semantics. Equal assignments leave time alone, while writing a
   different value and then writing back still counts. Prepare one prospective `updatedAt` for changed
   roots. The body sees the previous timestamp. Final validation reads the prospective timestamp and
   publication installs exactly that value. A clock read or any other fallible preparation runs before
   publication. Version advancement belongs to the existing repository contract.
5. Check event arguments when staging. For a nonempty batch, check for the required event context
   and synchronized transaction before publishing any field. An event-free command remains usable
   without a transaction. Publish only precomputed, generated field/edge/metadata assignments.
   No user callback, predicate, graph discovery or I/O runs in this phase. Clear the modification context before handing the
   buffered intents to `EventContext` in their original order. Guard normal Vernac repository writes
   and direct event delivery against execution inside a candidate or read/validation phase. Ordinary
   usecase orchestration and post-publication delivery continue through their existing boundaries.

### Compiler, editor and application migration

- **Native rules.** Resolve a read-only path such as `self leg stop units intValue` and entity element
  bindings such as `self stops sumBy: [stop | stop units intValue]`. Route reads through candidate-aware
  access and preserve the read-only effect inside the block. Cover local and imported entity types.
- **Native behavior.** Extend typed receiver resolution for a child reached from `self`, a bound local
  carrying that child, and an entity selected by ID from a declared collection. A lookup with no match
  must take an explicit absent/rejection path before a modify send. An example design target is
  `let stop = self primaryStop.` followed by `stop changeUnits: units.` Freeze the collection lookup
  and optional binding spelling against a working example in M0. The existing expression-only `match`
  stays read-only. Keep invariant predicates and read blocks free of modifying sends. Use one generated
  JVM facade for interpreted and Java-backed execution.
- **Tooling.** Use the shared compiler for CLI, LSP, IntelliJ and MCP. Offer eligible selectors, navigate
  every keyword part to its declaration, locate invalid receiver/effect diagnostics in saved and unsaved
  text, and expose statically resolved containment and `modifies` relationships. Membership of a
  particular runtime object is checked at execution. Preserve rule IDs' revision semantics and the
  `unavailable` result for imported implementations. Widen affected tests for opaque dependencies.
- **Consumers.** A 0.7 Java caller that reads or retains a child keeps its public getters and types.
  Migrate independent child writes to a named aggregate command. Rebuild producers exporting mutable
  entity/aggregate types against a versioned graph capability and verify it before generation/linking.
  A producer that lacks required hooks must yield a located rebuild diagnostic. Exercise immutable-only
  producers through the existing module compatibility contract. Migrate existing test fixtures that
  currently construct two roots over the same live stop.
- **Stored data.** Ownership is per in-memory graph. No extra SQL column is planned. Reuse the JDBC identity
  map for every root returned by ID, query or page. Validate and bind before exposing the result. Keep
  historical data intact on failure. Provide a read-only audit example and a migration example for a
  tightened rule, including a resumable backfill or explicit versioned translation. Reconstruction
  enforces current state rules without replaying creation actions, timestamps or events.
- **Development reload.** A rule or containment change invalidates affected generated classes, native
  resources, module compatibility and scenario selection. If existing live objects cannot be proved valid
  under a new rule revision, require fresh reconstruction or a development restart before serving that
  revision. The old revision and an unvalidated graph must never be reported as verified under the new one.

## M0 feasibility

The branch incorporates 0.7.0 [PR 168](https://github.com/DannyReinhold/vernac/pull/168), which extends
model inspection to guards, views, mappings and binary modules. The original observations are now
executable in `AggregateInvariantBaselineTest`. Its old-behavior assertions become rejection
assertions when M1 and M2 enforce ownership and validation.

`AggregateMembershipPrototypeTest` uses the production candidate store with a test-local topology
adapter. A shared stop remains the same instance through both paths. A rejecting second parent and
an attempt to detach one leg while its child is still owned both preserve fields and relationships.
A foreign receiver is a technical contract error. A parent's business rule remains a domain
validation error. The prototype uses child-before-parent validation and case-specific graph checks.
M1 still needs generated containment descriptors and the full graph traversal.

The native spike executes a typed entity local through the generated JVM bridge. This establishes
the spelling `let stop = self primaryStop.` followed by `stop change: units.` in an aggregate
`modify` body. Receiver authority remains the runtime's responsibility. For collection navigation,
use a typed lookup returning an optional entity and an explicit present branch before sending a
modification message. M3 must validate the concrete lookup and branch syntax end to end.

Module export metadata from 0.7.0 carries tenant provenance and can now carry rule descriptions.
The aggregate membership capability must have its own version. The module spike resolves a consumer
against the producer's published descriptor and builds the consumer against a separate producer JAR.
A test-injected hook rejects direct mutation of the bound stop and permits the corresponding tour
command on the same Java instance. A JAR built without the hook lacks that capability. Production
discovery and the located rebuild diagnostic belong to M1. A 0.7 mutable producer used in a protected
graph will require rebuilding.

A local timing sample on JDK 25 measured the existing three-object generated tour command in one
JVM. It alternated two prebuilt unit values after 20,000 warm-up commands. The next 10,000 commands
measured **0.97 µs p50** and **11.83 µs p95**, including the staging and validation already present
in 0.7.0. This single-process baseline is a reference for the same fixture. M5 measures graph sizes,
allocation and the packaged warm workflow separately.

## M1 membership implementation

Generated entities and aggregate roots expose the technical membership protocol V1. Creation and
reconstitution validate and register containment. Required and optional fields and entity
collections supply their current edges through candidate-aware getters. Changes to membership
are prepared before publication and committed with the staged fields. A bound entity can be
modified from its owning root command, including after attachment in the same command. Detachment
requires removal of all paths to the entity. Distinct instances with the same entity type and ID
in one aggregate and ownership across two roots are rejected.

Vernac emits a rebuild diagnostic at a local containment field that refers to an old producer
without the protocol, including when the reference is through a collection. Tenant provenance
and the SQL representation remain independent of in-memory membership. Application code with
an independent child mutation must move the operation into a command on the root.

## M2 command validation and publication

The generated command validates the candidate containment graph from children to parents,
including intermediate entities, shared descendants and changed entities detached by the command.
Generated read methods establish a read-only phase. Nested argument checks run inside the command
boundary, so catching a failing nested modification still prevents publication.

The runtime prepares the timestamp and checks the event context before publishing fields and
membership. Final validation reads the proposed timestamp. Buffered events are delivered after
publication through the existing transaction context. Generated JDBC writes and direct event
delivery are fenced while a candidate or generated read is active.

The tests exercise the existing and proposed state through retained references, including after
a skipped parent rejects a change. The [release notes](../maintainers/releases/0.8.0.md) highlight
the guarantee. Native collection lookup and the packaged tooling acceptance follow in M3.

## M3 native containment

Native aggregate commands can send to a required child path or a typed local. A
declared entity list or set can select a child with `by:`. The optional is resolved
with `orReject:` and a named rejection when the lookup misses. The compiler rejects
a modification whose entity type is outside the aggregate's declared containment.
The runtime checks the actual instance against the candidate graph.

Native rules can follow contained paths and read entity elements inside collection
queries. The same compiler supplies completion and selector references to the
language server and IntelliJ. Model inspection exposes `contains` and `modifies`
through the shared CLI and MCP index. The delivery example exercises a rejected
lookup, a capacity rejection and a successful retry in native Vernac.

## M4 PostgreSQL and upgrades

Generated repositories reconstruct a separate identity map for each root. The aggregate
factories bind the restored graph before returning it through `byId`, a declarative
query or a page. Membership needs no additional stored columns. Tenant provenance
continues to govern persistence after an entity is detached.

The PostgreSQL suite exercises the same graph through each query path, optimistic
locking, event ordering, rollback and reconstruction with a separately built producer
module. The [upgrade example](invariant-upgrade-example.md) shows a read-only audit and
an explicit data migration for a tightened rule with identical generated schema.

## M5 release acceptance

The [acceptance evidence](release-0.8.0-evidence.md) records the candidate build,
PostgreSQL tests, generated projects, packaged CLI and editor checks. Manual
IntelliJ acceptance follows the automated checks.

## Delivery plan

Estimates are engineering days for one contributor familiar with the compiler and runtime. They include
automated tests and review. CI queues, manual IDE acceptance and application-specific data migrations
can add calendar time. The test plan names the concrete fixtures, expected observations and release
evidence for each gate.

| Milestone | Depends on | Work and exit criterion | Days |
| --- | --- | --- | --- |
| M0 · Contract and feasibility | Pinned 0.7 baseline | Promote the four probes into versioned regression fixtures with 0.7 observations and 0.8 expectations. Prototype a diamond, partial detach, cross-package producer and one typed native child send. Resolve the source spelling, error category, ordering and old-module behavior. Prove stable JVM identity and measure the baseline cost. | 2–3 |
| M1 · Membership and construction | M0 | Add generated containment descriptors and the runtime owner/edge protocol. Cover standalone, required/optional fields, lists/sets, staged attachment, shared nodes and factories/restore. A detached alias and an owned alias exercise different allowed entry points, and a rejected edge leaks no registration. | 5–7 |
| M2 · Atomic commands and read access | M1 | Harden wrapper entry, read phases, graph validation, result checks, proposed metadata and event fencing. Reproduce the tour, skipped leg, diamond, caught rejection and prohibited read write through inline/external Java. Every pre-publication failure passes the full state oracle. | 5–8 |
| M3 · Native language and tooling | M0, M2 for end-to-end acceptance | Deliver typed native child commands and ID lookup/absence handling. Cover source maps, formatting, editor completion/navigation, model inspection, checked overlays and clean/warm scenario parity. Run the reference business scenario through the installed CLI and the generated application. | 4–6 |
| M4 · Persistence and upgrade | M1, M2 | Bind actual JDBC reconstitution and generated repository boundaries. Exercise a real PostgreSQL graph, tenant variants, transactions/events, optimistic conflicts and an independently built module consumer. Supply the upgrade example. Equal inputs and unchanged storage shape produce matching schema output. | 4–6 |
| M5 · Release acceptance | M2–M4 | Run automated acceptance, graph and warm-loop benchmarks on the candidate. Update contracts, examples, FAQ, AI reference, migration notes and both wizard smoke tests. Perform installed-plugin manual acceptance last. Publish evidence against the exact revision. | 3–4 |

**Go/no-go.** M0 must establish that a mutable imported child can be guarded, a shared descendant keeps
one identity across all paths, and a rejected split or edit preserves every old edge. If any of these
fails, revisit the mechanism and estimate before committing to the 0.8.0 guarantee. A complete-graph walk
is the first production implementation. Delta-only validation, deep Java read-proxy types, concurrent
observation of live objects and distributed transactions can be reviewed independently of this release.

**Acceptance is on the normal entry points.** A runtime unit test cannot establish a generated API
guarantee. The [test matrix](release-0.8.0-tests.md) ties each milestone to a domain scenario, an executed
Java caller, a real database/consumer or an installed tool. Build the candidate on JDK 25 and run a
generated Java 21 consumer. Manual approval follows the automated and packaged gates.

## M6 · Native starter and public documentation

Restore the responsive Small wins workspace from the 0.5.x wizard. Declare the
page structure, forms, status rows, counts and pagination in Vernac. Use native
behaviors for task rules and execution and native scenarios for the lifecycle and
the generated HTML. Keep Spring configuration and the PostgreSQL integration
harness in Java.

Add small, reusable language features for the missing presentation and behavior
operations. Exercise them through both the compiler and the installed template.
Use the same native examples on the website and in the guides. Explain the 0.7.0
MCP and daemon workflow and the 0.8.0 command invariant boundary with diagrams.

| Acceptance area | Checks |
| --- | --- |
| Compiler and tools | Existing view syntax still compiles. Styled elements escape data. Illegal tags and non-page counts produce diagnostics. Native sends, construction and page projection keep their declared types. |
| Starter behavior | Empty board, create, complete, reopen, title length, error redisplay, escaping, CSRF, page links, page totals, missing tasks and PostgreSQL persistence. |
| Starter presentation | Desktop and narrow layouts, real browser screenshot, visible focus, labels, and task status. |
| Documentation | Links and graphics resolve, native examples lead, and Java extension examples identify their boundary. |

### Public diagram review

| Visuals | M6 changes |
| --- | --- |
| Brand, architecture, task flow, HTTP boundary and migrations | Reviewed the roles and transaction boundaries represented by the existing assets. |
| Dispatch domain and command | Aligned the command labels with the native example. |
| Tutorial diagrams | Added static images for the Mermaid diagrams on the script-free site and retained their source. |
| Small wins | Replaced the 0.5.x screenshot with the generated 0.8.0 starter. |
| AI tooling and invariants | Added diagrams for the 0.7.0 assistant/daemon loop and the 0.8.0 validation boundary. |

The 0.7.0 development head is included in this branch. The 0.7.0 tag's merge
commit has the same source tree as that development head.

### SaaS scope

The larger SaaS reference, including organization onboarding, billing and
operational profiles, is deferred. Integration with Quibrix Next will be
planned once Quibrix is ready. Neither is a prerequisite for 0.8.0. The
attachment workflow and its acceptance evidence remain in scope.

### Remaining release gates

Run the release-candidate workflows against the M6 revision, then do the final
manual acceptance in IntelliJ with the packaged plugin. Generate both project
types, inspect the DSL with the editor tooling, and run the generated Spring
application through its Compose and Maven workflow. After manual acceptance,
use the normal release promotion and publishing process.

## SaaS form and navigation follow-up

The 0.8 branch adds typed scalar and bounded repeated form controls, model defaults,
GET filters and conditional named redirects. The [SaaS readiness review](saas-readiness.md) tracks
the broader workflows and lists the acceptance gaps for a larger application.
