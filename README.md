# Vernac

**Model your domain. Make its architecture executable.**

Vernac is an architecture language for Java applications built around Domain-Driven
Design. Describe values, identity, aggregate boundaries, application operations and
external capabilities in one coherent model. The compiler generates Java classes,
Spring transaction boundaries, JDBC repositories and outbound adapters that follow
those decisions.

Write business behavior, views and scenarios in Vernac. The compiler keeps the
model and its behavior typed and generates ordinary Java. Use Java extensions for
infrastructure and integrations that need handwritten implementation.

## Why the name Vernac?

Vernac takes its name from *vernacular language*, the everyday language
people use in a particular place or community. In Domain-Driven Design, that
idea shows up as the *ubiquitous language*: the vocabulary domain experts
and developers build together. Vernac brings that vocabulary into the code,
so the terms people use to discuss the work also appear in the software model.

## Clean architecture is useful before a project becomes large

Vernac makes Domain-Driven Design approachable for a solo developer, an internal
tool or a small SaaS as well as a larger application. Typed values, explicit
business operations and clear boundaries do not have to come with pages of
handwritten boilerplate. Start with one model and one useful operation; add
persistence, events and integrations when they solve a real problem.

New to DDD? [Learn the ideas with a task board](docs/tutorials/what-is-ddd.md), then
see [how little a small project needs](docs/tutorials/ddd-for-small-projects.md).
Prefer to start with a running product? The
[Spring Boot starter](docs/tutorials/spring-boot-starter.md) includes a browser UI,
PostgreSQL and migrations.

## One model, several architectural decisions

Imagine a delivery system. Completing a tour is a business operation, not just an
UPDATE. It needs a valid domain object, a transaction, persistence and an event:

```vernac
namespace example.dispatch;

id TourId;
value Title(String) validates {
    require !(self string isBlank) else BlankTitle.
};
value TourStatus = PLANNED | COMPLETED;
event TourCompleted(TourId);

aggregate Tour[TourId](Title, mut TourStatus) behavior {
    modify void complete() vernac {
        self tourStatus = TourStatus COMPLETED.
    }
} list Tours;

repository TourRepository for Tour {
    find Tours withStatus(TourStatus status)
        where tourStatus = :status order by title;
}

usecase CompleteTour(TourId) uses TourRepository tourRepository behavior {
    execute vernac {
        let tour = tourRepository byId: tourId.
        tour complete.
        tourRepository save: tour.
        events emit: (TourCompleted tourId: (tour id)).
    }
}
```

This model gives you:

- A validated, immutable Title and a typed TourId.
- A Tour with identity-based equality and explicitly mutable state.
- A declared collection and a type-checked query returning complete aggregates.
- A repository interface in the domain and a JDBC implementation outside it.
- A Spring usecase whose `execute` runs with REQUIRED transaction propagation.
- An immutable event occurrence. Add a synchronous or deferred listener to decide
  how another part of the application responds.

The example keeps transition policy deliberately small: a production application
must decide whether repeated completion is allowed. Events are emitted explicitly;
a field change does not invent an event, and a save does not publish one implicitly.

The same language expresses shared child entities, value collections, schema migration
candidates, domain services, outbound ports, transport DTOs, mappings and structured
integration failures. Each feature has an explicit contract rather than a hidden
framework convention.

## Start with a passing test

This branch describes the **Vernac 0.9.0 release candidate**. Use matching
compiler, runtime, CLI and IntelliJ plugin versions. A source build installs
the version configured in the root POM. For existing applications, see the
[0.8.0 to 0.9.0 upgrade guide](docs/maintainers/upgrading-0.8-to-0.9.md). See the [0.9.0 release notes](docs/maintainers/releases/0.9.0.md)
and [syntax and tool contract](docs/contracts/0.9.0/index.md). To test IntelliJ
and the CLI together, follow the [local candidate build](docs/tutorials/intellij-plugin.md#local-090-release-candidate).

Use JDK 25 and Maven 3.9.x (release automation pins 3.9.16). Generated application code targets Java 25.
From this repository, install the compiler and runtime, then try the minimal template:

```shell
mvn -pl vernac-maven-plugin -am clean install
mvn -f templates/vernac-basic/pom.xml clean test
```

Or create a project with the IntelliJ wizard. Its bundled language server provides
semantic diagnostics, completion and navigation; Java integration connects generated
APIs back to their Vernac declarations. Maven performs source generation.

- [Build your first domain model](docs/tutorials/your-first-domain-model.md)
- [See the architecture take shape](docs/tutorials/from-model-to-application.md)
- [Set up IntelliJ](docs/tutorials/intellij-plugin.md)
- [Create a real Spring Boot web application](docs/tutorials/spring-boot-starter.md) (UI, database and migrations)
- [Declare HTML pages and forms in Vernac](docs/tutorials/inbound-mvc.md) (declarative MVC adapters)
- [Choose an executable example](examples/README.md)

## Run the architecture

The [delivery walkthrough](examples/persistence-demo/README.md) exercises complete
aggregate graphs, optimistic locking, queries, Flyway migrations, synchronous and
durable event delivery, and REST/ACL integration. Runners verify expectations and
explain each outcome in the log. The HTTP walkthrough uses a local fixture and needs
no external account; persistence and event tests use PostgreSQL.

```shell
mvn -pl vernac-maven-plugin,vernac-jdbc-spring-boot-starter,vernac-runtime-http -am clean install
mvn -f examples/persistence-demo/pom.xml clean test -Dtest=PortDemoTest
```

## Work with AI coding agents

Vernac gives coding agents direct access to a typed domain model. With the
0.9.0 CLI or MCP, an agent can find a usecase, follow its relationships to views
and scenarios, and verify one change in a warm workspace. Native keyword
messages express business behavior, validation and scenario predicates using
the same domain vocabulary.

Start with the [AI quick reference](docs/ai-language-reference.md) and one
scoped task. The [agent setup guide](docs/ai/work-with-agents.md) lists what to
put in context and includes a prompt for Pi and MCP clients.

[What's new in Vernac 0.9.0](docs/maintainers/releases/0.9.0.md)

## Explore the language

[Documentation website](https://vernac.org) · [Tutorials](docs/tutorials/index.md) ·
[Language reference](docs/language-reference.md) · [Specification and contracts](docs/specification/index.md) ·
[FAQ](docs/faq/index.md)

Generated modifications stage writes until validation succeeds. Database transactions
and external calls have their own lifecycles. Migration candidates require
application-owner review.

## Develop Vernac

The repository contains the compiler, Maven plugin, runtime modules for core/JDBC/JSON/HTTP,
and IntelliJ/LSP tooling. See [contributor documentation](docs/development/index.md)
and the [0.7.0 development plan](docs/development/release-0.7.0.md).
The compiler also generates HTTP inbound adapters around usecases;
see [the tutorial](docs/tutorials/inbound-http.md). The development CLI exposes model
inspection, diagnostics and scenarios through MCP. Ordinary Java/Spring entry points
continue to work alongside generated ones.

Apache License 2.0. See [LICENSE](LICENSE).

[Legal notice / Impressum](docs/impressum.md) · [Privacy](docs/privacy.md)

## Explore the interactive showcase

[**Vernac Dispatch**](examples/dispatch/README.md) is an interactive delivery-planning
application: move stops, enforce capacity, dispatch tours and observe durable event
delivery through a generated REST adapter. It runs locally with PostgreSQL and a
carrier simulator.


## Reuse architecture across applications

Publish a Vernac capability as a versioned Maven module. Export its public domain
contracts, keep implementation helpers internal, and consume the compiled JAR without
copying or regenerating its definitions. Applications explicitly select providers and
activate usecases, listeners or HTTP entrypoints; required modules activate transitively.

The [module lifecycle tutorial](docs/tutorials/type-modules.md) follows values from
publication through consumption and schema evolution. The
[persistent module application](examples/persistent-modules/README.md) demonstrates
Billing, Receipts, durable events, an HTTP API and independent migration histories.
Migration candidates remain subject to application-owner review and testing.


The [ubiquitous-language tutorial](docs/tutorials/ubiquitous-language.md) shows how
to keep domain meanings beside model definitions. Namespaced terms appear in type hover,
travel with exported module types and produce readable/machine-readable glossaries.

[See the architecture as a diagram](docs/tutorials/domain-diagrams.md): export a namespace
from Maven or open its diagram directly from IntelliJ.


## Debug the business rule, in its source

With matching compiler and plugin versions, put a breakpoint inside an inline
Java behavior in Vernac and inspect the live JVM state without first finding its generated Java
implementation. Step through the rule, inspect `self` and locals, evaluate Java
expressions and use conditional breakpoints.

The [debugging walkthrough](docs/tutorials/debugging.md) takes you through a
small runnable example, including private helpers, handwritten Java transitions
and logpoints. It explains the current coverage and limits. Use matching release or source-checkout artifacts.

## Contributing and reporting problems

See [CONTRIBUTING.md](CONTRIBUTING.md) for contributor and maintainer documentation,
build checks and reporting guidance. Participation follows the
[Code of Conduct](CODE_OF_CONDUCT.md). Report vulnerabilities privately according
to the [security policy](SECURITY.md).
