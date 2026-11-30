---
title: Serve a real page from your domain model
---
# Serve a real page from your domain model

A JSON endpoint is a useful boundary, but it is not the only way to deliver an
application. For a small product or an internal tool, a server-rendered page can
be a simpler, durable starting point: one application, ordinary HTML forms and no
JavaScript build pipeline.

The **0.5.0** MVC adapter connects those pages directly to Vernac
usecases. It generates the Spring controller and its scoped error handling; you
write the templates and the domain decisions. Use matching 0.5.0 compiler/runtime artifacts; older releases do not
support this syntax. The [Spring Boot wizard starter](spring-boot-starter.md) is the
ready-to-run version of this approach.

## Model the operation, then the page

This is a complete alternative model. Put it in
`src/main/vernac/example/notes/notes.vernac`; do not mix it into a namespace that
already defines these types.

```vernac
namespace example.notes;

id NoteId;
value NoteText(String) validates {
    require !(self string isBlank) else BlankNote.
    require (self string length) <= 120 else NoteTooLong.
};
value PageNumber(int) validates {
    require self intValue > 0 else InvalidPageNumber.
};
value NoteCard(NoteId, NoteText) list NoteCards;
aggregate Note[NoteId](NoteText) list Notes;

repository NoteRepository for Note {
    find offset Notes latest() order by createdAt desc, id asc counting;
}
usecase ReadNotes(PageNumber) returns counted offset NoteCards uses NoteRepository behavior {
    execute vernac {
        let page = noteRepository latestPage: (pageNumber intValue) size: 12.
        return page collect: [note | NoteCard noteId: (note id) noteText: (note noteText)] into: NoteCards.
    }
}
usecase AddNote(NoteText) returns NoteId uses NoteRepository behavior {
    execute vernac {
        let note = Note noteText: noteText.
        noteRepository save: note.
        return note id.
    }
}

adapter NoteWeb inbound mvc uses ReadNotes, AddNote {
    base "/notes";
    error view NoteProblem;

    board {
        GET "/";
        query int page default "1";
        execute readNotes { pageNumber <- query.page; }
        render NoteBoard model notes;
    }
    add {
        POST "/";
        form String text;
        execute addNote { noteText <- form.text; }
        redirect "/notes" message "Note added.";
        errors {
            when invalid request then redisplay board status 400
                "INVALID_FORM" "Send one note text and try again.";
            when validation then redisplay board status 422
                "INVALID_NOTE" "Write a meaningful note of up to 120 characters.";
        }
    }
    errors {
        when optimistic conflict then render NoteProblem status 409
            "NOTE_CHANGED" "Reload the page before trying again.";
    }
}

view NoteBoard(counted offset NoteCards notes) {
    page "Your notes" layout notesPage theme "/notes.css" {
        group section style board {
            copy h1 style title "Your notes";
            count notes style total;
            form submit NoteWeb.add style newNote {
                textField text label "One small thing worth remembering"
                    placeholder "Something to remember" maxLength 120;
                button "Add note" variant primary;
            }
            list notes as note style noteList {
                copy p style noteText note.noteText;
            } empty {
                text "No notes yet.";
            }
            pagination notes at "/notes" style pagination;
        }
    }
}

view NoteProblem() {
    page "Notes unavailable" {
        heading "Something went wrong";
        link "Back to your notes" to "/notes";
    }
}
```

The `uses` clause is identical to that of the JSON adapter. Wire inputs remain
ordinary scalars; `noteText <- form.text` uses the existing exact String-to-value
conversion and calls `NoteText.of(...)`. There is no implicit trimming or
normalization. Every write still passes through the usecase transaction and the
aggregate repository.

## Give the result a home

`render NoteBoard model notes;` binds the typed model to the declared view.

Put the stylesheet at `src/main/resources/static/notes.css`. Vernac emits the
Thymeleaf template, CSRF-enabled form and escaped model fields. Existing HTML
applications can still render a handwritten template using a quoted name.

The usecase returns a completed page of values, not a live database cursor. A
usecase with several Result fields can return the whole Result under one model
name; templates then access its components. There is no automatic field flattening.

`inputs` contains only declared, permitted raw path/query/form values, keyed by
binding group and local name. It never contains the entire request. Headers and
bindings marked sensitive are excluded. For example:

```vernac
sensitive form String? password;
```

That is a binding fragment for an endpoint that actually needs a password. It does
not add authentication to this notes application. Its value can reach the declared
usecase input but cannot appear in the generated public input model. Do not place
passwords in template values or exception messages yourself.

Defaults also work for non-optional form scalars. A checkbox can send `value="true"`
and declare `form boolean subscribed default "false";`. An absent checkbox then
means false. Empty supplied values are parsed as supplied, not replaced with the
default. Repeated scalar values are rejected rather than silently choosing one.

## Build a create, edit or filter form

A `form submit` targeting an MVC GET uses query bindings. A POST uses form bindings.
Path values work on either method. For a POST, `query origin <- ticket.origin;`
adds a typed query argument to the action. Give each required submitted binding a control.
A visible control supplies its label. Use `initial model.field` for edit data. On
redisplay a permitted submitted value takes precedence.

| Control | Declaration |
| --- | --- |
| Text or password | `textField title label "Title";` uses a text input. A sensitive POST binding uses a password input without an initial value. |
| Longer text | `textarea description label "Description" rows 8 initial ticket.description;` |
| Typed HTML inputs | `inputField date as date label "Due date";` also supports `email`, `tel`, `url`, `search`, `number`, `time` and `dateTime`. Match the endpoint's wire type. |
| Boolean | `checkbox archived label "Archived" initial ticket.archived;` requires a boolean binding with `default "false"`. |
| One of several values | `selectField` or `radioGroup` with declared choices or a typed option collection. |
| Several values | `multiSelect` and `checkboxGroup` use the same option syntax with a bounded repeated binding, for example `form many 30 UUID labelIds;`. |
| Context for the POST | `hiddenField origin initial ticket.origin;` uses a model path. Treat the submitted value as user input. |

```vernac
selectField owner label "Assignee" initial ticket.ownerId {
    options ticket.assignees value id label name;
}
radioGroup priority label "Priority" {
    option "NORMAL" label "Normal";
    option "URGENT" label "Urgent";
}
```

Use a matching wire scalar for option values and `String` for labels. Use an
optional binding with `blank absent` for a clearable UUID or other non-String
select. POST actions are generated through Thymeleaf and use the application's
Spring Security CSRF integration. Apply business validation and authorization
to every submitted value, including IDs shown as options.

For a return to the board or planning page, use a conditional named redirect.
Compare `query.origin` from the action URL or `form.origin` from a hidden control. Each branch may supply different path and query arguments. See
[successful responses](../contracts/inbound-mvc.md#successful-responses).

## Follow a failed submission

![Invalid form redisplay and successful redirect](../assets/diagrams/inbound-mvc.svg)

<details markdown="1">
<summary>Mermaid source</summary>

```mermaid
sequenceDiagram
    participant Browser
    participant MVC as Generated MVC adapter
    participant Write as AddNote
    participant Read as ReadNotes
    Browser->>MVC: POST text
    MVC->>MVC: Construct NoteText
    alt Invalid value or rejected operation
        MVC->>Read: Reload board with declared inputs/defaults
        Read-->>MVC: Current page model
        MVC-->>Browser: 422 HTML + allowed original inputs + safe message
    else Valid operation
        MVC->>Write: Execute and commit
        Write-->>MVC: NoteId
        MVC-->>Browser: 303 Location /notes
        Browser->>MVC: GET /notes
        MVC->>Read: Read page
        Read-->>MVC: Current page model
        MVC-->>Browser: 200 HTML
    end
```

</details>

A conversion failure may occur before the write usecase is invoked at all. A
usecase rejection ends its transaction before the page is loaded again. In either
case `redisplay board` calls the named GET page loader, **not** the failed POST.
The original permitted form values replace the loader's public `inputs` map.

If the loader needs a required path/query/header value, declare it on the POST too,
or provide an appropriate query default. The compiler rejects a loader it cannot
supply. A loader failure ends on the safe fallback error view with status 500;
there is no recursion or automatic retry. GET loaders must be designed for reading:
the compiler cannot prove arbitrary Java bodies free of side effects.

In 0.7.0, `redirect detail { id <- result; };` redirects to a named GET route
using the ID returned by the command. Use `id <- path.id` to return to the
same item. Use `BoardPages.detail` for a destination in another adapter,
bind its query parameters if needed, and add `htmx` for an `HX-Redirect` response.
See [successful responses](../contracts/inbound-mvc.md#successful-responses)
for the typed path contract.

A committed write is not undone if later redirect/view processing fails. The MVC
adapter does not invent distributed rollback or idempotency behavior.

## Separate the failure from its public explanation

Error selectors are shared with the [JSON HTTP error contract](../contracts/inbound-http.md).
Endpoint rules precede adapter rules, then safe defaults: transport errors 400,
domain validation/rejection 422, not found 404, optimistic conflict 409 and unknown
technical failure 500. Typed rejection codes retain their enum identity.

A remote technical failure can be made explicit without exposing its internals:

```vernac
when integration remote TIMEOUT then render "problem" status 503
    "DEPENDENCY_UNAVAILABLE" "A required service is temporarily unavailable.";
```

This is an error-rule fragment. Use it inside the endpoint or adapter `errors`
block, not at top level. The selected template receives a safe `error` value with
`code()` and `message()` plus permitted `inputs`. A minimal `problem.html` is:

```html
<!doctype html>
<html lang="en" xmlns:th="http://www.thymeleaf.org">
<head><meta charset="utf-8"><title>Unable to finish</title></head>
<body>
<h1 th:text="${error.code()}"></h1>
<p th:text="${error.message()}"></p>
<a th:href="@{/notes}">Back to notes</a>
</body>
</html>
```

The first version offers form-wide public messages. It does not guess a field name
from an arbitrary domain exception. Use escaped text/values; `th:utext` would bypass
escaping. Technical failures are logged, and underlying exceptions are not rendered
implicitly. A Java error handler can still supply the existing HTTP `Reply` contract
through `errors implemented by ...`; MVC renders it using the fallback error view.

Optional usecase results require an explicit absent template with status 404 or 410.
Redirects are static application-local targets; they never automatically append
model values. Template names are logical names, not redirect/forward expressions.

## Infrastructure stays explicit

Add `spring-boot-starter-web`, `spring-boot-starter-thymeleaf` and matching
`vernac-runtime-http` artifacts, plus the JDBC starter for this persistent example.
Configure authentication/CSRF in Spring Security; Vernac does not disable those
filters. Thymeleaf `th:action` integrates with Spring's form handling. The wizard
starter includes the tested security configuration and uses no JavaScript framework.

Prepare/review the initial migration and history before starting against PostgreSQL;
see [schema tooling](postgresql-migrations.md). MVC adapters can also be internal
entrypoints of explicitly activated modules. The host application supplies the view
engine and resources; use template prefixes such as `billing/invoices` to keep
module resources distinct.

LSP completion/navigation covers dependencies, form paths and `redisplay` loaders;
loader hover explains the retry boundary. Type/Java mapping navigation uses the
existing plugin integration. Inline mapping assignments retain Vernac debugger
locations. Editing and debugging Thymeleaf expressions remains framework tooling.

The first version supports GET/POST and URL-encoded scalar forms. Multipart uploads,
repeated collection fields, template fragments and automatic
field-level validation metadata remain explicit future work.

[All tutorials](index.md) · [Formal MVC contract](../contracts/inbound-mvc.md)

The 0.6.0 development branch also supports [declarative views](declarative-views.md)
with typed models and generated templates.


## Edit structured rows

Declare a value object and a list in the domain, bind a bounded group in the
POST endpoint, and list its columns in the view.

```vernac
value Line(String description, int quantity, String? note) list Lines;
```

```vernac
save {
    POST "/lines";
    form rows 20 Line lines;
    execute saveLines { lines <- form.lines; }
    redirect editPage;
    errors {
        when invalid request then redisplay editPage status 400 "INVALID_ROWS" "Check the rows.";
        when validation then redisplay editPage status 422 "INVALID_LINE" "Check the line values.";
    }
}
```

```vernac
form submit LinePages.save {
    rows lines label "Lines" {
        field description label "Description";
        field quantity label "Quantity";
        field note label "Note";
    }
    button "Save lines";
}
```

Add or remove rows in the generated editor. Use `initial draft.lines` after
the label to load a typed list on the initial GET. On redisplay, the submitted
rows take precedence over initial values. Malformed cells are marked individually.
A value-object validation failure that concerns a whole line appears at that row.
For nested fields, declare dotted column paths such as
`field address.city label "City";`. If `address` is optional, leave all its
cells blank to omit it. Filling one of its cells activates the group and
Vernac validates that group's required fields on submission.
The generated editor's add and remove buttons require browser JavaScript.

Use `rejectRowsWhere:` in a native usecase to reject every matching row in
one pass. The receiver is a required list parameter.

```vernac
usecase SaveLines(Lines lines) behavior {
    execute vernac {
        lines rejectRowsWhere: [line | (line quantity) > 100].
    }
}
```

Map the list directly from the form binding. A validation redisplay rule
shows its public message at every rejected row. Place validation before
commands or external calls in the usecase.

## Compose views and carry edit context

Components can declare `slot main;` or a fallback such as
`slot toolbar { text "Overview"; }`. Use `include Shell(ticket) { fill main { ... } }`
to supply content from the caller's view model. A boolean field can drive
`when ticket.editable is true { ... } otherwise { ... }`.

A named link targets a local MVC GET endpoint. Bind required path and query
arguments from the view model.

```vernac
link "Edit" to TicketPages.edit {
    path id <- ticket.ticketId.value;
    query filter <- ticket.filter;
}
```

`pagination board.tickets at TicketPages.board using after { ... }` supplies the
continuation or page number through the declared query binding. Additional path
and query bindings preserve scope and filters.

Declare a scalar form binding for submit intent, then use
`button "Save and close" send intent value "close";`. An endpoint-level
4xx redisplay rule can append `field title` to associate the safe message
with that control. To show several independent input errors on the same
form submission, declare an invalid-request redisplay rule:

```vernac
when invalid request then redisplay editPage status 400 "INVALID_INPUT" "Check the submitted fields.";
```

For example, an invalid number and an over-limit selection are shown next
to their respective controls. Valid inputs are kept and the usecase only runs
once all input checks pass. With a `when validation then redisplay ...` rule,
independent value-object constraints on directly mapped form fields are also
shown together. When a business rule relates several fields, associate a single
safe message with each participating control. For example, in an endpoint that
declares both date bindings and handles a typed rejection:

```vernac
when rejection BookingProblem.INVALID_DATE_RANGE then redisplay editPage
    status 422 "INVALID_DATE_RANGE" "The end date must follow the start date."
    field startsOn field endsOn;
```

Read an aggregate's `persistedVersion` in a native usecase and project it in a
value wrapping `long`. Submit it as a hidden edit token. The native
`repository byId: id expectedVersion: (revision longValue)` message checks
that token before modification. Generated JDBC saves still check for competing
writes after the load.
