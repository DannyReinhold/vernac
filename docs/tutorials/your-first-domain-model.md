---
title: Your first domain model
---
# Your first domain model

Start with `templates/vernac-basic`, or create a project using the Vernac IntelliJ
project wizard. The wizard sets Maven coordinates, the namespace and source paths
for you. Use JDK 25 for the build; the application targets Java 21.

The wizard selects matching artifacts. For a source checkout, install the
matching 0.8.0 candidate or 0.8.0-SNAPSHOT artifacts locally first.
Released compiler and runtime artifacts are downloaded from Maven Central.

## Build and explore

From the generated project directory, run `./mvnw clean test` on Linux/macOS or
`.\mvnw.cmd clean test` in Windows PowerShell. In an IntelliJ Maven run
configuration, enter `clean test`.

Open `src/main/vernac/org/example/tasks/tasks.vernac` (with the corresponding
namespace path if you chose another namespace):

```vernac
namespace org.example.tasks;

id TaskId;

value Title(String) validates {
    require !(self string isBlank) else BlankText.
};

value Status = PENDING | IN_PROGRESS | COMPLETED | CANCELLED;

aggregate Task[TaskId](Title title, mut Status) behavior {
    modify void complete() vernac {
        self status = Status COMPLETED.
    }
};
```

`Title` validates its value when created. `Task.create(title, status)` creates a
fresh identity. Only the status is mutable, and the behavior accesses it through
`self`. Generated classes live in `org.example.tasks.domain`.

Create `src/test/vernac/org/example/tasks/lifecycle.vernac` and run `clean test`.

```vernac-test
namespace org.example.tasks;

suite TaskLifecycle {
    scenario completesAnOpenTask {
        given task = Task(Title("Write a first task"), Status.PENDING);
        when task.complete();
        expect task.status equals Status.COMPLETED;
    }
    scenario rejectsBlankTitle {
        expect Title(" ") is invalid;
    }
}
```

## Add your own behavior

Add this method inside the existing `behavior` block:

```vernac
modify void start() vernac {
    self status = Status IN_PROGRESS.
}
```

Extend the scenario with `when task.start();` and
`expect task.status equals Status.IN_PROGRESS;` before completing the task. Think about whether completing an
already cancelled task should be allowed: the initial example deliberately has
no transition policy. Add a policy and tests as a further exercise.

No database, Docker container or running Spring application is needed here.
For persistence and migrations, continue with the tutorials linked from the
[tutorial index](index.md).

Next, [follow a delivery operation through the architecture](from-model-to-application.md).
The Task exercise taught the domain API; the next chapter connects it to transactions,
persistence, events and an external capability.
