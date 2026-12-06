// Copyright 2026 Danny Reinhold
// SPDX-License-Identifier: Apache-2.0
package org.vernac.compiler.pipeline;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.io.IOException;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;

class ScenarioWorkspaceTest {
    @TempDir Path root;

    @Test
    void runsStateTransitionsWithIdentifierReferencesAndSignedLongValues() throws Exception {
        var model = Path.of("src/main/vernac/app/tickets.vernac");
        var test = Path.of("src/test/vernac/app/checks.vernac");
        String sources = """
                namespace app;
                id RunId;
                id TicketId;
                value MicroEur(long amount) list Amounts;
                value Status = PENDING | APPROVED;
                aggregate Ticket[TicketId](RunId, MicroEur, mut Status) validates {
                    require self microEur amount >= 0L else NegativeAmount.
                } behavior {
                    read long total(Amounts amounts) vernac {
                        return amounts sumBy: [entry | entry amount].
                    }
                    modify void approve() vernac {
                        require self status == Status PENDING else AlreadyApproved.
                        let amount = self microEur amount.
                        require amount > 2500000000L && amount == 2500000000L + 500000000L else WrongAmount.
                        require -amount == -3000000000L else WrongNegative.
                        require amount asDecimal == 3000000000.0 else WrongDecimal.
                        require -9223372036854775808L < -2147483648L else WrongBoundary.
                        let issued = LocalDate fromIso: "2026-12-06".
                        let due = issued plusDays: 1.
                        require issued isBefore: due else InvalidDates.
                        self status = Status APPROVED.
                    }
                }
                """;
        String scenarios = """
                namespace app;
                suite Checks {
                    scenario approves {
                        given run = RunId("00000000-0000-4000-8000-000000000001");
                        given sameRun = RunId("00000000-0000-4000-8000-000000000001");
                        given ticket = Ticket(run, MicroEur(3000000000L), Status.PENDING);
                        given generated = TicketId();
                        given budget = MicroEur(-9223372036854775808L);
                        given amounts = Amounts(MicroEur(3000000000L), MicroEur(500000000L));
                        given empty = Amounts();
                        given limit = 2500000000L;
                        given extra = 500000000L;
                        when ticket.approve();
                        when ticket.approve() rejects AlreadyApproved;
                        expect ticket.runId equals sameRun;
                        expect ticket.status equals Status.APPROVED;
                        expect ticket.microEur.amount equals 3000000000L;
                        expect (ticket microEur amount > limit && ticket microEur amount == limit + extra);
                        expect (ticket microEur amount <= 3000000000L);
                        expect (limit asDecimal == 2500000000.0);
                        expect ((ticket total: amounts) == 3500000000L);
                        expect ((amounts sumBy: [entry | entry amount]) == 3500000000L);
                        expect ((empty sumBy: [entry | entry amount]) == 0L);
                        expect (-9223372036854775808L < -2147483648L && -2147483648 < 0);
                        expect (" " isBlank && "abc" length == 3);
                        expect ((LocalDate fromIso: "2026-12-07") isAfter: (LocalDate fromIso: "2026-12-06"));
                        expect budget.amount equals -9223372036854775808L;
                        expect generated is present;
                        expect RunId("invalid") is invalid;
                    }
                }
                """;
        var classpath = Arrays.stream(System.getProperty("java.class.path").split(Pattern.quote(File.pathSeparator)))
                .map(Path::of).toList();
        var workspace = new ScenarioWorkspace(root, Map.of(model, sources, test, scenarios),
                Map.of(), List.of(), new InProcessScenarioExecutor(classpath), "domain");
        assertEquals(Map.of("app.Checks.approves", ScenarioRunSession.Outcome.PASSED),
                workspace.runScenario(0, "app.Checks.approves").outcomes());
    }

    @Test
    void executesNativeLoopsAndStringRulesThroughTheScenarioRuntime() throws Exception {
        var model = Path.of("src/main/vernac/app/labels.vernac");
        var test = Path.of("src/test/vernac/app/labels-test.vernac");
        var sources = """
                namespace app;
                value Label(String text) validates {
                    require self text startsWith: "axmcp_" else InvalidPrefix.
                    require self text matches: "axmcp_[a-z]+" else InvalidLabel.
                } list Labels;
                id CounterId;
                aggregate Counter[CounterId]() behavior {
                    read int total(Labels labels, int repeats) {
                        let mut total = 0.
                        labels do: [label |
                            let mut remaining = repeats.
                            [remaining > 0] whileTrue: [
                                total = total + label text length.
                                remaining = remaining - 1.
                            ].
                        ].
                        return total.
                    }
                    read int first(Labels labels) {
                        labels do: [label | return label text length. ].
                        return 0.
                    }
                    read String workingStorage(Labels labels) {
                        let queue = Deque of: String.
                        let visited = Map key: String value: int.
                        let output = TextBuffer empty.
                        labels do: [label |
                            queue addLast: label text.
                        ].
                        [queue isEmpty] whileFalse: [
                            let head = match queue first { present item => item, absent => "" }.
                            queue removeFirst.
                            if !(visited includesKey: head) {
                                visited at: head put: head length.
                                output append: head.
                            }
                        ].
                        let keys = visited keys.
                        keys do: [label |
                            let length = match (visited at: label) { present count => count, absent => 0 }.
                            require length == label length else WrongLength.
                        ].
                        return output contents.
                    }
                    read String concatenate(Labels labels) {
                        let mut queue = Labels empty.
                        labels do: [label | queue = queue plus: label. ].
                        let mut output = "".
                        [queue isEmpty] whileFalse: [
                            let head = queue at: 0.
                            output = output + head text.
                            queue = queue minus: head.
                        ].
                        return output.
                    }
                };
                """;
        var scenarios = """
                namespace app;
                suite LabelsCheck {
                    scenario loops {
                        given counter = Counter();
                        given labels = Labels(Label("axmcp_a"), Label("axmcp_bc"));
                        given empty = Labels();
                        expect ((counter total: labels repeats: 2) == 30);
                        expect ((counter total: labels repeats: 0) == 0);
                        expect ((counter first: labels) == 7);
                        expect ((counter first: empty) == 0);
                        expect ((counter concatenate: labels) == "axmcp_aaxmcp_bc");
                        given repeated = Labels(Label("axmcp_a"), Label("axmcp_bc"), Label("axmcp_a"));
                        expect ((counter workingStorage: repeated) == "axmcp_aaxmcp_bc");
                        expect ((counter workingStorage: empty) == "");
                        expect ((labels at: 1) text == "axmcp_bc");
                        expect (labels contains: (labels at: 0));
                        expect ((Labels empty) size == 0);
                        expect ("axmcp_one" startsWith: "axmcp_");
                        expect ("axmcp_one" matches: "axmcp_[a-z]+");
                        expect (!("invalid axmcp_one" matches: "axmcp_[a-z]+"));
                        expect Label("bad_one") is invalid;
                        expect Label("axmcp_123") is invalid;
                    }
                }
                """;
        var classpath = Arrays.stream(System.getProperty("java.class.path").split(Pattern.quote(File.pathSeparator)))
                .map(Path::of).toList();
        var workspace = new ScenarioWorkspace(root, Map.of(model, sources, test, scenarios),
                Map.of(), List.of(), new InProcessScenarioExecutor(classpath), "domain");
        assertEquals(Map.of("app.LabelsCheck.loops", ScenarioRunSession.Outcome.PASSED),
                workspace.runScenario(0, "app.LabelsCheck.loops").outcomes());
        var failure = assertThrows(org.vernac.compiler.analyzer.SemanticValidationException.class,
                () -> new VernacCompiler().compileSource(sources.replace("axmcp_[a-z]+", "[")));
        assertTrue(failure.diagnostics().stream().anyMatch(d -> d.message().contains("Invalid regular expression")));
        var immutable = assertThrows(org.vernac.compiler.analyzer.SemanticValidationException.class,
                () -> new VernacCompiler().compileSource(sources.replace("let mut total", "let total")));
        assertTrue(immutable.diagnostics().stream().anyMatch(d -> d.message().contains("requires a mutable local")));
    }

    @Test
    void separatesClientEditsAndExecutionBaselinesFromTheSharedRevision() throws Exception {
        var model = Path.of("src/main/vernac/app/model.vernac");
        var test = Path.of("src/test/vernac/app/checks.vernac");
        var scenario = """
                namespace app;
                suite Checks {
                    scenario counter { given counter = Counter(1); expect counter.intValue equals 1; }
                }
                """;
        var classpath = Arrays.stream(System.getProperty("java.class.path").split(Pattern.quote(File.pathSeparator)))
                .map(Path::of).toList();
        var workspace = new ScenarioWorkspace(root, Map.of(model, "namespace app; value Counter(int);", test, scenario),
                Map.of(), List.of(), new InProcessScenarioExecutor(classpath), null);
        workspace.apply(0, List.of(new VersionedSources.Put(test, scenario + "\n")));
        var first = workspace.openOverlay(1, new InProcessScenarioExecutor(classpath));
        var second = workspace.openOverlay(1, new InProcessScenarioExecutor(classpath));
        assertEquals(1, first.baseRevision());
        assertEquals(0, first.workspace().revision());
        assertEquals(0, second.workspace().revision());

        assertEquals(1, first.workspace().apply(0, List.of(new VersionedSources.Put(test,
                scenario.replace("equals 1", "equals 2")))));
        assertEquals(2, workspace.apply(1, List.of(new VersionedSources.Delete(test))));
        assertEquals(2, assertThrows(VersionedSources.Conflict.class,
                () -> workspace.openOverlay(1, new InProcessScenarioExecutor(classpath))).currentRevision());

        var failed = first.workspace().run(1, false);
        assertEquals(Map.of("app.Checks.counter", ScenarioRunSession.Outcome.FAILED), failed.outcomes());
        var passed = second.workspace().run(0, false);
        assertEquals(Map.of("app.Checks.counter", ScenarioRunSession.Outcome.PASSED), passed.outcomes());
        assertEquals(AffectedScenarioSelector.Reason.NO_BASELINE, passed.selected().getFirst().reason());
        assertTrue(second.workspace().run(0, false).selected().isEmpty());
        assertEquals(failed.outcomes(), first.workspace().run(1, false).outcomes());
        assertTrue(workspace.run(2, false).selected().isEmpty());
    }

    @Test
    void keepsAnInFlightRunPinnedWhilePublishingAMixedEdit() throws Exception {
        var model = Path.of("src/main/vernac/app/model.vernac");
        var test = Path.of("src/test/vernac/app/checks.vernac");
        String original = "namespace app; value Counter(int);";
        String scenario = """
                namespace app;
                suite Checks {
                    scenario counter { given counter = Counter(1); expect counter.intValue equals 1; }
                }
                """;
        var classpath = Arrays.stream(System.getProperty("java.class.path").split(Pattern.quote(File.pathSeparator)))
                .map(Path::of).toList();
        var executor = new InProcessScenarioExecutor(classpath);
        var started = new CountDownLatch(1);
        var resume = new CountDownLatch(1);
        var workspace = new ScenarioWorkspace(root, Map.of(model, original, test, scenario),
                Map.of(), List.of(), request -> {
                    if (request.revision() == 0) {
                        started.countDown();
                        try {
                            if (!resume.await(10, TimeUnit.SECONDS)) throw new IOException("Timed out waiting for editor");
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            throw new IOException("Interrupted", e);
                        }
                    }
                    return executor.execute(request);
                }, null);

        try (var pool = Executors.newSingleThreadExecutor()) {
            var running = pool.submit(() -> workspace.run(0, false));
            try {
                assertTrue(started.await(10, TimeUnit.SECONDS));
                assertThrows(IllegalArgumentException.class, () -> workspace.apply(0, List.of(
                        new VersionedSources.Delete(model), new VersionedSources.Put(Path.of("outside.vernac"), original))));
                assertEquals(0, workspace.revision());
                assertEquals(1, workspace.apply(0, List.of(
                        new VersionedSources.Put(model, original.replace("Counter", "Count")),
                        new VersionedSources.Put(test, scenario.replace("Counter", "Count").replace("equals 1", "equals 2")))));
                assertEquals(1, assertThrows(VersionedSources.Conflict.class,
                        () -> workspace.run(0, false)).currentRevision());
                assertEquals(1, assertThrows(VersionedSources.Conflict.class,
                        () -> workspace.apply(0, List.of())).currentRevision());
            } finally {
                resume.countDown();
            }
            var first = running.get(10, TimeUnit.SECONDS);
            assertEquals(0, first.revision());
            assertEquals(Map.of("app.Checks.counter", ScenarioRunSession.Outcome.PASSED), first.outcomes());
        }
        var second = workspace.run(1, false);
        assertEquals(1, second.revision());
        assertEquals(Map.of("app.Checks.counter", ScenarioRunSession.Outcome.FAILED), second.outcomes());
    }
}
