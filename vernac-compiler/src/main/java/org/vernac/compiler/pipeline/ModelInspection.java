// Copyright 2026 Danny Reinhold
// SPDX-License-Identifier: Apache-2.0
package org.vernac.compiler.pipeline;

import org.vernac.compiler.analyzer.CompilerDiagnostic;
import org.vernac.compiler.analyzer.SemanticValidationException;
import org.vernac.compiler.ast.*;
import org.vernac.compiler.generator.NativeValidationCompiler;
import org.vernac.compiler.modules.ModuleDefinition;
import org.vernac.compiler.modules.ModuleDescriptor;
import org.vernac.compiler.symbols.ResolvedType;
import org.vernac.compiler.tooling.VernacModelQueries;
import tools.jackson.databind.JsonNode;

import java.nio.file.Path;
import java.util.*;

final class ModelInspection {
    private static final String COVERAGE = "Direct compiler references. Java bodies, providers and fixtures can hide relationships.";
    private static final Set<String> KINDS = Set.of("id", "value_object", "enum", "collection", "entity",
            "aggregate", "event", "repository", "port", "outbound_adapter", "inbound_adapter", "use_case",
            "permission", "role", "domain_service", "listener", "view", "component", "scenario", "term", "validation");
    private static final Set<String> VALIDATED_KINDS = Set.of("aggregate", "entity", "value_object", "enum",
            "event", "use_case", "domain_service", "outbound_adapter");
    private static final Set<String> RELATIONS = Set.of("uses", "accepts", "returns", "requires_permission",
            "grants_permission", "invokes", "renders", "listens_to", "implements", "manages", "calls",
            "modifies", "writes", "emits", "field_type", "scenario_reference", "documents", "validates");

    record Position(String path, int line, int column) { }
    record Symbol(String id, String kind, String namespace, String module, String origin, Position source) { }
    record Edge(String from, String to, String kind, String detail, Position source) { }
    record Parameter(String name, String type, boolean optional) { }
    record Operation(String name, List<Parameter> parameters, String returns, String effect) { }

    private record Validation(String owner, Operation operation, ValidationRuleNode rule) { }

    private final Path root;
    private final ResolvedProject project;
    private final Map<String, Symbol> symbols = new TreeMap<>();
    private final Map<String, String> viewTemplates = new HashMap<>();
    private final Map<String, Path> sourcePaths = new HashMap<>();
    private final Map<SourceLocation, String> locations = new HashMap<>();
    private final Map<String, TopLevelDefinition> definitions = new HashMap<>();
    private final Map<String, VernacScenarioCompiler.ScenarioReferences> scenarios = new HashMap<>();
    private final Map<String, TermNode> terms = new HashMap<>();
    private final Map<String, Validation> validations = new HashMap<>();
    private final Map<String, List<String>> validationIds = new HashMap<>();
    private final Map<String, Set<Edge>> incident = new HashMap<>();
    private static final Comparator<Edge> EDGE_ORDER = Comparator.comparing(Edge::kind)
            .thenComparing(Edge::from).thenComparing(Edge::to).thenComparing(Edge::detail)
            .thenComparing(edge -> edge.source().path()).thenComparingInt(edge -> edge.source().line())
            .thenComparingInt(edge -> edge.source().column());
    private final String scenarioCatalog;
    private final boolean modelHasErrors;

    ModelInspection(Path root, ResolvedProject project, List<VernacScenarioCompiler.ScenarioReferences> cases,
                    Map<Path, String> configuration, List<ModuleDescriptor> modules,
                    List<NativeValidationCompiler.ModelRelation> nativeRelations) {
        this.root = root;
        this.project = project;
        modelHasErrors = project.diagnostics().stream().anyMatch(d -> d.severity() == CompilerDiagnostic.Severity.ERROR);
        scenarioCatalog = cases == null ? "unavailable" : "available";
        var localModules = new HashMap<Path, String>();
        configuration.forEach((path, text) -> {
            if (!path.getFileName().toString().equals(ModuleDefinition.FILE)) return;
            try {
                localModules.put(path, ModuleDefinition.parse(path, text).name());
            } catch (SemanticValidationException ignored) {
                // The compiler diagnostics report malformed module manifests.
            }
        });
        var externalModules = new HashMap<String, String>();
        for (var module : modules) {
            module.exports().forEach(export -> externalModules.put(export.identity(), module.module()));
            module.components().forEach(component -> externalModules.put(component.identity(), module.module()));
        }
        for (var source : project.project().sources()) {
            String namespace = source.unit().namespace();
            for (var definition : source.unit().definitions()) {
                String name = name(definition);
                String id = namespace + "." + name;
                String kind = kind(definition);
                // Views and roles have separate name scopes and may share a type's qualified name.
                if (definition instanceof WebViewNode || definition instanceof RoleNode)
                    id = kind + ":" + id;
                String module = source.external() ? externalModules.get(id) : localModule(localModules, namespace);
                if (symbols.putIfAbsent(id, symbol(id, kind, namespace, module, source.external(),
                        definition.location())) != null) continue;
                definitions.put(id, definition);
                sourcePaths.put(id, source.path());
                if (definition instanceof WebViewNode view && !view.component())
                    viewTemplates.put(WebViewNode.template(namespace, view.name()), id);
                locations.put(definition.location(), id);
                indexMembers(id, definition);
            }
            for (var candidate : project.project().symbols().inNamespace(namespace)) {
                if (!candidate.sourceFile().equals(source.path()) || candidate.kind() != org.vernac.compiler.symbols.TypeSymbol.Kind.COLLECTION)
                    continue;
                String id = candidate.identity().qualifiedName();
                symbols.putIfAbsent(id, symbol(id, "collection", namespace,
                        source.external() ? externalModules.get(id) : localModule(localModules, namespace),
                        source.external(), candidate.location()));
                locations.putIfAbsent(candidate.location(), id);
            }
        }
        for (var source : project.project().sources()) {
            String namespace = source.unit().namespace();
            for (var term : source.unit().terms()) {
                String id = "term:" + namespace + ":" + term.name();
                String modelId = namespace + "." + term.name();
                String module = source.external() ? externalModules.get(modelId) : localModule(localModules, namespace);
                if (symbols.putIfAbsent(id, symbol(id, "term", namespace, module, source.external(), term.location())) != null)
                    continue;
                terms.put(id, term);
                var documented = symbols.get(modelId);
                if (documented != null && documented.namespace().equals(namespace)) {
                    edge(id, modelId, "documents", "", term.location());
                }
            }
        }
        definitions.forEach((id, definition) -> {
            declarationEdges(id, definition);
            indexValidations(id, definition);
        });
        if (!modelHasErrors) for (var relation : nativeRelations)
            edge(locations.get(relation.owner().location()), locations.get(relation.target()), relation.kind(),
                    relation.detail(), relation.source());
        if (cases != null) for (var scenario : cases) {
            String id = scenario.id();
            String namespace = id.substring(0, id.lastIndexOf('.', id.lastIndexOf('.') - 1));
            String key = "scenario:" + id;
            scenarios.put(key, scenario);
            symbols.put(key, symbol(key, "scenario", namespace, localModule(localModules, namespace), false, scenario.location()));
            for (var reference : scenario.directReferences())
                edge(key, locations.get(reference.declaration()), "scenario_reference", "", reference.source());
        }
    }

    private void indexValidations(String owner, TopLevelDefinition definition) {
        if (symbols.get(owner).origin().equals("dependency")) return;
        var rules = switch (definition) {
            case AggregateNode node -> node.validations();
            case EntityNode node -> node.validations();
            case ValueObjectNode node -> node.validations();
            case EventNode node -> node.validations();
            case UseCaseNode node -> node.validations();
            default -> List.<ValidationRuleNode>of();
        };
        rules.forEach(rule -> addValidation(owner, null, rule));
        var methods = switch (definition) {
            case DomainServiceNode node -> node.methods();
            case OutboundAdapterNode node -> node.methods();
            default -> List.<ServiceMethodNode>of();
        };
        methods.forEach(method -> method.validations()
                .forEach(rule -> addValidation(owner, operation(method.method()), rule)));
    }

    private void addValidation(String owner, Operation operation, ValidationRuleNode rule) {
        var parent = symbols.get(owner);
        var siblings = validationIds.computeIfAbsent(owner, ignored -> new ArrayList<>());
        String id = "validation:" + owner + "#" + (siblings.size() + 1);
        siblings.add(id);
        symbols.put(id, symbol(id, "validation", parent.namespace(), parent.module(), false, rule.location()));
        validations.put(id, new Validation(owner, operation, rule));
        edge(id, owner, "validates", "", rule.location());
    }

    private String localModule(Map<Path, String> modules, String namespace) {
        var manifest = project.project().sourceRoot().resolve(namespace.replace('.', '/')).resolve(ModuleDefinition.FILE);
        return modules.getOrDefault(manifest, modules.get(root.resolve(ModuleDefinition.FILE)));
    }

    private Symbol symbol(String id, String kind, String namespace, String module, boolean external, SourceLocation source) {
        return new Symbol(id, kind, namespace, module, external ? "dependency" : "workspace", position(source));
    }

    private Position position(SourceLocation source) {
        String path = source.sourceName().replace('\\', '/');
        String workspace = root.toString().replace('\\', '/') + "/";
        return new Position(path.startsWith(workspace) ? path.substring(workspace.length()) : path,
                source.line(), source.column());
    }

    private void indexMembers(String id, TopLevelDefinition definition) {
        for (var member : switch (definition) {
            case AggregateNode node -> concat(node.fields(), node.methods());
            case EntityNode node -> concat(node.fields(), node.methods());
            case ValueObjectNode node -> concat(node.fields(), node.methods());
            case EventNode node -> node.fields();
            case PermissionNode node -> node.members();
            case PortNode node -> node.methods();
            default -> List.<AstNode>of();
        }) locations.putIfAbsent(member.location(), id);
        if (definition instanceof InboundHttpAdapterNode adapter)
            adapter.endpoints().forEach(endpoint -> locations.putIfAbsent(endpoint.location(), id));
    }

    private static List<AstNode> concat(List<? extends AstNode> first, List<? extends AstNode> second) {
        var nodes = new ArrayList<AstNode>(first);
        nodes.addAll(second);
        return nodes;
    }

    private void declarationEdges(String id, TopLevelDefinition definition) {
        switch (definition) {
            case UseCaseNode operation -> {
                operation.parameters().forEach(field -> typeEdge(id, field.type(), "accepts", field.name()));
                operation.injections().forEach(field -> typeEdge(id, field.type(), "uses", field.name()));
                operation.resultType().ifPresent(type -> typeEdge(id, type, "returns", ""));
                operation.resultFields().forEach(field -> typeEdge(id, field.type(), "returns", field.name()));
                operation.authorization().ifPresent(rule -> authorization(id, rule, "requires_permission"));
            }
            case AggregateNode node -> fieldEdges(id, node.fields());
            case EntityNode node -> fieldEdges(id, node.fields());
            case ValueObjectNode node -> fieldEdges(id, node.fields());
            case EventNode node -> fieldEdges(id, node.fields());
            case RoleNode role -> role.permissions().forEach(rule -> authorization(id, rule, "grants_permission"));
            case ListenerNode listener -> typeEdge(id, listener.eventType(), "listens_to", listener.deferred() ? "deferred" : "synchronous");
            case OutboundAdapterNode adapter -> typeEdge(id, adapter.portType(), "implements", "");
            case RepositoryNode repository -> {
                var scope = project.scopes().get(sourcePaths.get(id));
                if (scope != null && scope.resolve(repository.aggregateName(), repository.location()).type()
                        .orElse(null) instanceof ResolvedType.Declared declared)
                    edge(id, declared.symbol().identity().qualifiedName(), "manages", "", repository.location());
            }
            case InboundHttpAdapterNode adapter -> {
                var resolved = project.inboundAdapters().get(adapter);
                if (resolved == null) break;
                for (var endpoint : resolved.endpoints()) {
                    var source = endpoint.source();
                    edge(id, endpoint.dependency().symbol().identity().qualifiedName(), "invokes", source.name(), source.location());
                    source.view().filter(InboundHttpAdapterNode.View::generated).ifPresent(view ->
                            edge(id, viewTemplates.get(view.template()), "renders", source.name(), source.location()));
                }
            }
            default -> { }
        }
    }

    private void fieldEdges(String id, List<FieldNode> fields) {
        fields.forEach(field -> typeEdge(id, field.type(), "field_type", field.name()));
    }

    private void authorization(String id, AuthorizationNode rule, String relation) {
        switch (rule) {
            case AuthorizationNode.Permission permission -> typeEdge(id, permission.type(), relation,
                    permission.member() + permission.resource().map(resource -> " on " + resource).orElse(""));
            case AuthorizationNode.Group group -> group.children().forEach(child -> authorization(id, child, relation));
            case AuthorizationNode.Mode ignored -> { }
        }
    }

    private void typeEdge(String id, TypeNode type, String kind, String detail) {
        ResolvedType resolved = project.types().get(type);
        if (resolved == null) {
            var scope = project.scopes().get(sourcePaths.get(id));
            if (scope != null) resolved = scope.resolve(type.name(), type.location()).type().orElse(null);
        }
        if (resolved instanceof ResolvedType.Declared declared)
            edge(id, declared.symbol().identity().qualifiedName(), kind, detail, type.location());
    }

    private void edge(String from, String to, String kind, String detail, SourceLocation source) {
        if (from == null || to == null || !symbols.containsKey(from) || !symbols.containsKey(to)) return;
        var edge = new Edge(from, to, kind, detail, position(source));
        incident.computeIfAbsent(from, ignored -> new LinkedHashSet<>()).add(edge);
        if (!from.equals(to)) incident.computeIfAbsent(to, ignored -> new LinkedHashSet<>()).add(edge);
    }

    Map<String, Object> query(long revision, String operation, JsonNode request) {
        var result = new LinkedHashMap<String, Object>();
        result.put("revision", revision);
        result.put("coverage", COVERAGE);
        result.put("scenarioCatalog", scenarioCatalog);
        result.put("modelHasErrors", modelHasErrors);
        switch (operation) {
            case "listSymbols" -> {
                String namespace = text(request, "namespace");
                String module = text(request, "module");
                String kind = filter(request, "kind", KINDS);
                String owner = text(request, "owner");
                String query = text(request, "query").toLowerCase(Locale.ROOT);
                page(result, "symbols", symbols.values().stream()
                        .filter(s -> namespace.isEmpty() || s.namespace().equals(namespace) || s.namespace().startsWith(namespace + "."))
                        .filter(s -> module.isEmpty() || module.equals(s.module()))
                        .filter(s -> kind.isEmpty() || kind.equals(s.kind()))
                        .filter(s -> owner.isEmpty() || belongsTo(s.id(), owner))
                        .filter(s -> matches(s.id(), query)).toList(), request);
            }
            case "describeSymbol" -> {
                var symbol = requireSymbol(request);
                result.put("symbol", symbol);
                describe(result, symbol.id());
            }
            case "findRelationships" -> {
                var symbol = requireSymbol(request);
                String direction = filter(request, "direction", Set.of("incoming", "outgoing", "both"));
                String kind = filter(request, "kind", RELATIONS);
                result.put("symbol", symbol);
                var related = incident.getOrDefault(symbol.id(), Set.of()).stream().filter(edge -> kind.isEmpty() || kind.equals(edge.kind()))
                        .filter(edge -> (!direction.equals("outgoing") && edge.to().equals(symbol.id()))
                                || (!direction.equals("incoming") && edge.from().equals(symbol.id())))
                        .sorted(EDGE_ORDER)
                        .toList();
                page(result, "relationships", related, request);
            }
            default -> throw new IllegalArgumentException("Unknown model query: " + operation);
        }
        return result;
    }

    private boolean belongsTo(String id, String owner) {
        var validation = validations.get(id);
        return validation != null && validation.owner().equals(owner);
    }

    private boolean matches(String id, String query) {
        if (id.toLowerCase(Locale.ROOT).contains(query)) return true;
        var validation = validations.get(id);
        return validation != null && (validation.rule().message().toLowerCase(Locale.ROOT).contains(query)
                || validation.rule().nativeRule().map(rule -> rule.rejection().toLowerCase(Locale.ROOT).contains(query))
                        .orElse(false));
    }

    private Symbol requireSymbol(JsonNode request) {
        String id = text(request, "symbol");
        var symbol = symbols.get(id);
        if (symbol == null) throw new IllegalArgumentException("Unknown symbol: " + id + ". Use list_symbols to find its ID.");
        return symbol;
    }

    private void describe(Map<String, Object> result, String id) {
        var term = terms.get(id);
        if (term != null) {
            result.put("name", term.name());
            result.put("description", term.description());
            result.put("examples", term.examples());
            result.put("notes", term.notes());
            return;
        }
        if (validations.containsKey(id)) {
            result.putAll(validationDetails(id));
            return;
        }
        var symbol = symbols.get(id);
        if (VALIDATED_KINDS.contains(symbol.kind())) {
            result.put("validationAvailability", symbol.origin().equals("dependency") ? "unavailable" : "available");
            result.put("validations", validationIds.getOrDefault(id, List.of()).stream()
                    .map(this::validationDetails).toList());
        }
        var scenario = scenarios.get(id);
        if (scenario != null) {
            result.put("scenarioId", scenario.id());
            result.put("profile", scenario.profile());
            result.put("usesJavaFixture", scenario.usesJavaFixture());
            return;
        }
        switch (definitions.get(id)) {
            case UseCaseNode operation -> {
                result.put("parameters", parameters(operation.parameters()));
                result.put("returns", operation.resultType().map(TypeNode::name).orElse(
                        operation.resultFields().isEmpty() ? "void" : "record"));
                result.put("resultFields", parameters(operation.resultFields()));
                result.put("dependencies", parameters(operation.injections()));
                result.put("authorization", operation.authorization().map(this::authorizationSummary).orElse(Map.of("mode", "omitted")));
                result.put("body", !operation.nativeBody().isEmpty() ? "vernac" : "opaque");
            }
            case AggregateNode ignored -> typeDetails(result, id);
            case EntityNode ignored -> typeDetails(result, id);
            case ValueObjectNode ignored -> typeDetails(result, id);
            case EventNode event -> {
                result.put("fields", parameters(event.fields()));
                result.put("recorded", event.recorded());
            }
            case PortNode port -> result.put("methods", port.methods().stream().map(method -> operation(method.method())).toList());
            case DomainServiceNode service -> result.put("methods", service.methods().stream()
                    .map(method -> operation(method.method())).toList());
            case RepositoryNode repository -> result.put("queries", repository.methods().stream().map(method ->
                    new Operation(method.name(), parameters(method.parameters()), method.returnType().name(),
                            method.pagination().name())).toList());
            case PermissionNode permission -> result.put("members",
                    permission.members().stream().map(EnumConstantNode::name).toList());
            case InboundHttpAdapterNode adapter -> result.put("endpoints", adapter.endpoints().stream().map(endpoint ->
                    Map.of("name", endpoint.name(), "method", endpoint.verb(), "route", endpoint.route(),
                            "source", position(endpoint.location()))).toList());
            case WebViewNode view -> {
                result.put("title", view.title());
                result.put("model", view.model().stream().map(this::parameter).toList());
            }
            case null, default -> { }
        }
    }

    private void typeDetails(Map<String, Object> result, String id) {
        new VernacModelQueries(project).describeType(id).ifPresent(type -> {
            result.put("fields", type.fields().stream().map(field ->
                    Map.of("name", field.name(), "type", field.type().spelling(), "optional", field.type().optional(),
                            "mutable", field.mutable(), "source", position(field.location()))).toList());
            result.put("methods", type.methods().stream().map(method ->
                    new Operation(method.name(), method.parameters().stream().map(field ->
                            new Parameter(field.name(), field.type().spelling(), field.type().optional())).toList(),
                            method.returns().spelling(), method.effect().name())).toList());
            if (!type.enumConstants().isEmpty()) result.put("members", type.enumConstants());
        });
    }

    private Map<String, Object> validationDetails(String id) {
        var validation = validations.get(id);
        var rule = validation.rule();
        var details = new LinkedHashMap<String, Object>();
        details.put("id", id);
        details.put("owner", validation.owner());
        details.put("condition", rule.condition());
        details.put("message", rule.message());
        details.put("source", position(rule.location()));
        details.put("language", rule.nativeRule().isPresent() ? "vernac" : "java");
        details.put("scope", validation.operation() != null ? "operation_input"
                : definitions.get(validation.owner()) instanceof UseCaseNode ? "input" : "state");
        rule.nativeRule().ifPresent(nativeRule -> details.put("rejection", nativeRule.rejection()));
        if (validation.operation() != null) details.put("operation", validation.operation());
        return details;
    }

    private Map<String, ?> authorizationSummary(AuthorizationNode node) {
        return switch (node) {
            case AuthorizationNode.Mode mode -> Map.of("mode", mode.authenticated() ? "authenticated" : "public");
            case AuthorizationNode.Permission permission -> Map.of("mode", "permission", "type",
                    permission.type().name(), "member", permission.member(), "resource", permission.resource().orElse(""));
            case AuthorizationNode.Group group -> Map.of("mode", group.all() ? "all" : "any",
                    "requirements", group.children().stream().map(this::authorizationSummary).toList());
        };
    }

    private Operation operation(MethodNode method) {
        return new Operation(method.name(), parameters(method.parameters()), method.returnType().name(), method.mode().name());
    }

    private List<Parameter> parameters(List<FieldNode> fields) {
        return fields.stream().map(this::parameter).toList();
    }

    private Parameter parameter(FieldNode field) {
        return new Parameter(field.name(), field.type().name(), field.type().isOptional());
    }

    private static void page(Map<String, Object> result, String key, List<?> values, JsonNode request) {
        int offset = number(request, "offset", 0, 0, Integer.MAX_VALUE);
        int limit = number(request, "limit", 20, 1, 50);
        int start = Math.min(offset, values.size());
        int end = start + Math.min(limit, values.size() - start);
        result.put(key, values.subList(start, end));
        if (end < values.size()) result.put("nextOffset", end);
    }

    private static int number(JsonNode request, String key, int fallback, int min, int max) {
        var value = request.path(key);
        if (value.isMissingNode()) return fallback;
        if (value.isIntegralNumber() && value.canConvertToInt() && value.asInt() >= min && value.asInt() <= max)
            return value.asInt();
        throw new IllegalArgumentException("Expected " + key + " between " + min + " and " + max);
    }

    static String text(JsonNode request, String key) {
        var value = request.path(key);
        if (value.isMissingNode()) return "";
        if (value.isString() && !value.asText().isBlank()) return value.asText();
        throw new IllegalArgumentException("Expected nonempty string: " + key);
    }

    private static String filter(JsonNode request, String key, Set<String> choices) {
        String value = text(request, key);
        if (!value.isEmpty() && !choices.contains(value))
            throw new IllegalArgumentException("Unknown " + key + ": " + value);
        return value;
    }

    private static String kind(TopLevelDefinition node) {
        return switch (node) {
            case IdDeclarationNode ignored -> "id";
            case AggregateNode ignored -> "aggregate";
            case EntityNode ignored -> "entity";
            case ValueObjectNode value -> value.enumConstants().isEmpty() ? "value_object" : "enum";
            case EventNode ignored -> "event";
            case UseCaseNode ignored -> "use_case";
            case DomainServiceNode ignored -> "domain_service";
            case ListenerNode ignored -> "listener";
            case PermissionNode ignored -> "permission";
            case RoleNode ignored -> "role";
            case RepositoryNode ignored -> "repository";
            case PortNode ignored -> "port";
            case InboundHttpAdapterNode ignored -> "inbound_adapter";
            case OutboundAdapterNode ignored -> "outbound_adapter";
            case WebViewNode view -> view.component() ? "component" : "view";
        };
    }

    private static String name(TopLevelDefinition node) {
        return switch (node) {
            case IdDeclarationNode value -> value.name();
            case AggregateNode value -> value.name();
            case EntityNode value -> value.name();
            case ValueObjectNode value -> value.name();
            case EventNode value -> value.name();
            case UseCaseNode value -> value.name();
            case DomainServiceNode value -> value.name();
            case ListenerNode value -> value.name();
            case PermissionNode value -> value.name();
            case RoleNode value -> value.key();
            case RepositoryNode value -> value.name();
            case PortNode value -> value.name();
            case InboundHttpAdapterNode value -> value.name();
            case OutboundAdapterNode value -> value.name();
            case WebViewNode value -> value.name();
        };
    }
}
