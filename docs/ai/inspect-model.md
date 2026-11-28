# Find a use case and its tests

Vernac 0.7.0 can inspect the saved model through the CLI or MCP. Start at the
application root. Use the exact symbol IDs returned by Vernac.

## CLI for Pi and other shell agents

```sh
vernac model list --kind use_case --query delete --limit 5
vernac model describe --symbol example.documents.DeleteDocument
vernac model relationships --symbol example.documents.DeleteDocument --direction incoming --kind scenario_reference
```

This example uses Document Workspace. The first command finds the use case. The
second shows its inputs and permission requirement. The third links to scenarios
that refer directly to it. A browser-facing scenario may instead refer to the HTTP
adapter. Follow the incoming `invokes` edge to that adapter and then look for its
incoming `scenario_reference` edges.

To run one scenario, describe its symbol, then copy its `scenarioId` and profile.

```sh
vernac model describe --symbol scenario:example.documents.PermittedDeletion.deletesAndEmits
vernac test --warm --scenario example.documents.PermittedDeletion.deletesAndEmits
```

For JVM fixtures, prepare the project's compiled classes and dependency classpath first.
Pass the classpath through `VERNAC_PROJECT_CLASSPATH` when needed. Keep the profile
consistent when reusing a warm daemon. CLI model commands accept `--workspace`
and `--profile domain|mvc|postgres`.

## MCP calls

Call `list_symbols` with `{"kind":"use_case","query":"delete","limit":5}`.
Call `describe_symbol` with `{"symbol":"example.documents.DeleteDocument"}`.
Call `find_relationships` with
`{"symbol":"example.documents.DeleteDocument","kind":"emits","direction":"outgoing"}`
to find events the native body can emit. Read `structuredContent`.

These calls inspect saved files by default. To inspect edits in a private overlay,
include both `client` and `revision` from the overlay operation in every query.
The saved query's revision belongs to the warm daemon. To create an overlay, first
get the session's `workspace_revision`, refresh with `check_saved`, and use that
returned revision for `open_overlay`. On `stale_revision`, reconcile the current
overlay revision before continuing.

## Read only what you need

- Use `namespace` for a namespace and its descendants, or `module` for a
  declared module. Scope follows the selected application workspace. A namespace
  or module is not a declaration of a DDD bounded context.
- List and relationship results default to 20 entries, with a maximum of 50.
  Pass `nextOffset` as `offset` to continue. If the revision changes, restart
  pagination. `direction` defaults to `both`.
- Each relationship names one direct reference. Scenario references do not establish
  test coverage, and native event references describe possible emissions.
  Java implementations, providers and fixtures can hide other relationships.
  If `modelHasErrors` is true or `scenarioCatalog` is `unavailable`, run
  `vernac check --warm` or `check_overlay` on the same sources before relying on missing results.
- Open the reported source location when the structured answer lacks a detail you
  need. For edits, use the [AI task index](../ai-language-reference.md).
