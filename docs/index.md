---
title: Architecture, expressed.
---
<p><img src="assets/brand/vernac-logo-light.svg" alt="Vernac" width="420"></p>

# Architecture, expressed.

**Vernac is a Domain‑Driven Architecture Language.  
It turns your domain model into a working Java application.**

Modern systems grow fast — and architecture often decays just as fast.  
Domain logic spreads across layers, persistence leaks into business code, REST DTOs
creep into aggregates, and events become an afterthought.

Vernac addresses this by making architecture explicit.

It describes IDs, values, aggregates, behavior, usecases, events, ports, adapters,
repositories, persistence and integration in one language — then generates clean Java
and Spring infrastructure without hidden framework magic.

---

## Why the name Vernac?

Vernac takes its name from *vernacular language*, the everyday language
people use in a particular place or community. In Domain-Driven Design, that
idea shows up as the *ubiquitous language*: the vocabulary domain experts
and developers build together. Vernac brings that vocabulary into the code,
so the terms people use to discuss the work also appear in the software model.

## Small project. Clear domain. Less boilerplate.

You do not need a large team or microservices to benefit from Domain-Driven Design.
A task board, booking tool or small SaaS deserves meaningful names, valid values
and business rules that are easy to find. Vernac generates the repeated Java
structure so those choices remain affordable from the first useful operation.

Start small. You do not have to introduce every layer, event or integration on day
one. [Learn what DDD means](tutorials/what-is-ddd.md), explore
[DDD for a small project](tutorials/ddd-for-small-projects.md), or create a
[working Spring Boot application](tutorials/spring-boot-starter.md).

## Where would you like to start?

Open the [documentation map](documentation-map.md) for a guide by goal: first model,
working application, persistence, integration, modules, IDE tooling or contributing.
The [tutorial path](tutorials/index.md) builds the concepts step by step; the
[language reference](language-reference.md) helps while writing code.

---

## Why Vernac?

- Architecture stays consistent as your system grows
- Domain rules remain visible and enforceable
- Usecases are transactional and explicit
- Persistence is predictable and reviewable
- Events are durable and coordinated
- Integration is typed and controlled
- Java implementations remain ordinary and testable

Vernac is designed for applications where correctness, clarity and maintainability
matter, whether they begin as a small tool or grow into a long-lived system.

---

## The architecture at a glance

<p>
<img src="assets/vernac-architecture.svg"
     alt="Vernac architecture diagram"
    >
</p>

**Domain → Usecases → Repositories → Persistence**  
**Usecases → Ports → Adapters**  
**Usecases / Adapters → Events**

One language connects all of them.

---

## Change the model and verify it with an AI assistant

An assistant can use MCP or the CLI to inspect the project's model and vocabulary,
including dependencies and domain rules. The development daemon keeps that view
current, checks proposed changes and selects the affected Vernac scenarios. Review
the change in Git and run the full suite before merging. See the
[model inspection guide](ai/inspect-model.md) and [Vernac 0.7.0 tooling](development/release-0.7.0.md).

![AI assistant inspects the model, proposes a source change and receives daemon diagnostics and test results](assets/ai-development-loop.svg)

## Aggregate invariants in Vernac 0.8.0

The release branch checks the proposed aggregate graph at the end of a domain
command. If a contained entity or the root violates an invariant, the existing
state, containment edges and pending domain events are preserved. The
[invariant contract](contracts/entities-and-aggregates.md) explains the guarantee
and its persistence boundary.

![Candidate changes are validated across the aggregate before publishing or discarding the draft](assets/aggregate-command.svg)

## A complete operation, expressed

A domain model like this one ![Tour Domain Model](assets/dispatch-domain-model.svg) can be expressed in Vernac like
this:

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

Follow `CompleteTour`: load a complete aggregate, invoke domain behavior, save under
optimistic locking, and publish a fact inside the usecase transaction. A listener
chooses synchronous participation or durable deferred handling.

![CompleteTour transaction and event sequence](assets/dispatch-complete-tour.svg)

---

## Designed for AI‑assisted development

Vernac gives AI coding agents direct access to the domain model. An agent can ask
which usecase changes an aggregate, which permission protects it, and which
scenarios refer to it. The CLI and MCP return typed answers and source locations
so the model can work with a few declarations at a time. Native keyword messages
keep the same domain words in business behavior, validation and tests.

Give the agent the [AI quick reference](ai-language-reference.md), name one change
and ask it to run the relevant scenario in the warm workspace. The
[agent guide](ai/work-with-agents.md) includes a copyable prompt and covers both
shell-only agents such as Pi and MCP clients.

---

## Choose your next step

| Your goal                                                | Start here                           |
|----------------------------------------------------------|--------------------------------------|
| Understand DDD without prior experience | [What is DDD?](tutorials/what-is-ddd.md) |
| Keep a small project simple | [DDD for small projects](tutorials/ddd-for-small-projects.md) |
| Get a model compiling in minutes                         | [Your first model](tutorials/your-first-domain-model.md) |
| Start with a working UI and database | [Spring Boot starter](tutorials/spring-boot-starter.md) |
| Use the editor and project wizard                        | [IntelliJ setup](tutorials/intellij-plugin.md)         |
| See persistence, events and external calls work together | [Database walkthrough](tutorials/database-persistence.md)    |
| Find exact syntax                                        | [Language reference](language-reference.md)                |
| Understand guarantees and limits                         | [Specification](specification/index.md)               |
| Solve a common problem                                   | [FAQ](faq/index.md)                         |

---

## Version and prerequisites

These pages describe **Vernac 0.7.0**. Use matching compiler, runtime, CLI and
IntelliJ artifacts. Source checkouts default to **0.7.0-SNAPSHOT**.
See the [0.7.0 release notes](maintainers/releases/0.7.0.md) for installation and upgrade details.
Use JDK 25 to build the repository; generated applications target Java 21.  
Persistence examples use PostgreSQL 17.

The tutorials start without a database and gradually add architecture.  
The example guide contains build commands and separates database‑free tests from PostgreSQL checks.

Vernac is under active development. Migration review, external‑call idempotency and
business invariants remain application responsibilities.

---

## Explore a complete application

**Vernac Dispatch** puts the delivery story on screen.  
Balance tour capacity, release a plan and follow a durable event through a simulated
carrier outage and retry.

Generated HTTP endpoints and handwritten Java adapters connect the browser to
Vernac usecases. Business decisions stay in the domain.

[Run the Dispatch showcase](tutorials/dispatch.md).

---

[GitHub](https://github.com/DannyReinhold/vernac) ·  
[Contributing](development/index.md) ·  
[Apache License 2.0](https://www.apache.org/licenses/LICENSE-2.0) ·  
[Impressum](impressum.md) ·  
[Privacy](privacy.md)


## Reuse architecture across applications

Publish a Vernac capability as a versioned Maven module. Export its public domain
contracts, keep implementation helpers internal, and consume the compiled JAR without
copying or regenerating its definitions. Applications explicitly select providers and
activate usecases, listeners or HTTP entrypoints; required modules activate transitively.

The [module lifecycle tutorial](tutorials/type-modules.md) follows values from
publication through consumption and schema evolution. The
[persistent module application](https://github.com/DannyReinhold/vernac/blob/main/examples/persistent-modules/README.md) demonstrates
Billing, Receipts, durable events, an HTTP API and independent migration histories.
Migration candidates remain subject to application-owner review and testing.


The [ubiquitous-language tutorial](tutorials/ubiquitous-language.md) shows how
to keep domain meanings beside model definitions. Namespaced terms appear in type hover,
travel with exported module types and produce readable/machine-readable glossaries.

[See the architecture as a diagram](tutorials/domain-diagrams.md): export a namespace
from Maven or open its diagram directly from IntelliJ.


## Debug the business rule, in its source

With matching compiler and plugin versions, put a breakpoint inside an inline
Java behavior in Vernac and inspect the live JVM state without first finding its generated Java
implementation. Step through the rule, inspect `self` and locals, evaluate Java
expressions and use conditional breakpoints.

The [debugging walkthrough](tutorials/debugging.md) takes you through a
small runnable example, including private helpers, handwritten Java transitions
and logpoints. It explains the current coverage and limits. Use matching release or source-checkout artifacts.

### Server-rendered applications

The [Spring Boot starter](tutorials/spring-boot-starter.md) now declares its HTML
pages and forms in Vernac. Learn how [inbound MVC adapters](tutorials/inbound-mvc.md)
connect typed usecases to Thymeleaf views, preserve permitted form inputs after
validation errors and generate the controller and scoped error handling.
