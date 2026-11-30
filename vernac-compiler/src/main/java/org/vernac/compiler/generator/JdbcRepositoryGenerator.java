// Copyright 2026 Danny Reinhold
// SPDX-License-Identifier: Apache-2.0
package org.vernac.compiler.generator;

import com.palantir.javapoet.*;
import javax.lang.model.element.Modifier;
import java.util.*;
import org.jspecify.annotations.NullMarked;
import org.vernac.compiler.ast.*;
import org.vernac.compiler.persistence.*;
import org.vernac.compiler.pipeline.*;
import org.vernac.compiler.symbols.*;

/** Typed domain bindings compiled from the same plan that produces PostgreSQL DDL. */
public final class JdbcRepositoryGenerator {
    private static final ClassName M=ClassName.get("org.vernac.runtime.jdbc","JdbcMapping");
    private static final ClassName STORE=ClassName.get("org.vernac.runtime.jdbc","JdbcAggregateStore");
    private static final ClassName JDBC=ClassName.get("org.springframework.jdbc.core.namedparam","NamedParameterJdbcTemplate");
    private final ResolvedProject project;
    private final SchemaModel schema;
    private TypeSpec.Builder currentAdapter;
    private int bindingNumber;
    private final List<StoragePlan> plans;
    public JdbcRepositoryGenerator(ResolvedProject project, SchemaModel schema) { this(project, schema, List.of()); }
    public JdbcRepositoryGenerator(ResolvedProject project, SchemaModel schema, List<StoragePlan> plans) {
        this.project = project;
        this.schema = schema;
        this.plans = plans;
    }

    public List<JavaFile> generate(StoragePlan plan) {
        ClassName aggregate=ClassName.get(plan.aggregateNamespace()+".domain",plan.aggregate().name());
        ClassName id=(ClassName)ResolvedJavaTypes.javaType(project.typeOf(plan.aggregate().idDefinition().type()));
        ClassName api=ClassName.get(plan.repositoryNamespace()+".domain",plan.repository().name());
        JavaFile contract = new RepositoryContractGenerator().generate(plan.repository(),
                plan.repositoryNamespace(), plan.aggregate(), plan.aggregateNamespace(), project);
        var adapter=TypeSpec.classBuilder("Jdbc"+api.simpleName()).addModifiers(Modifier.PUBLIC).addSuperinterface(api).addAnnotation(NullMarked.class)
                .addAnnotation(ClassName.get("org.springframework.stereotype","Repository"))
                .addAnnotation(AnnotationSpec.builder(ClassName.get("org.springframework.transaction.annotation","Transactional"))
                        .addMember("propagation","$T.MANDATORY",ClassName.get("org.springframework.transaction.annotation","Propagation")).build());
        if(plan.aggregate().tenant()) adapter.addAnnotation(ClassName.get("org.springframework.boot.sql.init.dependency","DependsOnDatabaseInitialization"));
        currentAdapter=adapter; bindingNumber=0;
        TypeName storeType=ParameterizedTypeName.get(STORE,aggregate);
        adapter.addField(storeType,"store",Modifier.PRIVATE,Modifier.FINAL);
        adapter.addField(int.class,"maximumPageSize",Modifier.PRIVATE,Modifier.FINAL);
        adapter.addMethod(MethodSpec.constructorBuilder().addModifiers(Modifier.PUBLIC).addParameter(JDBC,"jdbc")
                .addStatement("this(jdbc, 1000)").build());
        boolean hasCursor=plan.repository().methods().stream().anyMatch(RepositoryMethodNode::cursor);
        ClassName cursorCodec=ClassName.get("org.vernac.runtime.jdbc", "JdbcCursorCodec");
        if(hasCursor) {
            adapter.addField(cursorCodec,"cursorCodec",Modifier.PRIVATE,Modifier.FINAL);
            adapter.addMethod(MethodSpec.constructorBuilder().addModifiers(Modifier.PUBLIC).addParameter(JDBC,"jdbc")
                    .addParameter(int.class,"maximumPageSize").addStatement("this(jdbc, maximumPageSize, $S)", "").build());
        }
        List<CodeBlock> uniqueBindings = plan.aggregate().fields().stream().filter(FieldNode::isUnique)
                .map(field -> CodeBlock.of("new $T.UniqueConstraint($S, $S, $S, $S, $S)", M,
                        SqlNames.physical(plan.aggregateNamespace()), SqlNames.physical(plan.aggregate().name()),
                        SqlNames.physical(SchemaBuilder.uniqueName(plan.aggregate().name(),field.name())),
                        plan.aggregateNamespace()+"."+plan.aggregate().name(), field.name())).toList();
        var constructor=MethodSpec.constructorBuilder().addModifiers(Modifier.PUBLIC)
                .addAnnotation(ClassName.get("org.springframework.beans.factory.annotation", "Autowired"))
                .addParameter(JDBC,"jdbc")
                .addParameter(ParameterSpec.builder(int.class,"maximumPageSize")
                        .addAnnotation(AnnotationSpec.builder(ClassName.get("org.springframework.beans.factory.annotation", "Value"))
                                .addMember("value", "$S", "${vernac.pagination.max-page-size:1000}").build()).build());
        if(hasCursor) constructor.addParameter(ParameterSpec.builder(String.class,"cursorKey")
                .addAnnotation(AnnotationSpec.builder(ClassName.get("org.springframework.beans.factory.annotation", "Value"))
                        .addMember("value", "$S", "${vernac.pagination.cursor-key:}").build()).build())
                .addStatement("this.cursorCodec = $T.configured(cursorKey)", cursorCodec);
        adapter.addMethod(constructor
                .addStatement("$T.of(1).checkMaximum(maximumPageSize)", ClassName.get("org.vernac.runtime.pagination", "PageSize"))
                .addStatement("this.maximumPageSize = maximumPageSize")
                .addStatement("this.store = new $T<>(jdbc, $T.class, rootMapping(), entityMappings(), tables(), $L)",STORE,aggregate,list(uniqueBindings)).build());
        adapter.addMethod(MethodSpec.methodBuilder("byId").addAnnotation(Override.class).addModifiers(Modifier.PUBLIC).returns(aggregate).addParameter(id,"id")
                .addStatement("return store.byId(id.value())").build());
        adapter.addMethod(MethodSpec.methodBuilder("save").addAnnotation(Override.class).addModifiers(Modifier.PUBLIC).returns(aggregate).addParameter(aggregate,"aggregate")
                .addStatement("store.save(aggregate)")
                .addStatement("return aggregate").build());
        adapter.addMethod(MethodSpec.methodBuilder("delete").addAnnotation(Override.class).addModifiers(Modifier.PUBLIC).addParameter(aggregate,"aggregate")
                .addStatement("store.delete(aggregate)").build());
        ClassName extensionSource=ClassName.get("org.vernac.runtime.jdbc","JdbcRepositoryExtensionSource");
        ClassName extensionAccess=ClassName.get("org.vernac.runtime.jdbc","JdbcRepositoryAccess");
        adapter.addSuperinterface(ParameterizedTypeName.get(extensionSource,aggregate,id));
        adapter.addMethod(MethodSpec.methodBuilder("jdbcExtensions").addAnnotation(Override.class).addModifiers(Modifier.PUBLIC)
                .addAnnotation(AnnotationSpec.builder(ClassName.get("org.springframework.transaction.annotation","Transactional"))
                        .addMember("propagation","$T.SUPPORTS",ClassName.get("org.springframework.transaction.annotation","Propagation")).build())
                .returns(ParameterizedTypeName.get(extensionAccess,aggregate,id))
                .addStatement("return store.extensions(($T id) -> id.value(), maximumPageSize, $S)",id,schema.fingerprint()).build());
        queryMethods(plan, adapter);
        List<CodeBlock> entities=new ArrayList<>(),tables=new ArrayList<>();
        for(var relation:plan.relations()) {
            var table=relation.table();
            List<CodeBlock> columns=table.columns().stream().map(c->CodeBlock.of("new $T.Column($S, $S)",M,SqlNames.physical(c.name()),c.sqlType())).toList();
            tables.add(table.tenantIsolation()==null
                    ?CodeBlock.of("new $T.Table($S, $S, $L, $L, $L)",M,table.sqlName(),relation.predicate(),relation.depth(),list(columns),strings(table.primaryKey()))
                    :CodeBlock.of("new $T.Table($S, $S, $L, $L, $L, true)",M,table.sqlName(),relation.predicate(),relation.depth(),list(columns),strings(table.primaryKey())));
            if(table.primaryKey().equals(List.of("id"))) {
                adapter.addMethod(MethodSpec.methodBuilder("rootMapping").addModifiers(Modifier.PRIVATE,Modifier.STATIC).returns(M.nestedClass("Domain"))
                        .addStatement("return $L",domain(relation,aggregate,id,true)).build());
            } else if(table.primaryKey().stream().filter(k->!k.equals("@tenantId")).toList().equals(List.of("@aggregateId","id"))) {
                var symbol=project.project().symbols().find(table.origin()).orElseThrow();
                EntityNode node=null;
                for(var source:project.project().sources()) for(var def:source.unit().definitions())
                    if(def instanceof EntityNode e && (source.unit().namespace()+"."+e.name()).equals(table.origin())) node=e;
                entities.add(domain(relation,ResolvedJavaTypes.domainClass(symbol.identity()),
                        (ClassName)ResolvedJavaTypes.javaType(project.typeOf(Objects.requireNonNull(node).idDefinition().type())),false));
            }
        }
        adapter.addMethod(MethodSpec.methodBuilder("entityMappings").addModifiers(Modifier.PRIVATE,Modifier.STATIC)
                .returns(ParameterizedTypeName.get(ClassName.get(List.class),M.nestedClass("Domain"))).addStatement("return $L",list(entities)).build());
        adapter.addMethod(MethodSpec.methodBuilder("tables").addModifiers(Modifier.PRIVATE,Modifier.STATIC)
                .returns(ParameterizedTypeName.get(ClassName.get(List.class),M.nestedClass("Table"))).addStatement("return $L",list(tables)).build());
        return List.of(contract,
                JavaFile.builder(plan.repositoryNamespace()+".adapter.outbound.jdbc",adapter.build()).indent("    ").skipJavaLangImports(true).build());
    }
    /** Event values reuse the exact same binding emitter as aggregate fields. */
    public JavaFile generate(EventStoragePlan plan) {
        ClassName event=ClassName.get(plan.namespace()+".domain",plan.event().name());
        ClassName store=ClassName.get("org.vernac.runtime.jdbc","JdbcEventStore");
        ClassName storage=ClassName.get("org.vernac.runtime.events","EventStorage");
        ClassName eventId=ClassName.get("org.vernac.runtime","EventId");
        var adapter=TypeSpec.classBuilder("Jdbc"+event.simpleName()+"Events").addModifiers(Modifier.PUBLIC)
                .addAnnotation(NullMarked.class).addAnnotation(ClassName.get("org.springframework.stereotype","Component"))
                .addSuperinterface(storage).addJavadoc("Generated immutable event storage. Do not edit.\n");
        currentAdapter=adapter; bindingNumber=0;
        var relation=plan.relations().stream().filter(r->r.table().primaryKey().equals(List.of("@eventId"))).findFirst().orElseThrow();
        List<CodeBlock> fields=new ArrayList<>(),args=new ArrayList<>();
        args.add(CodeBlock.of("$T.of(id)",eventId));
        args.add(CodeBlock.of("($T) values[0]",java.time.Instant.class));
        fields.add(CodeBlock.of("new $T.Field(value -> (($T) value).occurredAt(), $T.scalar($S, false, $S, $S))",
                M,event,M,"Instant","@occurredAt","@nanoRemainder:@occurredAt"));
        for(int i=0;i<relation.properties().size();i++) {
            var property=relation.properties().get(i);fields.add(property(event,property));
            args.add(CodeBlock.of("($T) values[$L]",ResolvedJavaTypes.javaType(property.value().type()).box(),i+1));
        }
        var mapping=CodeBlock.of("new $T.Domain($S, value -> (($T) value).eventId().value(), $L, (id, values) -> $T.reconstitute($L))",
                M,relation.table().sqlName(),event,list(fields),event,CodeBlock.join(args,", "));
        adapter.addMethod(MethodSpec.methodBuilder("mapping").addModifiers(Modifier.PRIVATE,Modifier.STATIC).returns(M.nestedClass("Domain"))
                .addStatement("return $L",mapping).build());
        List<CodeBlock> tables=new ArrayList<>();
        for(var r:plan.relations()) {
            var columns=r.table().columns().stream().map(c->CodeBlock.of("new $T.Column($S, $S)",M,SqlNames.physical(c.name()),c.sqlType())).toList();
            tables.add(CodeBlock.of("new $T.Table($S, $S, $L, $L, $L)",M,r.table().sqlName(),r.predicate(),r.depth(),list(columns),strings(r.table().primaryKey())));
        }
        adapter.addMethod(MethodSpec.methodBuilder("tables").addModifiers(Modifier.PRIVATE,Modifier.STATIC)
                .returns(ParameterizedTypeName.get(ClassName.get(List.class),M.nestedClass("Table"))).addStatement("return $L",list(tables)).build());
        adapter.addField(ParameterizedTypeName.get(store,event),"store",Modifier.PRIVATE,Modifier.FINAL);
        adapter.addMethod(MethodSpec.constructorBuilder().addModifiers(Modifier.PUBLIC).addParameter(JDBC,"jdbc")
                .addStatement("this.store = $T.withOriginSchema(jdbc, $T.class, $S, mapping(), tables())",store,event,plan.namespace()+"."+plan.event().name()).build());
        adapter.addMethod(MethodSpec.methodBuilder("eventType").addModifiers(Modifier.PUBLIC).addAnnotation(Override.class).returns(String.class)
                .addStatement("return $S",plan.namespace()+"."+plan.event().name()).build());
        adapter.addMethod(MethodSpec.methodBuilder("listenerId").addModifiers(Modifier.PUBLIC).addAnnotation(Override.class).returns(String.class)
                .addStatement("return $S","@storage:"+plan.namespace()+"."+plan.event().name()).build());
        adapter.addMethod(MethodSpec.methodBuilder("eventClass").addModifiers(Modifier.PUBLIC).addAnnotation(Override.class)
                .returns(ParameterizedTypeName.get(ClassName.get(Class.class),WildcardTypeName.subtypeOf(org.vernac.runtime.DomainEvent.class)))
                .addStatement("return $T.class",event).build());
        adapter.addMethod(MethodSpec.methodBuilder("persist").addModifiers(Modifier.PUBLIC).addAnnotation(Override.class)
                .addParameter(org.vernac.runtime.DomainEvent.class,"event").addParameter(ParameterizedTypeName.get(List.class,String.class),"listenerIds")
                .addStatement("store.persist(($T) event, listenerIds)",event).build());
        adapter.addMethod(MethodSpec.methodBuilder("load").addModifiers(Modifier.PUBLIC).addAnnotation(Override.class).returns(event).addParameter(eventId,"id")
                .addStatement("return store.load(id)").build());
        var origin=ClassName.get("org.vernac.runtime.events","EventOrigin");
        adapter.addMethod(MethodSpec.methodBuilder("tenantDeliveryVersion").addModifiers(Modifier.PUBLIC).addAnnotation(Override.class)
                .returns(int.class).addStatement("return 1").build());
        adapter.addMethod(MethodSpec.methodBuilder("verifyOrigin").addModifiers(Modifier.PUBLIC).addAnnotation(Override.class)
                .addParameter(origin,"origin").addStatement("store.verifyOrigin(origin)").build());
        adapter.addMethod(MethodSpec.methodBuilder("persist").addModifiers(Modifier.PUBLIC).addAnnotation(Override.class)
                .addParameter(org.vernac.runtime.DomainEvent.class,"event").addParameter(ParameterizedTypeName.get(List.class,String.class),"listenerIds")
                .addParameter(origin,"origin").addStatement("store.persist(($T) event, listenerIds, origin)",event).build());
        adapter.addMethod(MethodSpec.methodBuilder("load").addModifiers(Modifier.PUBLIC).addAnnotation(Override.class)
                .returns(event).addParameter(eventId,"id").addParameter(origin,"origin").addStatement("return store.load(id, origin)").build());
        return JavaFile.builder(plan.namespace()+".adapter.outbound.jdbc.event",adapter.build()).indent("    ").skipJavaLangImports(true).build();
    }
    private void queryMethods(StoragePlan plan, TypeSpec.Builder adapter) {
        ClassName queryType=ClassName.get("org.vernac.runtime.jdbc","ScalarQuery");
        for(var method:plan.repository().methods()) {
            var query=Objects.requireNonNull(project.queries().get(method),"Unresolved repository query");
            TypeName result=ResolvedJavaTypes.javaType(query.result());
            var signature = RepositoryContractGenerator.querySignature(method,
                    ClassName.get(plan.aggregateNamespace()+".domain", plan.aggregate().name()), project);
            var impl=MethodSpec.methodBuilder(signature.name()).addModifiers(Modifier.PUBLIC)
                    .addAnnotation(Override.class).returns(signature.returnType()).addParameters(signature.parameters());
            for(var p:method.parameters()) {
                TypeName type=ResolvedJavaTypes.javaType(project.typeOf(p.type()));
                if(!type.isPrimitive() && !p.type().isOptional()) impl.addStatement("$T.requireNonNull($L, $S)",Objects.class,p.name(),"Query parameter "+p.name()+" must not be null");
            }
            impl.addStatement("$T __vernacQuery = new $T()",queryType,queryType);
            List<CodeBlock> clauses=new ArrayList<>();
            for(var predicate:query.predicates()) {
                var f=predicate.field();
                var related = relatedPlan(plan, f);
                var columns=queryColumns(related,f);
                if(predicate.parameter()==null) {
                    var presence = CodeBlock.of("$T.presence($S, $L)",queryType,SqlNames.physical(columns.getFirst()),predicate.operator().equals("present"));
                    var scoped = relatedPredicate(plan, related, f, presence);
                    clauses.add(f.reference() == null ? scoped : CodeBlock.of("$S + $L + $S", "COALESCE(",
                            scoped, predicate.operator().equals("present") ? ", FALSE)" : ", TRUE)"));
                } else {
                    String scalar=f.scalar();
                    CodeBlock value=CodeBlock.of("$L$L",predicate.parameter().name(),(Set.of("like","contains","starts","ends").contains(predicate.operator()) || f.accessor().isEmpty())?"":"."+f.accessor()+"()");
                    if(scalar.equals("enum")) {
                        scalar="String";
                        var symbol=((ResolvedType.Declared)f.type()).symbol();
                        var cases=CodeBlock.builder().add("switch ($L) {\n",predicate.parameter().name());
                        schema.enumCodes().get(symbol.identity().qualifiedName()).forEach((constant,code)->cases.add("case $L -> $S;\n",constant,code));
                        value=cases.add("}").build();
                    }
                    var comparison = CodeBlock.of("__vernacQuery.compare($S, $L, $S, $L)", scalar,
                            strings(columns), predicate.operator(), value);
                    var scoped = relatedPredicate(plan, related, f, comparison);
                    clauses.add(predicate.parameter().type().isOptional()
                            ? CodeBlock.of("($N == null ? $S : $L)", predicate.parameter().name(), "TRUE", scoped)
                            : scoped);
                }
            }
            List<CodeBlock> orders=new ArrayList<>();
            for (var order : query.orders()) {
                var field = order.field();
                var target = relatedPlan(plan, field);
                var columns = queryColumns(target, field);
                if (field.reference() == null)
                    orders.add(CodeBlock.of("$T.order($S, $L, $L)", queryType, field.scalar(), strings(columns), order.descending()));
                else {
                    String ownerTable = method.counting() ? "\"@matches\"" : rootRelation(plan).table().sqlName();
                    String tail = relatedTail(plan, target, field.reference(), ownerTable);
                    orders.add(CodeBlock.of("$T.order($S, $L, $L, column -> $S + column + $S)",
                            queryType, field.scalar(), strings(columns), order.descending(), "(SELECT ", tail));
                }
            }
            if(method.paginated()) {
                impl.addStatement("String __vernacWhere = $L", queryCondition(method.condition(), method.predicates(), clauses));
                if(method.offset()) impl.addStatement("String __vernacOrder = $T.join($S, $L)", String.class, ", ", list(orders));
                if(method.cursor()) {
                    ClassName sort=ClassName.get("org.vernac.runtime.jdbc", "JdbcCursorSort");
                    var keys = query.orders().stream().map(order -> cursorSort(plan, sort, order)).toList();
                    impl.addStatement("var __vernacKeys = $L", list(keys));
                    impl.beginControlFlow("return __vernacRequest ->");
                    String queryName = plan.repositoryNamespace() + "." + plan.repository().name() + "." + method.name();
                    if (query.projection().isEmpty())
                        impl.addStatement("var __vernacPage = store.cursor($S, $S, __vernacWhere, __vernacKeys, __vernacQuery.parameters(), __vernacRequest, maximumPageSize, cursorCodec)",
                                queryName, schema.fingerprint());
                    else
                        impl.addStatement("var __vernacPage = store.reportCursor($S, $S, __vernacWhere, __vernacKeys, __vernacQuery.parameters(), __vernacRequest, maximumPageSize, cursorCodec, $L)",
                                queryName, schema.fingerprint(), reportProjection(plan, query));
                    impl.addStatement("return $T.of($T.of(__vernacPage.items()), __vernacRequest, __vernacPage.nextCursor())",
                            ClassName.get("org.vernac.runtime.pagination", "CursorPage"), result).endControlFlow("");
                } else {
                    impl.beginControlFlow("return __vernacRequest ->");
                    if (query.projection().isEmpty())
                        impl.addStatement("var __vernacPage = store.offset(__vernacWhere, __vernacOrder, __vernacQuery.parameters(), __vernacRequest, $L, maximumPageSize)", method.counting());
                    else
                        impl.addStatement("var __vernacPage = store.reportOffset(__vernacWhere, __vernacOrder, __vernacQuery.parameters(), __vernacRequest, $L, maximumPageSize, $L)",
                                method.counting(), reportProjection(plan, query));
                    ClassName page=ClassName.get("org.vernac.runtime.pagination",method.counting()?"CountedOffsetPage":"OffsetPage");
                    impl.addStatement("return $T.of($T.of(__vernacPage.items()), __vernacRequest, __vernacPage.$L())",
                            page, result, method.counting()?"totalElements":"hasNext").endControlFlow("");
                }
            } else {
                impl.addStatement("var __vernacResults = store.find($L, $T.join($S, $L), __vernacQuery.parameters(), $L, $S)",
                        queryCondition(method.condition(), method.predicates(), clauses),String.class,", ",list(orders),query.singleton(),plan.repositoryNamespace()+"."+plan.repository().name()+"."+method.name());
                if(query.singleton()) impl.addStatement("return __vernacResults.stream().findFirst()");
                else impl.addStatement("return $T.of(__vernacResults)",result);
            }
            adapter.addMethod(impl.build());
        }
    }
    private CodeBlock reportProjection(StoragePlan owner, org.vernac.compiler.query.ResolvedQuery query) {
        var components = new ArrayList<CodeBlock>();
        var arguments = new ArrayList<CodeBlock>();
        var componentType = STORE.nestedClass("ReportColumn");
        var codec = ClassName.get("org.vernac.runtime.jdbc", "ScalarCodec");
        for (var field : query.projection()) {
            var target = relatedPlan(owner, field);
            int first = components.size();
            for (String column : queryColumns(target, field)) {
                var stored = rootRelation(target).table().columns().stream()
                        .filter(candidate -> candidate.name().equals(column)).findFirst().orElseThrow();
                String expression = SqlNames.name(column);
                if (field.reference() != null)
                    expression = "(SELECT " + expression
                            + relatedTail(owner, target, field.reference(), rootRelation(owner).table().sqlName());
                components.add(CodeBlock.of("new $T($S, $S)", componentType, expression, stored.sqlType()));
            }
            var type = ResolvedJavaTypes.javaType(field.type()).box();
            CodeBlock decoded;
            if (field.scalar().equals("enum")) {
                var symbol = ((ResolvedType.Declared) field.type()).symbol();
                var cases = CodeBlock.builder().add("switch ((String) cells[$L]) {\n", first);
                schema.enumCodes().get(symbol.identity().qualifiedName()).forEach((constant, code) ->
                        cases.add("case $S -> $T.$N;\n", code, type, constant));
                decoded = cases.add("default -> throw new $T($S);\n}", IllegalStateException.class,
                        "Unknown stored report enum code").build();
            } else {
                var scalar = org.vernac.compiler.symbols.BuiltinTypes.find(field.scalar()).orElseThrow();
                decoded = CodeBlock.of("($T) $T.decode($S, $T.copyOfRange(cells, $L, $L))",
                        TypeName.get(scalar).box(), codec, field.scalar(), Arrays.class, first, components.size());
                if (field.type() instanceof ResolvedType.Declared)
                    decoded = CodeBlock.of("$T.of($L)", type, decoded);
            }
            arguments.add(field.optional() ? CodeBlock.of("cells[$L] == null ? null : $L", first, decoded) : decoded);
        }
        return CodeBlock.of("$L, cells -> $T.of($L)", list(components), ResolvedJavaTypes.javaType(query.element()),
                CodeBlock.join(arguments, ", "));
    }

    private CodeBlock cursorSort(StoragePlan owner, ClassName sort, org.vernac.compiler.query.ResolvedQuery.Order order) {
        var field = order.field();
        var target = relatedPlan(owner, field);
        var columns = queryColumns(target, field);
        if (field.reference() == null)
            return CodeBlock.of("new $T($S, $L, $L)", sort, field.scalar(), strings(columns), order.descending());
        var table = rootRelation(target).table();
        String tail = relatedTail(owner, target, field.reference(), rootRelation(owner).table().sqlName());
        var projected = columns.stream().map(column -> {
            var type = table.columns().stream().filter(candidate -> candidate.name().equals(column))
                    .findFirst().orElseThrow().sqlType();
            return CodeBlock.of("new $T($S, $S)", sort.nestedClass("ProjectedKey"),
                    "(SELECT " + SqlNames.name(column) + tail, type);
        }).toList();
        return CodeBlock.of("new $T($S, $L, $L, $L)", sort, field.scalar(), strings(columns),
                order.descending(), list(projected));
    }

    private CodeBlock relatedPredicate(StoragePlan owner, StoragePlan target,
                                       org.vernac.compiler.query.ResolvedQuery.Field field, CodeBlock predicate) {
        if (field.reference() == null) return predicate;
        return CodeBlock.of("($S + $L + $S)", "(SELECT ", predicate,
                relatedTail(owner, target, field.reference(), rootRelation(owner).table().sqlName()));
    }

    private StoragePlan relatedPlan(StoragePlan owner, org.vernac.compiler.query.ResolvedQuery.Field field) {
        if (field.reference() == null) return owner;
        return plans.stream().filter(candidate -> (candidate.aggregateNamespace() + "." + candidate.aggregate().name())
                .equals(field.reference().targetIdentity())).findFirst().orElseThrow();
    }

    private String relatedTail(StoragePlan owner, StoragePlan target,
                               org.vernac.compiler.query.ResolvedQuery.Reference reference, String ownerTable) {
        var property = rootRelation(owner).properties().stream()
                .filter(candidate -> candidate.name().equals(reference.ownerField())).findFirst().orElseThrow();
        return " FROM " + rootRelation(target).table().sqlName() + " AS \"@related\" WHERE \"@related\".\"id\" = "
                + ownerTable + "." + SqlNames.name(property.value().columns().getFirst())
                + (owner.aggregate().tenant() ? " AND \"@related\".\"@tenantId\" = " + ownerTable + ".\"@tenantId\"" : "")
                + ")";
    }

    private StoragePlan.Relation rootRelation(StoragePlan plan) {
        return plan.relations().stream().filter(relation -> relation.depth() == 0).findFirst().orElseThrow();
    }

    private List<String> queryColumns(StoragePlan plan, org.vernac.compiler.query.ResolvedQuery.Field field) {
        if(field.name().equals("id")) return List.of("id");
        if(field.name().equals("createdAt") || field.name().equals("updatedAt"))
            return List.of("@"+field.name(),"@nanoRemainder:@"+field.name());
        var root=plan.relations().stream().filter(r->r.table().primaryKey().equals(List.of("id"))).findFirst().orElseThrow();
        var value=root.properties().stream().filter(p->p.name().equals(field.name())).findFirst().orElseThrow().value();
        if(!value.children().isEmpty()) value=value.children().getFirst().value();
        return value.columns();
    }
    private CodeBlock domain(StoragePlan.Relation relation,ClassName owner,ClassName id,boolean root) {
        List<CodeBlock> fields=new ArrayList<>(),args=new ArrayList<>();
        args.add(CodeBlock.of("$T.of(id)",id));
        for(int i=0;i<relation.properties().size();i++) {
            var p=relation.properties().get(i); fields.add(property(owner,p));
            args.add(CodeBlock.of("($T) values[$L]",ResolvedJavaTypes.javaType(p.value().type()).box(),i));
        }
        if(root) {
            int n=fields.size();
            fields.add(CodeBlock.of("new $T.Field(value -> (($T) value).createdAt(), $T.scalar($S, false, $S, $S))",M,owner,M,"Instant","@createdAt","@nanoRemainder:@createdAt"));
            fields.add(CodeBlock.of("new $T.Field(value -> (($T) value).updatedAt(), $T.scalar($S, false, $S, $S))",M,owner,M,"Instant","@updatedAt","@nanoRemainder:@updatedAt"));
            fields.add(CodeBlock.of("new $T.Field(value -> (($T) value).persistenceState().version(), $T.scalar($S, false, $S))",M,owner,M,"long","@version"));
            args.add(CodeBlock.of("($T) values[$L]",java.time.Instant.class,n));
            args.add(CodeBlock.of("($T) values[$L]",java.time.Instant.class,n+1));
            args.add(CodeBlock.of("($T) values[$L]",Long.class,n+2));
        }
        boolean externalEntity=!root && project.project().symbols().find(relation.table().origin())
                .map(symbol->project.project().sources().stream().anyMatch(source->source.external()&&source.path().equals(symbol.sourceFile()))).orElse(false);
        if(!root && !externalEntity || relation.table().tenantIsolation()!=null) {
            var restored=new ArrayList<>(args);restored.add(CodeBlock.of("ownership"));
            return CodeBlock.of("new $T.Domain($S, value -> (($T) value).id().value(), $L, (id, values) -> $T.reconstitute($L), (id, values, ownership) -> $T.__vernacRestore($L))",
                    M,relation.table().sqlName(),owner,list(fields),owner,CodeBlock.join(args,", "),owner,CodeBlock.join(restored,", "));
        }
        return CodeBlock.of("new $T.Domain($S, value -> (($T) value).id().value(), $L, (id, values) -> $T.reconstitute($L))",
                M,relation.table().sqlName(),owner,list(fields),owner,CodeBlock.join(args,", "));
    }
    private CodeBlock property(ClassName owner,StoragePlan.Property p) {
        return CodeBlock.of("new $T.Field(value -> (($T) value).$L()$L, $L)",M,owner,p.name(),p.value().optional()?".orElse(null)":"",value(p.value()));
    }
    private CodeBlock value(StoragePlan.Value v) {
        String method="valueMapping" + bindingNumber++;
        CodeBlock expression=inlineValue(v);
        currentAdapter.addMethod(MethodSpec.methodBuilder(method).addModifiers(Modifier.PRIVATE,Modifier.STATIC)
                .returns(M.nestedClass("Value")).addStatement("return $L",expression).build());
        return CodeBlock.of("$L()",method);
    }
    private CodeBlock inlineValue(StoragePlan.Value v) {
        if(v.type() instanceof ResolvedType.Builtin b) return scalar(v,b.javaType().getSimpleName());
        var symbol=((ResolvedType.Declared)v.type()).symbol(); ClassName type=ResolvedJavaTypes.domainClass(symbol.identity());
        return switch(symbol.kind()) {
            case ID -> CodeBlock.of("$T.converted($L, value -> (($T) value).value(), value -> $T.of(($T) value))",M,scalar(v,"UUID"),type,type,UUID.class);
            case ENUM -> {
                var codes=schema.enumCodes().get(symbol.identity().qualifiedName());
                var encode=CodeBlock.builder().add("value -> switch (($T) value) {\n",type);
                var decode=CodeBlock.builder().add("value -> switch (($T) value) {\n",String.class);
                codes.forEach((constant,code)-> { encode.add("case $L -> $S;\n",constant,code);decode.add("case $S -> $T.$L;\n",code,type,constant); });
                encode.add("}");decode.add("default -> throw new $T($S + value);\n}",IllegalArgumentException.class,"Unknown persisted enum code: ");
                yield CodeBlock.of("$T.converted($L, $L, $L)",M,scalar(v,"String"),encode.build(),decode.build());
            }
            case ENTITY -> CodeBlock.of("$T.entity($S, $S, $L)",M,sqlTable(v.relation()),SqlNames.physical(v.columns().getFirst()),v.optional());
            case COLLECTION -> {
                var element=v.children().getFirst().value(); TypeName item=ResolvedJavaTypes.javaType(element.type());
                yield CodeBlock.of("$T.collection($S, $S, $S, $L, $L, $L, $L, items -> $T.of(items.stream().map($T.class::cast).toList()))",
                        M,sqlTable(v.relation()),v.ownerColumn(),v.ownerKey(),nullable(v.marker()),v.optional(),v.ordered(),value(element),type,item);
            }
            case VALUE_OBJECT -> {
                List<CodeBlock> fields=v.children().stream().map(p->property(type,p)).toList();
                List<CodeBlock> args=new ArrayList<>();
                for(int i=0;i<v.children().size();i++) args.add(CodeBlock.of("($T) values[$L]",ResolvedJavaTypes.javaType(v.children().get(i).value().type()).box(),i));
                yield CodeBlock.of("$T.object($L, $L, $L, $L, values -> $T.of($L))",M,v.optional(),nullable(v.witness()),nullable(v.marker()),list(fields),type,CodeBlock.join(args,", "));
            }
            default -> throw new IllegalArgumentException("Unsupported persistence binding: "+symbol.identity());
        };
    }
    private CodeBlock scalar(StoragePlan.Value v,String type) {
        return CodeBlock.of("$T.scalar($S, $L, $L)",M,type,v.optional(),CodeBlock.join(v.columns().stream().map(c->CodeBlock.of("$S",SqlNames.physical(c))).toList(),", "));
    }
    private String sqlTable(String identity) { return schema.tables().stream().filter(t->t.identity().equals(identity)).findFirst().orElseThrow().sqlName(); }
    private static CodeBlock nullable(String value) { return value==null?CodeBlock.of("null"):CodeBlock.of("$S",SqlNames.physical(value)); }
    private static CodeBlock strings(List<String> values) { return list(values.stream().map(s->CodeBlock.of("$S",SqlNames.physical(s))).toList()); }
    private static CodeBlock list(List<CodeBlock> values) { if(values.isEmpty()) return CodeBlock.of("$T.of()",List.class);
        return CodeBlock.builder().add("$T.of(\n",List.class).indent().add(CodeBlock.join(values,",\n")).unindent().add("\n)").build(); }
    private CodeBlock queryCondition(RepositoryMethodNode.Expression expression,
            List<RepositoryMethodNode.Predicate> leaves, List<CodeBlock> clauses) {
        if (expression instanceof RepositoryMethodNode.Predicate leaf) return clauses.get(leaves.indexOf(leaf));
        if (expression instanceof RepositoryMethodNode.Negation not)
            return CodeBlock.of("($S + $L + $S)", "NOT (", queryCondition(not.child(), leaves, clauses), ")");
        var group = (RepositoryMethodNode.Junction) expression;
        if (group.children().isEmpty()) return CodeBlock.of("$S", "");
        if (group.children().size() == 1) return queryCondition(group.children().getFirst(), leaves, clauses);
        var parts = group.children().stream().map(child -> queryCondition(child, leaves, clauses)).toList();
        return CodeBlock.of("($S + $T.join($S, $L) + $S)", "(", String.class,
                group.operator().equals("and") ? " AND " : " OR ", list(parts), ")");
    }
}
