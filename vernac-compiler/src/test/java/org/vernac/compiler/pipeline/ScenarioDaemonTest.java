// Copyright 2026 Danny Reinhold
// SPDX-License-Identifier: Apache-2.0
package org.vernac.compiler.pipeline;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.vernac.compiler.application.ApplicationDefinition;
import org.vernac.compiler.modules.ModuleArtifacts;
import org.vernac.compiler.modules.ModuleContracts;
import org.vernac.compiler.modules.ModuleDefinition;
import org.vernac.compiler.modules.ModuleDescriptor;
import org.vernac.compiler.persistence.SchemaModel;
import tools.jackson.databind.json.JsonMapper;

import java.io.File;
import java.io.StringReader;
import java.io.StringWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;

class ScenarioDaemonTest {
    @TempDir Path root;

    @Test
    void postgresCheckReportsRequiredStorageAndReadsUpdatedHistoryWithoutARestart() throws Exception {
        Path source = root.resolve("src/main/vernac/app/model.vernac");
        Files.createDirectories(source.getParent());
        Files.writeString(source, """
                namespace app;
                event RunStateChanged();
                deferred listener Observe on RunStateChanged behavior { execute java {} }
                """);
        ScenarioRunSession.Executor unused = request -> fail("check must not execute tests");
        var postgres = ScenarioWorkspace.openSaved(root, unused, "postgres");
        var domain = ScenarioWorkspace.openSaved(root, unused, "domain");
        var missing = postgres.check(postgres.revision());
        assertTrue(missing.valid());
        var messages = missing.diagnostics().stream().map(d -> d.message()).toList();
        assertTrue(messages.stream().anyMatch(text -> text.contains("app/@event:RunStateChanged")));
        assertTrue(messages.stream().anyMatch(text -> text.contains("vernac/@delivery")));
        assertTrue(messages.stream().anyMatch(text -> text.contains("catalog was not checked")));
        assertTrue(domain.check(domain.revision()).diagnostics().isEmpty());

        var previous = org.vernac.compiler.persistence.SchemaModel.empty();
        var project = new VernacCompiler().analyzeProject(root.resolve("src/main/vernac"));
        var next = new org.vernac.compiler.persistence.SchemaBuilder(project, previous).build();
        var history = new org.vernac.compiler.persistence.SchemaHistory(
                root.resolve("src/main/vernac-schema/history"), root.resolve("src/main/resources/db/migration"));
        var planner = new org.vernac.compiler.persistence.MigrationPlanner();
        history.append("20261204170000000", "event_storage", previous, next,
                planner.plan(previous, next, org.vernac.compiler.persistence.MigrationPlanner.Options.safe()));
        var recorded = postgres.check(postgres.revision());
        assertEquals(1, recorded.diagnostics().size(), recorded.diagnostics().toString());
        assertTrue(recorded.diagnostics().getFirst().message().contains("catalog was not checked"));
    }


    @Test
    void inspectsAndAppliesModelPreviewsAgainstOnePrivateRevision() throws Exception {
        var source = Path.of("src/main/vernac/app/amount.vernac");
        var amount = "namespace app; value Amount(int units);";
        ScenarioRunSession.Executor unused = request -> fail("model operations must not execute tests");
        var workspace = new ScenarioWorkspace(root, Map.of(source, amount), Map.of(), List.of(), unused, null);
        var daemon = new ScenarioDaemon(workspace, () -> unused);
        var json = JsonMapper.builder().build();
        var output = new StringWriter();
        daemon.serve(new StringReader("""
                {"id":1,"op":"open","revision":0}
                {"id":2,"op":"open","revision":0}
                {"id":3,"op":"describeType","client":"1","revision":0,"type":"app.Amount"}
                {"id":4,"op":"previewAddValueField","client":"1","revision":0,"path":"src/main/vernac/app/amount.vernac","type":"app.Amount","name":"reserved","fieldType":"int"}
                {"id":5,"op":"previewCreateAggregate","client":"1","revision":0,"path":"src/main/vernac/app/stock.vernac","namespace":"app","name":"Stock","idType":"StockId","declareId":true,"fields":[{"name":"amount","type":"Amount"}]}
                {"id":6,"op":"applyChecked","client":"1","revision":0,"edits":[{"kind":"put","path":"src/main/vernac/app/amount.vernac","text":"namespace app; value Amount(Missing amount);"}]}
                """), output);
        var replies = output.toString().lines().map(json::readTree).toList();
        assertEquals("units", replies.get(2).at("/result/type/fields/0/name").asText());
        assertEquals(0, replies.get(3).at("/result/revision").intValue());
        assertEquals("namespace app; value Amount(int units, int reserved);",
                replies.get(3).at("/result/edits/0/text").asText());
        assertTrue(replies.get(4).at("/result/edits/0/text").asText().contains("aggregate Stock[StockId](Amount amount)"));
        assertEquals(0, replies.get(5).at("/result/revision").intValue());
        assertFalse(replies.get(5).at("/result/applied").asBoolean());
        assertTrue(replies.get(5).at("/result/diagnostics/0/message").asText().contains("Missing"));

        String publish = json.writeValueAsString(Map.of("id", 7, "op", "applyChecked",
                "revision", 0, "client", "1", "edits",
                List.of(replies.get(3).at("/result/edits/0"), replies.get(4).at("/result/edits/0"))));
        output = new StringWriter();
        daemon.serve(new StringReader(publish + "\n" + """
                {"id":8,"op":"describeType","client":"1","revision":1,"type":"app.Amount"}
                {"id":9,"op":"describeType","client":"1","revision":1,"type":"app.Stock"}
                {"id":10,"op":"describeType","client":"2","revision":0,"type":"app.Amount"}
                {"id":11,"op":"previewAddValueField","client":"1","revision":0,"path":"src/main/vernac/app/amount.vernac","type":"app.Amount","name":"another","fieldType":"int"}
                """), output);
        replies = output.toString().lines().map(json::readTree).toList();
        assertTrue(replies.getFirst().at("/result/applied").asBoolean());
        assertEquals(1, replies.getFirst().at("/result/revision").intValue());
        assertEquals("reserved", replies.get(1).at("/result/type/fields/1/name").asText());
        assertEquals("amount", replies.get(2).at("/result/type/fields/0/name").asText());
        assertEquals(1, replies.get(3).at("/result/type/fields").size());
        assertEquals("stale_revision", replies.get(4).at("/error/code").asText());
        assertEquals(0, workspace.revision());
    }

    @Test
    void readsPublishedTermsAndValidationRulesWhileKeepingLegacyAvailabilityExplicit() throws Exception {
        Path producer = root.resolve("producer");
        Path sales = Files.createDirectories(producer.resolve("sales"));
        var producerSource = Files.writeString(sales.resolve("amount.vernac"), """
                namespace sales;
                term Amount { description "An amount published to consumers."; }
                term "Producer concept" { description "Internal vocabulary."; }
                value Amount(int units) validates { require self units >= 0 else NegativeAmount. };
                value Internal(int units) validates { require self units > 0 else InternalRule. };
                service Price behavior {
                    public int limit(int amount) validates {
                        require java (self.amount() >= 0, "Nonnegative amount");
                    } java { return amount; }
                }
                """);
        var compiler = new VernacCompiler();
        var model = compiler.analyzeProject(producer);
        var manifest = ModuleDefinition.parse(producer.resolve("vernac-module.vmodule"),
                "module sales.api { export sales.Amount; export sales.Price; }");
        var generated = compiler.generate(model, SchemaModel.empty(), Map.of()).generatedFiles();
        var published = ModuleContracts.publish(manifest, model, generated, "example", "sales", "1", List.of());
        var descriptor = (tools.jackson.databind.node.ObjectNode) ModuleDescriptor.JSON.valueToTree(published);
        Path artifact = root.resolve("artifact");
        ModuleDescriptor.write(artifact.resolve(ModuleDescriptor.RESOURCE), published);
        var dependency = ModuleArtifacts.read(List.of(artifact)).getFirst();
        assertEquals(2, dependency.validationRules().size());
        var changedSource = Files.readString(producerSource).replace("units >= 0", "units >= 1");
        Files.writeString(producerSource, changedSource);
        var changed = compiler.analyzeProject(producer);
        var changedGenerated = compiler.generate(changed, SchemaModel.empty(), Map.of()).generatedFiles();
        var revised = ModuleContracts.publish(manifest, changed, changedGenerated, "example", "sales", "2", List.of());
        assertEquals(dependency.exports(), revised.exports());
        assertNotEquals(dependency.validationRules(), revised.validationRules());
        assertEquals(dependency.validationRules(), dependency.withPersistentHistory().validationRules());
        descriptor.remove("validationRules");
        var legacyDependency = ModuleDescriptor.JSON.treeToValue(descriptor, ModuleDescriptor.class);

        var sources = Map.of(Path.of("src/main/vernac/app/reference.vernac"), """
                namespace app;
                term "sales.Amount" { description "A quoted concept."; }
                value Reference(int number);
                """);
        ScenarioRunSession.Executor unused = request -> fail("model operations must not execute tests");
        var workspace = new ScenarioWorkspace(root, sources, Map.of(), List.of(dependency), unused, null);
        var json = JsonMapper.builder().build();
        var terms = json.valueToTree(workspace.inspect(0, "listSymbols",
                json.readTree("{\"kind\":\"term\",\"module\":\"sales.api\"}")));
        assertEquals(1, terms.path("symbols").size());
        assertEquals("term:sales:Amount", terms.at("/symbols/0/id").asText());
        assertEquals("dependency", terms.at("/symbols/0/origin").asText());

        var term = json.valueToTree(workspace.inspect(0, "describeSymbol",
                json.readTree("{\"symbol\":\"term:sales:Amount\"}")));
        assertEquals("An amount published to consumers.", term.path("description").asText());
        var definition = json.valueToTree(workspace.inspect(0, "describeSymbol",
                json.readTree("{\"symbol\":\"sales.Amount\"}")));
        assertEquals("available", definition.path("validationAvailability").asText());
        assertEquals("self units >= 0", definition.at("/validations/0/condition").asText());
        assertEquals("NegativeAmount", definition.at("/validations/0/rejection").asText());
        var rule = json.valueToTree(workspace.inspect(0, "describeSymbol",
                json.readTree("{\"symbol\":\"validation:sales.Amount#1\"}")));
        assertEquals("dependency", rule.at("/symbol/origin").asText());
        assertEquals("dependency/sales.api/sales/amount.vernac", rule.at("/symbol/source/path").asText());
        var service = json.valueToTree(workspace.inspect(0, "describeSymbol",
                json.readTree("{\"symbol\":\"validation:sales.Price#1\"}")));
        assertEquals("operation_input", service.path("scope").asText());
        assertEquals("int", service.at("/operation/parameters/0/type").asText());
        var legacy = new ScenarioWorkspace(root, sources, Map.of(), List.of(legacyDependency), unused, null);
        var unavailable = json.valueToTree(legacy.inspect(0, "describeSymbol",
                json.readTree("{\"symbol\":\"sales.Amount\"}")));
        assertEquals("unavailable", unavailable.path("validationAvailability").asText());
        assertTrue(unavailable.path("validations").isEmpty());
        var quoted = json.valueToTree(workspace.inspect(0, "findRelationships",
                json.readTree("{\"symbol\":\"term:app:sales.Amount\",\"kind\":\"documents\"}")));
        assertTrue(quoted.path("relationships").isEmpty());
    }

    @Test
    void checksSavedSourcesAndRepairsOnTheSharedRevision() throws Exception {
        var main = Files.createDirectories(root.resolve("src/main/vernac/app"));
        var source = Files.writeString(main.resolve("counter.vernac"), "namespace app; value Counter(int);");
        ScenarioRunSession.Executor unused = request -> fail("diagnostics must not execute tests");
        var daemon = new ScenarioDaemon(ScenarioWorkspace.openSaved(root, unused, null), () -> unused);
        var output = new StringWriter();
        Files.writeString(source, "namespace app; value Counter(UnknownCounterType);");
        daemon.serve(new StringReader("""
                {"id":1,"op":"checkSaved","revision":0}
                {"id":2,"op":"checkSaved","revision":0}
                {"id":3,"op":"checkSaved","revision":1}
                """), output);
        Files.writeString(source, "namespace app; value Counter(int);");
        daemon.serve(new StringReader("""
                {"id":4,"op":"checkSaved","revision":1}
                """), output);

        var json = JsonMapper.builder().build();
        var replies = output.toString().lines().map(json::readTree).toList();
        assertEquals(4, replies.size());
        var invalid = replies.getFirst().path("result");
        assertEquals(1, invalid.path("revision").intValue());
        assertFalse(invalid.path("valid").booleanValue());
        assertTrue(invalid.at("/diagnostics/0/message").asText().contains("UnknownCounterType"));
        assertEquals("stale_revision", replies.get(1).at("/error/code").asText());
        assertEquals(invalid, replies.get(2).path("result"));
        var repaired = replies.get(3).path("result");
        assertEquals(2, repaired.path("revision").intValue());
        assertTrue(repaired.path("valid").booleanValue());
        assertTrue(repaired.path("diagnostics").isEmpty());
    }

    @Test
    void runsOnlyAffectedSavedScenariosAgainstTheLastPassingRevision() throws Exception {
        var main = Files.createDirectories(root.resolve("src/main/vernac/app"));
        Files.writeString(main.resolve("counter.vernac"), "namespace app; value Counter(int);");
        var tests = Files.createDirectories(root.resolve("src/test/vernac/app"));
        String passing = "namespace app; suite Edited { scenario counter { given n = Counter(1); expect n.intValue equals 1; } }";
        var edited = Files.writeString(tests.resolve("edited.vernac"), passing);
        Files.writeString(tests.resolve("other.vernac"),
                "namespace app; suite Other { scenario counter { given n = Counter(2); expect n.intValue equals 2; } }");
        var classpath = ScenarioDaemonLauncher.classpath();
        var daemon = new ScenarioDaemon(ScenarioWorkspace.openSaved(root, new InProcessScenarioExecutor(classpath), "domain"),
                () -> fail("saved runs must use the shared executor"));
        var output = new StringWriter();
        daemon.serve(new StringReader("""
                {"id":1,"op":"runSaved","revision":0}
                """), output);
        Files.writeString(edited, passing.replace("equals 1", "equals 3"));
        daemon.serve(new StringReader("""
                {"id":2,"op":"runSaved","revision":0}
                {"id":3,"op":"runSaved","revision":0}
                {"id":4,"op":"runSaved","revision":1}
                """), output);
        Files.writeString(edited, passing.replace("Counter(1)", "Counter(3)").replace("equals 1", "equals 3"));
        daemon.serve(new StringReader("""
                {"id":5,"op":"runSaved","revision":1}
                {"id":6,"op":"runSaved","revision":2}
                """), output);

        var json = JsonMapper.builder().build();
        var replies = output.toString().lines().map(json::readTree).toList();
        assertEquals(6, replies.size());
        var initial = replies.get(0).at("/result/outcomes");
        assertEquals("PASSED", initial.path("app.Edited.counter").asText());
        assertEquals("PASSED", initial.path("app.Other.counter").asText());
        assertEquals(1, replies.get(1).at("/result/revision").intValue());
        assertEquals(1, replies.get(1).at("/result/outcomes").size());
        assertEquals("FAILED", replies.get(1).at("/result/outcomes/app.Edited.counter").asText());
        assertEquals("stale_revision", replies.get(2).at("/error/code").asText());
        assertEquals("FAILED", replies.get(3).at("/result/outcomes/app.Edited.counter").asText());
        assertEquals(2, replies.get(4).at("/result/revision").intValue());
        assertEquals(1, replies.get(4).at("/result/outcomes").size());
        assertEquals("PASSED", replies.get(4).at("/result/outcomes/app.Edited.counter").asText());
        assertTrue(replies.get(5).at("/result/outcomes").isEmpty());
    }

    @Test
    void publishesSavedChangesAsOneRevisionWithoutRebasingOpenOverlays() throws Exception {
        var main = Files.createDirectories(root.resolve("src/main/vernac/app"));
        var tests = Files.createDirectories(root.resolve("src/test/vernac/app"));
        var source = Files.writeString(main.resolve("counter.vernac"), "namespace app; value Counter(int);");
        var scenario = Files.writeString(tests.resolve("checks.vernac"),
                "namespace app; suite Checks { scenario counter { expect true equals true; } }");
        ScenarioRunSession.Executor unused = request -> fail("check must not execute tests");
        var daemon = new ScenarioDaemon(ScenarioWorkspace.openSaved(root, unused, null), () -> unused);
        var json = JsonMapper.builder().build();
        var output = new StringWriter();
        daemon.serve(new StringReader("""
                {"id":1,"op":"open","revision":0}
                """), output);

        Files.move(source, main.resolve("renamed.vernac"));
        Files.writeString(scenario, "namespace app; suite");
        daemon.serve(new StringReader("""
                {"id":2,"op":"refresh","revision":0}
                {"id":3,"op":"refresh","revision":0}
                {"id":4,"op":"refresh","revision":1}
                {"id":5,"op":"open","revision":1}
                {"id":6,"op":"check","client":"1","revision":0}
                {"id":7,"op":"check","client":"2","revision":0}
                """), output);

        Files.writeString(root.resolve(ApplicationDefinition.FILE), "");
        daemon.serve(new StringReader("""
                {"id":8,"op":"refresh","revision":1}
                {"id":9,"op":"sharedRevision"}
                """), output);
        var replies = output.toString().lines().map(json::readTree).toList();
        assertEquals(9, replies.size());
        assertEquals(1, replies.get(1).at("/result/revision").intValue());
        assertEquals("stale_revision", replies.get(2).at("/error/code").asText());
        assertEquals(1, replies.get(3).at("/result/revision").intValue());
        assertTrue(replies.get(5).at("/result/valid").booleanValue());
        var diagnostics = replies.get(6).at("/result/diagnostics");
        assertFalse(replies.get(6).at("/result/valid").booleanValue());
        assertEquals(1, diagnostics.size());
        assertEquals("src/test/vernac/app/checks.vernac", diagnostics.get(0).at("/location/sourceName").asText());
        assertEquals("execution_error", replies.get(7).at("/error/code").asText());
        assertEquals(1, replies.get(8).at("/result/revision").intValue());
    }

    @Test
    void checksProductionAndScenarioDiagnosticsWithoutExecutingTests() throws Exception {
        var main = Path.of("src/main/vernac/app/counter.vernac");
        var test = Path.of("src/test/vernac/app/checks.vernac");
        String scenario = "namespace app; suite Checks { scenario counter { expect true equals true; } }";
        ScenarioRunSession.Executor unused = request -> fail("check must not execute tests");
        var workspace = new ScenarioWorkspace(root, Map.of(main, "namespace app; value Counter(int);", test, scenario),
                Map.of(), List.of(), unused, null);
        var daemon = new ScenarioDaemon(workspace, () -> unused);
        var json = JsonMapper.builder().build();
        var broken = json.writeValueAsString(Map.of("id", 3, "op", "apply", "client", "1", "revision", 0,
                "edits", List.of(Map.of("kind", "put", "path", test.toString(), "text", "namespace app; suite"))));
        var output = new StringWriter();
        daemon.serve(new StringReader("""
                {"id":1,"op":"open","revision":0}
                {"id":2,"op":"check","client":"1","revision":0}
                """ + broken + "\n" + """
                {"id":4,"op":"check","client":"1","revision":1}
                {"id":5,"op":"check","client":"1","revision":0}
                """), output);
        var replies = output.toString().lines().map(json::readTree).toList();
        assertEquals(5, replies.size());
        assertTrue(replies.get(1).at("/result/valid").asBoolean());
        assertFalse(replies.get(3).at("/result/valid").asBoolean());
        assertEquals(1, replies.get(3).at("/result/revision").asInt());
        assertEquals("src/test/vernac/app/checks.vernac",
                replies.get(3).at("/result/diagnostics/0/location/sourceName").asText());
        assertEquals("stale_revision", replies.get(4).at("/error/code").asText());
    }

    @Test
    void sendsRevisionedResultsAndKeepsOverlaysIsolated() throws Exception {
        var classpath = Arrays.stream(System.getProperty("java.class.path").split(Pattern.quote(File.pathSeparator)))
                .map(Path::of).toList();
        var main = Path.of("src/main/vernac/app/counter.vernac");
        var test = Path.of("src/test/vernac/app/checks.vernac");
        String scenario = "namespace app; suite Checks { scenario counter { given n = Counter(1); expect n.intValue equals 1; } }";
        var workspace = new ScenarioWorkspace(root, Map.of(main, "namespace app; value Counter(int);", test, scenario),
                Map.of(), List.of(), new InProcessScenarioExecutor(classpath), null);
        var daemon = new ScenarioDaemon(workspace, () -> new InProcessScenarioExecutor(classpath));
        var json = JsonMapper.builder().build();
        var edit = json.writeValueAsString(Map.of("id", 3, "op", "apply", "client", "1", "revision", 0,
                "edits", List.of(Map.of("kind", "put", "path", test.toString(),
                        "text", scenario.replace("equals 1", "equals 2")))));
        var input = """
                {"id":1,"op":"open","revision":0}
                {"id":2,"op":"open","revision":0}
                """ + edit + "\n" + """
                {"id":4,"op":"run","client":"1","revision":0}
                {"id":5,"op":"run","client":"1","revision":1}
                {"id":6,"op":"run","client":"2","revision":0}
                broken JSON
                {"id":8,"op":"close","client":"1"}
                {"id":9,"op":"run","client":"1","revision":1}
                """;
        var output = new StringWriter();
        daemon.serve(new StringReader(input), output);
        var replies = output.toString().lines().map(json::readTree).toList();
        assertEquals(9, replies.size());
        assertEquals("1", replies.get(0).at("/result/client").asText());
        assertEquals("2", replies.get(1).at("/result/client").asText());
        assertEquals(1, replies.get(2).at("/result/revision").asInt());
        assertEquals("stale_revision", replies.get(3).at("/error/code").asText());
        assertEquals(1, replies.get(3).at("/error/details/currentRevision").asInt());
        assertEquals(5, replies.get(4).path("id").asInt());
        assertEquals(1, replies.get(4).at("/result/revision").asInt());
        assertEquals("FAILED", replies.get(4).at("/result/outcomes/app.Checks.counter").asText());
        assertEquals("PASSED", replies.get(5).at("/result/outcomes/app.Checks.counter").asText());
        assertEquals("invalid_request", replies.get(6).at("/error/code").asText());
        assertTrue(replies.get(7).at("/result/closed").asBoolean());
        assertEquals("invalid_request", replies.get(8).at("/error/code").asText());
    }
    @Test
    void indexesNativeContainmentAndChildSendsAndRunsTheDeliveryScenarioWarm() throws Exception {
        var example = Path.of("../examples/namespace-values").toAbsolutePath();
        var main = Path.of("src/main/vernac/org/example/delivery/tour.vernac");
        var test = Path.of("src/test/vernac/org/example/delivery/invariants.vernac");
        var classpath = Arrays.stream(System.getProperty("java.class.path").split(Pattern.quote(File.pathSeparator)))
                .map(Path::of).toList();
        var workspace = new ScenarioWorkspace(root, Map.of(main, Files.readString(example.resolve(main)),
                test, Files.readString(example.resolve(test))), Map.of(), List.of(),
                new InProcessScenarioExecutor(classpath), "domain");
        var json = JsonMapper.builder().build();
        for (String kind : List.of("contains", "modifies")) {
            var query = json.createObjectNode().put("symbol", "org.example.delivery.Tour")
                    .put("kind", kind).put("direction", "outgoing");
            var result = json.valueToTree(workspace.inspect(0, "findRelationships", query));
            assertTrue(result.path("relationships").toString().contains("org.example.delivery.Stop"), result.toString());
        }
        var daemon = new ScenarioDaemon(workspace, () -> new InProcessScenarioExecutor(classpath));
        var output = new StringWriter();
        daemon.serve(new StringReader("""
                {"id":1,"op":"open","revision":0}
                {"id":2,"op":"run","client":"1","revision":0}
                """), output);
        var reply = json.readTree(output.toString().lines().toList().getLast());
        assertEquals("PASSED", reply.at("/result/outcomes/org.example.delivery.TourInvariants.rejectsAndRetriesDelivery").asText(),
                reply.toString());
    }
}
