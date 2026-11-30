# HTTP inbound adapter contract

For 0.5.4 source builds, Spring integration uses Boot 4.1.2. Generated codecs remain
Jackson 3: Boot 4 applications use `spring-boot-jackson` and the default Jackson 3
converter; standalone MVC uses `JacksonJsonHttpMessageConverter`.
See the [platform migration](../development/spring-boot-4-baseline.md). Jackson 3 support
for these generated codecs is not implied by the Boot upgrade.

Status: normative contract for HTTP inbound adapters, including 0.4.0 error policies. The application usecase is the
inbound operation contract; this slice adds no duplicate inbound port interface.

## Declaration and responsibilities

```vernac
adapter TourApi inbound http uses CreateTour createTour, ReleaseTour releaseTour {
    base "/api/tours";
    create {
        POST "/";
        body NewTour;
        execute createTour {
            title <- body.title;
            capacity <- body.capacity;
        }
        respond 201 CreatedTour using toCreated;
    }
    release {
        POST "/{id}/release";
        path UUID tourId named "id";
        execute releaseTour { tourId <- path.tourId; }
        respond 204;
    }
    schema NewTour(String title, int capacity);
    schema CreatedTour(UUID id);
    mapping toCreated: CreatedTour <- TourId { id <- source; }
}
```

The example assumes CreateTour(Title, Capacity) returns TourId and
ReleaseTour(TourId) has no result. Dependencies use the shared inferred/explicit
name rules; `uses` has no parentheses and accepts only required usecases. Each
endpoint has a unique explicit Java-compatible name and invokes exactly one of
those dependencies. It cannot load repositories or execute arbitrary Java statements.
Schemas/mappings can appear before or after endpoints. No custom packages.

The generator produces a constructor-injected Spring RestController in
`<namespace>.adapter.inbound.http`, a controller-scoped error advice, a `<Name>Dtos`
holder in its `.dto` subpackage, and `<Name>Mappings` in `.mapping`. The controller
has no transaction annotation; usecase REQUIRED transactions remain authoritative.
Input conversion precedes the usecase invocation. Response mapping occurs after
the usecase returns; its transaction may already have committed. A failed response
does not undo that operation. No automatic retry or idempotency is generated.
Web applications must include Spring MVC, Jackson, `vernac-runtime-http` and its
JSON runtime dependency at matching versions. Controllers require Spring component
scanning that includes their namespace. No authentication/authorization is implied.

## Endpoint clause order

1. Explicit endpoint name and opening brace.
2. GET, POST, PUT, PATCH or DELETE plus a literal route and semicolon.
3. Zero or more path/query/header binding declarations.
4. Optional `body Schema;` (one required JSON body).
5. `execute dependency { parameter <- source [using mapping]; ... }`.
6. `respond status;` or `respond status Schema using mapping;`.
7. Optional `on absent respond status;`, then closing brace.

Base/route paths start with `/`, contain no scheme/host, query, fragment, whitespace,
control characters or literal dot segments. Wildcards and regex path constraints are not supported. Base paths have no placeholders. Route
`/` means the base resource itself, without appending a trailing slash. Placeholder
names and bindings must match exactly. Route duplicates are checked across the
project, including placeholders renamed without changing a route's shape. Runtime
Spring mapping still governs overlaps with handwritten controllers or other modules.

## Inputs and ACL

Bindings are typed transport values, not domain objects:

```vernac
path UUID tourId named "id";
query String? search named "q";
header String tenant named "X-Tenant";
```

Names may be omitted when the shared type-derived default is useful and unambiguous.
`named` overrides the external HTTP name. Names are scoped to path/query/header;
headers are compared case-insensitively for duplicate detection. Paths are always
required. Query/header values are required unless optional; optional primitive
bindings must use their boxed type. Collections/domain enums are not wire bindings.

Supported wire types are the approved scalar catalog except EventId. UUID uses the
full canonical hyphenated shape (hex is case-insensitive); boolean accepts only
`true`/`false`. Numbers use their Java scalar parsers, currency uses ISO codes, time
values use Java ISO parsers, and Month/DayOfWeek use their Java uppercase names.
ZoneId/ZoneOffset use Java IDs. String is unchanged; char is one UTF-16 code unit.
Values are decoded once by Spring; there is no additional normalization. Invalid
wire input is 400 and the runtime exception does not capture the supplied value.

Sources in execute assignments are `path.name`, `query.name`, `header.name`, `body`
or `body.field...`. Targets are actual usecase parameter names. Every required
parameter is assigned once; omitted optional parameters are absent. Unknown fields,
duplicate assignments, incompatible types and optional-to-required assignments fail
compilation. PATCH instructions need an explicit application-value mapping.

Assignments reuse the existing ACL conversion rules: exact types, exact primitive/
boxed counterparts, and required single-value wrapping/unwrapping. UUID to an ID
uses Id.of; String to a String VO uses its validated factory. No text-to-UUID,
unit, enum-code or numeric conversion is inferred by an assignment. Declaring the
path as UUID makes its transport parsing explicit. Complex/nested transformations
use an adapter-local mapping, inline Java or `implemented by` under the existing
[mapping contract](adapter-mappings.md).

DTO codecs tolerate additional JSON fields, reject malformed/missing required values,
and preserve optional/PATCH semantics. GET bodies are rejected. A body schema is
always required; optional whole bodies are not part of this slice.

## Results

There is no inferred adapter Result. The result is exactly the type declared by the
usecase. Void operations have no response mapping; value-returning operations require
one. Success statuses are 2xx. Status 204/205 cannot carry a body.

For `returns (TaskId, Title? note)`, the explicit type `<Usecase>.Result` (or its fully
qualified Vernac name ending `.Result`) is available as a mapping **source** when that
usecase is injected into this adapter. Its components are read through their normal
getters; optional components remain optional. Result is not an ordinary domain type,
DTO declaration, mapping target or something inferred from the Java execute body.

An optional single result requires `on absent respond 204;`, `404;` or `410;`.
Absence does not call the response mapper. A present result is mapped normally. A
malformed present value never becomes absence. No Location header is inferred for 201.

## Error defaults and extension

Every generated adapter has its own scoped RestControllerAdvice. Defaults do not
install a global handler for arbitrary handwritten controllers. Generated advice
has Spring order 0; application advice with a higher priority can deliberately
override it. Request/response schemas explicitly select application/json.

| Failure | Status / stable code |
| --- | --- |
| Invalid JSON, missing required binding, invalid typed wire value | 400 / INVALID_REQUEST |
| DomainValidationException during input conversion or usecase execution | 422 / DOMAIN_VALIDATION |
| AggregateNotFoundException | 404 / NOT_FOUND |
| OptimisticLockingFailureException | 409 / OPTIMISTIC_LOCK_CONFLICT |
| PortRejectedException | 422 / the declared rejection enum constant name |
| Other VernacDomainException | 422 / DOMAIN_REJECTED |
| Response-mapping failure, BehaviorContractException, other technical/programming error | 500 / INTERNAL_ERROR |

Bodies contain `code` and a safe `message`; exception messages and stack traces are
not automatically published. 5xx failures are logged with their cause. Domain rejection
messages are deliberately generic by default. Custom policies may deliberately supply
public, application-specific text. Authentication/authorization failures handled by
Spring Security filters remain the application's security configuration responsibility.
Framework failures before a matching controller is selected retain Spring behavior.

At adapter scope, the optional final clause
`errors implemented by example.web.ApiErrors;` replaces the policy. That class must
provide a public static method:

```java
public static InboundHttpErrors.Reply handle(String endpoint, Exception error)
```

Use `org.vernac.runtime.http.inbound.InboundHttpErrors`. Reply contains status (400–599),
code and public message, all required. Return `InboundHttpErrors.defaultReply(error)`
to retain defaults for unhandled cases. A failing/null custom handler yields a safe 500.
Endpoint names identify failures inside an endpoint; pre-invocation MVC binding errors
use `request`. Request headers/bodies are not automatically supplied to the policy.
Response-mapping errors are exposed as ResponseMappingFailure with their original
cause, so a default fallback cannot mislabel them as a domain rejection.

No retries, OpenAPI, generated security policy, streaming or
asynchronous endpoints are added in this slice. Handwritten Spring adapters remain
available when an application's protocol needs more control.

## Verification

Compiler tests reject invalid dependencies, routes, bindings, arguments, result
mappings and optional-result policies. Spring MockMvc tests compile the generated
controllers/codecs/mappings and execute valid requests, absence, error defaults and
an external error policy. They require no database. Existing usecase/persistence
tests remain responsible for transaction and database behavior. LSP tests cover local
DTO, input and mapping completion/navigation; generated Java origin navigation and
inline mapping projections are covered by compiler tooling tests.

## Completed pages and cursor failures

Usecase results may contain materialized `offset`, `counted offset` and `cursor`
value-list components. Map them to corresponding page fields in a named local DTO;
`using <mapping>` applies to entries while metadata is copied unchanged. Query/header
numbers and strings still map into explicitly declared domain inputs. No lazy query
or serialization-time database work is introduced.

InvalidCursorException maps to HTTP 400 with code INVALID_CURSOR; its safe reply asks
for a new traversal and does not expose a token, key or internal exception message.
Ordinary domain validation stays 422 and optimistic locking stays 409. This applies
to blank, malformed or incompatible cursors, not to arbitrary domain exceptions.
See the [pagination tutorial](../tutorials/pagination.md) for a complete board/GET model.

## Declarative inbound error policies (0.4.0)

An adapter or endpoint may declare `errors { ... }` instead of
`errors implemented by fully.qualified.JavaClass;`. At endpoint scope, the clause
follows `respond` and optional `on absent`; the adapter clause follows all endpoints,
schemas and mappings. At least one rule is required. The two policy forms are
mutually exclusive at each scope. Endpoint Java hooks use the same static
`handle(String endpoint, Exception error)` signature as adapter hooks.

```vernac
errors {
    when rejection ShippingRejection.DESTINATION_NOT_SUPPORTED then respond 422;
    when integration remote TIMEOUT then respond 503
        "DEPENDENCY_UNAVAILABLE" "A required external service is temporarily unavailable.";
    when integration remote INVALID_RESPONSE then respond 502
        "DEPENDENCY_INVALID_RESPONSE" "A required external service returned an invalid response.";
    when optimistic conflict then respond 409;
    otherwise default;
}
```

| Selector | Matches |
| --- | --- |
| `rejection EnumType.CONSTANT` | PortRejectedException carrying that exact enum value; enum type is part of identity |
| `integration local CATEGORY` | LocalIntegrationException with that IntegrationCategory |
| `integration remote CATEGORY` | RemoteIntegrationException with that IntegrationCategory |
| `integration unknown CATEGORY` | PortInvocationException with unassigned responsibility and that category |
| `invalid request` | Malformed JSON, binding or typed wire value |
| `invalid cursor` | InvalidCursorException |
| `validation` | DomainValidationException, excluding InvalidCursorException |
| `not found` | AggregateNotFoundException |
| `optimistic conflict` | OptimisticLockingFailureException |
| `domain rejection` | Any VernacDomainException, including validation, absence and typed rejection |

Rules are tested in declaration order. The first match wins. Endpoint rules run
before adapter rules; when none matches, evaluation continues at adapter scope,
then to the existing safe defaults. An endpoint implemented-by policy is authoritative
and returns the final reply; it does not implicitly fall through to adapter rules. Optional `otherwise default;` explicitly names
that final fallback and does not prevent inheritance. Duplicate selectors within a
scope are errors. Overlap between different selectors is intentional; put specific
rules before broad `domain rejection` rules. No automatic specificity reordering.

`then respond STATUS;` changes only the status of the safe default reply. Alternatively,
`then respond STATUS "PUBLIC_CODE" "Public message";` replaces all three values.
Status must be 400–599. Code and message must both be supplied, nonblank, or both
omitted. String escapes follow the existing DSL string-literal rules. Replies retain
the existing JSON `{ "code": "...", "message": "..." }` format; no arbitrary payload,
expression, header, retry or exception-class selector is added.

Enum types/constants resolve through namespace/import rules. Categories are the
existing IntegrationCategory constants, not implicitly declared codes. A typed
rejection currently requires PortRejectedException and its AdapterInvocation; do not
invent an adapter context for a rejection originating directly in a domain model.
A general typed domain-rejection mechanism is outside this feature.

HTTP status does not determine failure responsibility. For example, an explicitly
remote timeout can be represented by 503 while retaining its original exception,
category and adapter invocation for diagnosis. No blanket mapping of integration
failures to 503 is added. Public messages must not contain secrets or upstream
payloads. Internal exception messages are never copied automatically. 5xx responses
retain the existing logging of their cause; no incident identifier is introduced.

Only boundary-owned invocation and recognized input-mapping wrappers are unwrapped
for classification. ResponseMappingFailure is never traversed: a domain exception
raised while producing a response remains a technical response failure. Arbitrary
Java cause chains are not searched. InvalidCursorException is separate from generic
validation but can be intentionally matched by broad `domain rejection`.

HTTP advice translates errors after usecase invocation has failed. It neither retries
nor changes REQUIRED transaction boundaries or rollback rules. Input failures occur
before the usecase; response failures may occur after commit. MVC errors before an
endpoint invocation use endpoint `request`, so only adapter rules apply. Application
security filters remain outside these scoped controller policies.

Compiler diagnostics, ordered generated policies, safe runtime classification,
Java 21 compilation, MockMvc execution and enum/category editor references are tested.

## Server-rendered MVC boundaries (0.5.0 development)

`adapter ... inbound mvc` shares this contract's routes, explicit usecase dependencies,
scalar/VO input conversion and error selectors, while returning templates or redirects
instead of JSON DTOs. It adds URL-encoded scalar form bindings, defaults, sensitive
input exclusion and explicit page redisplay. See the [MVC contract](inbound-mvc.md).
The JSON `inbound http` form continues to reject MVC-only clauses.

External implementation targets also follow the 0.5.0
[shared Java implementation resolution rules](implementation-contracts.md).
Their mapping/error-handler calling convention is unchanged.

## Declare a multipart upload

An authenticated MVC POST can collect scalar metadata alongside a single named
file. The following endpoint calls two application usecases exposed as
`reserveUpload` and `registerUpload` by the MVC adapter.

```vernac
submit {
    POST "/attachments";
    form String title;
    upload "file" maxBytes 10485760 reserve reserveUpload {
        title <- form.title;
    } version version;
    execute registerUpload { fileVersion <- upload.version; }
    redirect "/attachments";
}
```

The reservation operation authorizes the request, allocates a fresh UUID and
commits the reservation before returning a result with a non-optional UUID
field named `version`. The registration operation receives the exact staged
UUID through `upload.version` and commits the association and scan event.
Applications supply the `AttachmentStorage` bean and verified tenant scope.
Vernac rejects missing or duplicate file parts and applies the declared byte
limit during streaming. Configure the servlet's multipart request limits and
CSRF protection for the host application. The client-supplied filename does
not become a storage key or an application input.

A Vernac view can declare `fileField "file" label "Document";` inside the form
that targets this route. The generated form supplies multipart encoding and
a required file control. Applications can still write their own multipart
adapters for specialized transport flows.

## Stream a servlet multipart part to storage

A custom inbound adapter can call `MultipartUpload.transfer(part, maximumBytes, receiver)`
from `org.vernac.runtime.http.inbound`. The receiver consumes the content synchronously,
for example by copying it to a staging sink. The helper checks the advertised size
and enforces the limit again as bytes are read. It closes the stream when the
callback ends, including on rejection or storage failure. The default inbound
error mapper returns HTTP 413 and `UPLOAD_TOO_LARGE` for a size violation.

The servlet container owns multipart parsing, request limits and temporary parts.
The helper streams an already-parsed part to the application and does not control
how the container receives it.

Use `MultipartUpload.stage(part, maximumBytes, storage)` to coordinate a storage
staging handle. Its `write` method consumes the stream. Vernac calls `complete`
only after byte checks, end of stream and successful stream close. Implement
the handle's `close` to discard unpublished content on every exit. The handle
can return a quarantine reference. Application policies determine authorization,
scanning and promotion from quarantine.

`AttachmentStorage` is the provider contract for private staging, recovery,
promotion, downloads and cleanup. The application supplies the implementation.
Keys, bucket names, endpoint URLs, directory paths and credentials belong to
its configuration. Each provider maps tenant and version UUIDs to its own
physical layout. Vernac ships the local adapter and `S3AttachmentStorage`
for S3 and compatible endpoints.

For S3, add the optional AWS SDK for Java v2 dependency
`software.amazon.awssdk:s3` to the application. Configure an `S3Client` with
the region and credential provider, and optionally an endpoint override and
path-style addressing. Let the application manage the client lifecycle. Wire
it into `new S3AttachmentStorage(client, bucket, prefix, stagingDirectory)`
using application configuration.

The adapter uses a private bucket or prefix and needs PUT, GET, HEAD and DELETE
access. Configure bucket listing permissions for missing-object checks to
return 404. The endpoint must support create-only conditional PUTs and
read-after-write consistency. The version's bytes are uploaded once and
approval publishes a separate marker. Deletion removes the current objects.
Configure retention for noncurrent versions separately if bucket versioning
is enabled. The provider uses a single PUT per file, so set the route limit
within your backend's single-request limit.

The staging directory must be writable by the application only. It holds
bounded temporary content until the provider can send a fixed-length upload.
Recovery removes leftover staging files at the configured location. Workers
that recover each other's uploads need access to the same staging directory,
or node-local staging must have its own cleanup policy after writer recovery.

For a local filesystem, `FileUploadStorage` supplies a private staging
implementation. Pass the authenticated tenant's UUID to `staging`. A
completed upload gets an opaque version UUID and starts in quarantine.
Use `openForReview` to inspect that exact version or `scan` to pass a scoped
stream to a scanner adapter. The adapter must read the whole version before
returning `CLEAN`. Storage verifies that it reached the end of the stream.
`REJECTED` can stop at the first finding. Storage owns the stream and closes it.
An I/O failure leaves the quarantined version available for a retry. Persist
the verdict in the application. Use `approve` after a
successful check, or `discardQuarantined` after rejection. Only
`openApproved` opens approved versions for download. The supplied root
must be writable by the application only, outside the public web root,
on a filesystem that supports hard links and atomic moves. The application still
authorizes each operation and records workflow state for recovery.
If the filesystem move succeeds before the application's approval record
commits, repeat `approve` with the same tenant and version. It succeeds for
an already approved version and fails if the version was discarded or is
unknown. Record the approval decision durably before starting the move.
The download operation must also check the application's committed
approval state.

### Model an attachment

Keep the business association and the storage version as distinct fields:

```vernac
namespace documents;
id InvoiceId;
id AttachmentId;
value FileVersion(UUID);
value Filename(String);
value AttachmentState = QUARANTINED | AVAILABLE | RETIRED;

tenant aggregate Invoice[InvoiceId]();
tenant aggregate InvoiceAttachment[AttachmentId](
    InvoiceId invoice references Invoice,
    FileVersion fileVersion,
    Filename filename,
    AttachmentState state
);
repository Invoices for Invoice {}
repository InvoiceAttachments for InvoiceAttachment {}
```

`invoice references Invoice` is a same-tenant database reference.
`FileVersion` wraps the opaque UUID from storage. Add the state transitions
and authorizations appropriate to the application. For example, retire the
attachment and record a cleanup job in the same application transaction.
The job calls `discardVersion(tenant, version)`. Retrying that exact deletion
after a crash is safe even if the previous attempt removed the bytes. Before
opening a download, verify that the attachment is available for the caller.
A transfer already opened before retirement can finish.

An attachment is an aggregate when its release, retirement and processing
decisions have an independent lifecycle. If an invariant limits attachments
on the owning aggregate, enforce that invariant in the owning aggregate or
in an application transaction that serializes changes to it. Keep the
same-tenant reference to the owner in the domain model. The file version UUID
is an opaque reference. Bucket, physical key and scanner configuration belong
to the storage and scanner adapters.

### Resume interrupted file work

Use [tenant event delivery](events.md) for durable work tied to an attachment.
The application uses an attachment ID and the expected file version in each
event. Inject `AttachmentWork` with the configured `AttachmentStorage`
into the listener implementation. Each operation takes the exact file version
and resolves the tenant from the verified delivery context. A global listener
without a verified tenant cannot use these operations. The listener loads
the attachment again before invoking storage. If the attachment has advanced to another version or state, acknowledge
the obsolete work without acting on its storage. For cleanup, retain the exact
retired version in a durable record until deletion has been acknowledged.

| Application transaction | Deferred listener |
| --- | --- |
| Record the staged version and emit its submission event together. | Scan the exact quarantined version. On scanner failure, let delivery retry. On a verdict, record the decision and emit the next event in the same transaction. |
| Commit the clean verdict and the event for promotion together. | Promote the same version, then mark it available. If the move succeeds and the listener transaction rolls back, a retry repeats the idempotent move and marks it available again. |
| Record rejection or retirement and emit the event for deletion together. | Delete the recorded version from private storage. A retry after deletion can acknowledge the already absent version. |

A filesystem operation and a database commit are separate. To recover across
this boundary, commit an upload reservation with a freshly allocated version
UUID before writing any bytes. Pass the reserved UUID to
`staging(tenant, version)`. After staging, commit the attachment registration
and scan event together and consume the reservation. The application must
serialize staging, registration, abandonment and cleanup for that version.

A custom HTTP endpoint can call `AttachmentUpload.submit` with its two
application callbacks. The helper checks the declared size before reserving,
streams through the provider, then passes the exact staged version to
registration. Invoke it outside an enclosing Spring transaction so the
reservation can commit before streaming. A registration failure leaves the
reservation available for reconciliation. Generated MVC controllers use an
`AttachmentUpload.Exclusion` bean when the application supplies one. The
exclusion covers reservation, staging and registration. A recovery worker
must participate in the same exclusion policy before abandoning a reservation.

If the writer stops before registration commits, exclude active writers and
lock the application reservation. If it still awaits registration and the
application permits resuming the operation, call
`recoverCompletedUpload(tenant, version)`. A true result confirms that complete
bytes are in quarantine and removes any leftover pending link. Then commit
registration and the scan event together. This can be retried after a rollback.
A false result means there is no complete quarantined upload to register.

For a reservation the application will not resume, durably mark it abandoned
after excluding active writers. Then retry
`discardAbandonedUpload(tenant, version)` until it succeeds. This removes both
partial bytes and unpublished registration candidates. An abandoned version
must never be reused. If registration already committed, follow the normal
scan or retirement lifecycle. Configure the event lease and scanner timeout
together and expect repeat scans after worker crashes.

## Serve an approved binary attachment

An authenticated MVC GET endpoint can declare
`export "document.pdf" from version binary;`. The named non-optional UUID
field comes from the usecase result. The usecase resolves the requested
attachment, checks the actor's access and committed availability, and returns
the exact storage version. An optional result can use the usual
`on absent render "missing" status 404;` clause. Register the selected
`AttachmentStorage` as a Spring bean and establish the verified tenant scope
at the application boundary. The generated controller streams the approved
bytes as a private attachment. Use `export filename from version binary;`
to take the display name from a non-optional String field on the same result.
Vernac validates a dynamic display name before creating the response.

A tenant-scoped custom MVC controller using an `AttachmentStorage` provider can call
`MvcResponses.approvedAttachment(storage, authorize)` within a verified
`TenantContext`. The callback invokes the application operation that checks
the requesting actor's access to the attachment and its committed release
state. It returns an `ApprovedVersion` with the exact version and display
name from the model, or an empty result. The controller maps an empty result
to its existing absent response. The helper captures the verified tenant
before invoking the callback and uses it when opening the version for
rendering. Quarantined bytes cannot be opened by this response.

For integrations outside the attachment storage contract, a custom controller can use
`MvcResponses.binaryAttachment(filename, source)` after authorizing the
download. The source must open the exact approved version for that tenant.
Vernac opens the stream during response rendering, copies it to the response,
and closes it on success or failure. The filename is a display name and must
not be used as a storage path. Responses are attachments, use
`application/octet-stream` and disable caching and content sniffing.

A document can start in private staging or quarantine, acquire an approval
state after scanning or review, and become downloadable after authorization
for the requesting tenant and actor. Model the state and storage reference
in the application. Keep cleanup and retry state durable so interrupted work
can be resumed. These helpers provide stream boundaries for custom adapters.

## Endpoint access with Spring Security

Both `inbound http` and `inbound mvc` accept an adapter-wide access policy
before or after `base`. For example, an existing adapter exposing account routes can use
`access authenticated;`. Every generated handler in that adapter then
requires an authenticated Spring Security context before executing a usecase
or rendering a view. Anonymous authentication tokens are denied. An adapter
with `access public;` allows anonymous callers at the Vernac handler. Omitting
`access` preserves the existing behavior.

Add `spring-boot-starter-security` to the host application for authenticated
adapters. The application's `SecurityFilterChain` supplies authentication and
the authentication entry point. Configure public routes with `permitAll()`
in that chain if the application's default rule requires authentication.
Public MVC adapters additionally generate a route-scoped security chain. For protected routes the chain can also require authentication at the request
boundary. Its CSRF and other request rules apply independently of the
Vernac declaration.
