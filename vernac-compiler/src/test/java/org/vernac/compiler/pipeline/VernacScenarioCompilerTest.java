// Copyright 2026 Danny Reinhold
// SPDX-License-Identifier: Apache-2.0
package org.vernac.compiler.pipeline;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.vernac.compiler.analyzer.SemanticValidationException;
import org.vernac.compiler.format.VernacFormatter;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class VernacScenarioCompilerTest {
    @TempDir Path project;
    private final VernacScenarioCompiler compiler = new VernacScenarioCompiler();
    private static final String SCENARIO = """
            namespace example.tests;
            import example.domain.*;
            suite Tasks {
                scenario completes {
                    given task = Task(Title("Try Vernac"), Status.OPEN);
                    given originalId = task.id;
                    when task.complete();
                    expect task.id equals originalId;
                    expect task.status equals Status.DONE;
                    expect task.title.string equals "Try Vernac";
                }
            }
            """;

    @Test
    void generatesHeaderAndTypedRedirectAssertionsAfterMvcRequests() throws IOException {
        var mainRoot = project.resolve("src/main/vernac");
        var source = Files.createDirectories(mainRoot.resolve("example")).resolve("page.vernac");
        Files.writeString(source, """
                namespace example;
                id ItemId;
                usecase Show(ItemId) behavior { execute java {} }
                adapter Pages inbound mvc uses Show {
                    error view "problem";
                    home { GET "/"; render "home"; }
                    detail { GET "/{id}"; path UUID id; execute show { itemId <- path.id; } render "detail"; }
                    submit { POST "/{id}"; path UUID id; form many 3 String labels;
                        execute show { itemId <- path.id; }
                        redirect detail { id <- path.id; }; }
                }
                """);
        var main = new VernacCompiler().analyzeProject(mainRoot);
        var tests = Files.createDirectories(project.resolve("src/test/vernac/example"));
        var scenario = Files.writeString(tests.resolve("page.vernac"), """
                namespace example;
                suite Page profile mvc using example.Fixtures {
                    scenario reads {
                        when request Pages.home();
                        expect status 302;
                        expect header "Location" equals "/other";
                        given id = ItemId();
                        when request Pages.submit(id = id, labels = ["one", "two"]);
                        expect redirect to Pages.detail(id = id);
                    }
                }
                """);
        var output = project.resolve("target/generated-test-sources/vernac");
        assertEquals(1, compiler.generate(project.resolve("src/test/vernac"), java.util.List.of(scenario), main, output));
        String generated = Files.readString(output.resolve("org/vernac/generated/VernacScenariosTest.java"));
        assertTrue(generated.contains("getHeader(\"Location\")"), generated);
        assertTrue(generated.contains("fixture$id.asString()"), generated);
        assertTrue(generated.contains(".formField(\"labels\", String.valueOf(\"one\"), String.valueOf(\"two\"))"), generated);
        String draft = "namespace example; suite Page profile mvc using example.Fixtures { scenario reads { "
                + "expect redirect to Pages.";
        var targets = compiler.complete("page.vernac", draft, draft.length(), main).candidates();
        assertTrue(targets.contains("Pages.detail"), targets.toString());
        assertFalse(targets.contains("Pages.submit"), targets.toString());
    }

    @Test
    void reportsDirectReferencesPerScenarioWithoutMixingCases() throws IOException {
        var text = SCENARIO.replace("scenario completes {",
                "scenario independent { expect true equals true; } scenario completes {");
        var main = mainModel();
        var inventory = compiler.inspect(java.util.Map.of("tasks.vernac", text), main);
        assertEquals(java.util.List.of("example.tests.Tasks.independent", "example.tests.Tasks.completes"),
                inventory.stream().map(VernacScenarioCompiler.ScenarioReferences::id).toList());
        assertTrue(inventory.getFirst().directReferences().isEmpty());
        var task = inventory.getLast();
        assertEquals("domain", task.profile());
        assertEquals("tasks.vernac", task.location().sourceName());
        assertTrue(task.directReferences().stream()
                .anyMatch(reference -> reference.declaration().sourceName().endsWith("tasks.vernac")));
    }

    @Test
    void emitsOnlyRequestedScenariosAndRejectsUnknownIds() throws IOException {
        var main = mainModel();
        var root = Files.createDirectories(project.resolve("src/test/vernac"));
        var source = Files.writeString(root.resolve("tasks.vernac"),
                SCENARIO.replace("scenario completes {", "scenario other { expect true equals true; } scenario completes {"));
        var output = project.resolve("target/generated-test-sources/vernac");
        var bridge = output.resolve("org/vernac/generated/VernacScenariosTest.java");
        var ids = java.util.Set.of("example.tests.Tasks.completes");
        assertEquals(2, compiler.generate(root, java.util.List.of(source), main, output));
        assertEquals(1, compiler.generateSelected(root, java.util.List.of(source), main, output, null, ids));
        assertFalse(Files.readString(bridge).contains("Tasks.other"));
        assertThrows(SemanticValidationException.class,
                () -> compiler.generateSelected(root, java.util.List.of(source), main, output, "mvc", ids));
        assertThrows(SemanticValidationException.class,
                () -> compiler.generateSelected(root, java.util.List.of(source), main, output, null,
                        java.util.Set.of("example.tests.Tasks.missing")));
    }

    @Test
    void generatesNamedTestsAgainstMainDeclarationsAndRetiresDeletedCases() throws IOException {
        var main = mainModel();
        var tests = Files.createDirectories(project.resolve("src/test/vernac/example/tests"));
        var source = Files.writeString(tests.resolve("tasks.vernac"), SCENARIO);
        var root = project.resolve("src/test/vernac");
        var output = project.resolve("target/generated-test-sources/vernac");
        var bridge = output.resolve("org/vernac/generated/VernacScenariosTest.java");

        assertEquals(1, compiler.generate(root, compiler.discover(root), main, output));
        var java = Files.readString(bridge);
        assertTrue(java.contains("example.tests.Tasks.completes"), java);
        assertTrue(java.contains("fixture$task.complete()"), java);
        assertTrue(java.contains("src/test/vernac/example/tests/tasks.vernac:9:"), java);

        Files.delete(source);
        assertEquals(0, compiler.generate(root, compiler.discover(root), main, output));
        assertFalse(Files.readString(bridge).contains("completes"));
    }

    @Test
    void compilesTypedExpressionAssertionsAlongsideExistingAssertions() throws IOException {
        var main = mainModel();
        var root = Files.createDirectories(project.resolve("src/test/vernac"));
        var source = root.resolve("tasks.vernac");
        var output = project.resolve("target/generated-test-sources/vernac");
        var scenario = SCENARIO.replace("expect task.status equals Status.DONE;",
                "expect (task status == Status DONE && 2 * 3 + 1 >= 7);");
        Files.writeString(source, scenario);

        assertEquals(1, compiler.generate(root, compiler.discover(root), main, output));
        var java = Files.readString(output.resolve("org/vernac/generated/VernacScenariosTest.java"));
        assertTrue(java.contains("Objects.equals(fixture$task.status(), example.domain.domain.Status.DONE)"), java);
        assertTrue(java.contains("((2 * 3) + 1) >= 7"), java);

        Files.writeString(source, scenario.replace("Status DONE", "\"DONE\""));
        assertDiagnostic(root, output, main, "tasks.vernac:9:", "Expected example.domain.Status, got java.lang.String");
        Files.writeString(source, scenario.replace("task status == Status DONE && 2 * 3 + 1 >= 7", "task status"));
        assertDiagnostic(root, output, main, "tasks.vernac:9:", "Expected boolean, got example.domain.Status");
    }

    @Test
    void matchesOptionalValuesAndChecksBothBranchTypes() throws IOException {
        var main = mainModel();
        var root = Files.createDirectories(project.resolve("src/test/vernac"));
        var source = root.resolve("tasks.vernac");
        var output = project.resolve("target/generated-test-sources/vernac");
        var scenario = SCENARIO.replace("expect task.status equals Status.DONE;", """
                when result = task.maybeTitle();
                expect (match result {
                    present title => title string == "Try Vernac"
                    absent => false
                });
                """);
        Files.writeString(source, scenario);

        assertEquals(1, compiler.generate(root, compiler.discover(root), main, output));
        var java = Files.readString(output.resolve("org/vernac/generated/VernacScenariosTest.java"));
        assertTrue(java.contains("fixture$result.map(fixture$title ->"), java);
        assertTrue(java.contains(".orElseGet(() -> false)"), java);

        Files.writeString(source, scenario.replace("absent => false", "absent => 0"));
        assertDiagnostic(root, output, main, "tasks.vernac:12:", "Expected boolean, got int");
        Files.writeString(source, scenario.replace("match result", "match task"));
        assertDiagnostic(root, output, main, "tasks.vernac:10:", "Match requires an optional value");
    }

    @Test
    void linksKeywordSelectorsAndRestrictsModificationToWhen() throws IOException {
        var main = mainModel();
        var root = Files.createDirectories(project.resolve("src/test/vernac"));
        var source = root.resolve("tasks.vernac");
        var output = project.resolve("target/generated-test-sources/vernac");
        var scenario = SCENARIO.replace("when task.complete();", "when (task changeFrom: Status OPEN to: Status DONE);");
        Files.writeString(source, scenario);

        assertEquals(1, compiler.generate(root, compiler.discover(root), main, output));
        var java = Files.readString(output.resolve("org/vernac/generated/VernacScenariosTest.java"));
        assertTrue(java.contains("fixture$task.changeFrom(example.domain.domain.Status.OPEN, example.domain.domain.Status.DONE)"), java);
        Files.writeString(source, scenario.replace("when (task changeFrom", "expect (task changeFrom"));
        assertDiagnostic(root, output, main, "tasks.vernac:7:", "accessible behavior for selector 'changeFrom:to:'");
        Files.writeString(source, scenario.replace("Status DONE);", "Status DONE) rejects InvalidChange;"));
        assertEquals(1, compiler.generate(root, compiler.discover(root), main, output));
        assertTrue(Files.readString(output.resolve("org/vernac/generated/VernacScenariosTest.java"))
                .contains("assertEquals(\"InvalidChange\", Assertions.assertThrows(NativeValidation.Rejection.class"));
        Files.writeString(source, scenario.replace("to:", "destination:"));
        assertDiagnostic(root, output, main, "tasks.vernac:7:", "accessible behavior for selector 'changeFrom:destination:'");
    }

    @Test
    void diagnosesWrongTypesUnknownBehaviorsAndDuplicateCasesAtTheirSource() throws IOException {
        var main = mainModel();
        var root = Files.createDirectories(project.resolve("src/test/vernac"));
        var source = root.resolve("tasks.vernac");
        var output = project.resolve("target/generated-test-sources/vernac");

        Files.writeString(source, SCENARIO.replace("equals Status.DONE", "equals \"DONE\""));
        assertDiagnostic(root, output, main, "tasks.vernac:9:", "Expected example.domain.Status, got java.lang.String");
        Files.writeString(source, SCENARIO.replace("task.complete()", "task.finish()"));
        assertDiagnostic(root, output, main, "tasks.vernac:7:", "Unknown public behavior 'finish'");
        Files.writeString(source, SCENARIO.replace("scenario completes {",
                "scenario completes { expect true equals true; }\n    scenario completes {"));
        assertDiagnostic(root, output, main, "tasks.vernac:5:", "Duplicate scenario");
        assertFalse(Files.exists(output));
    }

    @Test
    void bindsBehaviorResultsAndChecksDomainValidation() throws IOException {
        var main = mainModel();
        var root = Files.createDirectories(project.resolve("src/test/vernac"));
        var source = root.resolve("tasks.vernac");
        var output = project.resolve("target/generated-test-sources/vernac");
        Files.writeString(source, SCENARIO.replace("when task.complete();", """
                when task.complete();
                when current = task.currentStatus();
                expect current equals Status.DONE;
                expect Title(" ") is invalid;
                """));
        assertEquals(1, compiler.generate(root, compiler.discover(root), main, output));
        var bridge = Files.readString(output.resolve("org/vernac/generated/VernacScenariosTest.java"));
        assertTrue(bridge.contains("var fixture$current = fixture$task.currentStatus()"), bridge);
        assertTrue(bridge.contains("assertThrows(DomainValidationException.class"), bridge);

        Files.writeString(source, SCENARIO.replace("when task.complete();", "when result = task.complete();"));
        assertDiagnostic(root, output, main, "tasks.vernac:7:", "does not return a value");
    }

    @Test
    void completesFieldsAndUsecasesBeforeTheStatementIsFinished() throws IOException {
        var main = mainModel();
        String prefix = """
                namespace example.tests;
                import example.domain.*;
                suite Tasks using example.tests.Configuration {
                    scenario opens {
                        given task = Task(Title("Try Vernac"), Status.OPEN);
                """;
        String fields = prefix + "expect task.st";
        var field = compiler.complete("draft.vernac", fields, fields.length(), main);
        assertEquals(java.util.List.of("task.status"), field.candidates());
        assertEquals("task.st", fields.substring(field.start()));
        String usecases = prefix + "when result = invoke Cur";
        assertEquals(java.util.List.of("CurrentStatus"),
                compiler.complete("draft.vernac", usecases, usecases.length(), main).candidates());
    }

    @Test
    void profileSelectionRejectsAnEmptyRunAndRetiresPreviouslySelectedMethods() throws IOException {
        var main = mainModel();
        var root = Files.createDirectories(project.resolve("src/test/vernac"));
        var source = root.resolve("tasks.vernac");
        var output = project.resolve("target/generated-test-sources/vernac");
        Files.writeString(source, SCENARIO + """
                suite Persistence profile postgres using example.tests.Configuration {
                    scenario committed { expect true equals true; }
                }
                """);
        assertEquals(1, compiler.generate(root, compiler.discover(root), main, output));
        var bridge = output.resolve("org/vernac/generated/VernacScenariosTest.java");
        assertFalse(Files.readString(bridge).contains("committed"));
        assertEquals(1, compiler.generate(root, compiler.discover(root), main, output, "postgres"));
        assertTrue(Files.readString(bridge).contains("committed"));
        assertFalse(Files.readString(bridge).contains("completes"));
        var failure = assertThrows(SemanticValidationException.class,
                () -> compiler.generate(root, compiler.discover(root), main, output, "mvc"));
        assertTrue(failure.getMessage().contains("No Vernac scenarios match profile 'mvc'"));
    }

    @Test
    void formatsScenariosIdempotently() {
        String compact = "namespace example.tests; suite Tasks{scenario waits{expect true equals true;}}";
        String formatted = VernacFormatter.format(compact, VernacFormatter.Kind.TEST);
        assertNotEquals(compact, formatted);
        assertTrue(formatted.contains("        expect true equals true;"), formatted);
        assertEquals(formatted, VernacFormatter.format(formatted, VernacFormatter.Kind.TEST));
    }

    @Test
    void productionParserRejectsTestDeclarations() {
        assertThrows(SemanticValidationException.class,
                () -> new VernacSourceParser().parse("tasks.vernac", SCENARIO));
    }

    private void assertDiagnostic(Path root, Path output, ResolvedProject main, String location, String message)
            throws IOException {
        var sources = compiler.discover(root);
        var failure = assertThrows(SemanticValidationException.class,
                () -> compiler.generate(root, sources, main, output));
        assertTrue(failure.getMessage().contains(location), failure.getMessage());
        assertTrue(failure.getMessage().contains(message), failure.getMessage());
    }

    private ResolvedProject mainModel() throws IOException {
        var root = project.resolve("src/main/vernac");
        var directory = Files.createDirectories(root.resolve("example/domain"));
        Files.writeString(directory.resolve("tasks.vernac"), """
                namespace example.domain;
                id TaskId;
                value Title(String) validates { require java (!self.string().isBlank(), "Blank title"); };
                value Status = OPEN | DONE;
                usecase CurrentStatus() returns Status behavior { execute java { return Status.OPEN; } }
                aggregate Task[TaskId](Title title, mut Status) behavior {
                    modify void complete() java { self.status(Status.DONE); }
                    modify void changeFrom(Status previous, Status to) java {
                        if (self.status() == previous) self.status(to);
                    }
                    read Status currentStatus() java { return self.status(); }
                    read Title? maybeTitle() java { return Optional.of(self.title()); }
                };
                """);
        return new VernacCompiler().analyzeProject(root);
    }
}
