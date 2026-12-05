# Vernac 0.9.0 read models and interactive MVC

This plan extends the [0.9.0 release plan](release-0.9.0.md) before the
[language freeze](release-0.9.0-language-freeze.md). Preserve existing
Vernac keyword messages, query and mapping forms. Vernac remains the default
for authored logic. Technical host-language bodies require existing explicit
opt-in. Add grammar only when the existing forms cannot express a required
contract. Update parser, formatter, compiler, model inspection, LSP and
IntelliJ together for any addition.

## Durable process foundation

An application can persist its process state in an aggregate, express
transitions and invariants in native behavior, and resume work through a
usecase invoked by a request, a deferred listener or an application-owned
adapter. Vernac already provides transactions, optimistic concurrency and
durable local event delivery. Generic scheduling, cancellation and work
spanning independently deployed contexts would need their own contracts.
The 0.9.0 progress and resume flows below need durable state and explicit
transitions. They can use the existing primitives. Check that the reference
application resumes after restart and that a duplicate deferred delivery
cannot apply a transition twice. Treat any deficiency in those primitives
found by this test as a 0.9.0 issue.

Quibrix Next integration targets Vernac 1.0 through a separately versioned
SDK and ports/adapters. Approval policy, deadlines as business policy,
identity, billing and other SaaS workflows belong to applications or the SDK.

## M5e · Typed, reusable read models

1. **Reuse report projections.** Start with typed paginated report rows,
   declared reference traversal and usecase composition of repositories in
   [repository queries](../contracts/repository-queries.md). Add an end-to-end
   reference query spanning two aggregates, with a typed result exposed by
   both MVC and JSON. Keep business-specific filter and access decisions in
   the read usecase and query contract. Map that result to a page or wire
   representation in the adapter. Move joins that affect filtering, sorting
   or page membership before pagination and execute supported joins in the
   database. Limit generated traversal to declared references with explicit
   cardinality. Resolve missing related values and ambiguous paths explicitly.
2. **Prove the local persisted projection path.** For a read model that needs
   independent refresh, give its owning context an explicit read-model
   storage contract and a refresh usecase. Use an existing event listener
   to invoke it and a narrow write port with a reviewed JDBC implementation
   where required. Refresh and per-event deduplication share one transaction.
   Use tenant and source identity as part of the row key and a source version
   to prevent stale updates. The application supplies a scoped rebuild
   usecase using authoritative data. Publish a consistent generation of the
   projection, or expose a clear initializing state until it is ready.
   Queries expose freshness where staleness matters to the caller.
3. **Acceptance.** PostgreSQL tests demonstrate tenant isolation across
   joins, optional relationships, stable ordering and offset/cursor boundaries
   where supported. Test an update between pages according to the existing
   pagination contract. For the persisted example exercise duplicate delivery,
   rollback and retry, deletion, restart, and rebuilding the projection.
   A domain write always uses the source aggregate and its invariants. Test
   repository and application behavior independently of HTTP and verify MVC
   and JSON map the same read result. Kafka, broker topology and cross-service
   replication remain on the platform roadmap.

## M5f · Interactive MVC flows

Deliver in three implementation PRs. Use one Document Workspace workflow as
the executable reference in all three. Keep controllers responsible for HTTP
binding and presentation, with application usecases owning mutations,
authorization and visible workflow state.

### PR A · Drafts, autosave and resume

- Extend the existing typed form and fragment contracts to cover explicit
  save-draft, step and final-submit endpoints. Model draft state and the
  current step using existing usecases and aggregates. A step may be
  incomplete. Final submission runs the full domain validation.
- Bind and round-trip the draft identity and expected revision. Reapply
  tenant, actor and object permissions on each read and write. Return a
  typed conflict fragment with a recovery path when the stored revision has
  advanced. Reuse the current redisplay, error and sensitive-field rules.
- Specify the htmx wiring for debounced autosave, serialized requests per
  draft, and observable saving, saved, invalid and conflict states. Guard
  against responses from older edits and against final submit racing an
  unfinished autosave. Ordinary form submission must permit progress when
  JS is disabled. Browser tests cover reload/resume, validation, a delayed
  response, stale writes from two tabs, forbidden access and retry.

### PR B · Progress for asynchronous actions

- Give the action a durable, actor- and tenant-scoped status resource
  exposed by an authorized read usecase. A start request returns a fragment
  and status URL, or redirects to a full-page equivalent. Dispatch work
  through the existing deferred worker. Commands express allowed state
  transitions and retries use an application operation key.
- Use bounded htmx polling on the typed GET endpoint. Expose pending,
  running and terminal states, stop polling on terminal status, and offer
  a manual refresh path. Distinguish an unavailable status response from a
  failed job. Avoid storing secrets in public state and URLs.
- Verify duplicate starts and deliveries, permission changes, concurrent
  browsers, worker restart, failure display, completion and polling stop.
  Use an actual DB/worker/browser test for the end-to-end case.

### PR C · Page composition across contexts

- Let a shell place fragments owned by distinct contexts using explicit
  endpoint contracts. Reuse typed local route references and model checking.
  For independently deployed contexts, start with browser requests to
  explicitly configured same-origin gateway routes. The gateway owns
  routing to the deployments and the receiving context independently
  resolves identity, tenant and access. Keep remote fragment targets finite
  and deployment-configured. Remote content is trusted application HTML
  under the same-origin boundary, with a documented asset and markup contract.
- Specify a loading state, a bounded request timeout, a local fallback,
  and a retry path for each fragment. Distinguish access denial, temporary
  unavailability and stale read data without exposing private state.
  Keep navigation, editable forms and CSRF functional in the composed page.
  Define contract checks for local endpoint/model references and an
  executable deployment contract test for gateway routes.
- Run a two-context browser test with separate service processes for the
  remote path. Verify that one unavailable context leaves the rest of the
  page usable. Cover tenant and permission boundaries, retry and recovery,
  escaped user values, and independently rendered fragments.

## Release evidence

Sequence the draft and progress PRs before the combined browser fixture.
The typed query can be implemented in parallel with drafts. Use the
read-model and fragment contracts in the composed example. Compile positive
and negative examples and exercise formatter round trips, exact diagnostic
ranges and model inspection through Maven, warm CLI, MCP, LSP and IntelliJ
where the surface applies. Add real PostgreSQL and Chromium runs to the
candidate gate. Cover native domain behavior, generated MVC, and browser
interaction at their respective boundaries. Put the current syntax and
runnable examples in the AI reference. Record migration notes separately.
Keep the existing release gates, including the warm behavior performance
check, applicable to the expanded candidate.
