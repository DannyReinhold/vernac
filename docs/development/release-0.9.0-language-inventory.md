---
title: Vernac 0.9.0 language coverage inventory
---

# 0.9.0 language coverage inventory

This is the initial source audit on v0.8.0. The M0 exit still requires
an executable method, invariant, and mapper prototype and the Axiomant baseline.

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
execute bodies, preserves already qualified bodies and delegates, and reports
syntax errors with source locations. Keep the output path separate from the
input path. Project-wide application and migration of legacy validation
expressions remain part of M1.

## MVC baseline correction

Generated GET handlers with a use case already call
`MvcResponses.view`. Their public inputs may include supplied path and query
values, with keys such as `query.page`. Template-only generated GET handlers
constructed `ModelAndView` directly, leaving out `inputs`. The initial MVC
change routes those handlers through the shared view builder with empty inputs.
Handwritten controllers still own their model contract.
