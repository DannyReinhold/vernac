# Vernac 1.0.0 syntax quick reference

Use the grammar of the surrounding block. Bare executable bodies use Vernac.
Java is explicit, and scenarios have their own grammar.

| Task | Native Vernac | Explicit Java |
| --- | --- | --- |
| Execute a use case | `execute { ... }` | `execute java { ... }` |
| Construct a task | `Task title: title status: (Status PENDING)` | `Task.create(title, Status.PENDING)` |
| Save it | `tasks save: task.` | `self.tasks().save(task);` |
| Return its ID | `return task id.` | `return task.id();` |
| Declare a value rule inside `validates { ... }` | `require !(self string isBlank) else BlankTitle.` | `require java (!self.string().isBlank(), "Blank title");` |

A native `require ... else Code.` also works inside a native executable body,
where it rejects the current operation. Use `validates` for declaration rules.
Put an aggregate's `list Tasks` after the aggregate's closing behavior brace.
Inside a scenario, `given task = Task(Title("Read"), Status.PENDING);` is valid
fixture syntax. That form belongs to the scenario grammar.

## Complete model with both dialects

```vernac
namespace ai.syntax;

id TaskId;
value Title(String) validates {
    require !(self string isBlank) else BlankTitle.
};
value Label(String) validates {
    require java (!self.string().isBlank(), "Blank label");
};
value Status = PENDING | COMPLETED;

aggregate Task[TaskId](Title, mut Status) behavior {
    modify void complete() {
        self status = Status COMPLETED.
    }
} list Tasks;

repository TaskRepository for Task {}

usecase CreateTask(Title) returns TaskId uses TaskRepository tasks behavior {
    execute {
        let task = Task title: title status: (Status PENDING).
        tasks save: task.
        return task id.
    }
}

usecase CreateTaskFromJava(Title) returns TaskId uses TaskRepository tasks behavior {
    execute java {
        var task = Task.create(title, Status.PENDING);
        self.tasks().save(task);
        return task.id();
    }
}
```

Save the scenario below as `src/test/vernac/ai/syntax/flows.vernac`. Select it
by the declared ID `ai.syntax.TaskCases.completesTask`.

```vernac-test
namespace ai.syntax;
suite TaskCases {
    scenario completesTask {
        given task = Task(Title("Read"), Status.PENDING);
        when task.complete();
        expect (task status == Status COMPLETED);
    }
}
```

[Start with a runnable model and scenario](start-model.md) ·
[Tool output and scenario verification](../ai-tools-reference.md#verify-scenario-results-in-a-harness)
