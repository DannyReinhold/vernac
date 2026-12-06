# Upgrade an application from Vernac 0.8.0 to 0.9.0

## Use the Java 25 toolchain

Configure JDK 25 for Maven, CI, the IDE and the Vernac CLI. Check the JVM Maven
actually uses with `mvn -v`. Keep the Vernac Maven plugin, runtimes, CLI and IDE
integration on matching versions. Generated application code targets Java 25.

## Qualify inline Java

In 0.9.0, a bare executable body uses Vernac. Java bodies use
`java { ... }`, including `execute java { ... }` for a Java use case body.
A Java validation uses `require java (condition, "message");`. Native bodies
and rules, declarative assignments and external `implemented by` clauses can
keep their existing syntax.

A validation and methods with unmarked Java in 0.8.0, alongside an explicitly marked mapping:

```vernac-before
namespace upgrade.example;

value Label(String) validates {
    require (!self.string().isBlank(), "Label is required");
} behavior {
    public String trimmed() { return self.string().strip(); }
};

port Labels { Label read(); }
adapter ExternalLabels implements Labels {
    behavior {
        public Label read() { return Label.of("Ready"); }
    }
    mapping text: String <- Label { java { return source.string(); } }
}
```

The explicit Java form in 0.9.0:

```vernac
namespace upgrade.example;

value Label(String) validates {
    require java (!self.string().isBlank(), "Label is required");
} behavior {
    public String trimmed() java { return self.string().strip(); }
};

port Labels { Label read(); }
adapter ExternalLabels implements Labels {
    behavior {
        public Label read() java { return Label.of("Ready"); }
    }
    mapping text: String <- Label { java { return source.string(); } }
}
```

Run the 0.9.0 CLI from the application checkout. Pass main Vernac source roots,
including those of any owned modules. Scenario sources use a separate grammar.

```sh
vernac migrate-java-bodies --preview src/main/vernac
vernac migrate-java-bodies --apply src/main/vernac
vernac migrate-java-bodies --check src/main/vernac
```

From 1.0, migration roots may also contain scenario files. The migrator parses
these files and preserves their contents.

Preview reports the absolute path and both versions of every changed file as JSON.
Inspect the preview before applying. Apply recomputes the changes, checks for
intervening edits and replaces each changed file atomically. Use a clean working
tree and stop concurrent edits. If the batch stops partway through, inspect the
reported replacements and rerun. Check exits with status 1 for pending changes
or syntax diagnostics and status 0 once all input files are ready.

For a single file, send the candidate to a different path for review.

```sh
vernac migrate-java-bodies src/main/vernac/example/model.vernac > model.migrated.vernac
```

## Verify the application

Run the normal Maven build, then exercise the changed behavior and web flows.
For MVC templates using redisplayed form values, use the null-safe map lookup
`${inputs?.get('form.title')}`. See the [MVC input model contract](../contracts/inbound-mvc.md)
for key names and redisplay behavior. Keep the existing Flyway history and verify
persistent changes against a disposable database before deployment.

```sh
mvn clean verify
vernac check --warm
vernac test --warm --scenario <qualified-id>
```

Use the application's Maven wrapper if it has one. Run the affected scenarios
with their declared profile and verify framework wiring through the Maven
integration tests.
