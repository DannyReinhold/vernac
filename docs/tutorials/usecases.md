# One operation, one usecase

Put the operation in `src/main/vernac/tasks/describe.vernac`. Declare the result
and use `execute vernac` to build it from the input values.

```vernac
namespace tasks;

id TaskId;
value Title(String) validates {
    require !(self string isBlank) else BlankTitle.
};

usecase DescribeTask(TaskId, Title)
    returns (TaskId, Title)
behavior {
    execute vernac {
        return Result taskId: taskId title: title.
    }
}
```

Spring supplies the transaction interceptor. When your application invokes the
generated bean, the usecase starts or joins a REQUIRED transaction. For a runnable
setup with a configured transaction manager, use the
[Spring Boot project wizard](spring-boot-starter.md).

The input and result share the same `Title` type, so the title invariant is checked
on construction. Test the rule in `src/test/vernac/tasks/describe.vernac`.

```vernac-test
namespace tasks;

suite TitleRules {
    scenario rejectsBlankTitle {
        expect Title(" ") is invalid;
    }
}
```

For persistence-backed usecases, declare the repository with `uses`. Send
`byId:` to load an aggregate, send the domain command to it, and send `save:` to
persist the change. The [home page example](../index.md) shows all three steps
and publishes a domain event.

## Java extension

Use `execute implemented by custom.DescribeTaskImplementation;` when an operation
needs a Java implementation. The generated validation and transaction wrapper still
applies. See the [usecase contract](../contracts/usecases.md) for the exact static
signature, dependency access and optionality.
