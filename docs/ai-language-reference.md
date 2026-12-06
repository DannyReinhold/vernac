# Working on a Vernac application

Use this page as the initial context for a coding agent working with the Vernac 1.0 development branch. Verify the project's pinned
Vernac version in its POM and keep compiler, runtime, CLI and IDE versions aligned.
[Set up the agent and copy the project prompt](ai/work-with-agents.md).

1. Start from the requested namespace or symbol. Use `vernac model list`,
   `describe` and `relationships` for saved source, or MCP `list_symbols`,
   `describe_symbol` and `find_relationships`. Use the exact ID returned by the tool.
2. Open the affected declaration and its closest scenario. Consult one matching
   task below when the existing project does not answer a syntax question. Modify
   the Vernac sources and retain existing Java fixture and provider contracts.
3. Run `vernac check --warm` and `vernac test --warm --scenario <qualified-id>`.
   Pick the correct profile and repeat with affected tests when appropriate.

Use the [0.9.0 syntax and tool contract](contracts/0.9.0/index.md) when integrating
an agent with MCP or consuming diagnostics programmatically.

## Choose one task

| Task | Read |
| --- | --- |
| Find a usecase, permission, event, scenario, term or validation rule | [Inspect the model without reading every file](ai/inspect-model.md) |
| Find the exact syntax for construction, returns, validation or lists | [Syntax quick reference](ai/syntax-quick-reference.md) |
| Start in an empty directory | [A minimal POM, task model and executable Vernac test](ai/start-model.md) |
| Write a native behavior, validation and matching scenario | [Use keyword messages and check the rejected change](ai/native-behavior.md) |
| Change an aggregate state transition | [Add reopening and test identity and state](ai/change-aggregate.md) |
| Filter a repository result | [Add a typed query and fetch a counted page](ai/add-query.md) |
| Add an application operation | [Load an aggregate, invoke its behavior and save](ai/add-usecase.md) |
| Test an existing workflow and assert a business error | [Bind a fixture bean and invoke the usecase](ai/test-usecase-fixtures.md) |
| Check the action on a particular row | [Test a view action through the rendered form](ai/test-view-action.md) |
| Generate or review a migration | [Build and migration commands](ai-tools-reference.md#generate-the-initial-or-next-migration-candidate) |

Start with bare Vernac behavior bodies and `require predicate else Code.` rules.
For Java integrations use explicit `java { ... }` bodies or `implemented by`.

For an exact rule, open the relevant [language contract](contracts/index.md). To find a passage in
the [detailed reference](ai-language-details.md), list its headings with
`rg -n '^#{2,3} ' docs/ai-language-details.md` in the Vernac checkout, then read the matching
line range. For offline reference, `python3 tools/bundle-ai-reference.py` prints the full reference.


## Preserve aggregate invariants

Change a bound entity through its owning root command. A rejected candidate leaves
held references usable and discards generated writes and event intents. Use native
`by:` with the declared entity ID and handle absence explicitly with `orReject:`.
Validate historical data before tightening a rule on a persisted aggregate.

[Native command example](ai/native-behavior.md#change-a-contained-entity) ·
[Data upgrade example](development/invariant-upgrade-example.md)
