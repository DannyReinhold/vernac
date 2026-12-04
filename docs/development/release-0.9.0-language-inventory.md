---
title: Vernac 0.9.0 language coverage inventory
---

# 0.9.0 language coverage inventory

This is the initial source audit on v0.8.0. The M0 exit still requires
the Axiomant migration baseline. Prototype evidence is recorded below.

| Surface | 0.8.0 entry point | 0.9.0 migration and acceptance |
| --- | --- | --- |
| Value objects, entities, aggregates and collections | `behaviorMethod` accepts a bare Java body, an explicit native body, or an external implementation. | Preserve explicit implementations and qualify legacy Java. Run native reads and modifications through their normal generated entry points. |
| Use-case entry points and helpers | `usecaseBehaviorMember` supports native execution. Helpers have a separate extraction path in `AstBuilderVisitor`. | Audit helper lowering independently. Test execute and helper calls with input, dependency, and result bindings. |
| Event listeners | Listener and use-case entry points share grammar. The listener AST has a distinct visitor path. | Exercise synchronous and deferred dispatch independently, including event bindings and helper methods. |
| Domain service and outbound adapter methods | `serviceMethod` has a raw Java or delegated implementation. It can carry validations. | Add native lowering for both consumers. Preserve declared dependencies and Java delegates. |
| Validation and aggregate invariants | `validationBlock` supports legacy `require(...)` expressions and native keyword predicates. Aggregate/entity validation feeds generated state checks. | Translate old syntax with typed context and preserve rejection behavior. Verify proposed-state visibility, rollback and event suppression. |
| Inbound and outbound mappings | `mappingDefinition` accepts declarative assignments, explicit inline Java or named delegates. | Preserve direct assignments and explicit implementations. Add computed native mappings with source bindings and target result checks. Verify both adapter directions and shape-based DTO/ACL conversion. |
| Endpoint binding, redirect conditions, REST error predicates | `mappingAssignment`, `inboundEndpoint`, and `restErrorPredicate` use dedicated native DSL structures. | Retain supported declarative forms and document operand scope and type restrictions. Verify any computed extensions use the shared native expression semantics. |
| Repository selection, persistence and extension mappings | `repositoryExpression` uses a restricted tree for query translation. Persistence/extension grammars need a separate audit. | Preserve SQL translation and parameterization. Confirm each persistence expression has a defined native mode and rejects unsupported operations during validation. |
| View conditions, model paths and form bindings | `webViewElement` and `webFormElement` accept native paths and restricted predicates. External templates have their own syntax. | Cover scoped input and model bindings, typed conditions and output escaping. Audit generated templates for any expression authored in DSL and evaluated by a foreign engine. |
| Scenarios | Actions and assertions can contain `keywordExpression` directly alongside declarative scenario forms. | Confirm native expression behavior and shared error-code semantics without changing declarative fixtures. |
| Java editor projections and native navigation | Java projection consumers distinguish raw Java contexts. Native navigation depends on native-body parse contexts. | Update consumers, formatter and migration together so a new default yields native diagnostics and symbol navigation and explicitly marked Java still projects correctly. |

The compiler grammar distinguishes body languages for some constructs, while
other AST and generator paths support only a subset of the grammar. Parser
acceptance alone therefore does not close a row. Each executable acceptance
fixture must go through its normal compiler, generator and runtime path.

## Initial implementation

Explicit `java { ... }` is accepted for inline behavior methods, execute
bodies and service/adapter methods. This lets the migration writer emit
the target spelling before the release switches unmarked bodies to Vernac.
The compiler still accepts the 0.8.0 unmarked spelling during this transition.

To preview the Java body migration for one file, run:

```sh
vernac migrate-java-bodies source.vernac > source.migrated.vernac
```

The command parses the file using the transitional grammar and writes the
candidate source to standard output. It qualifies legacy Java method and
execute bodies and marks legacy validation expressions as `require java (...)`, preserves already qualified bodies and delegates, and reports
syntax errors with source locations. Keep the output path separate from the
input path.

For a workspace or several modules, provide the model source roots:

```sh
vernac migrate-java-bodies --preview module-a/src/main/vernac module-b/src/main/vernac
```

The preview is JSON containing `filesScanned` and an ordered `changes` list
with each changed file's absolute path, original source, and migrated source.
Overlapping roots are deduplicated. Syntax diagnostics across all scanned files
prevent a partial preview. The command leaves the input files intact. Pass model
source roots only, since scenario files use a separate grammar and have no Java
bodies to qualify.

Use `--apply` with the same roots after reviewing the preview. It recomputes
the preview from disk, checks for intervening edits, and atomically replaces
each changed file. Run it with a clean working tree and without concurrent
editors. The batch is not a filesystem transaction. If a replacement fails,
the command lists the completed replacements and can be rerun. Already
qualified bodies and validations are unchanged on a second run.

Use `--check` with the same model roots in CI to list files that still
require Java markers. It exits with status 1 for pending changes or syntax
diagnostics and status 0 once all input files are ready.

## MVC baseline correction

Generated GET handlers with a use case already call
`MvcResponses.view`. Their public inputs may include supplied path and query
values, with keys such as `query.page`. Template-only generated GET handlers
constructed `ModelAndView` directly, leaving out `inputs`. The initial MVC
change routes those handlers through the shared view builder with empty inputs.
Handwritten controllers still own their model contract.

## M0 evaluator contracts and acceptance owners

Ordinary compiler entry points use Vernac for unmarked bodies. Embedded
Java requires an explicit marker, such as `java { ... }` for a method body
or `require java (...)` for a Java validation. The migration command reads
legacy unmarked Java and recognizes native bodies in the same source file.
It leaves both marked and unmarked native bodies intact.

| Surface | Bindings, result, effects and backend | Target spelling and acceptance owner |
| --- | --- | --- |
| Value and collection methods | Receiver and typed arguments, declared result, reads or permitted collection operations. Generated companion. | Public value methods support bare native bodies and typed keyword sends to value receivers. Explicit Java and external implementations remain available. Native private value helpers, optional results and collection methods remain open. |
| Entity and aggregate methods | Receiver and arguments, declared result. Reads and staged modifications are distinct; a command shares its aggregate change context. Generated companion and native program. | Bare native statements or `java { ... }`. Compiler behavior fixture plus runtime rollback/event suite. |
| Use cases, helpers and listeners | Inputs or event and declared dependencies, declared result or void, operation-specific access and effects. Generated companion under existing application entry points. | Bare native use-case execute for supported result shapes. Helpers and listener implementations still require explicit Java or an applicable external implementation. |
| Services and outbound methods | Typed arguments and declared dependencies, declared result, effects governed by the entry point. Generated Java companions today. | Explicit Java, external implementations and declarative adapter operations. Native service and outbound methods remain open. |
| Validation and state rules | Constructor fields or candidate `self`, or application inputs as applicable. Boolean and pure. Native state predicates use a typed interpreter. Legacy expressions lower to Java. | Native `require predicate else Code.` on values, entities, aggregates, events, use cases, domain service operations and outbound adapter operations. Java predicates use the explicit opt-in `require java (predicate, "message");`. Preserve the legacy expression grammar and validation semantics. Compiler and runtime invariant tests. |
| Inbound/outbound DTO, ACL and port mapping | Typed `source`, known mapper names, typed target construction, conversion without application effects. Existing path assignments lower to generated Java. | Keep direct assignments and explicit Java or delegate. Computed mappings support a DTO source and scalar result. Nested source traversal, PATCH and computed structured results remain open. Maven adapter execution tests in both directions. |
| Endpoint bindings, redirects and REST rules | Declared wire inputs, result and response fields as appropriate. Bindings must match target types; conditions are predicates. Generated HTTP/MVC and REST adapters. | Existing path assignments and predicates are Vernac forms. Compiler and Spring execution tests own the boundary fixtures. |
| Repository predicates and persistence | Model fields and declared query parameters, Boolean query filters, no arbitrary execution. Compiler translates to parameterized SQL. Storage configurations declare shapes and discriminators. | Preserve the restricted declarative syntax. Compiler schema/SQL tests and JDBC execution fixtures own translation and binding. |
| Views and forms | Model or scoped component/list item, typed paths, no mutations. Generated HTML/Thymeleaf expressions render the resolved model. | Keep existing typed paths and conditions. Compiler view tests and Spring render tests own the expressions; handwritten templates own their separate language. |
| Scenario actions and assertions | Fixtures and previous results, declared action types, Boolean predicates or expected outcomes. Effectful calls are restricted to action steps. Generated scenario runner. | Keep native keyword expressions and existing declarative steps. Scenario compiler and execution fixtures own the assertions. |
| Editor and migration | Parse the original and target grammar with source offsets; preserve Java projections only where the language permits them. | LSP/IntelliJ and formatter tests own parity. Migration fixtures own source preservation and compatibility with generated output. |

### Language and migration evidence

- `LanguageDefaultPrototypeTest` exercises the native-method default through AST, code generation, JVM compilation and generated
  aggregate and use-case entry points. Explicitly marked Java methods and
  execute bodies still run. The compiler requires the Java marker
  for old validation expressions. The legacy migration still uses the
  migration grammar and produces source the strict grammar accepts.
- The same aggregate exercises a native invariant and an explicitly marked
  legacy/JVM invariant. Both reject the staged mutation and preserve the
  previous value. The explicit marker selects the existing restricted
  expression syntax; it does not add arbitrary Java statements to invariants.
- `MappingExecutionTest` exercises equivalent computed native and explicitly
  marked Java mappers through their generated mapping methods:
  `mapping scaledAmount: int <- Row { return source amount * 3 + 1. }`.
  The prototype uses the native expression type checker and runtime. It binds
  direct scalar DTO fields and checks the declared scalar result. Use
  `match (source label) { present label => label, absent => source fallback }`
  to handle an optional field. Wrong result types, unknown fields, and
  unchecked optional results are compiler errors.
  Nested values, PATCH semantics, and computed structured targets
  remain M1 work before freezing the mapping syntax. Existing declarative
  assignments and Java/delegate forms remain available.

### 0.8.0 baseline evidence

Reference tag `v0.8.0` (`2e1534a`), Java 21 and Maven 3.9.16.
Record the baseline separately from the candidate so existing failures remain
visible.

| Reference | Exercise | Outcome |
| --- | --- | --- |
| Spring Boot wizard | Generate the project with the tagged wizard's template writer, including its initial SQL and model snapshot. Test the generated project with published 0.8.0 artifacts. | 9 tests passed. IntelliJ UI and database integration profiles were outside this check. |
| Document Workspace | Run the generated scenarios from the tagged Maven reactor. | 8 scenarios passed. |
| Dispatch | Run the tagged standalone example with `-Dvernac.version=0.8.0 test`. | Compiles. Five tests pass and `PlanningTest.movePreservesIdentityAndListOrder` fails with competing aggregate owners for the Stop identity. Treat as a baseline failure when comparing the candidate. |
| Axiomant | Check the available `main` at `e1fb909`. | This checkout declares Vernac 0.5.0-SNAPSHOT. The 0.8.0 migration checkout and recorded planning request/response flow are still needed. |

Reproduce the tracked example checks from the 0.8.0 checkout:

```sh
mvn -B -ntp -f examples/dispatch/pom.xml -Dvernac.version=0.8.0 test
mvn -B -ntp -pl examples/document-workspace-scenarios -am \
  -Dtest=VernacScenariosTest -Dsurefire.failIfNoSpecifiedTests=false test
```
