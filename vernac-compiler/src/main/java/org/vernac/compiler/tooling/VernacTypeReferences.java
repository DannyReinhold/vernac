// Copyright 2026 Danny Reinhold
// SPDX-License-Identifier: Apache-2.0
package org.vernac.compiler.tooling;

import org.antlr.v4.runtime.*;
import org.antlr.v4.runtime.tree.ParseTree;
import org.vernac.compiler.parser.*;
import org.vernac.compiler.pipeline.*;
import org.vernac.compiler.symbols.*;

import java.nio.file.Path;
import java.util.*;

/** Exact native-editor type and authorization-header references. Visibility and ambiguity remain FileTypeScope decisions. */
public final class VernacTypeReferences {
    public record Reference(
            int start, int end, String identity, VernacTypeNavigation.Target target) {}

    public List<Reference> build(VernacProject project, Path path, Map<Path, String> texts) {
        var source = project.sources().stream().filter(s -> s.path().equals(path)).findFirst();
        String text = texts.get(path);
        if (source.isEmpty() || text == null) return List.of();
        var parsed = new EditorSourceParser().analyze(source.get().unit().location().sourceName(), text, new ArrayList<>());
        if (parsed.isEmpty()) return List.of();
        var analysis = parsed.get();
        var namespaces = new HashSet<String>();
        project.sources().forEach(s -> namespaces.add(s.unit().namespace()));
        var scope = new FileTypeScope(source.get().unit(), project.symbols(), namespaces);
        if (scope.hasErrors()) return List.of();
        List<Reference> result = new ArrayList<>();
        Map<String, Optional<VernacTypeNavigation.Target>> targets = new HashMap<>();
        var terms =
                analysis.declarations().stream()
                        .map(VernacParser.TopLevelDeclarationContext::termDefinition)
                        .filter(Objects::nonNull)
                        .toList();
        Map<ParseTree, String> termNames = new IdentityHashMap<>();
        if (terms.size() == source.get().unit().terms().size())
            for (int i = 0; i < terms.size(); i++)
                termNames.put(terms.get(i), source.get().unit().terms().get(i).name());
        webReferences(project, source.get(), texts, analysis, scope, result);
        walkAccepted(
                analysis,
                node -> {
                    ParserRuleContext name = null, anchor = null;
                    String qualifiedTerm = null;
                    String permissionType = null;
                    if (node instanceof VernacParser.TermDefinitionContext term) {
                        String label = termNames.get(term);
                        if (label == null
                                || label.contains(".")
                                || label.codePoints().anyMatch(Character::isWhitespace)) return;
                        qualifiedTerm = source.get().unit().namespace() + "." + label;
                        name = term;
                        anchor = term.name != null ? term.name : term;
                    }
                    if (node instanceof VernacParser.TypeContext type) {
                        name = type.rawType;
                        anchor = type.rawType.qualifiedNameSegment().getLast();
                    } else if (node instanceof VernacParser.ImportDeclarationContext declaration
                            && declaration.getText().endsWith(".*;")) {
                        return; // A namespace import is not a reference to a type declaration.
                    } else if (node instanceof VernacParser.ImportDeclarationContext declaration) {
                        name = declaration.qualifiedName();
                        anchor = declaration.qualifiedName().qualifiedNameSegment().getLast();
                    } else if (node
                            instanceof VernacParser.RepositoryDefinitionContext repository) {
                        name = repository.aggregateName;
                        anchor = name;
                    }
                    if (node instanceof VernacParser.PermissionRequirementContext permission) {
                        authorizationReferences(project,path,texts,text,scope,permission,result);
                        var parts = permission.key.qualifiedNameSegment();
                        if (parts.size() < 2) return;
                        name = permission.key; anchor = parts.get(parts.size() - 2);
                        permissionType = parts.subList(0, parts.size() - 1).stream()
                                .map(ParseTree::getText).collect(java.util.stream.Collectors.joining("."));
                    }
                    if (name == null
                            || anchor == null
                            || name.getStart() == null
                            || anchor.getStop() == null) return;
                    var resolved =
                            scope.resolve(
                                            qualifiedTerm != null ? qualifiedTerm : permissionType != null ? permissionType : name.getText(),
                                            source.get().unit().location())
                                    .type();
                    if (!(resolved.orElse(null) instanceof ResolvedType.Declared declared)) return;
                    var symbol = declared.symbol();
                    String identity = symbol.identity().qualifiedName();
                    var target =
                            targets.computeIfAbsent(
                                    identity,
                                    ignored ->
                                            new VernacTypeNavigation()
                                                    .findSymbol(project, texts, symbol));
                    int a = anchor.getStart().getStartIndex(),
                            b = anchor.getStop().getStopIndex() + 1;
                    if (node instanceof VernacParser.TermDefinitionContext term
                            && term.label != null) {
                        a = term.label.getStartIndex();
                        b = term.label.getStopIndex() + 1;
                    }
                    if (a < 0 || b < a) return;
                    if (target.isPresent())
                        result.add(
                                new Reference(
                                        text.offsetByCodePoints(0, a),
                                        text.offsetByCodePoints(0, b),
                                        identity,
                                        target.get()));
                });
        return result.stream()
                .distinct()
                .sorted(Comparator.comparingInt(Reference::start))
                .toList();
    }

    private void webReferences(VernacProject project, VernacSourceFile source, Map<Path, String> texts,
                               EditorSourceParser.Analysis analysis, FileTypeScope scope, List<Reference> result) {
        if (analysis.declarations().stream().noneMatch(top -> top.webViewDefinition() != null
                || top.inboundHttpAdapterDefinition() != null)) return;
        String namespace = source.unit().namespace();
        Map<String, List<VernacTypeNavigation.Target>> declarations = new HashMap<>();
        var parser = new EditorSourceParser();
        for (var file : project.sources()) {
            var text = texts.get(file.path());
            if (file.external() || text == null || !file.unit().namespace().equals(namespace)) continue;
            var parsed = file.path().equals(source.path()) ? Optional.of(analysis)
                    : parser.analyze(file.path().toString(), text, new ArrayList<>());
            if (parsed.isEmpty()) continue;
            for (var top : parsed.get().declarations()) {
                var view = top.webViewDefinition();
                if (view != null) {
                    addWebTarget(declarations, view.component == null ? "view:" : "component:", view.name, file.path(), text);
                    if (view.component != null && view.name != null)
                        walk(view, node -> {
                            if (node instanceof VernacParser.WebViewElementContext element && element.slot != null)
                                addWebTarget(declarations, "slot:" + view.name.getText() + ".", element.slotName,
                                        file.path(), text);
                        });
                }
                var adapter = top.inboundHttpAdapterDefinition();
                if (adapter == null || !adapter.transport.getText().equals("mvc")) continue;
                addWebTarget(declarations, "mvc:", adapter.name, file.path(), text);
                for (var endpoint : adapter.inboundEndpoint()) {
                    addWebTarget(declarations, endpoint.verb.getText() + ":" + adapter.name.getText() + ".",
                            endpoint.name, file.path(), text);
                }
            }
        }
        var text = texts.get(source.path());
        walkAccepted(analysis, node -> {
            if (node instanceof VernacParser.InboundEndpointContext endpoint) {
                addWebReference(result, declarations, namespace, text, "view:", endpoint.generatedView);
                for (var redirect : Arrays.asList(endpoint.redirectEndpoint, endpoint.redirectFallback)) {
                    if (redirect != null && redirect.qualifiedNameSegment().size() > 1) {
                        addQualifiedRedirectReference(project, scope, source, texts, redirect, text, result);
                    } else if (endpoint.getParent() instanceof VernacParser.InboundHttpAdapterDefinitionContext adapter) {
                        addWebReference(result, declarations, namespace, text, "GET:" + adapter.name.getText() + ".", redirect);
                    }
                }
            } else if (node instanceof VernacParser.WebViewElementContext element) {
                addWebReference(result, declarations, namespace, text, "component:", element.componentName);
                if (element.componentName != null)
                    for (var fill : element.webSlotFill())
                        addWebReference(result, declarations, namespace, text, "slot:" + element.componentName.getText() + ".", fill.name);
                addWebReference(result, declarations, namespace, text, "mvc:", element.adapter);
                if (element.adapter != null)
                    for (String verb : element.link == null && element.pagination == null ? List.of("GET", "POST") : List.of("GET"))
                        addWebReference(result, declarations, namespace, text, verb + ":" + element.adapter.getText() + ".",
                                element.endpoint);
            }
        });
    }

    private void addQualifiedRedirectReference(VernacProject project, FileTypeScope scope, VernacSourceFile source,
            Map<Path, String> texts, VernacParser.QualifiedNameContext destination, String text, List<Reference> result) {
        var parts = destination.qualifiedNameSegment();
        String name = parts.subList(0, parts.size() - 1).stream().map(ParseTree::getText)
                .collect(java.util.stream.Collectors.joining("."));
        var type = scope.resolve(name, source.unit().location()).type().orElse(null);
        if (!(type instanceof ResolvedType.Declared declared)
                || declared.symbol().kind() != TypeSymbol.Kind.INBOUND_HTTP_ADAPTER) return;
        var target = declared.symbol();
        var adapterName = parts.get(parts.size() - 2);
        new VernacTypeNavigation().findSymbol(project, texts, target)
                .ifPresent(found -> addReference(result, text, adapterName, target.identity().qualifiedName(), found));
        String targetText = texts.get(target.sourceFile());
        if (targetText == null) return;
        var parsed = new EditorSourceParser().analyze(target.sourceFile().toString(), targetText, new ArrayList<>());
        if (parsed.isEmpty()) return;
        var reference = parts.getLast();
        var definitions = new HashMap<String, List<VernacTypeNavigation.Target>>();
        for (var declaration : parsed.orElseThrow().declarations()) {
            var adapter = declaration.inboundHttpAdapterDefinition();
            if (adapter == null || !adapter.name.getText().equals(target.identity().name())
                    || !adapter.transport.getText().equals("mvc")) continue;
            for (var endpoint : adapter.inboundEndpoint())
                if (endpoint.verb.getText().equals("GET"))
                    addWebTarget(definitions, "GET:", endpoint.name, target.sourceFile(), targetText);
        }
        addWebReference(result, definitions, target.identity().qualifiedName(), text, "GET:", reference);
    }

    private static void addWebTarget(Map<String, List<VernacTypeNavigation.Target>> declarations, String prefix,
                                     ParserRuleContext name, Path path, String text) {
        if (name == null || name.getStart() == null || name.getStop() == null || name.getStart().getStartIndex() < 0) return;
        String spelling = name.getText();
        declarations.computeIfAbsent(prefix + spelling, ignored -> new ArrayList<>()).add(new VernacTypeNavigation.Target(
                path, spelling, text.offsetByCodePoints(0, name.getStart().getStartIndex()),
                text.offsetByCodePoints(0, name.getStop().getStopIndex() + 1)));
    }

    private static void addWebReference(List<Reference> result, Map<String, List<VernacTypeNavigation.Target>> declarations,
                                        String namespace, String text, String prefix, ParserRuleContext name) {
        if (name == null || name.getStart() == null || name.getStop() == null || name.getStart().getStartIndex() < 0) return;
        String key = prefix + name.getText();
        var matches = declarations.getOrDefault(key, List.of());
        if (matches.size() == 1) addReference(result, text, name, namespace + "#web:" + key, matches.getFirst());
    }

    // Member/input identities cannot collide with exported type identities or their source-attachment map.
    private void authorizationReferences(VernacProject project,Path path,Map<Path,String> texts,String text,
            FileTypeScope scope,VernacParser.PermissionRequirementContext permission,List<Reference> result) {
        var parts=permission.key.qualifiedNameSegment();
        if(parts.size()>1) {
            String type=parts.subList(0,parts.size()-1).stream().map(ParseTree::getText).collect(java.util.stream.Collectors.joining("."));
            var resolved=scope.resolve(type,project.sources().stream().filter(s->s.path().equals(path)).findFirst().orElseThrow().unit().location()).type().orElse(null);
            if(resolved instanceof ResolvedType.Declared d && d.symbol().kind()==TypeSymbol.Kind.PERMISSION) {
                var member=parts.getLast();String identity=d.symbol().identity().qualifiedName()+"#"+member.getText();
                new VernacTypeNavigation().findMember(project,texts,JavaTypeNames.canonicalName(d),
                        new VernacTypeNavigation.Member(member.getText(),List.of(),true))
                    .ifPresent(target->addReference(result,text,member,identity,target));
            }
        }
        if(permission.resource==null)return;
        for(var parent=permission.getParent();parent!=null;parent=parent.getParent()) {
            if(!(parent instanceof VernacParser.UsecaseDefinitionContext operation)||operation.inputs==null)continue;
            var matches=operation.inputs.parameter().stream().filter(p->
                (p.name==null?org.vernac.language.VernacNames.defaultMemberName(p.paramType.rawType.getText()):p.name.getText()).equals(permission.resource.getText())).toList();
            if(matches.size()!=1)return;
            var parameter=matches.getFirst();if(parameter.paramType.isOptional!=null)return;
            var source=project.sources().stream().filter(s->s.path().equals(path)).findFirst().orElseThrow();
            var resolved=scope.resolve(parameter.paramType.rawType.getText(),source.unit().location()).type().orElse(null);
            if(!(resolved instanceof ResolvedType.Declared d)||!Set.of(TypeSymbol.Kind.ID,TypeSymbol.Kind.VALUE_OBJECT,TypeSymbol.Kind.ENUM).contains(d.symbol().kind()))return;
            ParserRuleContext anchor=parameter.name==null?parameter.paramType.rawType.qualifiedNameSegment().getLast():parameter.name;
            var target=new VernacTypeNavigation.Target(path,permission.resource.getText(),text.offsetByCodePoints(0,anchor.getStart().getStartIndex()),text.offsetByCodePoints(0,anchor.getStop().getStopIndex()+1));
            addReference(result,text,permission.resource,source.unit().namespace()+"."+operation.name.getText()+"#input:"+permission.resource.getText(),target);
            return;
        }
    }
    private static void addReference(List<Reference> result,String text,ParserRuleContext anchor,String identity,VernacTypeNavigation.Target target) {
        result.add(new Reference(text.offsetByCodePoints(0,anchor.getStart().getStartIndex()),text.offsetByCodePoints(0,anchor.getStop().getStopIndex()+1),identity,target));
    }

    /** Java class references in DSL syntax; raw Java remains owned by Java injection. */
    public record JavaReference(int start, int end, String javaName) {}

    public List<JavaReference> javaReferences(String text) {
        var parsed = new EditorSourceParser().analyze("<editor>", text, new ArrayList<>());
        if (parsed.isEmpty()) return List.of();
        var analysis = parsed.get();
        List<JavaReference> result = new ArrayList<>();
        walkAccepted(
                analysis,
                node -> {
                    VernacParser.QualifiedNameContext name = null;
                    String javaName = null;
                    if (node instanceof VernacParser.TypeContext type) {
                        var builtin = BuiltinTypes.find(type.rawType.getText());
                        if (builtin.isEmpty() || builtin.get().isPrimitive()) return;
                        name = type.rawType;
                        javaName = builtin.get().getCanonicalName();
                    } else {
                        name =
                                switch (node) {
                                    case VernacParser.BehaviorMethodContext method ->
                                            method.implementation;
                                    case VernacParser.ServiceMethodContext method ->
                                            method.implementation;
                                    case VernacParser.UsecaseBehaviorMemberContext member ->
                                            member.implementation;
                                    case VernacParser.MappingDefinitionContext mapping ->
                                            mapping.implementation;
                                    case VernacParser.InboundErrorPolicyContext errors ->
                                            errors.implementation;
                                    case VernacParser.RestOperationContext operation ->
                                            operation.errorImplementation;
                                    default -> null;
                                };
                        if (name != null) javaName = implementationName(name.getText(), node, analysis.tree());
                    }
                    if (name == null || javaName == null) return;
                    var anchor = name.qualifiedNameSegment().getLast();
                    int start = anchor.getStart().getStartIndex();
                    int end = anchor.getStop().getStopIndex() + 1;
                    if (start >= 0 && end >= start)
                        result.add(
                                new JavaReference(
                                        text.offsetByCodePoints(0, start),
                                        text.offsetByCodePoints(0, end),
                                        javaName));
                });
        return result.stream()
                .distinct()
                .sorted(Comparator.comparingInt(JavaReference::start))
                .toList();
    }

    private String implementationName(
            String name, ParseTree node, VernacParser.CompilationUnitContext tree) {
        if (name.contains(".")) return name;
        String namespace = tree.namespaceDeclaration().qualifiedName().getText();
        String suffix = ".domain";
        VernacParser.JavaImportsContext imports = null;
        boolean mapping = false;
        for (ParseTree current = node; current != null; current = current.getParent()) {
            if (current instanceof VernacParser.MappingDefinitionContext m) {
                mapping = true;
                imports = m.javaImports();
            }
            if (!mapping && current instanceof VernacParser.BehaviorBlockContext b)
                imports = b.javaImports();
            if (current instanceof VernacParser.UsecaseDefinitionContext u) {
                suffix = ".usecase";
                imports = u.javaImports();
                break;
            }
            if (current instanceof VernacParser.ListenerDefinitionContext l) {
                suffix = ".adapter.inbound.event";
                imports = l.javaImports();
                break;
            }
            if (current instanceof VernacParser.DomainServiceDefinitionContext d) {
                imports = d.javaImports();
                break;
            }
            if (current instanceof VernacParser.OutboundAdapterDefinitionContext a) {
                suffix = ".adapter.outbound" + (mapping ? ".mapping" : "");
                if (!mapping) imports = a.javaImports();
                break;
            }
            if (current instanceof VernacParser.InboundHttpAdapterDefinitionContext a) {
                suffix = ".adapter.inbound.http" + (mapping ? ".mapping" : "");
                break;
            }
        }
        List<org.vernac.compiler.ast.JavaImportNode> names =
                imports == null
                        ? List.of()
                        : imports.qualifiedName().stream()
                                .map(
                                        n ->
                                                new org.vernac.compiler.ast.JavaImportNode(
                                                        org.vernac.compiler.ast.SourceLocation
                                                                .UNKNOWN,
                                                        n.getText()))
                                .toList();
        try {
            return org.vernac.compiler.util.JavaImplementations.resolve(
                    name, names, namespace + suffix);
        } catch (IllegalArgumentException ambiguous) {
            return null;
        }
    }

    private static void walkAccepted(EditorSourceParser.Analysis analysis, java.util.function.Consumer<ParseTree> visit) {
        walk(analysis.tree().namespaceDeclaration(), visit);
        for (var imported : analysis.tree().importDeclaration()) walk(imported, visit);
        for (var declaration : analysis.declarations()) walk(declaration, visit);
    }

    private static void walk(ParseTree tree, java.util.function.Consumer<ParseTree> visit) {
        visit.accept(tree);
        for (int i = 0; i < tree.getChildCount(); i++) walk(tree.getChild(i), visit);
    }
}
