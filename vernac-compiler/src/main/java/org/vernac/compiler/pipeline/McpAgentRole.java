// Copyright 2026 Danny Reinhold
// SPDX-License-Identifier: Apache-2.0
package org.vernac.compiler.pipeline;

import org.antlr.v4.runtime.ParserRuleContext;
import org.antlr.v4.runtime.misc.Interval;
import org.vernac.compiler.parser.VernacParser;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/** Harness-selected permissions for a single MCP connection. */
record McpAgentRole(String name, Set<Area> writable, Set<String> tools) {
    private static final Path MAIN = Path.of("src/main/vernac");
    private static final Path TESTS = Path.of("src/test/vernac");
    private static final JsonMapper JSON = JsonMapper.builder().build();

    enum Area { MAIN, TESTS, DOMAIN, VIEWS, MVC, APPLICATION, INTEGRATIONS, AUTHORIZATION, VOCABULARY }

    static final McpAgentRole FULL = preset("full", Area.MAIN, Area.TESTS);
    static final McpAgentRole CODER = preset("coder", Area.MAIN);
    static final McpAgentRole TESTER = preset("tester", Area.TESTS);
    static final McpAgentRole REVIEWER = preset("reviewer");

    private static McpAgentRole preset(String name, Area... writable) {
        return new McpAgentRole(name, Set.of(writable), VernacMcpServer.toolNames());
    }

    McpAgentRole {
        writable = Set.copyOf(writable);
        tools = Set.copyOf(tools);
    }

    static McpAgentRole parse(String argument) {
        return switch (argument) {
            case "full" -> FULL;
            case "coder" -> CODER;
            case "tester" -> TESTER;
            case "reviewer" -> REVIEWER;
            default -> throw new IllegalArgumentException("Unknown MCP agent role. Select a role with --agent-policy.");
        };
    }

    static McpAgentRole load(Path path, String name) throws IOException {
        JsonNode document = JSON.readTree(path.toFile());
        if (document == null || !document.isObject() || !document.propertyNames().equals(Set.of("roles"))
                || !document.path("roles").isObject())
            throw new IllegalArgumentException("Expected an MCP policy object with a roles map.");
        JsonNode role = document.path("roles").path(name);
        if (!role.isObject()) throw new IllegalArgumentException("Unknown MCP agent policy role: " + name);
        if (!Set.of("write", "tools").containsAll(role.propertyNames()))
            throw new IllegalArgumentException("Unknown key in MCP agent policy role: " + name);
        var writable = new HashSet<Area>();
        for (String area : strings(role.path("write"), "write")) {
            try {
                if (!writable.add(Area.valueOf(area.toUpperCase(Locale.ROOT))))
                    throw new IllegalArgumentException("Duplicate MCP write area: " + area);
            } catch (IllegalArgumentException failure) {
                throw new IllegalArgumentException("Invalid MCP write area: " + area, failure);
            }
        }
        var tools = role.has("tools") ? strings(role.path("tools"), "tools") : VernacMcpServer.toolNames();
        if (!VernacMcpServer.toolNames().containsAll(tools))
            throw new IllegalArgumentException("Unknown tool in MCP agent policy role: " + name);
        return new McpAgentRole(name, writable, tools);
    }

    private static Set<String> strings(JsonNode array, String field) {
        if (!array.isArray()) throw new IllegalArgumentException("Expected an array for MCP policy " + field);
        var values = new HashSet<String>();
        for (var entry : array) {
            if (!entry.isString() || entry.asText().isBlank() || !values.add(entry.asText()))
                throw new IllegalArgumentException("Expected distinct nonblank strings in MCP policy " + field);
        }
        return values;
    }

    boolean allows(String name, String operation) {
        return tools.contains(name) && switch (operation) {
            case "previewAddValueField", "previewCreateAggregate" -> allowsArea(Area.DOMAIN);
            case "apply", "applyChecked" -> !writable.isEmpty();
            default -> true;
        };
    }

    private boolean allowsArea(Area area) {
        return writable.contains(area) || (area != Area.TESTS && writable.contains(Area.MAIN));
    }

    private boolean canEditMain() {
        return writable.stream().anyMatch(area -> area != Area.TESTS);
    }

    String instructions() {
        var areas = writable.stream().map(area -> area.name().toLowerCase(Locale.ROOT)).sorted().toList();
        return "MCP agent role: " + name + ". Writable areas: " + (areas.isEmpty() ? "none" : String.join(", ", areas)) + ".";
    }

    String denial(String tool) {
        return "MCP agent role '" + name + "' cannot call " + tool + ". " + instructions();
    }

    void checkPaths(Path workspace, List<VersionedSources.Edit> edits) {
        Path root = workspace.toAbsolutePath().normalize();
        for (var edit : edits) {
            var paths = switch (edit) {
                case VersionedSources.Put put -> List.of(put.path());
                case VersionedSources.Delete delete -> List.of(delete.path());
                case VersionedSources.Move move -> List.of(move.from(), move.to());
            };
            for (Path path : paths) {
                Path target = root.resolve(path).normalize();
                if (canEditMain() && target.startsWith(root.resolve(MAIN))
                        || allowsArea(Area.TESTS) && target.startsWith(root.resolve(TESTS))) continue;
                String location = target.startsWith(root) ? root.relativize(target).toString() : "outside the workspace";
                throw new Denied("MCP agent role '" + name + "' cannot edit " + location + ". " + instructions());
            }
        }
    }

    boolean checksDeclarations() {
        return canEditMain() && !writable.contains(Area.MAIN);
    }

    void checkDeclarations(Path root, Map<Path, String> before, Map<Path, String> after) {
        var paths = new java.util.TreeSet<Path>(before.keySet());
        paths.addAll(after.keySet());
        for (Path path : paths) {
            if (!path.startsWith(root.resolve(MAIN))) continue;
            String previous = before.get(path);
            String proposed = after.get(path);
            if (Objects.equals(previous, proposed)) continue;
            var location = root.relativize(path).toString();
            var oldProtected = protectedDeclarations(location, previous);
            var newProtected = protectedDeclarations(location, proposed);
            if (!oldProtected.equals(newProtected))
                throw new Denied("MCP agent role '" + name + "' cannot change protected declarations, namespace or imports in "
                        + location + ". " + instructions());
        }
    }

    private List<String> protectedDeclarations(String location, String source) {
        if (source == null) return List.of();
        var tree = new VernacSourceParser().parser(location, source).compilationUnit();
        var protectedText = new ArrayList<String>();
        for (var declaration : tree.topLevelDeclaration())
            if (!allowsArea(area(declaration))) protectedText.add(sourceText(declaration));
        if (protectedText.isEmpty()) return List.of();
        protectedText.add(sourceText(tree.namespaceDeclaration()));
        for (var imported : tree.importDeclaration()) protectedText.add(sourceText(imported));
        return protectedText;
    }

    private static String sourceText(ParserRuleContext node) {
        return node.getStart().getInputStream().getText(
                Interval.of(node.getStart().getStartIndex(), node.getStop().getStopIndex()));
    }

    private static Area area(VernacParser.TopLevelDeclarationContext d) {
        return switch (d.getChild(0)) {
            case VernacParser.WebViewDefinitionContext ignored -> Area.VIEWS;
            case VernacParser.InboundHttpAdapterDefinitionContext a ->
                    a.transport.getText().equals("mvc") ? Area.MVC : Area.INTEGRATIONS;
            case VernacParser.TermDefinitionContext ignored -> Area.VOCABULARY;
            case VernacParser.UsecaseDefinitionContext ignored -> Area.APPLICATION;
            case VernacParser.ListenerDefinitionContext ignored -> Area.APPLICATION;
            case VernacParser.PortDefinitionContext ignored -> Area.INTEGRATIONS;
            case VernacParser.OutboundAdapterDefinitionContext ignored -> Area.INTEGRATIONS;
            case VernacParser.PermissionDefinitionContext ignored -> Area.AUTHORIZATION;
            case VernacParser.RoleDefinitionContext ignored -> Area.AUTHORIZATION;
            case VernacParser.IdDeclarationContext ignored -> Area.DOMAIN;
            case VernacParser.ValueDefinitionContext ignored -> Area.DOMAIN;
            case VernacParser.EventDefinitionContext ignored -> Area.DOMAIN;
            case VernacParser.EntityDefinitionContext ignored -> Area.DOMAIN;
            case VernacParser.AggregateDefinitionContext ignored -> Area.DOMAIN;
            case VernacParser.RepositoryDefinitionContext ignored -> Area.DOMAIN;
            case VernacParser.DomainServiceDefinitionContext ignored -> Area.DOMAIN;
            default -> Area.MAIN;
        };
    }

    static final class Denied extends RuntimeException {
        Denied(String message) { super(message); }
    }
}
