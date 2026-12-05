# Document Workspace scenarios

Vernac defines a document, its deletion permission, a generated MVC adapter
and a typed page. Test-scoped Spring configurations supply an editor or reader,
a document store and a transaction manager. The same permission decision
controls the displayed Delete form and the guarded command.

Run the default cases from the repository root.

```sh
mvn -pl examples/document-workspace-scenarios -am test
```

For committed storage checks, set `VERNAC_PG_TEST_URL`, `VERNAC_PG_TEST_USER` and
`VERNAC_PG_TEST_PASSWORD` for a disposable PostgreSQL database. Each case creates
and drops its own schema. The database user needs permission to create schemas.

```sh
mvn -pl examples/document-workspace-scenarios -am -Dvernac.testProfile=postgres -Dtest=VernacScenariosTest -Dsurefire.failIfNoSpecifiedTests=false test
```

The PostgreSQL cases read committed documents and event records through separate
usecase invocations after the delete transaction has finished. The fixture uses
test JDBC adapters and an injected listener failure to exercise rollback. The
Spring Boot wizard's `database-tests` profile exercises the generated JDBC
repository and Flyway migration.

## Attachment lifecycle

The attachment model has a typed same-tenant reference to its document and a
separate opaque upload version. Registration checks that the staged version
matches the reservation before it saves the state change and records
`AttachmentRegistered`. A clean result permits release. A rejected scan or
abandoned reservation cannot later publish the file. The lifecycle scenarios
exercise these transitions in Vernac.

The deferred scan listener rechecks the attachment and version before opening
the quarantined bytes. Recording a clean scan or rejection and publishing the
next event commit together. The promotion listener marks the attachment
available only after the provider confirms promotion. Rejected, retired and
abandoned versions have separate cleanup listeners.

When running the attachment workflow in Spring, supply an
`AttachmentStorage` and an `AttachmentStorage.Scanner` bean. Scanner
transport failures cause the delivery to retry. Call
`AbandonAttachmentReservation` only from application recovery after
excluding active writers. The example's automated adapter test injects a
deterministic scanner and exercises real local storage.

The generated upload page and POST route are available at
`/workspace/documents/{document}/attachments`. Their application operations
require `AttachmentPermissions.ADD` on the document. Once the worker commits
availability, `/workspace/documents/{document}/attachments/{version}` can
stream the file with `AttachmentPermissions.DOWNLOAD` on that document.
Use a configured tenant selection and grant these permissions through the
host application's authorization policy. The download returns the same
missing response for an unavailable version and a version associated with
a different document.

## ClamAV

Start the example's scanner from this directory.

```sh
docker compose -f compose.clamav.yaml up -d --wait
```

Attach the application or file-processing worker to the Compose
`attachment-scan` network. Configure `workspace.clamav.host`,
`workspace.clamav.port` and `workspace.clamav.timeout-millis` as needed. Their
defaults are `clamav`, `3310` and `30000`. The Compose service uses the
official ClamAV image with freshclam and a persistent signature volume.
The daemon's TCP listener is available on the Compose network. It has no
published host port. Restrict network access to trusted services.

The worker streams only the file bytes. The same adapter works with local or
S3-backed attachments. The sample route and clamd accept files up to 10 MiB.
ClamAV's limits on unpacked content also apply. Timeouts, limit errors and
missing or malformed replies cause the event delivery to retry. A file
remains in quarantine until a complete clean verdict has been recorded.

Run the scanner tests with Maven from the repository root. To include the
real-daemon smoke test for clean bytes and the harmless EICAR sample, run
Maven in an environment on the scanner network and set
`VERNAC_CLAMAV_TEST_HOST=clamav`.

```sh
mvn -pl examples/document-workspace-scenarios -am \
  -Dtest=ClamAvAttachmentScannerTest,ClamAvServiceIT -Dsurefire.failIfNoSpecifiedTests=false test
```

See the [ClamAV container documentation](https://docs.clamav.net/manual/Installing/Docker.html)
and the [clamd protocol](https://docs.clamav.net/manual/Usage/ClamdProtocol.html).

### Automatic cleanup of interrupted uploads

Set `workspace.attachments.lock-directory` to a private persistent directory.
All application processes serving this example must run on one host and use the
same directory with functioning operating-system file locks. Use the example's
`LocalUploadExclusion` bean for all upload entrypoints. Keep the lock files in
place. The lock covers the reservation transaction, streaming and the
registration transaction for one tenant.

Configure `workspace.attachments.recovery-tenants` as a comma-separated list
of tenant UUIDs selected by the operator. An empty list disables recovery.
The sweep runs every 60 seconds by default and handles up to 32 reservations
per tenant per pass. It skips a tenant while an upload is active. After an
interruption it abandons reservations that never committed registration.
The abandonment event drives retryable cleanup of the exact version.
Successfully registered versions are excluded. Abandoned uploads require a
new submission. A multi-host deployment needs a coordination strategy that
can fence stale writers across hosts.

## Document drafts

The [draft model](src/main/vernac/example/documents/drafts/drafts.vernac)
adds a title step, a notes step and a terminal submitted state. Bind the
application's verified tenant and authorization providers and provision the
draft table with a reviewed Vernac migration before exposing the adapter.
A POST to `/drafts/documents/{id}` starts a draft and redirects to its resume
URL. The resume page offers ordinary form actions for saving, advancing
and submitting. Each mutation carries the revision shown on the page. A
conflict displays a link to the current draft so a repeat edit uses a fresh
revision. Submission completes the example draft workflow.

The native scenarios cover the transitions and rejected operations.
`DraftMvcTest` verifies the generated routes, stale-token handling and
permission denial with an in-memory repository fixture.


The resume page also loads a small progressive-enhancement script. Each autosave
uses the current revision and receives the new revision from the save operation
itself. The page keeps local edits while a request is pending. A conflict or
unconfirmed outcome requires reloading the current draft. Native forms remain
usable with JavaScript disabled.

Run the browser acceptance with `-Dvernac.browser.test=true`, Playwright Chromium
and the disposable PostgreSQL settings used by the release workflow. The test
uses the generated JDBC repository with a restricted database role and checks
cross-tenant reads, autosave, reload, stale tabs and submission during a delayed
autosave response.

## Persisted catalog read model

[The catalog fixture](src/main/vernac/example/documents/catalog/catalog.vernac)
shows a local projection owned by a bounded context. Publish, rename and
remove commands change the authoritative catalog aggregate and emit a
refresh event in the same transaction. The generated deferred listener
uses the current source row in PostgreSQL. Repeated notifications leave
the same revision untouched, and a delayed notification for a deleted
source removes any materialized row. Reads return a typed card with the
source revision. A missing card can also mean the worker has yet to process an
event. Business writes use the aggregate.

Provision the generated catalog/event schema and review
[the owned projection DDL](src/main/resources/catalog/projection.sql).
Register the generated event storage, worker, authorization and tenant
providers, and `JdbcCatalogProjection`. Rebuild is a permission-checked
usecase for the selected tenant. It refreshes and prunes from one source
snapshot in one transaction. Rebuild and worker refresh serialize their
projection writes per tenant. The pending-event queue continues to cover
source changes committed after that snapshot.

`CatalogProjectionTest` uses PostgreSQL with a restricted runtime role.
It exercises worker rollback, retry with a new worker, duplicate delivery,
tenant-isolated rebuild and delayed delivery after deletion.

### Follow an asynchronous refresh

`GET /catalog/refresh` prepares an operation key. Submitting the form
reserves that key for the authenticated actor and selected tenant and queues a
deferred catalog rebuild in the same transaction. Repeating the POST with
the same tenant and key keeps the existing operation. Access to the status
requires the rebuild permission and the original actor's verified identity.

The status adapter reads the durable worker lifecycle for that operation.
It projects queued, running, completed, failed and blocked states without
exposing internal failure details. The full page links to a manual refresh.
htmx polls the fragment while work is queued or running, with a three-second
request timeout and a two-minute polling budget. An inaccessible or failed
status request shows a message distinct from a failed rebuild.

Install [the request-table DDL](src/main/resources/catalog/refresh-requests.sql)
after the generated event schema, and register `JdbcCatalogRefreshRequests`
alongside the existing catalog projection and event-worker components. Serve
the included htmx WebJar and the local status script using the application's
static resource handling. The browser acceptance covers repeated start,
actor and tenant isolation, permission revocation, actual worker execution,
failure and polling termination.

## Compose a workspace across two services

`GET /workspace/{draft}/{card}` renders a shell that loads two independently
authorized fragments from the same browser origin. The route IDs identify a
draft and a catalog card independently. For a deployment, configure these
gateway routes with fixed upstreams.

| Browser route | Method | Owning service |
| --- | --- | --- |
| `/workspace/{draft}/{card}` | GET | Documents |
| `/drafts/{draft}` and `/drafts/{draft}/panel` | GET | Documents |
| `/drafts/{draft}/title`, `/drafts/{draft}/notes` and their `/autosave` variants | POST | Documents |
| `/drafts/{draft}/advance` and `/drafts/{draft}/submit` | POST | Documents |
| `/catalog/cards/{card}` and `/catalog/cards/{card}/panel` | GET | Catalog |

The gateway forwards session credentials and preserves same-origin cookies and
relative redirects. Each service verifies identity, tenant selection and the
permission for its own resource. Documents owns the edit form, including its
CSRF token and draft revision. Serve htmx and the workspace shell script from
the same origin. Keep gateway timeouts shorter than the shell request's
2.5-second limit, and use private, non-cacheable responses for composed content.

Both providers use typed Vernac views. Their fragments supply the children of
the generated `main` element. The shell selects those children into a local
section and disables script execution by htmx. Use the same-origin boundary
only with trusted provider HTML and keep provider assets and IDs scoped so
they do not collide. The Catalog panel shows the last indexed revision, which
can lag behind the authoritative catalog. The shell clears a failed section
and leaves the sibling section usable. Full-page links also work without
JavaScript.

`WorkspaceCompositionBrowserTest` boots two independent JVMs behind an
allowlisted loopback gateway fixture. It deliberately stops and restarts the
Catalog process while the editor saves a draft through the Documents process.
The fixture's local sessions, seeded data and process controls are test
infrastructure. Deployments use the application's authenticated session and
tenant-selection providers.
