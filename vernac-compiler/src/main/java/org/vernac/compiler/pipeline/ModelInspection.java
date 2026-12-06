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
import org.vernac.compiler.symbols.TypeSymbol;
import org.vernac.compiler.tooling.VernacModelQueries;
import tools.jackson.databind.JsonNode;

import java.nio.file.Path;
import java.util.*;

final class ModelInspection {
    private static final String COVERAGE = "Direct compiler references. Java bodies, providers and fixtures can hide relationships.";
    private static final Set<String> KINDS = Set.of("id", "value_object", "enum", "collection", "entity",
            "aggregate", "event", "repository", "port", "outbound_adapter", "inbound_adapter", "use_case",
            "permission", "role", "domain_service", "listener", "view", "component", "scenario", "term", "validation", "guard", "view_element", "mapping");
    private static final Set<String> RELATIONS = Set.of("uses", "accepts", "returns", "requires_permission",
            "grants_permission", "invokes", "renders", "listens_to", "implements", "manages", "calls",
            "modifies", "writes", "emits", "field_type", "scenario_reference", "documents", "validates", "guards", "contains", "uses_mapping");

    record Position(String path, int line, int column) { }
    record Symbol(String id, String kind, String namespace, String module, String origin, Position source) { }
    record Edge(String from, String to, String kind, String detail, Position source) { }
    record Parameter(String name, String type, boolean optional) { }
    record Operation(String name, List<Parameter> parameters, String returns, String effect) { }
    record GuardBranch(String arm, Position source) { }

    private record Member(String owner, Map<String, Object> details, String searchText) { }

    private final Path root;
    private final ResolvedProject project;
    private final Map<String, Symbol> symbols = new TreeMap<>();
    private final Map<String, String> viewTemplates = new HashMap<>();
    private final Map<String, Path> sourcePaths = new HashMap<>();
    private final Map<SourceLocation, String> locations = new HashMap<>();
    private final Map<String, TopLevelDefinition> definitions = new HashMap<>();
    private final Map<String, VernacScenarioCompiler.ScenarioReferences> scenarios = new HashMap<>();
    private final Map<String, TermNode> terms = new HashMap<>();
    private final Map<String, Member> members = new HashMap<>();
    private final Set<String> availableValidationModules = new HashSet<>();
    private final Map<String, List<String>> validationIds = new HashMap<>();
    private final Map<String, List<String>> guardIds = new HashMap<>();
    private final Map<String, List<String>> elementIds = new HashMap<>();
    private final Map<String, List<String>> mappingIds = new HashMap<>();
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
            indexRules(id, definition);
            indexViewAndMappings(id, definition);
        });
        indexPublishedValidations(modules);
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

    private void indexRules(String owner, TopLevelDefinition definition) {
        if (symbols.get(owner).origin().equals("dependency")) return;
        for (var declared : DeclaredValidation.on(definition)) {
            var rule = declared.rule();
            var method = declared.method() == null ? null : operation(declared.method());
            addRule(owner, "validation", declared.scope(), method, rule.condition(), rule.message(),
                    rule.nativeRule().map(ValidationRuleNode.NativeRule::rejection).orElse(null), rule.location());
        }
        for (var method : switch (definition) {
            case AggregateNode node -> node.methods();
            case EntityNode node -> node.methods();
            default -> List.<MethodNode>of();
        }) {
            indexGuards(owner, operation(method), method.nativeBody(), List.of());
        }
        if (definition instanceof UseCaseNode executable) {
            String returns = executable.resultType().map(TypeNode::name)
                    .orElse(executable.resultFields().isEmpty() ? "void" : "record");
            var execute = new Operation("execute", parameters(executable.parameters()), returns, "DEFAULT");
            indexGuards(owner, execute, executable.nativeBody(), List.of());
        }
    }

    private void indexGuards(String owner, Operation operation, List<NativeStatement> body, List<GuardBranch> branches) {
        for (var statement : body) {
            if (statement instanceof NativeStatement.Require rule) {
                String id = addRule(owner, "guard", "behavior", operation, rule.condition(), "", rule.rejection(), rule.source());
                members.get(id).details().put("branches", branches);
            } else if (statement instanceof NativeStatement.While loop) {
                indexGuards(owner, operation, loop.body(), branchPath(branches, new GuardBranch("while", position(loop.location()))));
            } else if (statement instanceof NativeStatement.ForEach loop) {
                indexGuards(owner, operation, loop.body(), branchPath(branches, new GuardBranch("for", position(loop.location()))));
            } else if (statement instanceof NativeStatement.Branch branch) {
                indexGuards(owner, operation, branch.onTrue(), branchPath(branches, new GuardBranch("then", position(branch.location()))));
                indexGuards(owner, operation, branch.onFalse(), branchPath(branches, new GuardBranch("else", position(branch.location()))));
            }
        }
    }

    private static List<GuardBranch> branchPath(List<GuardBranch> parent, GuardBranch branch) {
        var path = new ArrayList<>(parent);
        path.add(branch);
        return List.copyOf(path);
    }

    private void indexPublishedValidations(List<ModuleDescriptor> modules) {
        for (var module : modules) {
            if (module.validationRules() == null) continue;
            availableValidationModules.add(module.module());
            for (var rule : module.validationRules()) {
                var owner = symbols.get(rule.owner());
                if (owner == null || !owner.origin().equals("dependency") || !module.module().equals(owner.module()))
                    continue;
                var method = rule.operation();
                var operation = method == null ? null : new Operation(method.name(), method.parameters().stream()
                        .map(field -> new Parameter(field.name(), field.type().name(), field.type().optional())).toList(),
                        method.returns().name(), method.mode());
                var location = new SourceLocation("dependency/" + module.module() + "/" + rule.source(),
                        rule.line(), rule.column());
                addRule(rule.owner(), "validation", rule.scope(), operation, rule.condition(), rule.message(),
                        rule.rejection(), location);
            }
        }
    }

    private String addRule(String owner, String kind, String scope, Operation operation, String condition,
                           String message, String rejection, SourceLocation source) {
        boolean guard = kind.equals("guard");
        var siblings = (guard ? guardIds : validationIds).computeIfAbsent(owner, ignored -> new ArrayList<>());
        String id = kind + ":" + owner + "#" + (siblings.size() + 1);
        siblings.add(id);
        var details = new LinkedHashMap<String, Object>();
        details.put("id", id);
        details.put("owner", owner);
        details.put("condition", condition);
        details.put("message", message);
        details.put("source", position(source));
        details.put("language", rejection == null ? "java" : "vernac");
        details.put("scope", scope);
        if (rejection != null) details.put("rejection", rejection);
        if (operation != null) details.put("operation", operation);
        addMember(id, owner, kind, details, message + " " + Objects.toString(rejection, ""), source);
        edge(id, owner, guard ? "guards" : "validates", "", source);
        return id;
    }

    private void addMember(String id, String owner, String kind, Map<String, Object> details,
                           String searchText, SourceLocation source) {
        var parent = symbols.get(owner);
        symbols.put(id, symbol(id, kind, parent.namespace(), parent.module(), parent.origin().equals("dependency"), source));
        members.put(id, new Member(owner, details, searchText));
    }

    private void indexViewAndMappings(String owner, TopLevelDefinition definition) {
        if (definition instanceof WebViewNode view)
            elementIds.put(owner, indexElements(owner, owner, "elements", view.elements()));
        var declarations = switch (definition) {
            case InboundHttpAdapterNode inbound -> inbound.mappings();
            case OutboundAdapterNode outbound -> outbound.mappings();
            default -> List.<MappingNode>of();
        };
        if (declarations.isEmpty()) return;
        var resolved = switch (definition) {
            case InboundHttpAdapterNode inbound -> Optional.ofNullable(project.inboundAdapters().get(inbound))
                    .map(org.vernac.compiler.inbound.ResolvedInbound::mappings).orElse(List.of());
            case OutboundAdapterNode outbound -> project.mappings().getOrDefault(outbound, List.of());
            default -> List.<org.vernac.compiler.mapping.ResolvedMapping>of();
        };
        var resolvedByName = new HashMap<String, org.vernac.compiler.mapping.ResolvedMapping>();
        resolved.forEach(mapping -> resolvedByName.put(mapping.source().name(), mapping));
        var ids = new ArrayList<String>();
        for (var mapping : declarations) {
            String id = mappingId(owner, mapping.name());
            if (symbols.containsKey(id)) continue;
            var details = new LinkedHashMap<String, Object>();
            details.put("id", id);
            details.put("owner", owner);
            details.put("name", mapping.name());
            details.put("sourceType", mapping.sourceType().name());
            details.put("targetType", mapping.targetType().name());
            details.put("implementation", mapping.javaBody().isPresent() ? "java"
                    : mapping.implementation().isPresent() ? "delegate" : "declarative");
            mapping.implementation().ifPresent(target -> details.put("delegate", target));
            details.put("assignments", mapping.assignments().stream().map(this::assignment).toList());
            var plan = resolvedByName.get(mapping.name());
            if (plan != null) {
                details.put("resolvedSourceType", plan.input().identity());
                details.put("resolvedTargetType", plan.target().identity());
            }
            addMember(id, owner, "mapping", details, mapping.sourceType().name() + " " + mapping.targetType().name(),
                    mapping.location());
            edge(owner, id, "contains", "mappings", mapping.location());
            ids.add(id);
        }
        mappingIds.put(owner, List.copyOf(ids));
        for (var mapping : declarations) {
            String id = mappingId(owner, mapping.name());
            mapping.assignments().forEach(binding -> binding.mapping().ifPresent(name ->
                    edge(id, mappingId(owner, name), "uses_mapping", binding.target(), binding.location())));
        }
        if (definition instanceof InboundHttpAdapterNode inbound) for (var endpoint : inbound.endpoints()) {
            endpoint.responseMapping().ifPresent(name ->
                    edge(owner, mappingId(owner, name), "uses_mapping", endpoint.name() + " response", endpoint.location()));
            endpoint.arguments().forEach(binding -> binding.mapping().ifPresent(name ->
                    edge(owner, mappingId(owner, name), "uses_mapping", endpoint.name() + " " + binding.target(), binding.location())));
            endpoint.upload().ifPresent(upload -> upload.arguments().forEach(binding ->
                    binding.mapping().ifPresent(name -> edge(owner, mappingId(owner, name), "uses_mapping",
                            endpoint.name() + " reservation " + binding.target(), binding.location()))));
        }
        if (definition instanceof OutboundAdapterNode outbound) outbound.rest().ifPresent(rest -> {
            for (var operation : rest.operations()) {
                operation.body().ifPresent(body -> edge(owner, mappingId(owner, body.mapping()), "uses_mapping",
                        operation.method().name() + " request", body.location()));
                operation.response().ifPresent(response -> edge(owner, mappingId(owner, response.mapping()), "uses_mapping",
                        operation.method().name() + " response", operation.method().location()));
            }
        });
    }

    private static String mappingId(String owner, String name) {
        return "mapping:" + owner + "#" + name;
    }

    private Map<String, Object> inboundEndpoint(InboundHttpAdapterNode.Endpoint endpoint) {
        var details = new LinkedHashMap<String, Object>();
        details.put("name", endpoint.name());
        details.put("method", endpoint.verb());
        details.put("route", endpoint.route());
        details.put("source", position(endpoint.location()));
        endpoint.upload().ifPresent(upload -> details.put("upload", Map.of(
                "part", upload.part(), "maximumBytes", upload.maximumBytes(),
                "reservation", upload.dependency(), "versionField", upload.versionField())));
        return details;
    }

    private Map<String, Object> assignment(MappingAssignmentNode assignment) {
        var detail = new LinkedHashMap<String, Object>();
        detail.put("target", assignment.target());
        detail.put("path", assignment.path());
        detail.put("source", position(assignment.location()));
        assignment.mapping().ifPresent(name -> detail.put("mapping", name));
        return detail;
    }

    private List<String> indexElements(String owner, String parent, String slot, List<WebViewNode.Element> elements) {
        var ids = new ArrayList<String>();
        for (var element : elements) {
            String id = viewElementId(parent, slot, ids.size() + 1);
            String kind = switch (element) {
                case WebViewNode.Group ignored -> "group";
                case WebViewNode.Copy ignored -> "copy";
                case WebViewNode.Count ignored -> "count";
                case WebViewNode.Include ignored -> "include";
                case WebViewNode.Slot ignored -> "slot";
                case WebViewNode.Text text -> text.heading() ? "heading" : "text";
                case WebViewNode.Repeat ignored -> "repeat";
                case WebViewNode.Form ignored -> "form";
                case WebViewNode.Conditional ignored -> "conditional";
                case WebViewNode.Pagination ignored -> "pagination";
                case WebViewNode.Link ignored -> "link";
            };
            var details = addViewElement(owner, parent, slot, id, kind, element.location());
            switch (element) {
                case WebViewNode.Group group -> {
                    details.put("tag", group.tag());
                    details.put("style", group.style());
                    details.put("body", indexElements(owner, id, "body", group.body()));
                }
                case WebViewNode.Slot placeholder -> {
                    details.put("name", placeholder.name());
                    details.put("required", placeholder.fallback().isEmpty());
                    placeholder.fallback().ifPresent(body -> details.put("fallback", indexElements(owner, id, "fallback", body)));
                }
                case WebViewNode.Copy copy -> {
                    details.put("tag", copy.tag());
                    details.put("style", copy.style());
                    copy.text().literal().ifPresent(literal -> details.put("literal", literal));
                    copy.text().path().ifPresent(path -> details.put("path", path));
                }
                case WebViewNode.Count count -> {
                    details.put("path", count.path());
                    details.put("style", count.style());
                }
                case WebViewNode.Include include -> {
                    details.put("component", include.component());
                    details.put("argument", include.argument());
                    if (!include.fills().isEmpty()) {
                        var fills = new LinkedHashMap<String, List<String>>();
                        for (var fill : include.fills())
                            fills.put(fill.name(), indexElements(owner, id, "fill." + fill.name(), fill.body()));
                        details.put("fills", fills);
                    }
                }
                case WebViewNode.Text text -> {
                    text.literal().ifPresent(literal -> details.put("literal", literal));
                    text.path().ifPresent(path -> details.put("path", path));
                }
                case WebViewNode.Repeat repeat -> {
                    details.put("path", repeat.path());
                    details.put("item", repeat.item());
                    repeat.style().ifPresent(style -> details.put("style", style));
                    details.put("body", indexElements(owner, id, "body", repeat.body()));
                    details.put("empty", indexElements(owner, id, "empty", repeat.empty()));
                }
                case WebViewNode.Form form -> {
                    details.put("adapter", form.adapter());
                    details.put("endpoint", form.endpoint());
                    form.style().ifPresent(style -> details.put("style", style));
                    details.put("pathBindings", form.paths().stream().map(this::assignment).toList());
                    details.put("queryBindings", form.queries().stream().map(this::assignment).toList());
                    var controls = new ArrayList<String>();
                    for (var control : form.controls()) {
                        var controlId = viewElementId(id, "controls", controls.size() + 1);
                        var controlDetails = addViewElement(owner, id, "controls", controlId,
                                switch (control.kind()) {
                                    case "textField" -> "text_field";
                                    default -> control.kind();
                                }, control.location());
                        controlDetails.put("label", control.label());
                        control.field().ifPresent(field -> controlDetails.put("field", field));
                        control.variant().ifPresent(variant -> controlDetails.put("variant", variant));
                        control.submitValue().ifPresent(value -> controlDetails.put("submitValue", value));
                        control.placeholder().ifPresent(value -> controlDetails.put("placeholder", value));
                        control.maxLength().ifPresent(value -> controlDetails.put("maxLength", value));
                        control.initial().ifPresent(value -> controlDetails.put("initial", value));
                        control.inputType().ifPresent(value -> controlDetails.put("inputType", value));
                        control.rows().ifPresent(value -> controlDetails.put("rows", value));
                        if (!control.options().isEmpty()) controlDetails.put("options", control.options());
                        control.dynamicOptions().ifPresent(value -> controlDetails.put("dynamicOptions", value));
                        controls.add(controlId);
                    }
                    details.put("controls", List.copyOf(controls));
                }
                case WebViewNode.Conditional condition -> {
                    details.put("path", condition.path());
                    details.put("constant", condition.constant());
                    details.put("body", indexElements(owner, id, "body", condition.body()));
                    if (condition.booleanCondition()) details.put("boolean", true);
                    if (!condition.alternative().isEmpty())
                        details.put("otherwise", indexElements(owner, id, "otherwise", condition.alternative()));
                }
                case WebViewNode.Pagination pagination -> {
                    details.put("path", pagination.path());
                    if (pagination.destination().isEmpty()) details.put("route", pagination.route());
                    pagination.destination().ifPresent(destination -> {
                        details.put("adapter", destination.adapter());
                        details.put("endpoint", destination.endpoint());
                        details.put("pathBindings", destination.paths().stream().map(this::assignment).toList());
                        details.put("queryBindings", destination.queries().stream().map(this::assignment).toList());
                    });
                    pagination.pageBinding().ifPresent(binding -> details.put("pageBinding", binding));
                    pagination.style().ifPresent(style -> details.put("style", style));
                }
                case WebViewNode.Link link -> {
                    details.put("label", link.label());
                    if (link.destination().isEmpty()) details.put("route", link.route());
                    link.destination().ifPresent(destination -> {
                        details.put("adapter", destination.adapter());
                        details.put("endpoint", destination.endpoint());
                        details.put("pathBindings", destination.paths().stream().map(this::assignment).toList());
                        details.put("queryBindings", destination.queries().stream().map(this::assignment).toList());
                    });
                    link.style().ifPresent(style -> details.put("style", style));
                }
            }
            ids.add(id);
        }
        return List.copyOf(ids);
    }

    private static String viewElementId(String parent, String slot, int ordinal) {
        return parent.startsWith("view_element:") ? parent + "." + slot + "." + ordinal
                : "view_element:" + parent + "#" + ordinal;
    }

    private Map<String, Object> addViewElement(String owner, String parent, String slot, String id,
                                               String kind, SourceLocation location) {
        var details = new LinkedHashMap<String, Object>();
        details.put("id", id);
        details.put("owner", owner);
        details.put("parent", parent);
        details.put("slot", slot);
        details.put("elementKind", kind);
        addMember(id, owner, "view_element", details, kind, location);
        edge(parent, id, "contains", slot, location);
        return details;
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
            case AggregateNode node -> containmentEdges(id, node.fields());
            case EntityNode node -> containmentEdges(id, node.fields());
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
                    if (endpoint.upload() != null)
                        edge(id, endpoint.upload().reservation().symbol().identity().qualifiedName(),
                                "invokes", source.name() + " reservation", source.location());
                    source.view().filter(InboundHttpAdapterNode.View::generated).ifPresent(view ->
                            edge(id, viewTemplates.get(view.template()), "renders", source.name(), source.location()));
                }
            }
            default -> { }
        }
    }

    private void containmentEdges(String id, List<FieldNode> fields) {
        fieldEdges(id, fields);
        for (var field : fields) {
            if (!(project.types().get(field.type()) instanceof ResolvedType.Declared declared)) continue;
            var target = declared.symbol();
            if (target.kind() == TypeSymbol.Kind.COLLECTION) {
                var collection = CollectionTypes.find(project.project(), target.identity());
                if (collection.isEmpty()) continue;
                target = project.project().symbols().find(target.identity().namespace() + "."
                        + collection.get().elementName()).orElse(null);
            }
            if (target != null && target.kind() == TypeSymbol.Kind.ENTITY)
                edge(id, target.identity().qualifiedName(), "contains", field.name(), field.location());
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
        var member = members.get(id);
        return member != null && member.owner().equals(owner);
    }

    private boolean matches(String id, String query) {
        if (id.toLowerCase(Locale.ROOT).contains(query)) return true;
        var member = members.get(id);
        return member != null && member.searchText().toLowerCase(Locale.ROOT).contains(query);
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
        var member = members.get(id);
        if (member != null) {
            result.putAll(member.details());
            return;
        }
        var symbol = symbols.get(id);
        if (DeclaredValidation.supports(symbol.kind())) {
            boolean available = symbol.origin().equals("workspace") || availableValidationModules.contains(symbol.module());
            result.put("validationAvailability", available ? "available" : "unavailable");
            result.put("validations", validationIds.getOrDefault(id, List.of()).stream()
                    .map(rule -> members.get(rule).details()).toList());
        }
        if (guardIds.containsKey(id)) result.put("guards", guardIds.get(id));
        if (mappingIds.containsKey(id)) result.put("mappings", mappingIds.get(id));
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
            case RepositoryNode repository -> {
                result.put("queries", repository.methods().stream().map(method ->
                        new Operation(method.name(), parameters(method.parameters()), method.returnType().name(),
                                method.pagination().name())).toList());
                var optionalFilters = repository.methods().stream().flatMap(method -> method.predicates().stream()
                        .filter(RepositoryMethodNode.Predicate::guarded)
                        .map(predicate -> Map.of("query", method.name(), "field", predicate.field(),
                                "operator", predicate.operator(), "parameter", predicate.parameter(),
                                "source", position(predicate.location())))).toList();
                if (!optionalFilters.isEmpty()) result.put("optionalFilters", optionalFilters);
            }
            case PermissionNode permission -> result.put("members",
                    permission.members().stream().map(EnumConstantNode::name).toList());
            case InboundHttpAdapterNode adapter -> result.put("endpoints", adapter.endpoints().stream()
                    .map(this::inboundEndpoint).toList());
            case WebViewNode view -> {
                result.put("title", view.title());
                result.put("model", view.model().stream().map(this::parameter).toList());
                view.layout().ifPresent(layout -> result.put("layout", layout));
                view.theme().ifPresent(theme -> result.put("theme", theme));
                result.put("elements", elementIds.getOrDefault(id, List.of()));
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
            case CollectionDeclaration ignored -> "collection";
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
            case CollectionDeclaration value -> value.name();
            case WebViewNode value -> value.name();
        };
    }
}
