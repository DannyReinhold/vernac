// Copyright 2026 Danny Reinhold
// SPDX-License-Identifier: Apache-2.0
package org.vernac.compiler.pipeline;

import org.vernac.compiler.analyzer.CompilerDiagnostic;
import org.vernac.compiler.analyzer.SemanticValidationException;
import org.vernac.compiler.ast.*;
import org.vernac.compiler.generator.NativeValidationCompiler;
import org.vernac.compiler.symbols.*;
import org.vernac.compiler.util.TypeUtils;
import java.nio.file.Path;
import java.util.*;
import java.util.function.Consumer;
import java.util.stream.Collectors;

/** Resolves imports and VO field references without recursively following declarations. */
public final class ProjectTypeResolver {
    public ResolvedProject resolve(VernacProject project) {
        return resolve(project, true, Map.of(), true);
    }

    /** Read-only partial type information for editor APIs; never a generation entrypoint. */
    public ResolvedProject resolveForAnalysis(VernacProject project) {
        return resolve(project, false, Map.of(), true);
    }

    public ResolvedProject resolve(VernacProject project, Map<Path, String> configurationSnapshots) {
        return resolve(project, true, configurationSnapshots, true);
    }

    public ResolvedProject resolve(VernacProject project, Map<Path, String> configurationSnapshots,
                                   Consumer<NativeValidationCompiler.Reference> references) {
        return resolve(project, true, configurationSnapshots, true,
                new NativeValidationCompiler.Editor(references, null, null));
    }

    public List<NativeValidationCompiler.Completion> completeNative(VernacProject project,
                                                                   Map<Path, String> configurationSnapshots,
                                                                   SourceLocation cursor) {
        var completions = new LinkedHashSet<NativeValidationCompiler.Completion>();
        resolve(project, false, configurationSnapshots, true,
                new NativeValidationCompiler.Editor(null, cursor, completions::add));
        return List.copyOf(completions);
    }

    ResolvedProject resolveSnapshot(VernacProject project, Map<Path, String> configuration,
                                    Consumer<NativeValidationCompiler.ModelRelation> relations) {
        return resolve(project, false, configuration, false,
                new NativeValidationCompiler.Editor(null, null, null, relations));
    }

    private ResolvedProject resolve(VernacProject project, boolean strict, Map<Path, String> configurationSnapshots,
                                    boolean includeDisk) {
        return resolve(project, strict, configurationSnapshots, includeDisk, null);
    }

    private ResolvedProject resolve(VernacProject project, boolean strict, Map<Path, String> configurationSnapshots,
                                    boolean includeDisk, NativeValidationCompiler.Editor editor) {
        Set<String> namespaces = project.sources().stream().map(source -> source.unit().namespace())
                .collect(Collectors.toCollection(TreeSet::new));
        Map<Path, FileTypeScope> scopes = new LinkedHashMap<>();
        List<CompilerDiagnostic> diagnostics = new ArrayList<>();
        var modules = new org.vernac.compiler.modules.SourceModules(project, configurationSnapshots, diagnostics, includeDisk);
        for (var source : project.sources()) {
            var scope = new FileTypeScope(source.unit(), modules.visibleFrom(source.unit().namespace()), namespaces);
            scopes.put(source.path(), scope);
            diagnostics.addAll(scope.diagnostics());
        }
        // Import errors only prevent lookups in the affected file.

        Map<TypeNode, ResolvedType> fieldTypes = new LinkedHashMap<>();
        Map<OutboundAdapterNode,List<org.vernac.compiler.dto.ResolvedSchema>> schemas = new LinkedHashMap<>();
        for (var source : project.sources()) {
            FileTypeScope scope = scopes.get(source.path());
            boolean validScope = scope.diagnostics().stream()
                    .noneMatch(d -> d.severity() == CompilerDiagnostic.Severity.ERROR);
            for (var value : source.unit().valueObjects()) {
                if (validScope) diagnostics.addAll(BehaviorImports.validate(project, scope, source.unit().namespace(),
                        value.name(), value.javaImports(), value.methods()));

                if (!value.isEnum() && value.fields().isEmpty()) {
                    diagnostics.add(CompilerDiagnostic.error(value.location(),
                            "Value Object '" + value.name() + "' must declare at least one field."));
                }
                for (var field : value.fields()) {
                    if (field.isMutable()) {
                        diagnostics.add(CompilerDiagnostic.error(field.location(),
                                "Value Object '" + value.name() + "' cannot have mutable field '" + field.name() + "'."));
                    }
                    if (validScope) resolveField(field, scope, fieldTypes, diagnostics, project, false);
                }
                for (var method : value.methods()) {
                    if (method.mode() != MethodNode.Mode.DEFAULT) diagnostics.add(CompilerDiagnostic.error(method.location(), "read/modify currently belong to entity and aggregate behavior. Use public/private for value behavior."));
                    TypeNode returnType = method.returnType();
                    if (returnType.name().equals("void") && !returnType.isOptional() && returnType.typeArguments().isEmpty()) {
                        fieldTypes.put(returnType, new ResolvedType.VoidReturn());
                    } else if (validScope) {
                        resolveField(new FieldNode(method.location(), returnType, method.name()), scope, fieldTypes, diagnostics, project, false);
                    }
                    if (validScope) for (var parameter : method.parameters()) resolveField(parameter, scope, fieldTypes, diagnostics, project, false);
                }
            }
            for (var definition : source.unit().definitions()) {
                diagnostics.addAll(ValidationContracts.validate(definition, source.unit().namespace(), project));
                if (definition instanceof PermissionNode permission) new AuthorizationContracts().declaration(permission, diagnostics);
                if (definition instanceof UseCaseNode usecase && validScope)
                    new UseCaseContracts().validate(usecase, scope, fieldTypes, diagnostics, project, source.unit().namespace());
                if (definition instanceof PortNode port && validScope)
                    new PortContracts().validate(port,scope,fieldTypes,diagnostics,project);
                if (definition instanceof OutboundAdapterNode adapter && validScope) {
                    new PortContracts().validate(adapter,scope,fieldTypes,diagnostics,project,source.unit().namespace());
                    schemas.put(adapter,new org.vernac.compiler.dto.SchemaContracts().resolve(adapter,diagnostics));
                }
                if (definition instanceof DomainServiceNode service && validScope)
                    new ServiceContracts().validate(service, scope, fieldTypes, diagnostics, project, source.unit().namespace());
                if(definition instanceof EventNode event && validScope) new EventContracts().validate(event,scope,fieldTypes,diagnostics,project,source.unit().namespace());
                if(definition instanceof ListenerNode listener && validScope) new EventContracts().validate(listener,scope,fieldTypes,diagnostics,project,source.unit().namespace());
                var mutable = MutableDomain.of(definition);
                if (mutable.isPresent()) {
                    var model = mutable.get();
                    for (var method : model.methods()) if (method.accessModifier().equals("public") && method.mode() == MethodNode.Mode.DEFAULT)
                        diagnostics.add(CompilerDiagnostic.error(method.location(), "Entity/aggregate behavior requires read or modify instead of public. Move legacy inline methods into behavior."));
                    if (validScope) {
                        diagnostics.addAll(BehaviorImports.validate(project, scope, source.unit().namespace(), model.name(), model.imports(), model.methods()));
                        var idLookup = scope.resolve(model.id().type().name(), model.id().location());
                        diagnostics.addAll(idLookup.diagnostics());
                        if (!model.id().type().isOptional() && model.id().type().typeArguments().isEmpty()
                                && idLookup.type().orElse(null) instanceof ResolvedType.Declared id && id.symbol().kind() == TypeSymbol.Kind.ID)
                            fieldTypes.put(model.id().type(), id);
                        else diagnostics.add(CompilerDiagnostic.error(model.id().location(), "Entity/aggregate identity requires a Vernac id type."));
                        for (var field : model.fields()) {
                            resolveField(field, scope, fieldTypes, diagnostics, project, true);
                            if (fieldTypes.get(field.type()) instanceof ResolvedType.Builtin)
                                diagnostics.add(CompilerDiagnostic.error(field.location(), "Entity/aggregate field '" + field.name()
                                        + "' requires a Vernac domain type. Wrap Java type '" + field.type().name() + "' in a value object."));
                            if (fieldTypes.get(field.type()) instanceof ResolvedType.Declared declared) {
                                boolean aggregate = declared.symbol().kind() == TypeSymbol.Kind.AGGREGATE;
                                if (declared.symbol().kind() == TypeSymbol.Kind.COLLECTION) aggregate = CollectionTypes.find(project, declared.symbol().identity())
                                        .map(c -> project.symbols().find(declared.symbol().identity().namespace() + "." + c.elementName())
                                                .map(element -> element.kind() == TypeSymbol.Kind.AGGREGATE).orElse(false)).orElse(false);
                                if (aggregate) diagnostics.add(CompilerDiagnostic.error(field.location(), "Entities and aggregates cannot contain aggregates or their collections. Reference aggregate IDs instead."));
                            }
                        }
                        for (var method : model.methods()) {
                            if (method.returnType().name().equals("void") && !method.returnType().isOptional()) fieldTypes.put(method.returnType(), new ResolvedType.VoidReturn());
                            else resolveField(new FieldNode(method.location(), method.returnType(), method.name()), scope, fieldTypes, diagnostics, project, true);
                            for (var parameter : method.parameters()) resolveField(parameter, scope, fieldTypes, diagnostics, project, true);
                        }
                        diagnostics.addAll(new DomainAccessValidator().validate(model, fieldTypes, source.unit().namespace(), project));
                        diagnostics.addAll(BehaviorImports.validateLowered(source.unit().namespace(), model.name(), model.methods(), fieldTypes));
                    }
                }
                for (var collection : CollectionDeclaration.of(definition)) {
                    if (validScope) diagnostics.addAll(BehaviorImports.validate(project, scope, source.unit().namespace(),
                            collection.name(), collection.definition().javaImports(), collection.definition().customMethods()));
                    if (validScope) collection.idType().ifPresent(id -> {
                        var lookup = scope.resolve(id.name(), id.location());
                        diagnostics.addAll(lookup.diagnostics());
                        if (lookup.type().orElse(null) instanceof ResolvedType.Declared declared
                                && declared.symbol().kind() == TypeSymbol.Kind.ID && !id.isOptional() && id.typeArguments().isEmpty())
                            fieldTypes.put(id, declared);
                        else if (lookup.type().isPresent()) diagnostics.add(CompilerDiagnostic.error(id.location(),
                                "Collection ID helpers require a non-optional Vernac id type."));
                    });
                    for (var method : collection.definition().customMethods()) {
                        if (method.mode() != MethodNode.Mode.DEFAULT) diagnostics.add(CompilerDiagnostic.error(method.location(), "read/modify currently belong to entity and aggregate behavior. Collection behavior remains public/private."));
                        if (method.returnType().name().equals("void") && !method.returnType().isOptional()
                                && method.returnType().typeArguments().isEmpty())
                            fieldTypes.put(method.returnType(), new ResolvedType.VoidReturn());
                        else if (validScope) resolveField(new FieldNode(method.location(), method.returnType(), method.name()),
                                scope, fieldTypes, diagnostics, project, true);
                        if (validScope) for (var parameter : method.parameters())
                            resolveField(parameter, scope, fieldTypes, diagnostics, project, true);
                    }
                    diagnostics.addAll(new CollectionApiValidator().validate(collection, fieldTypes, source.unit().namespace()));
                    diagnostics.addAll(BehaviorImports.validateLowered(source.unit().namespace(), collection.name(),
                            collection.definition().customMethods(), fieldTypes));
                }
            }
        }
        for (var source : project.sources()) {
            for (var value : source.unit().valueObjects()) {

                diagnostics.addAll(new ValueObjectApiValidator().validate(value, fieldTypes, source.unit().namespace()));
                diagnostics.addAll(BehaviorImports.validateLowered(source.unit().namespace(), value.name(), value.methods(), fieldTypes));
            }
        }
        diagnostics.addAll(org.vernac.compiler.tenancy.TenancyContracts.validate(project, scopes, configurationSnapshots, includeDisk));
        diagnostics.addAll(new ContainmentValidator().validate(project, fieldTypes));
        diagnostics.addAll(new UniqueFields().validate(project, fieldTypes));
        diagnostics.addAll(new GlobalIdReferences().validate(project,scopes,fieldTypes));
        var queries = new org.vernac.compiler.query.QueryResolver(project, fieldTypes, diagnostics).resolve(project, scopes);
        Set<String> invalidSources=diagnostics.stream().filter(d -> d.severity()==CompilerDiagnostic.Severity.ERROR)
            .map(d -> d.location().sourceName()).collect(java.util.stream.Collectors.toSet());
        Map<OutboundAdapterNode,List<org.vernac.compiler.mapping.ResolvedMapping>> mappings=new LinkedHashMap<>();
        for(var source:project.sources()) for(var definition:source.unit().definitions())
            if(definition instanceof OutboundAdapterNode adapter && !invalidSources.contains(source.path().toString()))
                mappings.put(adapter,new org.vernac.compiler.mapping.MappingResolver(project,fieldTypes,diagnostics)
                    .resolve(adapter,source.unit().namespace(),scopes.get(source.path()),schemas.getOrDefault(adapter,List.of())));
        Map<MethodNode, org.vernac.compiler.rest.ResolvedRestOperation> restOperations = new LinkedHashMap<>();
        for (var source : project.sources()) for (var definition : source.unit().definitions())
            if (definition instanceof OutboundAdapterNode adapter && adapter.rest().isPresent()
                    && !invalidSources.contains(source.path().toString())) {
                restOperations.putAll(new org.vernac.compiler.rest.RestResolver(project, fieldTypes, diagnostics,
                    adapter, source.unit().namespace(), scopes.get(source.path()), schemas.getOrDefault(adapter, List.of()),
                    mappings.getOrDefault(adapter, List.of())).resolve(adapter.rest().get()));
            }
        Map<InboundHttpAdapterNode,org.vernac.compiler.inbound.ResolvedInbound> inboundAdapters = new LinkedHashMap<>();
        Set<String> inboundRoutes = new HashSet<>();
        for (var source : project.sources()) for (var definition : source.unit().definitions())
            if (definition instanceof InboundHttpAdapterNode adapter && !invalidSources.contains(source.path().toString()))
                inboundAdapters.put(adapter,new org.vernac.compiler.inbound.InboundResolver(project,fieldTypes,diagnostics,inboundRoutes)
                        .resolve(adapter,source.unit().namespace(),scopes.get(source.path())));
        new RoleDeclarations().validate(project, scopes, diagnostics);
        List<TypeSymbol> deferred = namespaces.stream().flatMap(namespace -> project.symbols().inNamespace(namespace).stream())
                .filter(symbol -> switch (symbol.kind()) {
                    case PERMISSION, ID, VALUE_OBJECT, ENUM, COLLECTION, ENTITY, AGGREGATE, REPOSITORY, USE_CASE, DOMAIN_SERVICE, EVENT, LISTENER, PORT, OUTBOUND_ADAPTER, INBOUND_HTTP_ADAPTER -> false;
                    default -> true;
                }).toList();
        var partial = new ResolvedProject(project, scopes, fieldTypes, diagnostics, deferred, queries,
                schemas, mappings, restOperations, inboundAdapters, Map.of());
        if (diagnostics.stream().noneMatch(diagnostic -> diagnostic.severity() == CompilerDiagnostic.Severity.ERROR))
            diagnostics.addAll(NativeValidationCompiler.diagnostics(partial, editor));
        var webTemplates = new WebViews(partial, diagnostics).compile();
        if (strict) failOnErrors(diagnostics);
        return new ResolvedProject(project, scopes, fieldTypes, diagnostics, deferred, queries, schemas,
                mappings, restOperations, inboundAdapters, webTemplates);
    }

    private void resolveField(FieldNode field, FileTypeScope scope, Map<TypeNode, ResolvedType> resolved,
                              List<CompilerDiagnostic> diagnostics, VernacProject project, boolean collectionMethod) {
        TypeNode reference = field.type();
        if (!reference.typeArguments().isEmpty()) {
            diagnostics.add(CompilerDiagnostic.error(reference.location(),
                    "Generic field type '" + reference.name() + "' is not supported in "
                            + (collectionMethod ? "this declaration." : "a Value Object.")
                            + " Declare a Vernac list/set type for collections."));
            return;
        }
        var lookup = scope.resolve(reference.name(), reference.location());
        diagnostics.addAll(lookup.diagnostics());
        if (lookup.type().isEmpty()) return;
        ResolvedType type = lookup.type().get();
        if (type instanceof ResolvedType.Builtin builtin && reference.isOptional() && builtin.javaType().isPrimitive()) {
            String wrapper = TypeUtils.getWrapperType(builtin.javaType().getName());
            diagnostics.add(CompilerDiagnostic.error(reference.location(),
                    "Primitive type '" + reference.name() + "' cannot be optional. Use '" + wrapper + "?' instead."));
            return;
        }
        if (type instanceof ResolvedType.Declared declared) {
            switch (declared.symbol().kind()) {
                case ID, VALUE_OBJECT, ENUM -> { }
                case COLLECTION -> {
                    var declaration = CollectionTypes.find(project, declared.symbol().identity());
                    if (!collectionMethod && (declaration.isEmpty() || !declaration.get().valueElements())) {
                        diagnostics.add(CompilerDiagnostic.error(reference.location(),
                                "Value Objects cannot contain collections of Entities or Aggregates."));
                        return;
                    }
                }
                case ENTITY, AGGREGATE -> {
                    if (!collectionMethod) {
                        diagnostics.add(CompilerDiagnostic.error(reference.location(),
                                "Value Object field '" + field.name() + "' cannot use "
                                        + declared.symbol().kind().name().toLowerCase(Locale.ROOT) + " type '"
                                        + declared.symbol().identity().qualifiedName() + "'. Use a value object, enum, or identifier."));
                        return;
                    }
                }
                default -> {
                    diagnostics.add(CompilerDiagnostic.error(reference.location(),
                            "Value Object field '" + field.name() + "' cannot use "
                                    + declared.symbol().kind().name().toLowerCase(Locale.ROOT).replace('_', ' ')
                                    + " type '" + declared.symbol().identity().qualifiedName()
                                    + "'. Use a value object, enum, or identifier."));
                    return;
                }
            }
        }
        resolved.put(reference, type);
    }

    private void failOnErrors(List<CompilerDiagnostic> diagnostics) {
        if (diagnostics.stream().anyMatch(d -> d.severity() == CompilerDiagnostic.Severity.ERROR)) {
            throw new SemanticValidationException(diagnostics);
        }
    }
}
