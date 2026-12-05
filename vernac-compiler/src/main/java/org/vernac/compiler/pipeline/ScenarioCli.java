// Copyright 2026 Danny Reinhold
// SPDX-License-Identifier: Apache-2.0
package org.vernac.compiler.pipeline;

import org.vernac.compiler.analyzer.SemanticValidationException;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Map;
import java.util.Set;

/** CLI for a saved workspace check, test run, application build or local daemon session. */
public final class ScenarioCli {
    private static final class Json {
        private static final JsonMapper MAPPER = JsonMapper.builder().build();
    }

    private ScenarioCli() { }

    public static void main(String[] args) {
        var output = new PrintStream(System.out, true, StandardCharsets.UTF_8);
        System.setOut(System.err);
        System.exit(execute(args, output));
    }

    private static int execute(String[] args, PrintStream output) {
        try {
            if (args.length < 1) return usage(output);
            if (args[0].equals("editor")) {
                if (args.length < 3 || args.length > 4
                        || args.length == 4 && !ScenarioDaemonLauncher.PROFILES.contains(args[3])) return 2;
                try {
                    WarmWorkspace.bridgeEditor(Path.of(args[1]), args.length == 4 ? args[3] : null,
                            Path.of(args[2]), System.in, output);
                    return 0;
                } catch (IOException | RuntimeException failure) {
                    System.err.println("Vernac editor bridge: " + failure.getMessage());
                    return 2;
                }
            }
            if (args[0].equals("migrate-java-bodies")) {
                var migration = new JavaBodyMigration();
                if (args.length >= 3 && Set.of("--preview", "--apply", "--check").contains(args[1])) {
                    var roots = Arrays.stream(args, 2, args.length).map(Path::of).toList();
                    var preview = migration.preview(roots);
                    if (args[1].equals("--check")) {
                        var changedFiles = preview.changes().stream().map(JavaBodyMigration.Change::path).toList();
                        write(output, Map.of("filesScanned", preview.filesScanned(), "changedFiles", changedFiles));
                        return changedFiles.isEmpty() ? 0 : 1;
                    }
                    write(output, args[1].equals("--apply") ? migration.apply(preview) : preview);
                    return 0;
                }
                if (args.length != 2 || args[1].startsWith("--")) return usage(output);
                var file = Path.of(args[1]);
                output.print(migration.rewrite(file.toString(), Files.readString(file)));
                output.flush();
                return 0;
            }
            if (args[0].equals("model")) return model(args, output);
            if (args[0].equals("build")) return build(args, output);
            if (!Set.of("check", "test", "daemon", "mcp").contains(args[0])) return usage(output);
            boolean test = args[0].equals("test");
            int next = 1;
            boolean warm = (test || args[0].equals("check")) && next < args.length && args[next].equals("--warm");
            if (warm) next++;
            Path root = Path.of(".");
            if (next < args.length && !args[next].startsWith("--")) root = Path.of(args[next++]);
            String profile = null;
            if (next < args.length && ScenarioDaemonLauncher.PROFILES.contains(args[next])) profile = args[next++];
            String scenario = null;
            boolean opaqueChange = warm && test && args.length - next == 1 && args[next].equals("--opaque-change");
            if (opaqueChange) next++;
            McpAgentRole agentRole = McpAgentRole.FULL;
            if (args[0].equals("mcp")) {
                String name = null;
                Path policy = null;
                while (next < args.length) {
                    if (args.length - next < 2) return usage(output);
                    String option = args[next++];
                    String value = args[next++];
                    if (option.equals("--agent-role") && name == null && !value.isBlank()) name = value;
                    else if (option.equals("--agent-policy") && policy == null && !value.isBlank()) policy = Path.of(value);
                    else return usage(output);
                }
                if (policy != null && name == null) return usage(output);
                if (name != null) agentRole = policy == null ? McpAgentRole.parse(name) : McpAgentRole.load(policy, name);
            }
            if (next < args.length) {
                if (!test || args.length - next != 2 || !args[next].equals("--scenario") || args[next + 1].isBlank()) {
                    return usage(output);
                }
                scenario = args[next + 1];
            }
            if (args[0].equals("mcp")) {
                try (var daemon = ScenarioDaemonLauncher.daemon(root, profile)) {
                    new VernacMcpServer(daemon, root, profile, agentRole).serve(
                            new InputStreamReader(System.in, StandardCharsets.UTF_8),
                            new OutputStreamWriter(output, StandardCharsets.UTF_8));
                    return 0;
                } catch (IOException | RuntimeException failure) {
                    System.err.println("Vernac MCP: " + failure.getMessage());
                    return 2;
                }
            }
            if (args[0].equals("daemon")) {
                ScenarioDaemonLauncher.serve(root, profile, new InputStreamReader(System.in, StandardCharsets.UTF_8),
                        new OutputStreamWriter(output, StandardCharsets.UTF_8));
                return 0;
            }
            if (warm) {
                var reply = !test ? WarmWorkspace.check(root, profile)
                        : scenario == null ? WarmWorkspace.testAffected(root, profile, opaqueChange)
                        : WarmWorkspace.testScenario(root, profile, scenario);
                write(output, reply);
                if (reply.has("error")) return reply.path("error").asText().equals("diagnostics") ? 1 : 2;
                if (test) {
                    var outcomes = reply.path("outcomes");
                    if (!outcomes.isObject()) return 2;
                    for (var outcome : outcomes) {
                        if (!outcome.asText().equals("PASSED")) return 1;
                    }
                    return 0;
                }
                return reply.path("valid").asBoolean() ? 0 : 1;
            }
            var workspace = ScenarioDaemonLauncher.openWorkspace(root, profile, ScenarioDaemonLauncher.classpath());
            long revision = workspace.revision();
            if (!test) {
                var check = workspace.check(revision);
                write(output, Map.of("revision", revision, "valid", check.valid(), "phase", "model", "diagnostics", check.diagnostics()));
                return check.valid() ? 0 : 1;
            }
            try {
                var run = scenario == null ? workspace.run(revision, false) : workspace.runScenario(revision, scenario);
                write(output, run);
                return run.outcomes().values().stream().allMatch(value -> value == ScenarioRunSession.Outcome.PASSED) ? 0 : 1;
            } catch (InProcessScenarioExecutor.CompilationFailure failure) {
                write(output, Map.of("error", "scenario_compilation_failed", "phase", failure.phase(), "message", failure.explanation(profile),
                        "diagnostics", failure.diagnostics()));
                return 2;
            }
        } catch (SemanticValidationException failure) {
            write(output, Map.of("error", "diagnostics", "diagnostics", failure.diagnostics()));
            return 1;
        } catch (IOException | IllegalArgumentException | IllegalStateException failure) {
            write(output, Map.of("error", "execution_error", "message", String.valueOf(failure.getMessage())));
            return 2;
        }
    }

    private static int model(String[] args, PrintStream output) throws IOException {
        if (args.length < 2) return usage(output);
        var operation = switch (args[1]) {
            case "list" -> "listSymbols";
            case "describe" -> "describeSymbol";
            case "relationships" -> "findRelationships";
            default -> null;
        };
        if (operation == null) return usage(output);
        var fields = switch (operation) {
            case "listSymbols" -> Set.of("namespace", "module", "kind", "query", "owner", "offset", "limit");
            case "describeSymbol" -> Set.of("symbol");
            default -> Set.of("symbol", "direction", "kind", "offset", "limit");
        };
        var request = Json.MAPPER.createObjectNode();
        var seen = new java.util.HashSet<String>();
        Path root = Path.of(".");
        String profile = null;
        for (int index = 2; index < args.length; index += 2) {
            String flag = args[index];
            if (!flag.startsWith("--") || index + 1 == args.length || !seen.add(flag)) return usage(output);
            String value = args[index + 1];
            String key = flag.substring(2);
            switch (key) {
                case "workspace" -> root = Path.of(value);
                case "profile" -> {
                    if (!ScenarioDaemonLauncher.PROFILES.contains(value)) return usage(output);
                    profile = value;
                }
                default -> {
                    if (!fields.contains(key)) return usage(output);
                    if (key.equals("offset") || key.equals("limit")) request.put(key, Integer.parseInt(value));
                    else request.put(key, value);
                }
            }
        }
        var reply = WarmWorkspace.inspect(root, profile, operation, request);
        write(output, reply);
        if (!reply.has("error")) return 0;
        return reply.path("error").asText().equals("diagnostics") ? 1 : 2;
    }

    private static int build(String[] args, PrintStream output) throws IOException {
        boolean development = false;
        Path workspace = null;
        for (int index = 1; index < args.length; index++) {
            String argument = args[index];
            if (argument.equals("--dev") && !development) development = true;
            else if (!argument.startsWith("--") && workspace == null) workspace = Path.of(argument);
            else return usage(output);
        }
        Path root = (workspace == null ? Path.of(".") : workspace).toRealPath();
        if (development) {
            var reply = DevelopmentBuildServer.request(root);
            output.writeBytes(reply.json());
            output.println();
            return reply.exitCode();
        }
        if (Files.isRegularFile(root.resolve(StandaloneProjectBuild.DESCRIPTOR))) {
            if (Files.isRegularFile(root.resolve("pom.xml")))
                throw new IllegalArgumentException("Use either pom.xml or " + StandaloneProjectBuild.DESCRIPTOR);
            var artifact = StandaloneProjectBuild.packageProject(root);
            if (artifact != null) {
                write(output, Map.of("built", true, "backend", "vernac", "workspace", root.toString(),
                        "artifact", artifact.toString()));
                return 0;
            }
            write(output, Map.of("built", false, "backend", "vernac", "workspace", root.toString(),
                    "error", "build_failed"));
            return 1;
        }
        int status = MavenProjectBuild.packageProject(root);
        if (status == 0) {
            write(output, Map.of("built", true, "backend", "maven", "workspace", root.toString()));
            return 0;
        }
        write(output, Map.of("built", false, "backend", "maven", "workspace", root.toString(),
                "error", "build_failed", "mavenExitCode", status));
        return 1;
    }

    private static int usage(PrintStream output) {
        write(output, Map.of("error", "usage", "message",
                "Usage: vernac <check [--warm]|test [--warm]|daemon|mcp> [workspace [domain|mvc|postgres]]"
                        + " [--scenario <id> | --opaque-change (warm affected tests only) | --agent-role <name> [--agent-policy <file>] (MCP only)] or vernac build [--dev] [workspace]"
                        + " or vernac model <list|describe|relationships> [--workspace <path>] [--profile <profile>] [--symbol <id>] [filters]"
                        + " or vernac migrate-java-bodies <source.vernac> | [--preview|--apply|--check] <source-root> [source-root...]"));
        return 2;
    }

    private static void write(PrintStream output, Object result) {
        output.println(Json.MAPPER.writeValueAsString(result));
    }
}
