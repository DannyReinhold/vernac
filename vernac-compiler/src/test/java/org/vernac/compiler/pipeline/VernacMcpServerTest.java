// Copyright 2026 Danny Reinhold
// SPDX-License-Identifier: Apache-2.0
package org.vernac.compiler.pipeline;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.StringReader;
import java.io.StringWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class VernacMcpServerTest {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    @TempDir Path root;

    @Test
    void negotiatesStdioAndServesBundledLanguageHelpWithoutCheckingTheWorkspace() throws Exception {
        var main = Files.createDirectories(root.resolve("src/main/vernac/proof"));
        Files.writeString(main.resolve("invalid.vernac"), "This file has no namespace");
        var server = new VernacMcpServer(ScenarioDaemonLauncher.daemon(root, "domain"), root, "domain");

        var replies = exchange(server, """
                {"jsonrpc":"2.0","id":"early","method":"resources/list"}
                {"jsonrpc":"2.0","id":"init","method":"initialize","params":{"protocolVersion":"2025-06-18","capabilities":{},"clientInfo":{"name":"test","version":"1"}}}
                {"jsonrpc":"2.0","method":"notifications/initialized"}
                {"jsonrpc":"2.0","id":"tools","method":"tools/list"}
                {"jsonrpc":"2.0","id":"docs","method":"resources/list"}
                {"jsonrpc":"2.0","id":"page","method":"resources/read","params":{"uri":"vernac://docs/ai-language-reference.md"}}
                {"jsonrpc":"2.0","id":"lookup","method":"tools/call","params":{"name":"search_docs","arguments":{"query":"keyword messages"}}}
                {"jsonrpc":"2.0","id":"unlisted","method":"resources/read","params":{"uri":"file:///etc/passwd"}}
                {invalid JSON
                """);
        assertEquals(8, replies.size());
        assertEquals(-32000, replies.get(0).at("/error/code").asInt());
        assertEquals("2025-06-18", replies.get(1).at("/result/protocolVersion").asText());
        var version = replies.get(1).at("/result/serverInfo/version").asText();
        assertTrue(version.matches("[0-9]+\\.[0-9]+\\.[0-9]+.*"), version);
        var advertised = replies.get(2).at("/result/tools");
        assertTrue(advertised.size() >= 10);
        var operationsWithoutModelCalls = advertised.valueStream()
                .filter(tool -> {
                    var modelCalls = tool.path("_meta").path("vernac.org/modelCalls");
                    return modelCalls.isBoolean() && !modelCalls.asBoolean();
                })
                .map(tool -> tool.path("name").asText())
                .toList();
        assertEquals(List.of("check_shared_saved", "test_shared_affected", "test_shared_scenario"),
                operationsWithoutModelCalls);
        var resources = replies.get(3).at("/result/resources");
        assertTrue(resources.valueStream().anyMatch(resource ->
                resource.path("uri").asText().equals("vernac://docs/ai/work-with-agents.md")));
        assertTrue(resources.valueStream().anyMatch(resource ->
                resource.path("uri").asText().equals("vernac://docs/ai/native-behavior.md")));
        assertTrue(replies.get(4).at("/result/contents/0/text").asText().contains("Working on a Vernac application"));
        assertEquals(version, replies.get(5).at("/result/structuredContent/vernacVersion").asText());
        var behaviorPage = exchange(server, """
                {"jsonrpc":"2.0","id":"behavior","method":"resources/read","params":{"uri":"vernac://docs/ai/native-behavior.md"}}
                """);
        var behaviorText = behaviorPage.getFirst().at("/result/contents/0/text").asText();
        for (String feature : List.of("whileTrue:", "Deque of:", "Map key:", "TextBuffer empty", "helper method:", "matches:"))
            assertTrue(behaviorText.contains(feature), feature);
        var hit = replies.get(5).at("/result/structuredContent/matches/0/uri").asText();
        assertTrue(hit.contains("#"), hit);
        var section = exchange(server, JSON.writeValueAsString(java.util.Map.of("jsonrpc", "2.0", "id", "section",
                "method", "resources/read", "params", java.util.Map.of("uri", hit))));
        assertTrue(section.getFirst().at("/result/contents/0/text").asText().startsWith("#"));
        var queryGuide = exchange(server, """
                {"jsonrpc":"2.0","id":"query-guide","method":"resources/read","params":{"uri":"vernac://docs/ai/add-query.md"}}
                """);
        assertTrue(queryGuide.getFirst().at("/result/contents/0/text").asText()
                .contains("order by tour.title asc, id counting;"));
        assertEquals(-32002, replies.get(6).at("/error/code").asInt());
        assertEquals(-32700, replies.get(7).at("/error/code").asInt());
    }

    @Test
    void runsRealScenariosAndKeepsModelEditsInsideTheSelectedOverlay() throws Exception {
        var main = Files.createDirectories(root.resolve("src/main/vernac/proof"));
        var tests = Files.createDirectories(root.resolve("src/test/vernac/proof"));
        Files.writeString(main.resolve("model.vernac"), "namespace proof; value Counter(int); value Points(int amount);");
        Files.writeString(tests.resolve("counter.vernac"),
                "namespace proof; suite Checks { scenario count { given n = Counter(1); expect n.intValue equals 1; } }");
        var server = new VernacMcpServer(ScenarioDaemonLauncher.daemon(root, "domain"), root, "domain");

        var replies = exchange(server, """
                {"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-03-26"}}
                {"jsonrpc":"2.0","method":"notifications/initialized"}
                {"jsonrpc":"2.0","id":2,"method":"tools/call","params":{"name":"test_affected_saved","arguments":{"revision":0}}}
                {"jsonrpc":"2.0","id":3,"method":"tools/call","params":{"name":"test_affected_saved","arguments":{"revision":0}}}
                {"jsonrpc":"2.0","id":4,"method":"tools/call","params":{"name":"open_overlay","arguments":{"revision":0}}}
                {"jsonrpc":"2.0","id":5,"method":"tools/call","params":{"name":"preview_add_value_field","arguments":{"client":"1","revision":0,"path":"src/main/vernac/proof/model.vernac","type":"proof.Points","name":"bonus","fieldType":"int"}}}
                {"jsonrpc":"2.0","id":6,"method":"tools/call","params":{"name":"apply_checked","arguments":{"client":"1","revision":0,"edits":[{"kind":"put","path":"src/main/vernac/proof/model.vernac","text":"namespace proof; value Counter(int); value Points(int amount, int bonus);"}]}}}
                {"jsonrpc":"2.0","id":7,"method":"tools/call","params":{"name":"describe_type","arguments":{"client":"1","revision":1,"type":"proof.Points"}}}
                {"jsonrpc":"2.0","id":8,"method":"tools/call","params":{"name":"check_overlay","arguments":{"client":"1","revision":0}}}
                {"jsonrpc":"2.0","id":9,"method":"tools/call","params":{"name":"workspace_revision"}}
                """);

        assertEquals("2025-11-25", replies.getFirst().at("/result/protocolVersion").asText());
        assertEquals("PASSED", replies.get(1).at("/result/structuredContent/outcomes/proof.Checks.count").asText());
        assertTrue(replies.get(2).at("/result/structuredContent/outcomes").isEmpty());
        assertEquals("1", replies.get(3).at("/result/structuredContent/client").asText());
        assertTrue(replies.get(4).at("/result/structuredContent/edits/0/text").asText().contains("bonus"));
        assertTrue(replies.get(5).at("/result/structuredContent/applied").asBoolean());
        assertEquals("bonus", replies.get(6).at("/result/structuredContent/type/fields/1/name").asText());
        assertTrue(replies.get(7).at("/result/isError").asBoolean());
        assertEquals("stale_revision", replies.get(7).at("/result/structuredContent/code").asText());
        assertEquals(0, replies.get(8).at("/result/structuredContent/revision").asInt());
        assertFalse(Files.readString(main.resolve("model.vernac")).contains("bonus"));
    }

    @Test
    void roleFiltersToolsAndRejectsAnEntireMixedBatchBeforeApplyingIt() throws Exception {
        var main = Files.createDirectories(root.resolve("src/main/vernac/proof"));
        var tests = Files.createDirectories(root.resolve("src/test/vernac/proof"));
        Files.writeString(main.resolve("model.vernac"), "namespace proof; value Counter(int);");
        Files.writeString(tests.resolve("counter.vernac"),
                "namespace proof; suite Checks { scenario count { given n = Counter(1); expect n.intValue equals 1; } }");
        try (var daemon = ScenarioDaemonLauncher.daemon(root, "domain")) {
            var server = new VernacMcpServer(daemon, root, "domain", McpAgentRole.CODER);
            var replies = exchange(server, """
                    {"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-11-25"}}
                    {"jsonrpc":"2.0","method":"notifications/initialized"}
                    {"jsonrpc":"2.0","id":2,"method":"tools/call","params":{"name":"open_overlay","arguments":{"revision":0}}}
                    {"jsonrpc":"2.0","id":3,"method":"tools/call","params":{"name":"apply_checked","arguments":{"client":"1","revision":0,"edits":[{"kind":"put","path":"src/main/vernac/proof/model.vernac","text":"namespace proof; value Counter(int); value Points(int);"},{"kind":"delete","path":"src/main/vernac/../../test/vernac/proof/counter.vernac"}]}}}
                    {"jsonrpc":"2.0","id":4,"method":"tools/call","params":{"name":"apply_edits","arguments":{"client":"1","revision":0,"edits":[{"kind":"move","from":"src/main/vernac/proof/model.vernac","to":"src/test/vernac/proof/model.vernac"}]}}}
                    {"jsonrpc":"2.0","id":5,"method":"tools/call","params":{"name":"apply_checked","arguments":{"client":"1","revision":0,"edits":[{"kind":"put","path":"src/main/vernac/proof/model.vernac","text":"namespace proof; value Counter(int); value Points(int);"}]}}}
                    """);
            for (int denied : List.of(2, 3)) {
                assertTrue(replies.get(denied).at("/result/isError").asBoolean());
                assertEquals("agent_role_denied", replies.get(denied).at("/result/structuredContent/code").asText());
                assertTrue(replies.get(denied).at("/result/structuredContent/message").asText().contains("coder"));
            }
            assertTrue(replies.get(4).at("/result/structuredContent/applied").asBoolean());
            assertEquals(1, replies.get(4).at("/result/structuredContent/revision").asInt());
        }

        try (var daemon = ScenarioDaemonLauncher.daemon(root, "domain")) {
            var server = new VernacMcpServer(daemon, root, "domain", McpAgentRole.TESTER);
            var replies = exchange(server, """
                    {"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-11-25"}}
                    {"jsonrpc":"2.0","method":"notifications/initialized"}
                    {"jsonrpc":"2.0","id":2,"method":"tools/list"}
                    {"jsonrpc":"2.0","id":3,"method":"tools/call","params":{"name":"preview_create_aggregate"}}
                    {"jsonrpc":"2.0","id":4,"method":"tools/call","params":{"name":"open_overlay","arguments":{"revision":0}}}
                    {"jsonrpc":"2.0","id":5,"method":"tools/call","params":{"name":"apply_edits","arguments":{"client":"1","revision":0,"edits":[{"kind":"move","from":"src/main/vernac/proof/model.vernac","to":"src/test/vernac/proof/model.vernac"}]}}}
                    {"jsonrpc":"2.0","id":6,"method":"tools/call","params":{"name":"apply_edits","arguments":{"client":"1","revision":0,"edits":[{"kind":"delete","path":"src/test/vernac/proof/counter.vernac"}]}}}
                    """);
            var tools = replies.get(1).at("/result/tools").valueStream().map(tool -> tool.path("name").asText()).toList();
            assertFalse(tools.contains("preview_create_aggregate"));
            assertFalse(tools.contains("preview_add_value_field"));
            assertTrue(tools.containsAll(List.of("apply_edits", "describe_type", "test_scenario")));
            assertEquals("agent_role_denied", replies.get(2).at("/result/structuredContent/code").asText());
            assertEquals("agent_role_denied", replies.get(4).at("/result/structuredContent/code").asText());
            assertEquals(1, replies.get(5).at("/result/structuredContent/revision").asInt());
            assertTrue(Files.exists(tests.resolve("counter.vernac")));
        }
    }

    @Test
    void harnessPolicyProtectsDeclarationsInAMixedFileAndNarrowsToolDiscovery() throws Exception {
        var main = Files.createDirectories(root.resolve("src/main/vernac/proof"));
        var model = main.resolve("model.vernac");
        String original = "namespace proof; value Label(String); view Board() { page \"Old\" {} }";
        Files.writeString(model, original);
        var policy = root.resolve("harness.json");
        Files.writeString(policy, """
                {"roles":{"ux-designer":{"write":["views"],"tools":["open_overlay","apply_checked","list_symbols","preview_create_aggregate"]}}}
                """);
        var role = McpAgentRole.load(policy, "ux-designer");
        assertThrows(IllegalArgumentException.class, () -> McpAgentRole.load(policy, "unknown"));
        try (var daemon = ScenarioDaemonLauncher.daemon(root, "domain")) {
            var server = new VernacMcpServer(daemon, root, "domain", role);
            var tools = exchange(server, """
                    {"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-11-25"}}
                    {"jsonrpc":"2.0","method":"notifications/initialized"}
                    {"jsonrpc":"2.0","id":2,"method":"tools/list"}
                    {"jsonrpc":"2.0","id":3,"method":"tools/call","params":{"name":"open_overlay","arguments":{"revision":0}}}
                    """).get(1).at("/result/tools");
            assertEquals(List.of("apply_checked", "list_symbols", "open_overlay"),
                    tools.valueStream().map(tool -> tool.path("name").asText()).toList());

            String updated = original.replace("Old", "New");
            for (String forbidden : List.of(updated.replace("Label(String)", "Label(int)"),
                    updated.replace("value Label(String);", ""), updated.replace("namespace proof", "namespace other"),
                    updated.replace("value Label", "import another.Name; value Label"))) {
                var denied = applyModel(server, forbidden);
                assertEquals("agent_role_denied", denied.at("/result/structuredContent/code").asText());
                assertTrue(denied.at("/result/structuredContent/message").asText().contains("ux-designer"));
            }
            assertTrue(applyModel(server, updated).at("/result/structuredContent/applied").asBoolean());
            assertEquals(original, Files.readString(model));
        }
    }

    private static JsonNode applyModel(VernacMcpServer server, String source) throws Exception {
        var request = JSON.createObjectNode().put("jsonrpc", "2.0").put("id", 4).put("method", "tools/call");
        var arguments = request.putObject("params").put("name", "apply_checked").putObject("arguments");
        arguments.put("client", "1").put("revision", 0);
        arguments.putArray("edits").addObject().put("kind", "put")
                .put("path", "src/main/vernac/proof/model.vernac").put("text", source);
        return exchange(server, JSON.writeValueAsString(request)).getFirst();
    }

    private static List<JsonNode> exchange(VernacMcpServer server, String requests) throws Exception {
        var output = new StringWriter();
        server.serve(new StringReader(requests), output);
        return output.toString().lines().map(JSON::readTree).toList();
    }
}
