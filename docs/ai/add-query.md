# Add a repository query

The repository already loads tasks by ID. Add a search for a state, ordered by title. `Tasks`
is the collection declared on the aggregate. The parameter `:state` binds the typed method
argument. The two added lines belong inside the repository declaration.

`src/main/vernac/guide/search/tasks.vernac`

```diff
 namespace guide.search;
 id TaskId;
 value Title(String);
 value TaskState = OPEN | DONE;
 aggregate Task[TaskId](Title, TaskState) list Tasks;
 repository TaskRepository for Task {
+    find Tasks withState(TaskState state)
+        where taskState = :state order by title;
 }
```

If the caller needs a board with numbered pages, declare a counted offset query.
This version uses a no-argument query and fetches page one natively.

```vernac
repository TaskRepository for Task {
    find offset Tasks latest() order by createdAt desc, id asc counting;
}

usecase FirstTaskPage() returns counted offset Tasks uses TaskRepository behavior {
    execute vernac {
        return taskRepository latestPage: 1 size: 12.
    }
}
```

Use the existing aggregate and collection declarations. In a configured project,
`./mvnw compile` checks the query and usecase against the same type model.

For a persistence acceptance case, save two open tasks with different titles and one done task
in a disposable PostgreSQL database. The query must return the two open tasks in title order.
[Repository query rules](../contracts/repository-queries.md)


## Filter and order by a referenced aggregate

Given two persisted global aggregates or two tenant aggregates, declare
`TourId tour references Tour` on `Booking` and add this query to
`BookingRepository`:

```vernac
find offset Bookings byTourTitle(Title? title)
    where tour.title = :title when present
    order by tour.title asc, id counting;
```

`Tour.title` and the parameter have the same nominal type. When the title is
absent, the sort still applies. Put the source root's `id` last for stable
pagination. A cursor sort can use a related field when both the reference and
the field are required.


## Select report values

Use a value list for a SQL report. Put selection paths in the report value's
field order and keep the same type at each position.

```vernac
value BookingCard(BookingId booking, Title tourTitle) list BookingCards;

// Inside BookingRepository:
find offset BookingCards byLabel(Title label)
    select id, tour.title where label = :label
    order by tour.title, id counting;
```

The page contains report values. Use optional report fields for nullable paths.
Call the query from native behavior with `byLabelPage: 1 size: 20 label: label`.
For a cursor report, use `find cursor`, omit `counting`, and call
`byLabelAfter: after size: 20 label: label`.
