# Domain events

Status: the first event implementation includes synchronous listeners, relational
recording, durable jobs, deferred execution, bounded retries and token-fenced lease
recovery. Administrative replay, retention and automatic payload evolution are not
included. See the [delivery plan](../development/event-delivery.md).

## Definition and payload

```vernac
namespace example.delivery;
id StopId;
id TourId;
value Reason(String);
event StopMoved(StopId, TourId sourceTourId, TourId targetTourId, Reason?);
```

An event describes a fact that has happened. Its type does not choose how a listener
reacts. Payload fields are IDs, value objects, enum values, or declared collections
of those values. Entities, aggregates and collections of mutable domain objects
are forbidden, as are raw Java scalars (wrap them in a domain value). EventId is a
shared runtime identifier and may also be used explicitly, for example as a
correlation field. Fieldless events are allowed.

Fields are immutable. Names follow the common default-name rules; repeated types
need explicit roles. Metadata names `eventId` and `occurredAt`, generated factory
names and conflicting Object API names are reserved. `id` remains available as a
payload name. No custom packages or behavior blocks are supported.

## Generated Java contract

A final, @NullMarked class is generated in `<namespace>.domain` and implements
`org.vernac.runtime.DomainEvent`:

- Private constructor and final fields; no setters.
- `create(payload...)` creates an EventId and an Instant occurredAt internally.
- `reconstitute(EventId, Instant, payload...)` retains identity and time and validates
  the payload just as create does. This is reconstruction, not a new occurrence.
- If any payload is optional, a required-only create overload delegates to the full
  factory. All-optional events also get create().
- Non-null inputs use DomainChecks; optional inputs are @Nullable, stored nullable,
  and exposed through Optional-returning record-style getters.
- `eventId()` and `occurredAt()` expose metadata. EventId wraps a UUID and offers
  create(), of(UUID), of(String), value(), asString(), equals/hashCode/toString.
- equals/hashCode represent event identity: same generated type and EventId. Equal
  payloads do not make two newly created occurrences equal.
- toString includes identity, occurrence time and every payload field.
- There are no transport constants, DDL, dbValue methods or Java serialization
  requirements on the domain class.

Identity equality does not authorize changing an existing stored event payload.
The event store rejects conflicting payloads or occurrence times for one stored occurrence.

An optional `validates` block uses `self` and a generated read interface, as for
value objects. It runs for both factories. It exposes payload and metadata getters,
not emit or dependencies. Java compilation checks Java expressions; this is not a
purity/security sandbox.

## Synchronous listeners

```vernac
synchronous listener NotifyPlanning on StopMoved
    uses PlanningService planning
behavior {
    execute { self.planning().stopMoved(event.stopId()); }
}
```

The service in this example is an application declaration, not an implicit builtin.
Every listener has its own name. Multiple listeners may target the same event.
Their ordering is unspecified; do not encode an operation sequence between them.
Listeners reside in `<namespace>.adapter.inbound.event` and are Spring beans.
They do not open a transaction. Synchronous execution participates in the emitter's
transaction. They may invoke usecases whose REQUIRED transaction joins that transaction.

One execute block is required, or `execute implemented by my.application.Handler;`.
External implementations supply `public static void execute(NameAccess self,
EventType event)`. They are not required to be Spring beans. Both implementations
use the generated companion class. Optional private inline helpers and a first
`java imports { fully.qualified.Type; }` block work as for usecases. `event` is the
fixed input name. Dependencies are constructor-injected into the generated bean and
exposed through self; the external class does not receive a Spring container.

## Publication and transaction context

`self.emit(event)` is available to entity/aggregate modify implementations, domain
services, usecase implementations and listeners. It is absent from Read interfaces,
validators and value-object behavior. Domain services do not yet have read/modify
classification; revisiting this is a roadmap item.

Generated usecase execute methods establish a scoped EventContext. Nested REQUIRED
usecases reuse it; the outer scope closes in a finally-equivalent try-with-resources.
Handlers are discovered lazily through an injected ObjectProvider, avoiding eager
constructor cycles between usecases and listeners. The context is thread-bound and
is not inherited by worker threads. It cannot span independent transactions.

Emit requires an active synchronized transaction. Calling a generated usecase on a
manually constructed object does not activate Spring interception. For handwritten
transactional entry points, open `EventContext.open(() -> handlers)` inside the
transaction with an explicit list of EventHandler instances; always close the scope.
No global application context lookup is performed by domain objects.

Synchronous listeners run immediately during emit. A failure propagates and prevents
a successful transaction commit even if application code catches the exception.
A failed context cannot continue emitting. Recursive publication of the same active
event, duplicate listener identities, and excessive nested dispatch are rejected.
There is no ordering guarantee between independent listeners. Without listeners,
publication stores only events explicitly declared `recorded`.

Repository save never publishes buffered events. The previous registerEvent /
pullDomainEvents / EventDispatcher mechanism and its generic JSON outbox have been
removed. Previously unreviewed examples using that syntax need deliberate migration.

Database rollback does not restore Java objects or undo remote calls. Use synchronous
listeners for work belonging to the current transaction. Durable external work uses deferred listeners; synchronous handling is not a durability
substitute. Deferred execution follows the worker contract below.

## Recording and durable delivery jobs

```vernac
recorded event StopMoved(StopId, TourId sourceTourId, TourId targetTourId, Reason?);
deferred listener NotifyDriver on StopMoved behavior {
    execute { /* delivery implementation */ }
}
```

Recording is optional. A normal event is also persisted when at least one deferred
listener is registered. A recorded event implements the runtime RecordedEvent marker
(which extends DomainEvent); this requests storage even without listeners.

The compiler generates `Jdbc<EventName>Events` in
`<namespace>.adapter.outbound.jdbc.event`. It is a Spring component implementing the
technical EventStorage interface, discovered with the EventHandler beans. It requires
NamedParameterJdbcTemplate, the JDBC runtime and the generated Flyway migration.
Include these components in application component scanning. Missing or duplicate
storage adapters cause publication to fail; storage is never silently skipped.

EventContext persists the immutable payload and one job per deferred listener before
calling synchronous listeners. All writes participate in the publisher's transaction.
A synchronous listener failure rolls back the event, jobs and other transactional
application writes. Deferred bodies do not run during emit.

The event table is `<namespace>."@event:<EventName>"`; `@eventId` is its primary key,
`@occurredAt` and its nanosecond remainder retain the original time. Payload fields
reuse the normal scalar, flattened value-object and collection mappings. A payload
field named `id` remains independent of event identity. Domain VOs do not need Java
serialization or Jackson annotations.

The common `"vernac"."@delivery"` table stores event identity, listener identity,
status, attempts, scheduling timestamps, claim token, lease and last error. The unique
key is (eventType, eventId, listenerId). New jobs are PENDING with zero attempts and
no claim. Worker-related columns support claiming, recovery and acknowledgement. There is no
polymorphic SQL foreign key from delivery to the different event tables; generated
storage creates both atomically. Direct changes to owned tables are unsupported.

Republishing an identical stored occurrence creates neither another payload nor new
jobs, including for listeners added later. A different payload or time with the same
event identity fails. Synchronous listeners still run on every emit: this is durable
storage deduplication, not global suppression of publication. Payload comparison uses
value equality, not the event class's identity-based equals method.

No automatic deletion, retention or replay runs. All stored payloads
remain, including those stored only for deferred delivery. Renaming event/listener
identities, removing the last deferred listener, changing payload types or changing
nested VO validations requires deliberate deployment and migration review. The schema
and migration goals include event and delivery tables; a generated migration candidate
does not guarantee that old payloads can still be reconstructed and validated.

## Tooling and verification

Namespace resolution, payload diagnostics, event/listener completion, definition
navigation, and Java projection share the compiler model. Tests compile generated
storage adapters and listeners and check recording selection, collection ownership,
schema changes and synchronous/deferred routing.

`EventStoragePostgresTest` additionally verifies payload round trips, nanoseconds,
BigDecimal scale, nested lists, duplicate occurrences, two listener jobs and transactional
rollback. Its database test requires VERNAC_PG_TEST_URL, VERNAC_PG_TEST_USER and
VERNAC_PG_TEST_PASSWORD; without a URL that test is explicitly skipped. Compilation
coverage runs independently. `EventWorkerPostgresTest` tests concurrent claims, expired leases, stale processing
rollback, retries, independent listener results, terminal failures, missing handlers
and automatic polling. These PostgreSQL tests must run without skips before claiming
database verification in a particular environment.

## Deferred worker contract

The JDBC runtime registers Spring Boot auto-configuration. With an EventStorage bean,
NamedParameterJdbcTemplate and PlatformTransactionManager, it creates a worker. It
starts one polling thread per application instance when a deferred listener is
registered. Database initialization (including Flyway) must finish first. Multiple
application instances can use the same queue. All instances sharing it must run a
compatible set of event storage adapters and listeners; an incompatible instance may
block a job whose listener it does not know. Use dedicated application databases.

Each job uses three transaction boundaries:

1. A short REQUIRES_NEW transaction selects the oldest due job (createdAt, then job ID)
   using FOR UPDATE SKIP LOCKED, increments attempts, assigns a fresh claim token and
   lease expiry, and commits. Expired processing jobs are eligible for recovery.
2. A new transaction reconstructs and validates the event, opens EventContext, invokes
   the deferred handler and acknowledges success. REQUIRED usecases join this transaction.
   Application database writes, newly emitted events and acknowledgement commit together.
3. On processing failure, the processing transaction rolls back. A separate transaction
   records the exception class and retry time, conditional on the same claim token.

Successful acknowledgement requires the current token and an unexpired lease. A stale
worker cannot commit its database effects or overwrite another worker's outcome.
If a worker dies, the lease eventually permits retry. An expired final attempt becomes
FAILED, so no job remains PROCESSING forever merely because it exhausted its attempts.
Reducing max-attempts also terminates pending jobs already at that limit.

Only database effects participating in the same transaction manager/data source have
this atomicity. Remote HTTP requests, emails and messages can happen more than once;
use eventId plus listener identity for downstream idempotency. No exactly-once external
execution is promised. A long-running handler is not interrupted at lease expiry and
may overlap its replacement; token fencing protects database commit, not external work.
There is no automatic heartbeat. Choose a lease longer than the expected processing
time and configure sensible external-call timeouts.

Runtime exceptions roll back processing and schedule retry. A process failure or fatal
Error may leave the claim until lease recovery. If recording the failure itself fails,
the infrastructure error is reported and the claim likewise expires for recovery.
Exception messages and payloads are not copied into lastError; it stores an exception
class, or an explicit missing-handler/attempt-limit explanation.

Due jobs are preferred by creation time, not domain occurredAt. Failed jobs waiting for
backoff do not block later jobs. There is no completion ordering guarantee with parallel
workers and no aggregate-specific ordering. Each listener has its own independent job.

Missing, ambiguous or incompatible listeners/storage adapters produce BLOCKED jobs
without consuming a processing attempt. FAILED and BLOCKED are retained and not retried
automatically. Diagnose and repair the deployment before deliberately re-enabling jobs;
a managed retry/replay API is a later feature. No records are automatically deleted.

## Operational configuration

```yaml
vernac:
  events:
    enabled: true
    poll-interval: PT1S
    lease: PT5M
    max-attempts: 5
    initial-backoff: PT1S
    max-backoff: PT5M
```

These are the defaults. Durations use ISO-8601 and must be at least one millisecond.
Backoff doubles after each failed attempt up to max-backoff; max-attempts includes the
initial attempt. One polling cycle processes at most one job. Poll interval is the
pause after the previous processing cycle finishes. Database time controls leases and
due dates, avoiding differences between application-host clocks. No maximum event age
is imposed in this version.

`enabled: false` disables automatic worker creation and polling, **not event storage**.
This is useful while inspecting queued jobs. Non-Boot applications can construct
JdbcEventWorker and call runOnce from their own scheduler outside an application
transaction. An application-provided JdbcEventWorker replaces the default worker bean.
A recorded-only application does not start polling and needs no delivery table.
Graceful shutdown waits for the current work through Spring's lifecycle shutdown phase;
forced termination is handled by lease recovery.

<a id="tenant-execution-boundary-054-development"></a>

## Tenant execution boundary

Recorded and deferred events can be published under a verified TenantContext with
current generated storage. Publication captures origin from that context; application
code still uses the ordinary event factory and `self.emit(event)`. It MUST NOT supply
an origin/tenant argument as a substitute for trusted execution selection. Immediate
listeners run in the publisher's existing transaction/context.

Payload roots and every owned VO/collection table carry nullable `@tenantId` and a
non-null `@scopeKey`. Schema format 3 and scope-qualified foreign keys protect both
GLOBAL and tenant graphs. A deferred recipient row stores nullable `tenantId`: NULL
means GLOBAL. Payloads and the initial recipient set commit with the publisher's
business writes. Republishing an identity requires the same origin/payload and does
not add newly registered receivers.

<a id="internal-origin-and-legacy-storage-boundaries-054-development"></a>

### Internal origin and legacy storage boundaries

`EventOrigin` is internal runtime metadata, independent of business payload, factory
arguments, DTOs, actor identity and permissions. Capture validates the synchronized
transaction and pins a verified tenant. A stale pin without live selection is an
error, never GLOBAL. Diagnostic string rendering redacts tenant identifiers.

The `EventStorage` SPI declares `tenantDeliveryVersion() == 1` in current generated
adapters and forwards origin through persist/load/verifyOrigin. Version 0 is the
legacy GLOBAL-only default. Tenant publication through an older adapter fails with
TENANT_EVENT_STORAGE_REBUILD_REQUIRED before calling it; the failed event context
prevents commit. A tenant job whose active adapter lacks this capability is BLOCKED,
without consuming a delivery attempt or loading payload. Rebuild the producer module
and application; never silently reinterpret an old adapter as tenant-capable.

The old JdbcEventStore constructor remains an explicit legacy GLOBAL path. Origin-aware
storage validates table layout and uses exact scope/tenant predicates at every owned
level. It rejects old/new adapter/database mismatches even on a bypassing connection.
Tenant storage additionally verifies nonowner/NOBYPASSRLS privileges, ENABLE/FORCE RLS,
the exact owned mixed-origin policy without extra policies, schema USAGE and payload
SELECT/INSERT access. No unsafe schema CREATE/TRUNCATE permission is allowed. Binding
uses the actual Spring JDBC transaction and transaction-local database setting, shared
with aggregate repositories on the same DataSource. Construct generated infrastructure
outside business transactions so its baseline connection can be verified.

### Worker transactions and context lifetime

A worker MUST enter without an ambient application transaction or tenant selection.
It claims only control-plane routing metadata in an independent unscoped transaction.
For a tenant claim it restores exactly that tenant before starting the processing
transaction and loading payload. A GLOBAL claim takes the explicit unscoped path;
it cannot inherit a surrounding tenant or a contaminated pooled session.

The listener, nested REQUIRED usecases, local business writes and acknowledgement
share the processing transaction. Storage rechecks the physical/context binding after
the listener, before acknowledgement. ACK, block and failure writes match both the
claim token and claimed origin; ACK also requires a live lease. A lost token/origin
or lease rolls local effects back, preserving a replacement claim. Tenant scopes,
pins and JDBC settings are cleared before independent failure bookkeeping. Runtime
failures persist only safe classifications, not arbitrary exception messages, payloads,
credentials, tenant identifiers or tokens. Control-plane SQL failures are sanitized.

Each receiver retries independently; other due jobs may progress during backoff.
Expired final attempts reach a terminal state. Restart uses persisted origin, not
an in-memory request context. External side effects remain at-least-once and need
idempotency/reconciliation. This adds neither strict per-tenant ordering nor a human
permission snapshot. Tenant routing is not authentication or authorization; future
actor/security policy integration remains a separate SaaS requirement.

### Schema history and upgrades

Existing payloads need reviewed `'GLOBAL'` backfills when acquiring format-3 metadata.
The queue upgrade adds nullable `tenantId`; existing jobs remain GLOBAL. It never
guesses historical tenant attribution. A new producer with recipients or a new worker
rejects an unmigrated queue before payload writes/claims. Removing queue-origin
metadata is unsupported even with force. Migration candidates retain responsibility
notices and specific origin/deployment comments.

Stop older workers and deploy matching rebuilt producer/application/runtime artifacts
and reviewed migrations before enabling tenant publication. Older workers cannot be
retroactively taught to recognize the new routing protocol. Existing global event
modules retain normal dependency-first migrations and activation. Applied SQL/snapshots
must not be rewritten. The developer/operator alone reviews, tests and approves data,
ordering, grants, deployment compatibility and recovery. See the
[schema guide](../development/event-origin-schema.md) and
[worker tutorial](../tutorials/tenant-events.md).
