---
title: Vernac 0.8.0 invariant acceptance scenarios
---

# 0.8.0 invariant acceptance scenarios

The [release plan](release-0.8.0.md) defines the proposed guarantee. The following **48 scenario groups
are planned acceptance work**. The 41 executed 0.7.0 baseline tests and four additional observations
are recorded separately in the plan. A group can require several parameterized cases.

## Fixtures and observations

- Use the existing delivery example to introduce `Tour → Leg → Stop`. The stop requires nonnegative
  units, a leg limits its stops, and the tour limits the total delivered units. Include a diamond where
  two legs refer to the same stop. State explicitly whether a business sum counts visits or distinct
  stops. Use a direct field, an optional field, a repeated list and a set in the topology fixtures.
- Retain the existing interval scenario for multi-field changes and a small sibling aggregate for
  cross-root tests. Use the same fixed IDs, amounts, initial timestamps and expected decisions for
  native, inline Java and `implemented by` variants. Use `reconstitute` with an old timestamp to
  establish an observable baseline. Supply a controlled clock for prospective-time boundary cases.
- Before a command, capture field values, optional presence, list positions, set membership, Java
  references, ID, `createdAt`, `updatedAt` and persistence version. Capture a separately retained child
  and the old collection. In Java, compare references with `assertSame` and `assertNotSame`.
  Entity `equals` compares IDs and would miss replacement or corruption.
- **Rejection oracle.** On the same instances, compare every captured observation, probe the expected
  owner through a public command, check that no handler/outbox/port saw a rejected intent, and execute
  a subsequent valid command. Verify the exact business rejection or distinct infrastructure error
  and its cause where applicable. Count events in a transaction and check durable rows in a new one.
- **Success oracle.** Re-evaluate independent expected business values, preserved references and final
  membership. Record validator invocations for shared nodes, the single published timestamp, event order
  and the state a listener actually reads. A successful Java command and a successful SQL commit have
  separate assertions.

Representative scenario source for the planned delivery fixture, using the existing Vernac test syntax.
The fixture declares a native state rule with rejection code `TourCapacityExceeded` and a root command
`deliver(Units)`. The leg in this case accepts 50 so the failing rule has only one possible owner.
The snippet was also compiled and executed on the pinned 0.7.0 revision with a Java-backed root
command and read helper. It demonstrates the already-working root rejection and retry. B01 and B02
add the child-alias and skipped-parent cases that differentiate 0.8.0.

```vernac
suite DeliveryInvariants {
    scenario rejectedDeliveryKeepsTheRetainedStop {
        given stop = Stop(Units(30));
        given leg = Leg(stop, Units(55));
        given tour = Tour(leg, Units(40));
        when tour.deliver(Units(50)) rejects TourCapacityExceeded;
        expect stop.units equals Units(30);
        expect tour.capacity equals Units(40);
        when tour.deliver(Units(35));
        expect stop.units equals Units(35);
    }
}
```

Keep business assertions in `.vernac`. Use JVM harnesses for reference identity, access lifetime and
injected failures, and real Spring/PostgreSQL fixtures for transaction and delivery observations.

## A · Creation and command semantics

| ID | Exercise | Required observation |
| --- | --- | --- |
| A01 | Construct a VO, event, entity and aggregate with valid and invalid state. Exercise full and required-only factories where generated, including absent optionals. | All public factories enforce the applicable rules. A failed factory returns no object and creates no membership in existing children. |
| A02 | Reconstitute a complete graph with historical IDs, times and version. Repeat with invalid child state, invalid root state, null required value and invalid version. | Valid reconstruction preserves metadata and shared references. Invalid reconstruction yields no usable root. Creation actions, clock initialization and events are never replayed. |
| A03 | Start with interval [10,20]. Move to [30,40] through nested setters, then propose [70,60]. Run as entity and aggregate. | A temporary [30,20] is allowed. The invalid final state rejects and [30,40] survives. The same object then accepts [50,60]. |
| A04 | Stage multiple fields, an optional transition and an event, then throw in the body, return a forbidden null, or throw from validation. Exercise a legal empty optional result too. | Every pre-publication failure satisfies the rejection oracle. The body/contract exception remains distinguishable from a domain rejection. A legal empty result succeeds. |
| A05 | Root stages a write, then a nested child fails by native guard, Java exception, null argument or null result. Catch it and try further valid edits. | Outer publication fails with the first nested cause and publishes none of the writes. An uncaught nested failure retains its original type. |
| A06 | Assign equal values, the same entity, equal entity lists, reordered lists/sets and a different instance with the same ID. Also change and change back. | Follow the 0.7 effective-change contract. No-op calls preserve time, ordered list changes count, set order alone does not. Write-back counts once, while command success never advances the technical version. |
| A07 | Validate a time-dependent-on-state rule using only generated timestamps. Arrange for the old `updatedAt` to pass and the prospective value to fail, then test a passing case. | The body reads the previous timestamp, the final rule sees the exact prepared timestamp, and a rejected command retains the old one. The published state satisfies the rule immediately. |
| A08 | Run declared native and Java rules on the same object, including two failing rules in declaration order. Fail a usecase input rule or an operation guard before a write. | The first applicable domain rule and its source/code or Java message are preserved. Input/guard failures retain their own timing and classification. |

## B · Ownership, aliases and graph shape

| ID | Exercise | Required observation |
| --- | --- | --- |
| B01 | Tour capacity 40, leg limit 55, stop 30. Call the root with 35 and 50. Independently attempt 35, 50 and a no-op through the bound stop. | Valid root change succeeds. Excess rejects with the tour's rule. Each direct call fails for missing root authority before the child body, even for the locally valid amounts. |
| B02 | Tour capacity 100, leg limit 40. Root jumps directly to its grandchild and requests 50. | The leg rejects with its own rule despite having no active modify method and no directly assigned field. Root, leg and held stop still show 30. |
| B03 | Two legs share one stop. Only the second leg rejects a proposed change. Reverse the action entry order and exercise two calls to the stop in one command. | Both parents validate, the shared child validates once at the final boundary, and the root publishes no partial state. On success every path returns the identical stop. |
| B04 | Exercise required, optional and non-replaceable entity fields, optional lists/sets, absent vs present-empty, direct/list mixed paths and multiple namespaces. | Every actual entity edge enforces ownership. IDs and collections of IDs to other aggregates create no owner edge. Required/optional semantics are preserved. |
| B05 | List [S,S] also refers to S through another field. Remove one occurrence, reorder entries, remove each remaining path. Retain the old list. | Earlier removals keep the owner. Only final successful removal frees S. The old list keeps its occurrence order and points at the same S. |
| B06 | Add the same instance twice to a set, then an equal-ID alternative. Try to include distinct equal-ID instances through two actual paths. Replace the only old path by the alternative. | The set retains its selected instance. A conflicting final graph rejects. Sole replacement can succeed, detaches the old reference and keeps equality/identity semantics distinct. |
| B07 | Insert or remove a subtree, edit another field and force rejection. Also try a failed root factory with an already valid standalone graph. | No partial attachment/detachment. Previously free objects remain usable, previously bound objects still require their original root, and retry succeeds on the same instances. |
| B08 | Remove one leg of a diamond while that leg still contains the shared stop. Repeat after staging removal of its crossing edge in the same command. Try partial adoption of a standalone diamond. | The ambiguous split/adoption rejects with actionable paths. The explicitly separated components succeed. A bare retained Java reference or old collection never causes a false conflict. |
| B09 | Attempt simultaneous adoption by two aggregate instances, including roots reconstructed with the same database ID. Try a nested cross-root command. Then detach and attach in two independent commands. | Double ownership and nested foreign mutation fail before publication. Sequential transfer of a fully free compatible child succeeds. A rejected second attach leaves the detached graph valid. |
| B10 | Standalone parent and grandparent reference a child. Add a second standalone parent. Mutate the child directly, then adopt the complete graph and retry. | While free, all affected ancestor rules participate. Once owned, the same retained reference can read and must route changes through the owning root. |
| B11 | Create a fresh stop inside a command, stage insertion, edit it and reject. Also change an old child and remove it in the same candidate, then try to edit it after removal. | Rejection leaves no membership on existing objects. A changed node leaving a successful graph must itself be valid. Removed nodes cannot borrow root authority after their last staged path disappears. |
| B12 | Try direct, optional, list and set containment cycles across namespaces. Add an ID back-reference and a legal diamond. Exercise a malformed technical descriptor in a runtime fixture. | Static cycles give a located field path. The legal graph compiles. Runtime traversal rejects malformed cycles without recursion overflow or publishing a partial graph. |

## C · Access paths and scope lifetime

| ID | Exercise | Required observation |
| --- | --- | --- |
| C01 | Retain a child from an ordinary getter, `by(id)`, iterator, stream, optional, read-behavior result and external Java delegate. Invoke the public child modify method through each. | All references preserve identity and reads. Every write uses the same owner check independently of the route that produced the reference. |
| C02 | Invoke nested read behavior inside and outside a root command. Inline/delegated Java tries to change a child, a different aggregate or a captured access facade. | The read-only phase blocks generated writes before their bodies. The enclosing command cannot publish a swallowed nested modify failure. A read helper can compute from the candidate. |
| C03 | Try a generated write, recursive modify and event delivery from validators during `create`, `reconstitute` and final validation. Exercise native read calls into a Java helper. | The guard applies at every validation entry. No child, event or owner is changed. An ordinary pure Java predicate continues to work. |
| C04 | Store a write facade and invoke it after success, after rejection, in a later command, during validation and from another thread. Keep a read view as a control. | Each invalid write fails. The retained read view forwards current published values. A fresh valid call still works. |
| C05 | Modify two independent graphs on separate threads. Submit more commands on the same pooled thread after rejection and after a listener failure. | Scope, membership proposals, read-only depth, buffered events and poisoning are isolated and cleared. The test makes no concurrent-read guarantee for a shared live graph. |
| C06 | Attempt generated repository save/delete and direct `EventContext.emit` from an active candidate or a Java read helper. Compare a generated staged emit and an ordinary usecase save after return. | Forbidden effects fail before SQL/delivery. Staged events and the post-command usecase write follow normal ordering. |
| C07 | From opaque Java, change an unrelated application counter and throw after staging a generated field. Also throw in a validator helper. | Generated state is preserved, the external counter follows Java semantics, and the original helper exception remains available. The documentation states the purity/effect boundary. |
| C08 | Complete a successful root command and let a synchronous listener read the same root and start a new valid command. Repeat with a listener that throws. | Listener observes the already published state with a fresh scope. After delivery failure the graph is valid and published. A later command on the same graph can proceed. |

## D · Persistence, events and upgrading existing data

| ID | Exercise | Required observation |
| --- | --- | --- |
| D01 | Save and load a shared graph using `byId`, a declarative query and a page. Load the same root twice. Include optional/empty collections, duplicate list positions and set members. | One Java instance per entity key per load. Each returned root owns its own graph. Reordering, reload and queries preserve the modeled membership and the owner check. |
| D02 | Save a successful change, then try a rejected mutation on the loaded instance. In a separate transaction save/reload the still-valid old object. Compare child, relation, root metadata and versions. | Rejection performs no SQL or version advancement. A legitimate later save obeys the ordinary repository version contract. Unreachable states disappear only after the last path is removed and saved. |
| D03 | Two transactions load the same root/version and publish different valid in-memory commands. Coordinate competing saves with a barrier. | One wins, one observes the existing optimistic conflict. No losing child rows persist. Both Java graphs stay individually valid. Distinguish the loser's in-memory domain change from its unsuccessful save. |
| D04 | Stage two event intents and reject on a child, parent and root respectively. Try a null intent, a missing event context and a context without a synchronized transaction. Then issue a successful command with two distinguishable events. | Each pre-publication failure satisfies the rejection oracle, with zero synchronous calls, stored events and deferred/outbox entries. An event-free domain command succeeds without a transaction. Success with events delivers in declared emission order after publication. Verify durable evidence from a fresh transaction. |
| D05 | After successful graph publication, force synchronous listener failure, deferred-storage failure and later rollback after a successful save. | SQL effects roll back per the Spring contract. The already published Java fields/time stay valid. Check the documented version update point after successful SQL and before transaction commit. |
| D06 | Exercise global and tenant roots, restored and newly created children, same-tenant detach/reattach and a forbidden tenant reassignment. | Graph ownership and existing tenant provenance are checked independently. Detachment cannot clear a tenant claim. Global behavior and tenant-scoped row isolation retain their existing outcomes. |
| D07 | Persist an old, formerly valid row, then tighten a modeled rule. Load by ID and via a query/page. Audit, explicitly migrate/translate and rerun the load. Include a mixed valid/invalid result set. | Invalid historical data produces a useful failure and no partial result, repair or event. Bytes in storage are untouched until the explicit migration. Translated/repaired data loads under the new rule. |
| D08 | A usecase orchestrates two root commands and a port. Exercise authorization denial, pre-publication rejection, port failure after publication and transaction abort after both commands. | Authorization denial runs no command. On rejection no later port call runs. A later abort can roll back SQL for both roots while already accepted in-memory commands and completed external calls keep their own outcomes. |

## E · Compiler, modules and developer tools

| ID | Exercise | Required observation |
| --- | --- | --- |
| E01 | Run one root-to-child business command with a direct child, a typed local and an ID-selected collection element including a missing ID. Define native rules over a nested entity path and `sumBy:` over entity elements. Exercise native, mixed and Java-backed implementations. | Identical success state and business rejection across the installed CLI, scenario runner and generated application. Predicates read staged child values. The native fixture expresses the rules, accepted and absent paths without handwritten business Java. |
| E02 | Submit a modify send in a predicate/read block, an unresolved/ambiguous selector, a send to an optional without handling absence, and a provably foreign receiver. Pass a same-typed foreign child at runtime via Java. | Statically invalid input gives a located Vernac diagnostic. Runtime membership catches object-level misuse that static types cannot decide. A runtime ownership error is distinguishable from a business rejection. |
| E03 | Open saved and unsaved native child calls in LSP and IntelliJ. Complete a selector, navigate each keyword, format twice, fix a diagnostic and exercise Java injection for `Read` and `Access`. | Shared resolver, correct source ranges and target, idempotent formatting, live removal of the diagnostic. Candidate/native stack locations point to Vernac. Plugin acceptance uses the installed distribution. |
| E04 | List and describe rules with CLI and MCP, inspect containment/`modifies` edges, edit a state rule with `apply_checked`, introduce an invalid edit and submit a stale revision. | Same saved model, owner, scope, rejection and source. A valid private overlay changes the scenario outcome only for that client. Invalid/stale edits preserve the last good state. Missing dependency bodies remain explicitly unavailable. |
| E05 | In the warm daemon, tighten/relax a child, intermediate or root rule, change a containment type, remove a selector and change opaque Java. Compare with clean runs, restart and packaged execution. | Affected tests include all impacted aggregates or widen conservatively. Accepted/invalid/repaired edits match the clean run, including source locations. Old live objects are never reused as validated for new rules. |
| E06 | Build a producer JAR exporting a mutable entity and an independent consumer that owns it. Exercise an old mutable producer, an immutable-only dependency and mismatched runtime/CLI artifacts. | Compatible artifacts enforce root checks across packages. Missing mutable graph capability fails before an unguarded application runs, with a rebuild instruction. Record the supported immutable-only combinations. |
| E07 | Compile/run an existing Java 21 caller against regenerated public classes. Migrate direct child writes and a two-root fixture. Compare identity, equality/hash, signatures, schema snapshot and Flyway candidates against the 0.7 baseline. | Readers and external delegate signatures still compile. Documented write migration succeeds. The in-memory protocol creates no unexplained DDL, persisted ownership columns or user-visible generic setters. |

## F · Independent verification and release gates

| ID | Exercise | Required observation |
| --- | --- | --- |
| F01 | Generate seeded acyclic graphs with sharing, detached entities, duplicate list entries and equal-ID alternatives. Generate sequences of edits, successes, failures and retries. | Compare each outer operation with an independent immutable reference model for rules, reachability and membership. Print the seed and shortest failing sequence. Never derive expected values from runtime traversal. |
| F02 | Seed four defects separately: skip an intermediate validator, treat entities as ID-equal for membership, publish an edge early, or dispatch an intent before validation. | At least one named test fails per defect. Run the unmodified implementation again to show the fixture isolates the intended failure. |
| F03 | Measure root-only and populated graphs (10, 100 and 1,000 entities), chain and diamond shapes, high fan-out and repeated edges. Time valid command, rejection, attach/detach and a no-op. | Report per-shape p50/p95, allocations, validator calls and edge visits on identical JDK/hardware. One final validation per instance and bounded visits per actual edge. Fix per-shape latency/allocation regression thresholds against the measured M0 baseline before optimizing. |
| F04 | Run the installed CLI with shared MCP on the existing Document Workspace `view-diagnostics` and `delete-behavior` workloads. Add the delivery scenario separately. | Keep the existing 100 ms diagnostics and 500 ms affected-scenario p95 budgets on the reference workloads. Record three sessions with 20 warmups and 100 edits each, every session's samples, revision and hardware. The new graph benchmark has its own budget. |
| F05 | Build with JDK 25, run a Java 21 application and external consumer, both wizard projects, the real database/event suite and packaged IDE checks. Perform the manual IntelliJ walkthrough last. | Archive reports for the candidate SHA. Missing PostgreSQL configuration, skipped gates or a source-only IDE test cannot count toward packaged acceptance. |

## Execution and promotion

1. **M0:** Run the baseline selection below. Introduce B01, B02, C02 and A05 first and record
   the old observations for that commit. Add B03, B08 and E06 to prove feasibility.
2. **M1–M2:** Turn A01–A08, B01–B12 and C01–C08 into automated checks at their owning layers.
   Extend the existing generated-Java suites and use the underlying runtime tests for failure
   ordering and thread cleanup. Run F01/F02 against the same entry points.
3. **M3–M4:** Exercise E01–E07 and D01–D08. Run the real PostgreSQL profile with the
   [documented local test configuration](local-testing.md), a disposable database and independent
   observation transactions. Build the external consumer from packaged artifacts.
4. **M5:** Run `mvn clean verify` with the configured PostgreSQL environment, the separate examples,
   installed CLI and plugin checks, and F03–F05. Record pass/fail/skip counts per group, the exact
   Git SHA and tool versions. Review the candidate against every row before publishing the guarantee.

Baseline command from the repository root:

```sh
mvn -pl vernac-compiler -am \
  -Dtest=BehaviorModificationTest,DomainBehaviorAccessTest,EntityAggregateContractTest,BehaviorContractTest,ScenarioDaemonTest \
  -Dsurefire.failIfNoSpecifiedTests=false test
```

Useful starting suites include `DomainBehaviorAccessTest`, `EntityAggregateContractTest`,
`BehaviorContractTest`, `BehaviorModificationTest`, `ScenarioDaemonTest` and
`AffectedScenarioSelectorTest`. The persistence demo contains `PersistenceRoundTripTest` and
`PersistenceConcurrencyTest`. The Maven plugin contains `TenantGeneratedPostgresTest` and
`TenantEventWorkerPostgresTest`. Extend the test closest to the observable guarantee.
