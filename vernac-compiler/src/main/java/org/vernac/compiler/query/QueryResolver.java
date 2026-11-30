// Copyright 2026 Danny Reinhold
// SPDX-License-Identifier: Apache-2.0
package org.vernac.compiler.query;

import java.nio.file.Path;
import java.time.Instant;
import java.util.*;
import javax.lang.model.SourceVersion;
import org.vernac.compiler.ast.*;
import org.vernac.compiler.analyzer.CompilerDiagnostic;
import org.vernac.compiler.pipeline.*;
import org.vernac.compiler.symbols.*;

/** Shared by project compilation and LSP diagnostics; never guesses Java or SQL types. */
public final class QueryResolver {
    public static final Set<String> ORDERED = Set.of("byte","Byte","short","Short","int","Integer",
            "long","Long","char","Character","String","BigInteger","BigDecimal","Year","LocalDate",
            "LocalTime","LocalDateTime","Instant","Duration","YearMonth","MonthDay");
    private final Map<String,TopLevelDefinition> definitions = new HashMap<>();
    private final Map<AggregateNode, Path> aggregateFiles = new IdentityHashMap<>();
    private final Map<TypeNode,ResolvedType> types;
    private final List<CompilerDiagnostic> diagnostics;
    public QueryResolver(VernacProject project, Map<TypeNode,ResolvedType> types, List<CompilerDiagnostic> diagnostics) {
        this.types=types; this.diagnostics=diagnostics;
        for(var source:project.sources()) for(var d:source.unit().definitions()) {
            if(d instanceof AggregateNode a) {
                definitions.put(source.unit().namespace()+"."+a.name(),a);
                aggregateFiles.put(a, source.path());
            }
            if(d instanceof ValueObjectNode v) definitions.put(source.unit().namespace()+"."+v.name(),v);
        }
    }
    public Map<RepositoryMethodNode,ResolvedQuery> resolve(VernacProject project, Map<Path,FileTypeScope> scopes) {
        var result=new LinkedHashMap<RepositoryMethodNode,ResolvedQuery>();
        for(var source:project.sources()) for(var d:source.unit().definitions()) if(d instanceof RepositoryNode repo) {
            var scope=scopes.get(source.path());
            var lookup=scope.resolve(repo.aggregateName(),repo.location());
            diagnostics.addAll(lookup.diagnostics());
            if(!(lookup.type().orElse(null) instanceof ResolvedType.Declared target)
                    || target.symbol().kind()!=TypeSymbol.Kind.AGGREGATE) {
                error(repo.location(),"Repository requires an aggregate root."); continue;
            }
            if(source.external()) {
                for(var method:repo.methods()){resolveType(scope,method.returnType());for(var parameter:method.parameters())resolveType(scope,parameter.type());}
                continue;
            }
            if(project.sources().stream().anyMatch(s->s.external()&&s.path().equals(target.symbol().sourceFile()))) {
                error(repo.location(),"Cannot create a local repository for a module-owned aggregate: "+target.symbol().identity().qualifiedName()+". Import its exported repository instead.");continue;
            }
            AggregateNode aggregate=(AggregateNode)definitions.get(target.symbol().identity().qualifiedName());
            Set<String> names=new HashSet<>(Set.of("byId","save","delete","jdbcExtensions","getClass","hashCode","equals","toString","wait","notify","notifyAll","finalize","clone","rootMapping","entityMappings","tables"));
            for(var method:repo.methods()) {
                int before=diagnostics.size();
                if(method.name().matches("valueMapping[0-9]+") || !SourceVersion.isIdentifier(method.name()) || SourceVersion.isKeyword(method.name()) || !names.add(method.name()))
                    error(method.location(),"Invalid, duplicate or reserved repository method: "+method.name());
                ResolvedType returns=resolveType(scope,method.returnType());
                boolean singleton=method.returnType().isOptional();
                boolean list=false;
                boolean projected = !method.projection().isEmpty();
                ResolvedType element = target;
                var projection = new ArrayList<ResolvedQuery.Field>();
                if (projected && (!method.paginated() || singleton))
                    error(method.location(), "SQL report projections require a paginated query returning a value list.");
                if(singleton) {
                    if(!target.equals(returns)) error(method.location(),"Optional query result must be the repository aggregate: "+aggregate.name()+"?");
                    if(!method.orders().isEmpty()) error(method.location(),"Optional singleton queries cannot use order by; multiple matches are an error.");
                } else {
                    var collection = returns instanceof ResolvedType.Declared rt
                            && rt.symbol().kind() == TypeSymbol.Kind.COLLECTION
                            ? CollectionTypes.find(project, rt.symbol().identity()) : Optional.<CollectionDeclaration>empty();
                    list = collection.isPresent() && collection.get().definition().kind() == CollectionDefinitionNode.Kind.LIST;
                    if (projected && list) {
                        var identity = ((ResolvedType.Declared) returns).symbol().identity();
                        var rowName = identity.namespace() + "." + collection.orElseThrow().elementName();
                        var row = definitions.get(rowName);
                        var rowType = scope.resolve(rowName, method.location()).type().orElse(null);
                        if (!(row instanceof ValueObjectNode value) || !(rowType instanceof ResolvedType.Declared rowDeclaration)
                                || rowDeclaration.symbol().kind() != TypeSymbol.Kind.VALUE_OBJECT
                                || value.fields().size() != method.projection().size()) {
                            error(method.location(), "Projection paths must match the report value fields in declaration order.");
                        } else {
                            element = rowType;
                            for (int i = 0; i < value.fields().size(); i++) {
                                var field = predicateField(aggregate, method.projection().get(i), method.location(), scopes);
                                var output = value.fields().get(i);
                                if (field == null) continue;
                                if (!field.type().equals(types.get(output.type()))
                                        || field.optional() && !output.type().isOptional())
                                    error(method.location(), "Projection path must match the type and optionality of " + output.name());
                                projection.add(field);
                            }
                        }
                    } else if (collection.isEmpty() || projected
                            || !((ResolvedType.Declared) returns).symbol().identity().namespace().equals(target.symbol().identity().namespace())
                            || !collection.orElseThrow().elementName().equals(aggregate.name())) {
                        error(method.location(),"Query result requires an explicitly declared list or set of "+aggregate.name()+". Declare it on the aggregate, or use "+aggregate.name()+"?.");
                    }
                    if(!list && !method.orders().isEmpty()) error(method.location(),"A set result cannot preserve order by; use a list result.");
                    if(list && method.orders().isEmpty()) diagnostics.add(CompilerDiagnostic.warning(method.location(),"List query has no order by; result order is unspecified."));
                }
                if(method.counting() && !method.offset())
                    error(method.location(), "counting requires an offset query.");
                if(method.paginated()) {
                    if(singleton || !list) error(method.location(), "Pagination requires a declared list of complete aggregates.");
                    if(method.orders().isEmpty() || !method.orders().getLast().field().equals("id"))
                        error(method.location(), "Pagination requires order by with the aggregate id as its final explicit tie-breaker.");
                }
                Map<String,FieldNode> params=new HashMap<>();
                for(var p:method.parameters()) {
                    resolveType(scope,p.type());
                    if(p.name().startsWith("__vernac") || !p.hasExplicitName() || !SourceVersion.isIdentifier(p.name()) || SourceVersion.isKeyword(p.name()) || params.putIfAbsent(p.name(),p)!=null)
                        error(p.location(),"Query parameters require explicit, valid and unique names.");
                    if (p.isMutable() || p.type().isOptional() && types.get(p.type()) instanceof ResolvedType.Builtin builtin
                            && builtin.javaType().isPrimitive())
                        error(p.location(), "Query parameters must be immutable and optional scalars must use boxed types.");
                }
                validateGuardPlacement(method.condition(), true);
                List<ResolvedQuery.Predicate> predicates=new ArrayList<>();
                Set<String> used=new HashSet<>();
                for(var p:method.predicates()) {
                    var f=predicateField(aggregate,p.field(),p.location(),scopes);
                    if(f==null) continue;
                    FieldNode param=null;
                    if(p.operator().equals("absent") || p.operator().equals("present")) {
                        if(!f.optional()) error(p.location(),"is absent/is present requires an optional field: "+p.field());
                    } else {
                        param=params.get(p.parameter()); used.add(p.parameter());
                        if(param==null) error(p.location(),"Unknown query parameter: "+p.parameter());
                        else if(Set.of("like","contains","starts","ends").contains(p.operator())) {
                            if(!f.scalar().equals("String"))
                                error(p.location(),"Text search requires a String-backed value object: "+p.field());
                            if(!new ResolvedType.Builtin(String.class).equals(types.get(param.type())))
                                error(p.location(),"Text search requires a String parameter, not a domain value object.");
                        }
                        else if(!Objects.equals(f.type(),types.get(param.type()))) error(p.location(),"Query field and parameter must have the same Vernac type: "+p.field()+" and :"+p.parameter());
                        if (param != null && param.type().isOptional() != p.guarded())
                            error(p.location(), "Use when present exactly on comparisons with optional query parameters.");
                        if(!Set.of("=","!=","like","contains","starts","ends").contains(p.operator()) && !ORDERED.contains(f.scalar()))
                            error(p.location(),"Range comparison is not supported for "+p.field()+" ("+f.scalar()+").");
                    }
                    predicates.add(new ResolvedQuery.Predicate(f,p.operator(),param));
                }
                for(var p:method.parameters()) if(!used.contains(p.name())) error(p.location(),"Unused query parameter: "+p.name());
                List<ResolvedQuery.Order> orders=new ArrayList<>();
                Set<String> sorted=new HashSet<>();
                for(var o:method.orders()) {
                    var f=predicateField(aggregate,o.field(),o.location(),scopes);
                    if(f==null) continue;
                    if(!ORDERED.contains(f.scalar()) && !(method.paginated() && o.field().equals("id"))) error(o.location(),"Ordering is not supported for "+o.field()+" ("+f.scalar()+").");
                    if(method.cursor() && f.optional()) error(o.location(), "Cursor sort fields must be required: " + o.field());
                    if(!sorted.add(o.field())) error(o.location(),"Duplicate sort field: "+o.field());
                    orders.add(new ResolvedQuery.Order(f,o.descending()));
                }
                if(returns!=null && diagnostics.subList(before,diagnostics.size()).stream().noneMatch(x->x.severity()==CompilerDiagnostic.Severity.ERROR))
                    result.put(method,new ResolvedQuery(method,returns,singleton,List.copyOf(predicates),List.copyOf(orders),List.copyOf(projection),element));
            }
        }
        return result;
    }
    private ResolvedType resolveType(FileTypeScope scope, TypeNode t) {
        var lookup=scope.resolve(t.name(),t.location()); diagnostics.addAll(lookup.diagnostics());
        if(!t.typeArguments().isEmpty()) error(t.location(),"Use a declared aggregate collection or Aggregate?, not Java generics.");
        lookup.type().ifPresent(v->types.put(t,v));
        return lookup.type().orElse(null);
    }
    private ResolvedQuery.Field predicateField(AggregateNode owner, String name, SourceLocation location,
                                                Map<Path, FileTypeScope> scopes) {
        if (!name.contains(".")) return field(owner, name, location);
        var parts = name.split("\\.", -1);
        var reference = owner.fields().stream().filter(candidate -> candidate.name().equals(parts[0]))
                .findFirst().orElse(null);
        if (parts.length != 2 || !(owner.global() || owner.tenant()) || reference == null || reference.referenceTarget() == null) {
            error(location, "Related query filters require one declared aggregate reference and a target field: " + name);
            return null;
        }
        var resolved = scopes.get(aggregateFiles.get(owner)).resolve(reference.referenceTarget(), reference.location())
                .type().orElse(null);
        if (!(resolved instanceof ResolvedType.Declared target)
                || !(definitions.get(target.symbol().identity().qualifiedName()) instanceof AggregateNode aggregate)
                || aggregate.classification() != owner.classification()) {
            error(location, "Related query filters require a persisted target of the same scope: " + name);
            return null;
        }
        var leaf = field(aggregate, parts[1], location);
        if (leaf == null) return null;
        return new ResolvedQuery.Field(leaf.name(), leaf.type(), reference.type().isOptional() || leaf.optional(),
                leaf.scalar(), leaf.accessor(), new ResolvedQuery.Reference(reference.name(),
                        target.symbol().identity().qualifiedName()));
    }

    private ResolvedQuery.Field field(AggregateNode a,String name,SourceLocation location) {
        if(name.equals("createdAt") || name.equals("updatedAt")) return new ResolvedQuery.Field(name,new ResolvedType.Builtin(Instant.class),false,"Instant","");
        if(name.equals("id")) return new ResolvedQuery.Field(name,types.get(a.idDefinition().type()),false,"UUID","value");
        var f=a.fields().stream().filter(v->v.name().equals(name)).findFirst().orElse(null);
        if(f==null) { error(location,"Unknown aggregate query field: "+name); return null; }
        ResolvedType t=types.get(f.type());
        if(t instanceof ResolvedType.Declared d) {
            if(d.symbol().kind()==TypeSymbol.Kind.ID) return new ResolvedQuery.Field(name,t,f.type().isOptional(),"UUID","value");
            if(d.symbol().kind()==TypeSymbol.Kind.ENUM) return new ResolvedQuery.Field(name,t,f.type().isOptional(),"enum","");
            if(d.symbol().kind()==TypeSymbol.Kind.VALUE_OBJECT) {
                var vo=(ValueObjectNode)definitions.get(d.symbol().identity().qualifiedName());
                if(vo.fields().size()==1 && !vo.fields().getFirst().type().isOptional()
                        && types.get(vo.fields().getFirst().type()) instanceof ResolvedType.Builtin b)
                    return new ResolvedQuery.Field(name,t,f.type().isOptional(),b.javaType().getSimpleName(),vo.fields().getFirst().name());
            }
        }
        error(location,"Query field requires an ID, enum or single-value object with one required built-in scalar: "+name);
        return null;
    }
    private void validateGuardPlacement(RepositoryMethodNode.Expression expression, boolean allowed) {
        switch (expression) {
            case null -> { }
            case RepositoryMethodNode.Predicate predicate -> {
                if (predicate.guarded() && !allowed)
                    error(predicate.location(), "An optional query filter cannot appear within OR or NOT.");
            }
            case RepositoryMethodNode.Negation negation -> validateGuardPlacement(negation.child(), false);
            case RepositoryMethodNode.Junction group -> {
                boolean childrenAllowed = allowed && (group.children().size() == 1 || group.operator().equals("and"));
                group.children().forEach(child -> validateGuardPlacement(child, childrenAllowed));
            }
        }
    }

    private void error(SourceLocation at,String message) { diagnostics.add(CompilerDiagnostic.error(at,message)); }
}
