# Vernac 0.8.0 acceptance evidence

The tests below used the 0.8.0 candidate built from
[`b0b89c0`](https://github.com/DannyReinhold/vernac/commit/b0b89c0490146e40a5613cb01aebc1829b08a991).
The follow-up changes in the persistence demo were tested with those installed
0.8.0 artifacts. The local environment used Zulu JDK 25, Maven 3.9.16 and PostgreSQL
17.6 with UTF-8. The packaged consumer and Boot application also ran on Java 21.

| Automated check | Passed | Failed | Skipped |
| --- | ---: | ---: | ---: |
| Reactor tests for Runtime, Compiler, JDBC, Maven plugin, examples and LSP | 1,103 | 0 | 0 |
| IntelliJ tests and packaged-distribution checks | 73 | 0 | 0 |
| Document Workspace PostgreSQL scenario profile | 3 | 0 | 0 |
| Minimal Domain and Spring Boot projects generated from the plugin ZIP | 15 | 0 | 0 |
| Standalone persistence demo with its database profile enabled | 13 | 0 | 0 |
| External type-module consumer example | 2 | 0 | 0 |

The Java 21 Boot application returned HTTP 200. The packaged CLI built and ran a
standalone Java/Vernac consumer against an independent producer JAR. CLI and MCP
model inspection agreed, and two packaged editor sessions kept private overlays
while sharing the daemon with the saved CLI check.

## Graph validation

The reference model computes expected capacities separately from the runtime graph.
Four seeds exercise repeated list positions, shared leaves and failed commands.
Separate topology cases cover distinct instances with the same ID and rejected
partial detachment. Each of the following mutations failed its targeted test.
The unmodified control passed.

| Injected fault | Test that detected it |
| --- | --- |
| Skip the intermediate validator | `seededCommandsAgreeWithIndependentCapacityAndMembershipModel` |
| Merge distinct instances with the same ID | `rejectedTopologyKeepsEdgesAndOwnership` |
| Publish a staged edge immediately | `rejectedTopologyKeepsEdgesAndOwnership` |
| Dispatch buffered events before validation | `domainRejectionPrecedesEventPublicationPreflight` |

The [graph measurements](evidence/0.8.0-aggregate-graph.csv) record 400 sampled commands
per case after 120 warmups on AMD EPYC 9V74. The columns include elapsed p50/p95,
allocated bytes per command, validators and edge visits. Each successful no-op and
field change executes one validator per instance in its candidate graph. The diamond
with scale 1,000 contains 2,001 instances and 3,000 edge occurrences. Authority checks
add visits to the final validation traversal for commands that target a child.

The M0 measurement used a generated three-object command and predates this fixture.
These samples provide the first baseline for comparing these graph shapes on this
host. A topology-specific allocation or latency regression needs a repeat run on
the same host and JDK. The shared-daemon budgets below cover a different workload.

## Warm CLI and MCP measurements

Three sessions per workload, with 20 warmups and 100 edits in each session. The first
reference run overlapped with build activity. The repeat ran after the builds. The
[timing samples](evidence/0.8.0-warm-workloads.csv) retain every measured edit.

| Run | Workload | p95 per session | Budget |
| --- | --- | --- | ---: |
| first | `view-diagnostics` | 87.2, 98.8, 127.2 ms | 100 ms |
| first | `delete-behavior` | 519.3, 664.9, 712.1 ms | 500 ms |
| delivery | `delivery-invariant` | 259.9, 365.5, 370.0 ms | 500 ms |
| repeat | `view-diagnostics` | 62.1, 77.6, 61.6 ms | 100 ms |
| repeat | `delete-behavior` | 467.0, 515.5, 455.3 ms | 500 ms |

The repeated `delete-behavior` run reached 515.5 ms p95 in its slowest session.
The 500 ms budget remains in the release workflow. The branch candidate runs on its
own concurrency key so automated checks can proceed during a separate publication.

Local artifact SHA-256 values

- CLI ZIP `909f07c42163cec8f9a536ce866314c3938fd89875d1076dfe48db8bfffb105f`
- IntelliJ plugin ZIP `f8caaf02712062735b942a3e20b1ffd442d93a25138e62abd4b1e84767c2d224`

## Manual IDE acceptance

The [installed-plugin walkthrough](../tutorials/intellij-plugin.md#vernac-080-aggregate-invariant-walkthrough)
is the final manual gate. The local environment has no interactive IntelliJ desktop.

## M6 starter and documentation acceptance

Both project types were generated from the packaged 0.8.0 IntelliJ plugin using
a custom namespace. The Maven builds passed with all 13 tests executed, including
the four native Spring starter scenarios and its PostgreSQL 17.6 integration test.
A fresh database bootstrapped from the generated Flyway migration. The HTTP
smoke test created three tasks and completed one. Chromium rendered the board at
1,280 and 390 CSS pixels. The [desktop screenshot](../assets/small-wins-starter.png)
comes from that running application.

The reactor passed with PostgreSQL enabled. The documentation link checker found
no broken local links. The SVG assets parse as XML and the site renders tutorial
diagrams from static SVG, with the original Mermaid sources available for editing.

## Attachment boundaries

The generated MVC integration test exercises an authenticated multipart POST,
a Vernac file control, missing and oversized parts, reservation before staging,
and registration of the staged version. Its download test exercises the
authenticated binary response and a model-supplied Unicode filename.
The tenant worker integration test uses PostgreSQL for the generated event
and delivery job. It exercises rollback after promotion, retry in a new
worker, authorized streaming and idempotent deletion, with the same version
UUID present under another tenant. These fixtures cover the boundary
contracts. The document workspace now contains the reservation, scan,
release and retirement usecases and the ClamAV adapter. The Attachment
workflow CI job runs the component proofs with PostgreSQL, MinIO and ClamAV
and verifies that its real-service cases were executed. The single
application-level run from multipart submission through deletion remains open.
The single-host example schedules automatic abandonment and cleanup for the
configured tenants. A tenant file lock covers upload staging and both
application transactions so the sweep skips active writers.

## DDD consistency review

- **Domain state and persistence.** Factory and reconstitution checks precede
  returning a root. Generated modification stages graph writes, membership and
  event intents until the outer command validates. Save and delivery use an
  independent transaction boundary. A failed database commit does not restore
  application-held Java objects or undo external effects. Reload in a new
  transaction before retrying persistence.
- **Ownership and reporting.** Contained members belong to their aggregate.
  A cross-root relationship uses a typed ID and a declared reference. Reports
  project values within the usecase transaction. Those values carry neither
  aggregate identity-map membership nor write authority. SQL projection
  applies tenant correlation and uses the source root's page and order.
  Composition over several repositories is still one lookup per projected row
  when the usecase explicitly requests it.
- **File lifecycle.** The attachment model owns the document association,
  reservation and availability. A scan, promotion or cleanup carries an
  immutable version and runs under the verified delivery tenant. The provider
  owns physical keys and bytes. Safe recovery must exclude active writers
  before abandoning a reservation. The single-host example coordinates the
  sweep and uploads through an operating-system file lock. Multi-host
  recovery requires a deployment-specific fencing strategy.
