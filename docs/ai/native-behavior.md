# Change a native behavior and scenario

Write behavior, validation and executable assertions in Vernac. A bare method
body uses Vernac statements. The method signature defines its generated JVM API. Use the keywords from the
declared method and its ordered argument names at native call sites.

For example, under `src/main/vernac/example/documents/`:

```vernac
namespace example.documents;

id DocumentId;
value DocumentTitle(String);

aggregate Document[DocumentId](mut DocumentTitle) validates {
    require self documentTitle string != "" else EmptyDocumentTitle.
} behavior {
    modify void renameTo(DocumentTitle title) {
        self documentTitle = title.
    }
};
```

Under `src/test/vernac/example/documents/`, use the same field paths and
comparison expressions in a scenario:

```vernac
namespace example.documents;

suite DocumentRules {
    scenario rejectsBlankRename {
        given document = Document(DocumentTitle("Minutes"));
        given title = DocumentTitle("Agenda");
        given blank = DocumentTitle("");
        when (document renameTo: title);
        when (document renameTo: blank) rejects EmptyDocumentTitle;
        expect (document documentTitle string == "Agenda");
    }
}
```

A typed unary chain such as `document documentTitle string` reads one property
at a time. `renameTo:` sends the method one argument. With multiple arguments,
the selector reads like `booking moveFrom: previous to: destination`.
Parenthesize a nested keyword call when it is an argument or operator operand.
Use the dedicated decimal rounding, date and typed collection operations when
the rule needs them. Consult the [calculation examples](../development/behavior-language-decision.md#calculation-coverage)
for exact operator and type spellings.

Run `vernac test --warm --scenario example.documents.DocumentRules.rejectsBlankRename`
from the application root. The scenario proves that a rejected modification
retains the previously accepted title. For a Spring usecase with fixtures, see
[test a usecase with a fixture bean](test-usecase-fixtures.md).

## Loops, local working values and private helpers

Use `[condition] whileTrue: [ ... ].` or `whileFalse:` for loops that reevaluate
a condition. Use `items do: [item | ... ].` to iterate a list, set or deque.
Declare a local with `let mut` when you need to reassign it. A native private helper
receives explicit arguments and is called with `helper method: value`.

```vernac
public String format(Labels labels) {
    let queue = Deque of: String.
    let seen = Map key: String value: boolean.
    let output = TextBuffer empty.
    labels do: [label |
        let text = label text.
        if !(seen includesKey: text) {
            seen at: text put: true.
            queue addLast: text.
        }
    ].
    queue do: [text | output append: (helper decorate: text). ].
    return output contents.
}
private String decorate(String text) {
    return "[" + text + "]".
}
```

This example assumes `value Label(String text) list Labels;` in the same model.
Working values live inside the behavior and their update messages are statements.
Use `match` with optional reads such as `queue first` or `seen at: text`.
Use `0L` for a `long` bound and `startsWith:` or `matches:` for a String
predicate. `matches:` requires a constant pattern and checks the whole string.

For all selectors and collection contracts, see
[Native behavior language](../development/behavior-language-decision.md).
For changes that need a regenerated JVM bridge, see
[Warm checks and incremental builds](../ai-tools-reference.md).

## Set or clear an optional field

Within a `modify` behavior, assign a value or an optional expression of the
field's element type. An optional expression preserves presence or absence.
Use `= absent.` to clear the field explicitly.

```vernac
modify void setDueDate(DueDate? date) {
    self dueDate = date.
}
modify void clearDueDate() {
    self dueDate = absent.
}
```

Here `dueDate` is declared as `mut DueDate?`. Use `match` to handle absence
explicitly before assigning an optional value to a required field. These
changes participate in the same invariant validation as other assignments.

## Change a contained entity

In an aggregate command, send a modifying message to a required child field or to a
local binding of the child. Entity lists and sets support lookup by their declared
ID type. Lookup returns an optional. Use `orReject:` with a rejection code to get the
entity or reject the command if the lookup misses.

```vernac
modify void changeDelivery(StopId id, Units units) {
    let selected = self stops by: id.
    let stop = selected orReject: StopNotOnTour.
    stop changeUnits: units.
}
```

State rules can read contained entity paths and bind entity elements in collection
queries. The expression below reads the staged units during final validation.

```vernac
require (self stops sumBy: [stop | stop units intValue]) <= 100 else TourCapacityExceeded.
```

A command can modify only entity types that occur in its aggregate's containment
graph. The runtime checks that the actual instance belongs to the active command.
Use the tour scenario in `examples/namespace-values` to exercise a missing stop, an
exceeded capacity and a retry on the same objects.


## Send messages from services and listeners

Send a keyword message to a dependency by its declared alias. The first
keyword is the method name and subsequent keywords are parameter names in
declaration order. Private helpers use the local receiver `helper`; pass
every input explicitly.

```vernac
value Title(String);
event Renamed(Title);
port TitleIndex { void store(Title title); }

synchronous listener UpdateIndex on Renamed uses TitleIndex index behavior {
    execute { index store: (helper checked: event title). }
    private Title checked(Title title) {
        require !(title string isBlank) else BlankTitle.
        return title.
    }
}
```

A deferred listener uses the same body syntax under `deferred listener`.
It runs through the delivery worker with the recorded event and its tenant
context. Listener bodies can read the typed `event` parameter and call
their declared services, ports and repositories.

## Query a collection in its own behavior

```vernac
value Count(int) list Counts behavior {
    public int total() { return self sumBy: [item | item intValue]. }
};
```
