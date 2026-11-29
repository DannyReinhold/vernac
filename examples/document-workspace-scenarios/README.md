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
