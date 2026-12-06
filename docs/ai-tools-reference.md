# Vernac build and migration tools for AI agents

Use the application's POM to select the matching tool version. Read the section for the build,
schema or migration step you are performing. For a model edit, start at the
[AI task index](ai-language-reference.md).

<details class="on-this-page" markdown="1">
<summary>On this page</summary>

* Contents
{:toc}

</details>

The supported application stack is Java/Spring Boot. Preserve its dependency
injection, transaction, adapter and runtime integration; compiling a domain type or
running a plain Java test does not verify a framework-independent application path.
Do not replace Spring Boot with another framework based on the separation of Maven
artifacts. See the [compiler architecture](development/compiler-architecture.md).

Use Java 25. For the Spring Boot 4 stack, use Jackson 3 for generated DTO codecs
and converters. Keep Spring Security and Jackson aligned with the application POM.

The [1.0.0 contract](contracts/1.0.0/index.md) pins MCP argument schemas and
the diagnostic shape. Use `serverInfo.version` for the Vernac release and
`tools/list` for the tools available in the active MCP session.

## Locate the project and respect its configuration

Run commands from the directory containing the application's POM. A standalone
example under `examples/` has its own POM; it is not necessarily a root reactor
module. Keep the project's compiler, runtime and plugin versions aligned. Do not
replace them with a guessed release or silently upgrade Spring, Java or Flyway.
Use the configured JDK and Maven wrapper if supplied.

Models normally live in `src/main/vernac/<namespace-as-directories>/`. Generated
Java normally lives in `target/generated-sources/vernac/`. Edit Vernac and
handwritten Java; do not repair generated Java by hand. Build output is not the
source of truth for schema history.

## Install the CLI and run warm checks

Extract the matching CLI archive and add its `bin` directory to `PATH`. On
Windows the included launcher is `vernac.cmd`. Run the following from the
application root, or pass the workspace and profile explicitly.

```sh
vernac check --warm . domain
vernac test --warm . domain --scenario example.documents.DocumentRules.rejectsBlankRename
vernac test --warm . domain
```

The first request starts a local daemon on demand. Use the scenario ID from
`vernac model describe`. Its reported profile tells you which backend the
scenario needs. Prepare compiled Java fixtures and their classpath before
selecting a Spring-backed profile. Use the configured Maven lifecycle for
clean builds and integration checks.

## Inspect the model using the CLI or MCP

Start with the [short model inspection guide](ai/inspect-model.md). The saved-source commands
`vernac model list`, `vernac model describe` and `vernac model relationships` use the shared
warm daemon and write JSON. The same reads are available as `list_symbols`, `describe_symbol`
and `find_relationships` over MCP, including private overlays.

## Connect the development CLI over MCP

Configure a local stdio MCP client to launch the installed CLI. The second argument is the
workspace and the optional third argument selects the test profile (`domain`, `mvc` or
`postgres`). For example, use this server entry in a client that accepts `command` and `args`.

```json
{"command":"vernac","args":["mcp","/work/project","domain"]}
```

The harness can choose one role per MCP process:

```json
{"command":"vernac","args":["mcp","/work/project","domain","--agent-role","tester"]}
```

| Role | MCP overlay edits | Model-edit previews |
| --- | --- | --- |
| `full` (default) | Main and test sources | Available |
| `coder` | `src/main/vernac` | Available |
| `tester` | `src/test/vernac` | Hidden |
| `reviewer` | None | Hidden |

The presets retain model inspection, documentation and scenario tools.

### Define harness roles

Pass a harness-owned JSON file and the role name as process arguments. The name
is an exact key in `roles`; it can use your harness's own vocabulary.

```json
{
  "roles": {
    "ux-designer": {
      "write": ["views"],
      "tools": ["workspace_revision", "open_overlay", "close_overlay", "list_symbols",
                "describe_symbol", "apply_checked", "check_overlay", "search_docs"]
    },
    "architect": {
      "write": ["domain", "application"]
    },
    "design-reviewer": {
      "write": [],
      "tools": ["list_symbols", "describe_symbol", "find_relationships", "search_docs"]
    }
  }
}
```

```sh
vernac mcp /work/project domain --agent-role ux-designer --agent-policy /harness/vernac-roles.json
```

| Write area | Editable Vernac sources |
| --- | --- |
| `views` | View and component declarations, including their layout and theme references |
| `mvc` | Inbound MVC adapters, including routes and their usecase bindings |
| `domain` | IDs, values, events, entities, aggregates, repositories and domain services |
| `application` | Usecases and listeners |
| `integrations` | Ports, outbound adapters and inbound HTTP adapters |
| `authorization` | Permission and role declarations |
| `vocabulary` | Terms |
| `tests` | Files under `src/test/vernac` |
| `main` | All editable sources under `src/main/vernac`, including the areas above except tests |

Every role in the example declares a `write` array. An empty array allows
inspection only. The optional `tools` array is an allowlist of exact MCP tool
names. Omitting it keeps the role-compatible catalog. Domain-edit previews
require `domain` or `main`, even when the allowlist includes them. MCP
documentation resources remain available. Invalid selected roles fail startup.

For granular main-source roles, Vernac parses the original and proposed source.
A designer can edit a view in a file that also declares a value object. The
protected declaration text and the shared namespace and imports must stay the
same. A file containing only writable declarations can change its namespace
and imports. Granular main-source edits require syntactically valid production
source. Separate CSS and assets live outside the Vernac overlay.

The selected role is fixed for the process. The server filters `tools/list`
and returns `agent_role_denied` on a denied direct call or edit. Both ends of a
move are checked and a denied edit leaves the overlay revision unchanged.
Store the policy in the harness configuration and retain static gates on the
actual working-tree changes. Permissions cover MCP tools and overlay writes.
An allowed inspection tool can still return information across write areas.

### Work with revisions and tools

- Use `workspace_revision`, then `check_saved` or `test_affected_saved` with that revision.
  The first test request establishes the comparison baseline. Send the returned revision next.
- Use `check_shared_saved` with no arguments to check the latest saved files through the same
  background process as `vernac check --warm`. The first call starts the process if needed.
  Its returned revision belongs to that process. For session tests and overlays, get the
  session's revision with `workspace_revision`.
- Use `test_shared_scenario` with `{"scenario":"app.Checks.counter"}` to run one scenario
  from saved files through that process. It returns the shared revision, the explicit
  selection and the outcome. Assertion failures appear in `outcomes`. Invalid sources
  return a tool error with compiler diagnostics.
- Use `test_shared_affected` or `vernac test --warm` to run affected saved scenarios. Both
  use the last successful affected run in the same daemon. The first run selects the
  full profile. Set `opaqueChange: true` or pass `--opaque-change` after changes outside
  the tracked source and precompiled output roots.
- In MCP `tools/list`, the three shared warm tools advertise
  `"_meta": {"vernac.org/modelCalls": false}`. This means that Vernac
  itself makes no model calls, including when invoked through the equivalent
  warm CLI commands. A harness can check for the boolean `false` explicitly
  for model budgeting. It still applies workspace execution permissions:
  project tests can perform their own I/O or make their own model calls.
- For unsaved edits, use `open_overlay`. Send its `client` and `revision` to
  `check_overlay`, `test_affected_overlay`, or `test_scenario`. Use `close_overlay` when done.
- To run affected tests in the background, use `start_affected_saved` or
  `start_affected_overlay`. Keep the returned `runId` and poll `run_status`. Use
  `cancel_run` to request cancellation. `CANCELLING` means the current test may still be
  finishing. A cancelled run leaves the previous passing test baseline in place unless the
  request explicitly invalidated it with `opaqueChange`.
- Supply an optional unique `requestKey` when starting a background run. A retry with the same
  key and parameters returns the original run ID while it is retained in that server process.
- Saved-source background runs can be looked up by `runId` from a new MCP session for the same
  workspace. If the previous process exited mid-run, the result is `INTERRUPTED`. The most recent
  32 saved reports are retained under `target/vernac-scenario-runs-v1`, which a clean build can
  remove. Private overlays, replay keys, and the passing test baseline start fresh on restart.
- Use `describe_type` to inspect fields and methods. The preview tools for aggregate creation
  and value-object fields return ordinary edit batches. Send those edits, or other source edits,
  to `apply_checked` to publish a validated overlay revision. Overlay edits stay in memory.
  Supply a unique `requestKey` to `apply_checked` or `apply_edits` to retrieve the original
  response on a retry with the same arguments. The server retains the latest 32 keyed edit
  responses and drops an overlay's responses when it closes.
- Read the bundled task index at `vernac://docs/ai-language-reference.md` or the FAQ at
  `vernac://docs/faq/index.md`. `search_docs` returns versioned section matches. Read those URIs
  through the client's resource support. The
  [agent guide](ai/work-with-agents.md) gives a starter prompt and a strategy for
  reading only the section you need.

Read tool data from `structuredContent`. A stale revision returns a tool error containing
`currentRevision`; inspect and reconcile the current source before retrying an edit. A failed
scenario is a case outcome in a successful tool response. For Maven-backed JVM fixtures, run
`mvn test-compile` with the project's Vernac `test-compile` goal bound. Vernac
records Maven's resolved test classpath, class outputs, generated source directories
and Vernac source roots in `target/vernac-scenario-classpath.json`.
CLI, daemon, MCP and editor integrations read that snapshot automatically.
A source check does not launch Maven. Rebuild after changing dependencies or Maven
profiles. If a running daemon still has the previous inputs, reconnect the workspace. Use `VERNAC_PROJECT_CLASSPATH` to
supply additional entries or to support a project without the snapshot. A warm scenario
that cannot compile reports `scenario_compilation_failed` with the selected
profile and generated Java diagnostics. It has no assertion outcomes.

Model checks return `phase: "model"`, `valid` and `diagnostics`. A diagnostic
includes `code`, `severity`, `message`, and `location`; when available, `end`
is exclusive. Source coordinates are one-based Unicode code points.
LSP converts them to zero-based UTF-16. Treat the code as machine-readable and
the message as display text.

CLI scenario failures distinguish `phase: "build_inputs"` from
`phase: "java_compile"`. A javac diagnostic retains the generated Java file,
line, column and javac code. Where its generated line matches a verified source
map entry, `location` supplies the original Vernac line. Verbatim lines can
also provide the column and exclusive `end`. A zero column marks an unknown
source column. A normal Maven build also annotates errors in Vernac-owned
generated Java, using the same verified source maps. Maven retains the original
javac diagnostics and exit status, including handwritten Java errors.

## Build and inspect

```text
mvn generate-sources
mvn test
```

The first command executes generation when the POM binds Vernac to that phase.
The second also compiles generated and handwritten Java and runs configured tests.
Inspect the actual result: skipped database tests are not successful database
verification. See [local testing and skipped cases](development/local-testing.md)
for prerequisites, Windows setup and separate browser suites.
A language-only check cannot validate arbitrary embedded Java.
An unresolvable embedded-Java class in IntelliJ may require a generation build
and indexing of the generated source root; do not rewrite valid domain code to
accommodate a broken editor inference.

For repository contributors rebuilding local compiler/plugin changes, use the
repository's build instructions and install matching snapshot artifacts before
building a separate example. `verify` alone does not install them locally.

## Inspect the schema without changing a database

```text
mvn vernac:schema
```

Inspect `target/vernac-schema/schema.json` and `schema.sql`. The SQL describes the
complete expected schema; it is not an incremental migration to run against an
existing database. This goal does not execute application SQL.

## Generate the initial or next migration candidate

After changing persisted models, including embedded VOs from dependencies:

```text
mvn vernac:migration -Dvernac.migrationDescription=add_feature_tasks
```

Use a description appropriate to the actual change. The same goal handles initial
and subsequent migrations. It compares the resolved current model with the latest
source-controlled schema snapshot. It does not diff an arbitrary live database.
An unchanged model produces no new candidate.

For applications, review both new files together:

- `src/main/resources/db/migration/V<UTC-timestamp>__<description>.sql`
- `src/main/vernac-schema/history/V<UTC-timestamp>__<description>.json`

Commit the SQL and matching snapshot together after review. Do not hand-edit the
snapshot, remove prior history or overwrite applied/published migrations. For
parallel unpublished histories, rebase and regenerate candidates on the integrated
history instead of merging snapshots blindly.

Module projects with `.vmodule` normally keep SQL under
`src/main/vernac-schema/migration`; module packaging supplies its own migration
bundle. Consumers embedding changed exported VOs need their own application
migration. Activation and module migration ordering are described in the
[module tutorial](tutorials/type-modules.md).

### Required values, destructive changes and errors

A required new column can need an explicit, domain-approved SQL backfill. Do not
invent one to make generation pass. Use the reviewed transformations JSON format
from the [migration tutorial](tutorials/postgresql-migrations.md) and pass it with
`-Dvernac.transformations=src/main/vernac-schema/transformations.json`.

Potentially destructive changes can require `-Dvernac.force=true`. Do not choose
this override without the user's authorization of that concrete change. It only
allows candidate generation; it is not approval, execution or a safety guarantee.
Renames and data conversions require explicit review; the generator cannot infer
the author's intent. Report divergence/backfill errors rather than deleting data,
resetting Flyway or replacing existing migrations.

## Verify candidates on a disposable PostgreSQL server

Obtain a designated test server and credentials from the user/environment:
`VERNAC_CHECK_URL`, `VERNAC_CHECK_USER`, `VERNAC_CHECK_PASSWORD`. The administrative
JDBC URL commonly ends in `/postgres`; the role needs CREATEDB permission. Never
choose a production server or commit credentials.

```text
mvn vernac:schema-check
```

The goal creates two temporary databases, replays migrations in one, creates the
expected schema in the other, compares owned schema objects and removes those
temporary databases. It does not migrate the application database. A successful
check on empty databases does not validate existing production data, deployment
ordering, performance or locking. Also test representative data where relevant.

## Application startup and reporting

After review and approval, configured Spring Boot/Flyway startup applies pending
migrations to the application datasource. Candidate generation and schema-check
do not do this. Do not run startup against an arbitrary environment to test SQL.
Never reset an application database or run Flyway clean/repair as a fallback.

Report changed models, generated candidate paths, checks actually executed,
failures/skips and the review still required. The application owner alone is
responsible for reviewing, testing and approving migrations before application;
automated generation and verification do not transfer that responsibility.

## Shell syntax

Commands above use Maven argument spelling suitable for IntelliJ's Maven command
field (without `mvn`) and POSIX shells. In PowerShell terminals, quote each complete
dotted property argument, for example:

```powershell
mvn vernac:migration "-Dvernac.migrationDescription=add_feature_tasks"
```

Do not put those shell quotes into IntelliJ's Maven command field. Do not change
the goal to `deploy-file` or switch working directories to work around an argument
parsing error; check the active run configuration and shell first.

## Verify scenario results in a harness

Parse CLI stdout as one JSON document. For MCP, read `structuredContent`.
Use `selected` for the selection and `outcomes` for the result of each case.
For a required check, request the qualified case ID with
`vernac test --warm --scenario <namespace.Suite.case>`. Discover IDs with
`vernac model list --kind scenario`. Pass the qualified case ID without the
model symbol key’s `scenario:` prefix. The ID comes from the declared namespace,
suite and case. The file stem is independent.

A successful process exit can accompany an empty affected selection. For a
required check, require the expected IDs and a `PASSED` outcome for each.
Treat an empty or incomplete result as missing evidence, and retain
`FAILED`, `SKIPPED` and execution errors as separate results. For example, after
checking the CLI exit status and parsing stdout into Python's `report`:

```python
expected = {"ai.syntax.TaskCases.completesTask"}
selected = {case["id"] for case in report.get("selected", [])}
outcomes = report.get("outcomes", {})
passed = expected <= selected and all(outcomes.get(case) == "PASSED" for case in expected)
```

Store the requested profile, source revision, selected IDs, outcomes and any
diagnostics alongside the reviewer’s judgment. This lets a harness replay a
decision against the same recorded evidence without asking a model to
recount results from the terminal.

When generated JDBC code cannot resolve `org.springframework.jdbc`, run
`mvn test-compile` in the same project and Maven profile. Confirm the
project resolves `org.vernac:vernac-runtime-jdbc` and
`org.springframework:spring-jdbc`, directly or through the JDBC starter.
For a standalone sandbox, supply the resolved entries through
`VERNAC_PROJECT_CLASSPATH` using the platform path separator.
