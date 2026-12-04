# Vernac 0.9.0 language freeze and diagnostic parity

This plan extends the [0.9.0 release plan](release-0.9.0.md) with the findings
from the pre-release audit. The [language inventory](release-0.9.0-language-inventory.md)
records the starting coverage. PR #221 already fixed the crash when checking
a native value method and established a positional regression test.

## Release contract

Freeze the accepted grammar, documented semantics, canonical spellings and
machine-readable check contracts at the candidate. Existing valid native and
explicit Java sources must keep their meaning across the implementation.
Prefer expanding the owners and type shapes supported by existing spellings.
Any genuinely new spelling must be documented and tested before the freeze.
Preserve existing explicit Java bodies, Java predicates and external
implementations. Kotlin remains follow-up work.

The release requires all increments below. Each implementation PR includes
its execution tests, diagnostics and the corresponding reference examples.

## PR 1 · Native preconditions and methods

1. **Preconditions.** Compile native `require predicate else Code.` in
   use-case and service operation `validates` blocks using the same typed
   predicate resolver as state validation. Bind inputs by their declared
   names and expose the existing read-only input view through `self`.
   Confirm grammar and generator coverage for operation-level validation
   wherever an adapter exposes it. Restrict predicates to pure expressions.
   Preserve guard ordering, nullable arguments and explicit Java validation
   messages. Expose a native rejection code through the same classification
   used by scenario assertions and HTTP rules.
2. **Methods.** Extend the native body compiler to ordinary and enum value
   methods, explicit collection methods, services, outbound adapter methods
   and private helpers. Resolve the owner's actual receiver and dependency
   view rather than assuming an aggregate. Public read methods may read
   their typed receiver. Private helpers use their explicit arguments and
   the existing receiver contract. Service and adapter effects are limited
   to declared operations and dependencies. Keep external implementations
   available for technical integrations.
3. **Listeners.** Accept native `execute` for synchronous and deferred
   listeners. Bind the typed event and declared dependencies. Verify event
   dispatch, transaction boundaries, tenant context and delivery retry
   behavior through the existing listener entry points.
4. **Optional results.** Support native optional returns for methods and
   use cases. Use `return absent.`, a compatible present expression and an
   already optional expression under the existing return syntax. Define
   lifting and absence at the declared boundary, including the generated
   Java Optional contract. Verify branch joins, missing returns, nested
   method calls, impossible absence in required results and unchanged
   mutable optional assignment semantics.

**Acceptance.** For every owner, run a native positive fixture, an explicit
Java counterpart and a negative fixture with a positional diagnostic.
Exercise public and private calls, optional present/absent returns, a
rejected precondition before effects, aggregate rollback without emitted
events, and real synchronous/deferred delivery. Compile through both normal
generation and model checks. Reuse existing runtime tests where they
already prove behavior.

## PR 2 · Native computed mappings

1. Keep declarative field assignments and computed mapper bodies. Resolve
   nested source paths using the same typed access rules as other native
   expressions. Unknown segments and traversal through optional values must
   produce targeted diagnostics. Use native `match` for optional branches.
2. Support typed construction of structured results in computed mapper
   returns using the existing keyword-constructor conventions. Validate
   required fields, ordered selectors, per-field optionality and
   incompatible result types. Keep direct field assignments and named
   element mappings for collection conversions.
3. Preserve the three PATCH states independently: unspecified, clear and
   set. Expose typed case analysis and construction with existing
   expression conventions where possible. Specify the exact syntax in the
   reference before implementing a new spelling. Reject implicit collapse
   into a two-state optional and transformations on unspecified or clear
   values. Keep mappers pure and use the explicit Java escape hatch for
   application-specific behavior outside the mapping contract.

**Acceptance.** Run the same examples through inbound and outbound mapping
generation and actual Java execution. Include nested optional objects,
structured targets, optional results, all PATCH states and invalid
cross-state conversions. Verify the formatter, navigation and completion
on the chosen spellings and migrate outdated Java-only examples.

## PR 3 · One project layout and one diagnostic contract

1. **Project inputs.** Share the effective Maven model, source roots,
   dependencies and output-path snapshot between CLI, Daemon, MCP and LSP.
   Capture main and test roots from the normal Maven configuration and
   preserve conventional defaults. Resolve IntelliJ projects with multiple
   Maven modules independently. Handle generated or stale Maven metadata,
   missing classpath entries and unsaved buffers explicitly. Passive editor
   checks must not invoke Maven. Give an actionable diagnostic when build
   evidence needs refreshing.
2. **Diagnostic schema.** Extend the common diagnostic envelope with a stable
   code and an optional end position while preserving existing fields.
   Document source path, one-based Unicode code-point coordinates for
   compiler/CLI/MCP, and zero-based UTF-16 conversion for LSP. Support
   location-free project findings and generated-Java locations as related
   evidence. Keep wording independently editable and use codes and ranges
   in tests that exercise machine consumers.
3. **Java diagnostics.** Carry generated-source ownership and source maps
   through Maven and the standalone/warm scenario compiler. Translate
   errors in embedded Java and generated wrappers to the original Vernac
   range when the map provides evidence. Preserve the actual Java filename,
   line, column and javac code for debugging. Keep handwritten Java errors
   on their own files. If a location cannot be mapped, label it as generated
   and report the enclosing declaration only when known. Distinguish model
   checking from Java compilation and execution in the CLI and MCP response.
4. **Actionable errors and recovery.** Diagnose reserved identifiers such as
   a field named `from` at the offending token, with a rename suggestion.
   Add a bounded syntax recovery path for independent errors, suppress
   derived errors in invalid declarations and keep strict generation
   fail-closed. Report unsupported owner, expression, type or effect at
   the smallest reliable span, with the supported spelling or escape hatch.
   Apply the same diagnostics to the Maven goal, cold and warm checks,
   MCP and IntelliJ. Keep severity and result validity consistent.

**Acceptance.** Run an end-to-end parity fixture across Maven, cold CLI, warm
Daemon, MCP and a packaged IntelliJ/LSP session. Include custom roots,
multiple modules, unsaved edits, stale metadata, CRLF and supplementary
Unicode. Verify a known native error, two independent parse errors, a
reserved name, an embedded Java symbol error, a handwritten Java error and
a dependency/classpath error. Compare code, severity, original source,
range and validity. Verify that a model-only success and a later build
failure are distinguishable in the machine-readable output.

## PR 4 · Freeze evidence and release acceptance

- Promote the inventory to a supported-syntax matrix with canonical
  examples and explicit boundaries. Test all example snippets used by the
  migration guide and AI reference. Add accepted/rejected fixtures by
  grammar surface, including formatter round trips, migration idempotency
  and strict rejection of unmarked Java. Preserve previous valid forms.
- Version the grammar, MCP operation schemas and diagnostic schemas with
  the candidate. Document how consumers can detect incompatible changes.
  Retain a small, runnable corpus of positive examples, recoverable negative
  examples and daemon tool traces as the first training-data reference.
  Publish it with the candidate version and fixture provenance. Model
  training remains a separate activity.
- Run the full JDK 25 reactor, packaged CLI and installed IntelliJ gates,
  PostgreSQL replay and genuine htmx browser checks. Run normal and warm
  checks on the same fixtures, repeat the agreed p95 benchmark and record
  which cases ran or were skipped. Complete the Axiomant planning-flow and
  migration-chain checks when the relevant checkout is available.
- Run a final compatibility review before accepting the candidate. Treat
  any remaining undocumented accepted syntax, unpositioned source error
  with a known source range, silent unsupported evaluator or valid
  model rejected by a supported entry point as a release blocker.

PRs 1 and 2 establish the language surface. PR 3 can start independently
and must include parity coverage for the final native surface. PR 4 follows
all three and records evidence on the candidate commit.
