# Inbound MVC adapter contract

This contract covers the inbound HTTP boundary for server-rendered views.
Vernac can generate a Thymeleaf view or render an application-owned template.

## Declaration and ownership

`adapter Name inbound mvc uses Usecase ... { ... }` declares an internal HTTP
entrypoint. Like JSON inbound adapters, it generates a Spring controller and scoped
advice in `<namespace>.adapter.inbound.http`. Usecases own transactions and business
behavior. The controller MUST NOT create a transaction. Thymeleaf/templates, CSS,
JavaScript, authentication and CSRF configuration remain application-owned.

An MVC adapter MUST declare an absolute `base` path and a safe fallback
`error view "problem";`. HTTP route collision detection is shared with JSON adapters,
including placeholders. Activated modules register MVC entrypoints/advice using the
existing inbound component mechanism; entrypoints are not exported callable types.
The host application must supply its template engine and template resources.

## Requests and usecase arguments

An endpoint declares GET or POST, path/query/header/form bindings, an
`execute dependency { argument <- group.field; }` block, then a view or redirect.
The same exact scalar/VO conversions and named mappings as JSON inbound apply.
There is no implicit normalization, conversion by name, repository access, or SQL.

- GET MUST NOT declare form bindings. Form bindings use URL-encoded POST requests.
- Binding types MUST be supported wire scalars; optional values require boxed types.
- A path placeholder MUST have exactly one matching non-optional path binding.
- Query and form bindings MAY specify `default "literal"`. The default applies only when
  absent, never to an explicitly submitted empty value. Defaults are parsed using
  the same wire format as supplied values; invalid default literals are compile errors.
  Defaults require non-optional query/form bindings.
- Missing required and duplicate scalar values MUST be rejected as invalid requests;
  values MUST NOT be selected arbitrarily from multiple candidates.
- `sensitive` before the binding (for example `sensitive form String password;`) excludes a binding from all rendered input models. Headers are always
  excluded. CSRF/reserved transport fields MUST NOT be declared as application inputs.
- Only declared form/query/path inputs may be exposed to templates. No arbitrary
  request-parameter, header, session or cookie map is copied into a view.

Form names and mapping paths are explicit. An absent optional field and an empty
String are distinct. Write `form UUID? owner blank absent;` or
`query String? search blank absent;` to opt into treating blank input as absent.
The modifier requires an optional query or form binding without a default.
Redisplay keeps the original permitted text. Optional domain values remain governed by ordinary Vernac
contracts. A multipart POST can declare a single bounded file upload next to
ordinary form bindings. Use `fileField "file" label "Document";` in its
generated view. See [multipart uploads](inbound-http.md#declare-a-multipart-upload)
for the reservation and registration contract. Arbitrary Java request objects
require an application-owned adapter.

A repeated binding has an explicit element count bound, for example
`form many 30 UUID labelIds;` or `query many 10 String states;`. It yields an
ordered list of parsed scalars. Omission yields an empty list. Excess elements
or an invalid scalar reject the request with status 400. Repeating a scalar field
continues to be a request error. Use explicit application rules for minimum
cardinality, duplicate identity and whether each selected record may be used.
The generated views pair repeated bindings with `multiSelect` and
`checkboxGroup` controls. Native MVC scenarios use list syntax for repeated values, for example
`when request Tickets.save(labels = ["bug", "urgent"]);`.

## Successful responses

`render "board" model tasks;` passes a non-optional usecase result as attribute
`tasks`, status 200 by default. The result is the complete returned value, implicit
Result object or completed page; it is not flattened into untyped attributes.
`render "thanks";` is allowed for a void result. A returned value MUST have an
explicit model name; a void result MUST NOT claim one. A render status MAY be an
explicit 2xx other than 204/205. `inputs`, `error` and `notice` are reserved model names.

An optional result requires `on absent render "missing" status 404;` (404 or 410).
It is unwrapped only at this top-level boundary. Nested Optional values keep their
ordinary Java API. A successful `redirect "/";` discards any returned value
explicitly. Redirects use 303 after POST and 302 after GET. A quoted target MUST be an
application-local path without placeholders. External and protocol-relative targets are forbidden.
Optional `message "Saved."` supplies a static flash notice.

Starting in 0.7.0, a named redirect can bind path and query parameters of a Vernac MVC
GET endpoint. Use an endpoint name in the current adapter or an adapter-qualified name
such as `BoardPages.show`. The adapter resolves in the current namespace and imports.
Name each target parameter by its local binding name or unambiguous wire name.
The compiler resolves the source against the current endpoint's `path` or `query` inputs
or the successful usecase `result`, including fields such as `result.id`.
Each binding needs an exact wire conversion. An optional value can feed an optional or
defaulted query parameter. Applications can use an adapter-local `using` mapping when
automatic scalar/VO conversion is insufficient.

```vernac
show { GET "/{id}"; path UUID id; execute loadBoard { boardId <- path.id; }
    render "board" model board;
}
create { POST "/"; execute createBoard {}
    redirect show { id <- result; } message "Board created.";
}
approve { POST "/{id}/approve"; path UUID id; execute approveBoard { boardId <- path.id; }
    redirect show { id <- path.id; };
}
```

Each dynamic value is URI-encoded. Form and header values are excluded as redirect sources.
Supply every required path and query parameter. Absent optional query values are omitted, and a
required header prevents a named redirect. For optional results, the existing `on absent render`
branch still applies.

For two named destinations, select a branch by equality against a declared,
non-sensitive String path, query or form binding. Omitted values take the fallback
unless the binding default matches. Both targets have their own checked arguments.
The usecase runs once and the comparison selects the response after success.

```vernac
redirect when form.origin equals "board"
    then BoardPages.board
    otherwise BoardPages.planning { id <- result; }
    htmx message "Ticket created.";
```

The compared input selects an allowed destination. URI components still come
from the checked arguments. Use authorization on the target endpoints.

Append `htmx` before the optional flash message to opt in to HTMX navigation. An HTMX request
receives status 200 and an `HX-Redirect` header with the same application-relative destination,
including the servlet context path. A standard request keeps the usual 302 or 303 and the
`Location` header.

```vernac
redirect BoardPages.show { id <- result.id; tab <- query.tab; } htmx message "Saved.";
```

Templates are logical slash-separated names, not expressions, absolute files,
redirect/forward instructions or traversal paths. The template engine resolves
them; the compiler does not assume a template root or inspect template expressions.

GET endpoints and redisplay loaders MUST be designed for reading. The compiler
cannot prove arbitrary Java usecase bodies free of side effects. A committed
usecase is not rolled back if subsequent view rendering fails.

## Error policies and redisplay

Endpoint rules precede adapter rules, followed by safe defaults. Rules use existing
selectors: invalid request/cursor, validation, not found, optimistic conflict,
domain rejection, typed rejection code, and integration responsibility/category.
Codes remain typed enum constants where the existing HTTP contract requires them.
Use `when is error "BUDGET_EXHAUSTED" then ...` to match a native
rejection code or the complete message of a legacy `IllegalStateException`.
Exact-code rules run before category rules within the same policy.
Endpoint policies retain precedence over adapter policies. The separate
rule response code and message determine the public feedback.

Only the public code/message selected by a rule or safe defaults are exposed.
Exception messages, causes, stack traces and infrastructure names are not exposed
implicitly. `errors implemented by` retains the HTTP static Reply contract and uses
the adapter's fallback error view.

`then render "conflict" status 409 "CODE" "Public message";` selects a dedicated
error page. `then respond 409 ...;` uses the fallback error view with that status;
it never switches an MVC endpoint to JSON. Statuses MUST be 4xx/5xx.

`then redisplay board status 422 "INVALID_TITLE" "Check the task title.";` reloads
the named GET endpoint's view model and then renders its view with the chosen error
status. This is a page-loader reference, not a template name. It MUST target a GET
endpoint with a direct, non-optional render result in the same adapter. Every
required binding needed by the loader MUST be available on the failed endpoint
under the same kind/external name as a required binding of the same wire type,
or have a loader default. No implicit usecase input is
invented. Redisplay is endpoint-specific and MUST NOT be declared as an adapter-wide
rule. It cannot recursively redisplay or rerun the failed POST usecase.

A loader uses its declared inputs/defaults. Its returned value is exposed under
the name from `render ... model`, for example `page` when declared as
`render "board" model page;`. On redisplay, the original allowed submitted
values are restored into the separate public `inputs` model. Sensitive and
header values are excluded.

Generated render responses expose `inputs` as an immutable map keyed by binding
kind and declared name. A normal GET has no previous form values. It can still
have entries such as `query.page` when the request supplies a public loader
binding. For Thymeleaf use index access, for example
`${inputs['form.title']}`. For templates shared with handwritten controllers or
0.8.0 template-only routes that may omit the map, use
`${inputs?.get('form.title')}`.
The original POST's HTTP status is replaced with the rule's error status. If the
loader fails, the operation MUST end at the safe fallback error view with status
500; no recursive policy or optimistic retry is attempted. The original transaction
has already ended at the failed usecase boundary. Redisplay is a new usecase call;
it does not undo prior commits or external effects.

Safe defaults follow the JSON boundary: malformed/missing input 400, domain
validation/rejection 422, not found 404, optimistic conflict 409 and unknown
technical failure 500. Technical integration status customization uses the same
explicit policies, for example remote TIMEOUT → 503. Technical failures are logged;
the boundary itself MUST NOT log input maps. Custom exceptions/logging remain the
application author's responsibility.

For URL-encoded form endpoints with an applicable `when invalid request` rule,
a missing Content-Type triggers that rule before form capture or usecase
execution. Redisplay can still use the declared loader bindings. Explicitly
unsupported media types return 415, as do missing Content-Type headers on
form endpoints without such a rule. Multipart uploads retain their own
media-type contract.

Error views receive a safe code and message in `error` and permitted raw strings
in `inputs`. On `when invalid request then redisplay ...`, MVC validates all
declared wire bindings before calling the usecase. Missing or malformed values,
duplicate scalars and over-limit selections can produce separate messages in
the same response. Generated form controls link to their own message using
`aria-describedby`. Custom templates can read `vernacFieldErrors`, keyed by
`Adapter.endpoint.field`. Messages contain no submitted text.

With `when validation then redisplay ...`, direct scalar-to-value-object bindings
also report independent domain constraints together after wire validation.
The usecase runs after both stages succeed. Form controls show a safe default
for these constraint failures. Use a `field` clause to supply the policy message
for a specific control. Repeat the clause, as in `field startsOn field endsOn`,
to associate a cross-field failure from the usecase with each participating
control. Targets must be distinct form bindings on the submitting endpoint.
A failure constructing a directly bound value object only highlights the
controls with failed constructions. The supplied Thymeleaf
views escape submitted text and field messages.

A `form rows N RowType rows` binding accepts indexed parameters such as
`rows[0].quantity`. The maximum is between 1 and 1000. The endpoint binds
the list in ascending index order. Sparse indices are accepted, and an empty
submission produces an empty list. Indices outside the declared bound,
undeclared columns and duplicate cells produce input errors. Each row must
provide all required scalar fields. Blank optional scalar fields are absent.
The adapter constructs the value objects before executing the usecase.

Custom templates can inspect `vernacFormRows`, keyed by
`Adapter.endpoint.binding`, then by submitted integer index and column name.
The matching error keys are `Adapter.endpoint.binding[index].column` for a
cell and `Adapter.endpoint.binding[index]` for a value-object failure.
Separate structured bindings during the same request are processed in declaration
order. Row transport supports acyclic nested value objects with scalar leaves.
For example, `rows[0].address.city` supplies the `city` field of a nested
address. An optional object is absent when all its submitted descendants are
blank or omitted. Once a descendant has a value, Vernac requires the mandatory
cells of the active group. Each nested optional object applies the same rule.

For a native usecase list argument bound directly from a structured form,
`rejectRowsWhere:` evaluates a boolean block for all rows. MVC maps rejected
list positions back to their submitted indices and uses the validation rule's
public message. The mapping requires an order-preserving direct binding.
Other callers receive a domain validation error containing the argument name
and zero-based list positions. Each rejection statement reports all matches
of its own predicate before the usecase stops.

Routing/content negotiation failures and security filters may reject a request
before the controller is selected. They keep the framework's HTTP behavior; MVC
policies are not a substitute for authentication, authorization or CSRF handling.

## Tooling and verification

The LSP MUST provide semantic diagnostics, dependency/argument/binding completion,
and navigation for redisplay endpoint references. Native type navigation and Java
mapping injection remain available. Shared keyword highlighting MUST recognize MVC
syntax. Source maps for copied Java mappings keep their existing contract; native
view-template editing/debugging remains the host framework's responsibility.

Tests MUST cover actual Spring MVC/Thymeleaf rendering, input preservation,
sensitive/undeclared data exclusion, malformed/duplicate values, optional absence,
local redirects, precedence, loader failures, technical errors and CSRF integration,
alongside compiler diagnostics and existing JSON inbound regressions.

External implementation targets also follow the 0.5.0
[shared Java implementation resolution rules](implementation-contracts.md).
Their mapping/error-handler calling convention is unchanged.

## Pages with a template only

A GET page can render a template directly when it needs no application data.

```vernac
namespace example.web;

adapter Information inbound mvc {
    base "/";
    about {
        GET "/about";
        render "about";
    }
}
```

With Spring Boot's Thymeleaf starter, place the template in
`src/main/resources/templates/about.html`. The controller returns the logical
view name through Spring MVC. A template-only route has no request bindings or
model. An adapter consisting exclusively of template-only routes can omit
`error view` when it also has no adapter-level error policy.

## Text downloads

A usecase-backed route can return a UTF-8 text attachment with
`export "report.txt" from content;`. The named result field provides the text.
The browser receives an attachment response instead of a rendered view.

IntelliJ completes the logical template names and opens their HTML files from a
`render` declaration.

## Binary downloads

Authenticated GET routes can also return an approved binary attachment with
`export "document.pdf" from version binary;`. The usecase returns the
authorized, available version in a non-optional UUID field. For a
model-supplied display name, use `export filename from version binary;` with
a non-optional String field. The application
selects an `AttachmentStorage` provider and establishes the verified tenant
context. See the [attachment storage contract](inbound-http.md#serve-an-approved-binary-attachment).

### External Thymeleaf fragments

Use `render fragment "planning/board :: panel" model page status 200;` to
render the named fragment of an external Thymeleaf template. The same form
works in an error rule, for example
`when is error "BUDGET_EXHAUSTED" then render fragment "planning/board :: panel" status 409 "BUDGET_EXHAUSTED" "No planning budget remains.";`.

Spring's Thymeleaf view resolver selects the fragment. Vernac validates the
literal template path and selector syntax. The template must define the named
fragment. Use a regular render or redirect on a separate endpoint when a
full-page response is needed. A fragment response applies to every request
matched by its endpoint. For htmx to swap a response with status 409, configure
the client to allow swaps for that status.

Use `render fragment PlanningPage model page;` to render the main content
of a Vernac-owned page. The compiler checks the same page reference and
model type as a full render. An error rule can render the fragment of a
Vernac page declared without a model.

Append `message key "planning.budget"` after an error rule's public code
and fallback text to resolve localized text through Spring's message source.
The configured literal text is used if no translation is available.

### Checking mixed Spring mappings and htmx swaps

In a Spring integration test, call `MvcRouteAudit.inspect(mapping, request)`
with the application's `RequestMappingHandlerMapping` and a representative
request. The audit evaluates the effective registrations, including registered
controller prefixes and Spring's method, parameter, header and media-type
conditions. A report lists matching handlers and the most specific handler
when Spring can distinguish them. Repeat the check for requests that matter
to the application. Spring still rejects duplicate registrations at startup.

The opt-in browser test uses Playwright Chromium and a local copy of htmx
2.x. Install Playwright and its Chromium browser, then run from the repository root.

```sh
mvn -pl vernac-maven-plugin -am \
  -Dtest=InboundMvcExecutionTest#browserSwapsGeneratedMvcSuccessAndConflictFragments \
  -Dsurefire.failIfNoSpecifiedTests=false \
  -Dvernac.htmx.script=/absolute/path/to/htmx.min.js test
```

The test submits a real browser form to the generated MVC fixture and checks
the DOM after htmx receives 200 and 409 responses.
