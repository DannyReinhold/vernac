# Publish a domain event

An event records a fact, while its listeners decide how to react. This walkthrough
first observes a fact in the current transaction, then delivers it durably after
commit. Use a Spring Boot application with the matching JDBC starter and transaction
manager. The [persistence demo](database-persistence.md) already supplies this setup.
The small Task model below is an alternative exercise; avoid duplicating its types
in a namespace from another tutorial.

In a Spring Boot application with Vernac generation enabled, create
`src/main/vernac/example/tasks/events.vernac`:

```vernac
namespace example.tasks;
id TaskId;
value Title(String);
event TaskRenamed(TaskId, Title);

usecase ReportRename(TaskId, Title)
behavior {
    execute vernac { events emit: (TaskRenamed taskId: taskId title: title). }
}

synchronous listener PrintRename on TaskRenamed
behavior {
    execute java {
        System.out.println("Renamed " + event.taskId().asString()
                + " to " + event.title().string());
    }
}
```

This small example reports a fact; it does not persist or rename an aggregate.
In a real operation, perform the domain change before reporting its completion.
Place the application's component scan above `example.tasks`, and configure a Spring
transaction manager as in the persistence demo. Inject the generated
`example.tasks.usecase.ReportRename` bean, then invoke it from a Vernac scenario backed by your application's Spring fixture.
Use a test fixture that exposes the configured Spring bean so the call crosses its
transaction interceptor. The listener runs before execute returns, in the same
transaction. Printing demonstrates execution only; console output cannot be rolled back.

Try a second synchronous listener with a different name. Both receive the same event
occurrence. Do not depend on which listener runs first. Then make one listener throw:
the usecase fails and its database transaction rolls back. Catching the listener exception
inside application code does not make the transaction committable again.

## External implementation

Replace the listener body with:

```vernac
synchronous listener PrintRename on TaskRenamed
behavior {
    execute implemented by example.tasks.custom.PrintRenameImplementation;
}
```

Supply a Java source file (outside generated sources):

```java
package example.tasks.custom;

import example.tasks.domain.TaskRenamed;
import example.tasks.adapter.inbound.event.access.PrintRenameAccess;

public final class PrintRenameImplementation {
    public static void execute(PrintRenameAccess self, TaskRenamed event) {
        System.out.println(event);
    }
}
```

There is no Spring annotation on this implementation. The generated listener bean
and companion delegate to it. Declared `uses` dependencies are available through
self getters, and `self.emit(...)` can report another event. Validators never receive
that capability.

See the [event contract](../contracts/events.md) for factories, identity and nullability.
The next sections add durable relational storage and per-listener delivery jobs. Do not simulate durability by switching this example to an
asynchronous thread or by catching and ignoring listener failures.

## Record occurrences and queue delivery

Replace `event TaskRenamed(TaskId, Title);` with
`recorded event TaskRenamed(TaskId, Title);` to retain occurrences
without a deferred consumer. Alternatively, declare a `deferred listener` to request
storage and a delivery job for that listener. Keep synchronous listeners where their
work belongs to the caller's transaction.

Run the normal Vernac migration goal, review the candidate, then apply it through
Flyway before publishing. Event tables use the same schema history as aggregates.
Never edit an already applied migration to add these tables. Review and test every
candidate yourself; generation is not an approval or a guarantee of data compatibility.

After committing a publication, inspect the event table and `"vernac"."@delivery"`.
Two deferred listeners produce two jobs pointing to one payload. A rolled-back
publication produces neither. `recorded` without deferred listeners stores only the
payload. With `vernac.events.enabled: false`, jobs remain PENDING for inspection. With the
default configuration, the worker processes them after commit.

The generated-code and PostgreSQL demonstration tests are in
`vernac-maven-plugin/src/test/resources/persistence/events` and
`EventStoragePostgresTest`. From the reactor root, with the existing PostgreSQL test
environment variables configured, run this in IntelliJ's Maven command window:

```text
-pl vernac-maven-plugin -am test -Dtest=EventStoragePostgresTest -Dsurefire.failIfNoSpecifiedTests=false
```

Expect two tests and zero skipped tests when PostgreSQL is configured. The compilation
test always runs; the database test is skipped when VERNAC_PG_TEST_URL is absent.
The configured PostgreSQL account must be able to create and drop disposable databases.

## Run a deferred listener

Add this listener alongside PrintRename for the same TaskRenamed event:

```vernac
deferred listener PrintRenamedLater on TaskRenamed behavior {
    execute { System.out.println("Deferred event: " + event.eventId()); }
}
```

Generate and review the migration, apply it through Flyway, and rebuild the generated
Java adapters with the current compiler. Run the application with the JDBC starter and
component scanning covering the generated adapters. Keep the application running long
enough for polling; a command-line runner that immediately closes Spring can stop before
an event is selected.

Publish through the transactional usecase. Inspect the queue:

```sql
SELECT "eventType", "eventId", "listenerId", status, attempts,
       "lastAttemptAt", "nextAttemptAt", "completedAt", "lastError"
FROM "vernac"."@delivery"
ORDER BY "createdAt", id;
```

The job moves through PENDING and PROCESSING to SUCCEEDED. A handler exception rolls
back its database work, then schedules a retry. The default maximum is five attempts.
Printing is an external side effect: repeated output after a retry is possible even
when database changes rolled back.

If a job is BLOCKED, check the listener's fully qualified Vernac name, generated adapter
and deployment compatibility. FAILED means attempts are exhausted. Neither state is
silently discarded. There is no automatic cleanup or manual replay API yet.

Run both database tests with the same three PostgreSQL environment variables:

```text
-pl vernac-maven-plugin -am test -Dtest=EventStoragePostgresTest,EventWorkerPostgresTest -Dsurefire.failIfNoSpecifiedTests=false
```

Expect four tests with zero skipped tests. The worker test forces lease expiry rather
than waiting minutes and proves that a resumed stale worker cannot commit its writes.
It also tests automatic polling, independent subscribers and processing rollback.

## Runnable example

The standalone [persistence demo](https://github.com/DannyReinhold/vernac/blob/main/examples/persistence-demo/README.md#event-walkthrough)
contains a complete event runner. It demonstrates synchronous observation, two deferred
subscribers, an intentional first-attempt failure, successful retry and publisher rollback.
Its event migration is committed alongside the source schema snapshot. Run it after
installing the current Maven plugin and JDBC starter; the application keeps running
until the runner has observed both successful delivery acknowledgements.

## Existing event databases on the 0.5.4 development line

Persisted payloads now use format-3 origin metadata and matching generated storage.
Existing events remain explicitly GLOBAL through a new reviewed migration; applied
migrations and source snapshots are retained. The demo includes that candidate and
its explicit backfill file. Rebuild with matching compiler/runtime artifacts, review
the upgrade and run schema-check before deployment. See the
[event schema upgrade guide](../development/event-origin-schema.md) for details.
This does not yet enable tenant publication or tenant worker context restoration.
