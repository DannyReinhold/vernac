# Vernac 1.0.0 syntax and tool contract

Use the version in the MCP initialization response's `serverInfo.version`
to select a Vernac contract. The separately negotiated `protocolVersion`
identifies MCP itself. The CLI ZIP includes the matching files under
`contracts/1.0.0/`. Session roles can restrict the tools visible to a client.
Discover that session's tools with `tools/list`.

| Contract | Stable surface |
| --- | --- |
| [Language reference](../../language-reference.md) · [Native expressions](../../development/behavior-language-decision.md) | Supported syntax, execution boundaries and examples |
| [Tool snapshot](tool-contract.json) | Grammar fingerprint, MCP operation names, argument schemas and action metadata for the default session |
| [Diagnostic schema](diagnostic.schema.json) | Compiler diagnostics in CLI and daemon machine-readable results |
| [Daemon replay](daemon-replay.json) | Valid source and scenario, a rejected edit with source position, a corrected edit and a passing run |

Read returned field names, types and diagnostic codes for automation. Display
diagnostic messages to people. Positions are one-based, with zero used when
a coordinate is unknown. A supplied `end` is exclusive. LSP translates the
positions to its own coordinate convention. Each CLI/daemon response
envelope has its own fields, such as a workspace revision, phase or outcome.
Keep the revision and the source view together when applying edits.

The supported source forms and machine-readable field meanings are fixed
for this version. Optional response fields and documentation may grow over
time. Changes to required arguments, accepted syntax, diagnostic codes or
field semantics need an explicit compatibility review and a corresponding
versioned contract. The snapshot verifier detects grammar and tool schema
drift. Its replay detects regressions in the selected results and diagnostic
positions. Test outcomes and positions can also be compared against
the compiler and editor suites.

Run `python3 tools/verify-freeze-contracts.py /path/to/vernac` from the
checkout with the packaged 1.0.0 CLI. The replay derives its fixtures
from the [native behavior example](../../ai/native-behavior.md) and
normalizes the temporary workspace path. Use this small replay as a
reviewed starting point for training and evaluation datasets.
