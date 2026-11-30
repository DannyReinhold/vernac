# Vernac readiness for a larger SaaS

This review starts from common application workflows. A row is complete when its
positive and negative paths work through the supported authoring, build, editor and
runtime entrypoints. A generated Spring boundary with an explicit adapter can
complete a workflow even when the native language has a gap. It still costs
application code and integration testing.

The Axiomant reference is the A38/A39 migration report. Its public workspace
model provides a minimal create/archive flow. Its
[architecture gaps](https://github.com/DannyReinhold/axiomant/blob/main/ARCHITECTURAL_GAPS.md)
also identify webhooks and binary handling. The public main branch does not
contain the reported A38/A39 screens.

| Workflow | What works in the 0.8 branch | Gap found and acceptance needed |
| --- | --- | --- |
| Create and edit business records | Server-rendered forms with typed scalar fields, labels, longer text, single and multiple select, radio, checkbox groups, hidden context and model defaults. Repeated selections and structured rows with nested value objects have declared bounds. The generated row editor supports additions, removals and redisplay with cell or row errors. Errors can reload the current view with allowed inputs. | Real browser acceptance for adding, removing and redisplaying multiple rows. Verify real browser submissions with mixed invalid fields, collection bounds, duplicate tampering and optimistic conflicts. |
| Upload and attach documents | An authenticated MVC POST can reserve, stage and register a bounded multipart file. The generated view supplies multipart encoding and a file control. Local filesystem and S3 providers support private quarantine, review, approval and discard. An authenticated MVC GET endpoint can export the authorized, approved version under the verified tenant as a private binary attachment. | A production-shaped reference lifecycle with scanner integration and recovery of abandoned reservations. Verify cross-tenant access, rejection mid-stream and retries using real storage and HTTP. |
| Browse, search and navigate | GET filters, counts, named redirects, typed query parameters and cursor support through the Java pagination API. | Native bounded pages can project fields loaded from a second repository. Database-side filters and sorting can follow declared global or same-tenant references. Cursor sorts require non-optional paths. Cursor and offset reports can select typed fields directly in PostgreSQL. |
| Project and ticket creation | A38/A39 can use typed descriptions, single owner/priority selection and create/update flows. A bounded String input can choose board or planning after success. | Axiomant-specific acceptance needs its real A38/A39 screens and scenarios. Multiple assignees or labels can use a bounded repeated wire binding. Verify empty option lists, permissions, redisplay and return from both contexts. |
| Identity, tenant admin and back office | Explicit authorization requirements, tenant-qualified persistence, a guarded invocation context and module contracts. | An end-to-end SaaS starter with organization selection, invitations, role changes, billing and tenant-scoped operations. Verify revocation, isolation for background jobs and cross-tenant failure paths. |
| Long-running work and integrations | Typed ports, transactional events, persisted delivery, retries, explicit failure classification. | Idempotent ingress, replay and operator handling as coherent profiles. Verify duplicate/out-of-order webhooks, backoff, exhausted jobs, authorized replay and external side effects when a commit is uncertain. |
| Reporting and operational support | Aggregate queries, stable pagination, schema history and developer tooling. | Reporting read models and exports across roots, business audit access, privacy deletion/export workflows and operational tenant context. Verify resource bounds, retention and tenant isolation over real data. |
| Authoring and CI | Compiler diagnostics, Maven scenarios, editor navigation and daemon/CLI/MCP inspection. | Each new feature needs clean/warm execution parity, source-located diagnostics, a migrated project and a generated reference app. Actual browser workflows and real PostgreSQL tests remain distinct acceptance gates. |

## Follow-up scope

The broader SaaS work below is deferred beyond 0.8.0. A combined reference
should be planned together with Quibrix Next when it is ready. The attachment
workflow and acceptance of already implemented 0.8.0 capabilities remain
in the current release.

1. **Complete structured forms.** Verify native multi-row rejection and structured redisplay in a real browser. Cover MVC requests, native scenarios, generated views and redisplay.
2. **Complete search and reporting.** Add typed cross-aggregate projections
   and verify reporting with realistic tenant-scoped data.
3. **Add an explicit binary boundary.** Define streamed multipart values and storage
   ports with metadata, limits, error classification and lifecycle. Exercise real
   requests, storage and authorization at compatible boundaries.
4. **Use one production-shaped reference SaaS as acceptance.** Add organizations,
   invitations and role administration first, then document workflow, webhook ingress
   and scheduled delivery. Run tenant isolation, retries, concurrent edits, migration,
   observability and replay against that same application.

For every increment, acceptance includes one ordinary workflow, one edit or retry
workflow, and one authorization or concurrency failure. Extend the primitive when
a second caller needs the same capability. Keep framework and provider integration
behind the declared boundary.

## 0.8 navigation, edit and search follow-up

View components support named slots, typed links and cursor or offset controls
with declared query bindings. Submit buttons send a typed action value.
Redisplay reports independent wire binding and direct value-object construction failures together and can associate a cross-field rejection with multiple declared form fields. Native usecases can
reject a stale edit version before applying a command. Offset and cursor queries
accept optional filters that combine with AND. The PostgreSQL query fixture
covers stale edits, filter combinations and a cursor continuation that retains
its filter scope.
