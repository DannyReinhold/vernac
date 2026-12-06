// Copyright 2026 Danny Reinhold
// SPDX-License-Identifier: Apache-2.0
package org.vernac.compiler.generator;

import com.palantir.javapoet.*;
import javax.lang.model.element.Modifier;
import org.vernac.compiler.analyzer.CompilerDiagnostic;
import org.vernac.compiler.analyzer.SemanticValidationException;
import org.vernac.compiler.ast.*;
import org.vernac.compiler.pipeline.ResolvedProject;
import org.vernac.compiler.dto.ResolvedSchema;
import org.vernac.compiler.inbound.ResolvedInbound;
import org.vernac.compiler.mapping.ResolvedMapping;
import org.vernac.compiler.mapping.MappingResolver;
import org.vernac.compiler.pipeline.NativeKeywordMessages;
import org.vernac.compiler.symbols.ResolvedType;
import org.vernac.compiler.symbols.TypeSymbol;
import org.vernac.runtime.NativeBehavior;
import org.vernac.runtime.NativeValidation;

import java.math.BigDecimal;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.function.Consumer;

/** Resolves state reads and emits an executable predicate against the domain read interface. */
public final class NativeValidationCompiler {
    private static final int BEHAVIOR_FORMAT_VERSION = 1;
    private static final ResolvedType.Builtin BOOL = new ResolvedType.Builtin(boolean.class);
    private static final ResolvedType.Builtin INT = new ResolvedType.Builtin(int.class);
    private static final ResolvedType.Builtin LONG = new ResolvedType.Builtin(long.class);
    private static final ResolvedType.Builtin DECIMAL = new ResolvedType.Builtin(BigDecimal.class);

    private final TopLevelDefinition owner;
    private final ResolvedProject project;
    private final List<FieldNode> parameters;
    private final List<Binding> bindings;
    private final List<LocalSlot> locals;
    private final boolean invocation;
    private final Editor editor;
    private final ComputedMapping computedMapping;

    private record ComputedMapping(ResolvedMapping mapping, MappingResolver types) { }
    private boolean hasSelf = true;

    private NativeValidationCompiler nested(List<Binding> bindings, List<LocalSlot> locals) {
        var compiler = new NativeValidationCompiler(owner, project, parameters, bindings, locals, invocation, editor, computedMapping);
        compiler.hasSelf = hasSelf;
        return compiler;
    }

    public record Reference(SourceLocation source, int width, SourceLocation declaration) { }

    /** An empty argument list denotes a field or a single keyword part that already has arguments. */
    public record Completion(String name, List<String> arguments, boolean keyword,
                             String snippet, boolean statement) {
        public Completion(String name, List<String> arguments, boolean keyword) {
            this(name, arguments, keyword, null, false);
        }
    }

    public record ModelRelation(TopLevelDefinition owner, String kind, SourceLocation target,
                                SourceLocation source, String detail) { }

    public record Editor(Consumer<Reference> references, SourceLocation cursor, Consumer<Completion> completions,
                         Consumer<ModelRelation> relations) {
        public Editor(Consumer<Reference> references, SourceLocation cursor, Consumer<Completion> completions) {
            this(references, cursor, completions, null);
        }
    }

    private void relation(String kind, SourceLocation target, KeywordExpression.Message message) {
        relation(kind, target, message.location(), message.selector());
    }

    private void relation(String kind, SourceLocation target, SourceLocation source, String selector) {
        if (editor != null && editor.relations() != null)
            editor.relations().accept(new ModelRelation(owner, kind, target, source, selector));
    }

    NativeValidationCompiler(TopLevelDefinition owner, ResolvedProject project) {
        this(owner, project, validationParameters(owner), List.of(), List.of(), false, null);
    }

    NativeValidationCompiler(DomainServiceNode owner, ResolvedProject project, List<FieldNode> parameters) {
        this(owner, project, parameters, List.of(), List.of(), false, null);
    }

    private NativeValidationCompiler(TopLevelDefinition owner, ResolvedProject project,
                                     List<FieldNode> parameters, List<Binding> bindings, List<LocalSlot> locals,
                                     boolean invocation, Editor editor) {
        this(owner, project, parameters, bindings, locals, invocation, editor, null);
    }

    private NativeValidationCompiler(TopLevelDefinition owner, ResolvedProject project,
                                     List<FieldNode> parameters, List<Binding> bindings, List<LocalSlot> locals,
                                     boolean invocation, Editor editor, ComputedMapping computedMapping) {
        this.computedMapping = computedMapping;
        this.owner = owner;
        this.project = project;
        this.parameters = parameters;
        this.bindings = bindings;
        this.locals = locals;
        this.invocation = invocation;
        this.editor = editor;
    }

    public static List<CompilerDiagnostic> diagnostics(ResolvedProject project) {
        return diagnostics(project, null);
    }

    public static List<CompilerDiagnostic> diagnostics(ResolvedProject project, Editor editor) {
        var diagnostics = new java.util.ArrayList<CompilerDiagnostic>();
        for (var source : project.project().sources()) {
            if (source.external() || (editor != null && editor.cursor() != null
                    && !source.path().toString().equals(editor.cursor().sourceName()))) continue;
            for (var definition : source.unit().definitions()) {
                var mappings = switch (definition) {
                    case OutboundAdapterNode adapter -> project.mappings().getOrDefault(adapter, List.of());
                    case InboundHttpAdapterNode adapter -> Optional.ofNullable(project.inboundAdapters().get(adapter))
                            .map(ResolvedInbound::mappings).orElse(List.of());
                    default -> List.<ResolvedMapping>of();
                };
                for (var mapping : mappings) {
                    if (mapping.source().computed().isEmpty()) continue;
                    try {
                        compileMapping(definition, project, mapping, editor);
                    } catch (SemanticValidationException failure) {
                        diagnostics.addAll(failure.diagnostics());
                    }
                }
                var rules = switch (definition) {
                    case ValueObjectNode value -> value.validations();
                    case EntityNode entity -> entity.validations();
                    case AggregateNode aggregate -> aggregate.validations();
                    case EventNode event -> event.validations();
                    case UseCaseNode useCase -> useCase.validations();
                    default -> List.<ValidationRuleNode>of();
                };
                var namespace = source.unit().namespace();
                switch (definition) {
                    case ValueObjectNode value -> checkMethods(value, namespace + ".domain", value.name(), project, editor, diagnostics);
                    case EntityNode entity -> checkMethods(entity, namespace + ".domain", entity.name(), project, editor, diagnostics);
                    case AggregateNode aggregate -> checkMethods(aggregate, namespace + ".domain", aggregate.name(), project, editor, diagnostics);
                    case DomainServiceNode service -> checkMethods(service, namespace + ".domain", service.name(), project, editor, diagnostics);
                    case OutboundAdapterNode adapter -> checkMethods(adapter, namespace + ".adapter.outbound", adapter.name(), project, editor, diagnostics);
                    case UseCaseNode useCase -> checkOperation(useCase, namespace + ".usecase", project, editor, diagnostics);
                    case ListenerNode listener -> checkOperation(listener.operation(), namespace + ".adapter.inbound.event", project, editor, diagnostics);
                    default -> { }
                }
                for (var collection : CollectionDeclaration.of(definition))
                    checkMethods(collection, namespace + ".domain", collection.name(), project, editor, diagnostics);
                var operationOwner = switch (definition) {
                    case DomainServiceNode service -> service;
                    case OutboundAdapterNode adapter -> adapter.behavior();
                    default -> null;
                };
                if (operationOwner != null) {
                    for (var operation : operationOwner.methods()) {
                        var compiler = new NativeValidationCompiler(operationOwner, project,
                                operation.method().parameters(), List.of(), List.of(), false, editor);
                        for (var rule : operation.validations()) {
                            if (rule.nativeRule().isEmpty()) continue;
                            try {
                                compiler.compile(rule.nativeRule().orElseThrow().predicate());
                            } catch (SemanticValidationException failure) {
                                diagnostics.addAll(failure.diagnostics());
                            }
                        }
                    }
                }
                var compiler = new NativeValidationCompiler(definition, project, validationParameters(definition), List.of(), List.of(), false, editor);
                for (var rule : rules) {
                    if (rule.nativeRule().isEmpty()) continue;
                    try {
                        compiler.compile(rule.nativeRule().orElseThrow().predicate());
                    } catch (SemanticValidationException failure) {
                        diagnostics.addAll(failure.diagnostics());
                    }
                }
            }
        }
        return diagnostics;
    }

    private static void checkMethods(TopLevelDefinition owner, String pkg, String name, ResolvedProject project,
                                     Editor editor, List<CompilerDiagnostic> diagnostics) {
        var ownerType = ClassName.get(pkg, name);
        for (var method : methods(owner)) {
            if (method.nativeBody().isEmpty()) continue;
            try {
                emitBody(MethodSpec.methodBuilder(method.name()), TypeSpec.classBuilder("Check"),
                        ownerType, owner, method, 0, project, editor);
            } catch (SemanticValidationException failure) {
                diagnostics.addAll(failure.diagnostics());
            }
        }
    }

    private static void checkOperation(UseCaseNode operation, String pkg, ResolvedProject project,
                                       Editor editor, List<CompilerDiagnostic> diagnostics) {
        checkMethods(operation, pkg, operation.name(), project, editor, diagnostics);
        if (operation.nativeBody().isEmpty()) return;
        try {
            var access = ClassName.get(pkg + ".access", operation.name() + "Access");
            emitUseCase(MethodSpec.methodBuilder("execute"), TypeSpec.classBuilder("Check"), access, operation, project, editor);
        } catch (SemanticValidationException failure) {
            diagnostics.addAll(failure.diagnostics());
        }
    }

    static void emitBody(MethodSpec.Builder implementation, TypeSpec.Builder companion, ClassName ownerType,
                         TopLevelDefinition owner, MethodNode method, int index, ResolvedProject project) {
        emitBody(implementation, companion, ownerType, owner, method, index, project, null);
    }

    private static void emitBody(MethodSpec.Builder implementation, TypeSpec.Builder companion, ClassName ownerType,
                                 TopLevelDefinition owner, MethodNode method, int index, ResolvedProject project,
                                 Editor editor) {
        boolean hasSelf = !method.accessModifier().equals("private");
        boolean bean = owner instanceof DomainServiceNode || owner instanceof OutboundAdapterNode;
        var receiver = !hasSelf ? ClassName.get(Object.class) : bean
                ? ClassName.get(ownerType.packageName() + ".access", ownerType.simpleName() + "Access")
                : BehaviorGenerator.receiver(ownerType, method);
        var result = behaviorResult(owner, method, project);
        var compound = result instanceof ResolvedType.CompositeResult ? ownerType.nestedClass("Result") : null;
        emit(implementation, companion, receiver, owner,
                method.parameters(), method.nativeBody(), hasSelf, hasSelf && (bean || method.mode() == MethodNode.Mode.MODIFY),
                result, method.returnType().isOptional(), compound, method.location(), index, project,
                BehaviorGenerator.companion(ownerType), editor);
    }

    private static ResolvedType behaviorResult(TopLevelDefinition owner, MethodNode method, ResolvedProject project) {
        if (owner instanceof UseCaseNode operation) {
            if (method.returnType().name().equals("void")) return new ResolvedType.VoidReturn();
            if (method.returnType().name().equals("Result")) {
                return compositeResult(operation, project);
            }
        }
        return project.typeOf(method.returnType());
    }

    private static ResolvedType.CompositeResult compositeResult(UseCaseNode operation, ResolvedProject project) {
        var namespace = project.project().sources().stream()
                .filter(source -> source.unit().definitions().contains(operation))
                .map(source -> source.unit().namespace()).findFirst().orElseThrow();
        return new ResolvedType.CompositeResult(namespace, operation.name());
    }

    static void emitUseCase(MethodSpec.Builder implementation, TypeSpec.Builder companion, ClassName receiver,
                            UseCaseNode useCase, ResolvedProject project) {
        emitUseCase(implementation, companion, receiver, useCase, project, null);
    }

    private static void emitUseCase(MethodSpec.Builder implementation, TypeSpec.Builder companion, ClassName receiver,
                                    UseCaseNode useCase, ResolvedProject project, Editor editor) {
        var result = useCase.resultType().map(project::typeOf).orElseGet(ResolvedType.VoidReturn::new);
        var owner = ClassName.get(receiver.packageName().substring(0, receiver.packageName().lastIndexOf('.')), useCase.name());
        var compoundResult = useCase.resultFields().isEmpty() ? null : owner.nestedClass("Result");
        emit(implementation, companion, receiver, useCase, useCase.parameters(), useCase.nativeBody(),
                true, true, result, useCase.resultType().map(TypeNode::isOptional).orElse(false),
                compoundResult, useCase.location(), 0, project, BehaviorGenerator.companion(owner), editor);
    }

    private static void emit(MethodSpec.Builder implementation, TypeSpec.Builder companion, ClassName receiver,
                             TopLevelDefinition owner, List<FieldNode> parameters, List<NativeStatement> body,
                             boolean hasSelf, boolean canModify, ResolvedType returns, boolean optionalResult,
                             ClassName compoundResult, SourceLocation location, int index,
                             ResolvedProject project, ClassName implementationClass, Editor editor) {
        if (parameters.stream().anyMatch(p -> p.name().equals("__vernacInvocation")))
            throw error(location, "Reserved native parameter '__vernacInvocation'");
        var locals = new java.util.ArrayList<LocalSlot>();
        var compiler = new NativeValidationCompiler(owner, project, parameters, List.of(), locals, true, editor);
        compiler.hasSelf = hasSelf;
        var bodyProgram = compiler.compileBlock(body, canModify, returns, optionalResult, compoundResult);
        boolean returnsValue = compoundResult != null || !(returns instanceof ResolvedType.VoidReturn);
        if (!bodyProgram.returns() && returnsValue) throw error(location, "Native behavior must return a value");

        String name = "nativeBehavior" + index;
        var programType = ParameterizedTypeName.get(ClassName.get(NativeBehavior.Program.class), receiver);
        companion.addField(FieldSpec.builder(programType, name, Modifier.PRIVATE, Modifier.STATIC, Modifier.FINAL)
                .initializer("new $T<>($L, $L, $T.of($L), $T.class, $L)", NativeBehavior.Program.class,
                        BEHAVIOR_FORMAT_VERSION, bodyProgram.localCount(), List.class,
                        CodeBlock.join(bodyProgram.instructions(), ",\n"), implementationClass, index)
                .build());
        var arguments = parameters.stream().map(parameter -> parameter.type().isOptional()
                ? CodeBlock.of("$T.ofNullable($N)", java.util.Optional.class, parameter.name())
                : CodeBlock.of("$N", parameter.name())).toList();
        var execute = CodeBlock.of("$N.execute($L, $T.of($L), $T.class, $L)", name,
                hasSelf ? "self" : "Boolean.FALSE", List.class, CodeBlock.join(arguments, ", "),
                implementationClass, index);
        if (returnsValue) {
            TypeName resultType = compoundResult != null ? compoundResult : ResolvedJavaTypes.javaType(returns);
            if (optionalResult) {
                var names = new NameAllocator();
                parameters.forEach(parameter -> names.newName(parameter.name()));
                String returned = names.newName("__vernacResult");
                String present = names.newName("__vernacOptional");
                // Layout operands can replace the expression at runtime. Lift at the method boundary.
                implementation.addStatement("Object $N = $L", returned, execute);
                implementation.addStatement("return $N instanceof $T<?> $N ? $N.map($T.class::cast) : $T.of($T.class.cast($N))",
                        returned, Optional.class, present, present, resultType.box(), Optional.class, resultType.box(), returned);
            } else {
                implementation.addStatement("return ($T) $L", resultType, execute);
            }
        } else {
            implementation.addStatement("$L", execute);
        }
    }

    private record CompiledBlock(List<CodeBlock> instructions, boolean returns, int localCount) { }

    private CompiledBlock compileBranch(List<NativeStatement> steps, boolean canModify, ResolvedType returns, boolean optionalResult,
                                        ClassName compoundResult) {
        return nested(bindings, new java.util.ArrayList<>(locals))
                .compileBlock(steps, canModify, returns, optionalResult, compoundResult);
    }

    private CompiledBlock compileBlock(List<NativeStatement> body, boolean canModify, ResolvedType returns, boolean optionalResult,
                                       ClassName compoundResult) {
        var instructions = new java.util.ArrayList<CodeBlock>();
        boolean returned = false;
        int localCount = locals.size();
        for (var statement : body) {
            var at = statement.location();
            if (returned) throw error(at, "Native statement after return");
            instructions.add(switch (statement) {
                case NativeStatement.Let let -> {
                    checkBindingName(let.name());
                    var value = resolve(let.value());
                    if (value.type() instanceof ResolvedType.VoidReturn)
                        throw error(let.value(), "A local binding requires a value");
                    int slot = locals.size();
                    locals.add(new LocalSlot(let.name().name(), value.type(), value.optional(), let.mutable()));
                    yield CodeBlock.of("new $T<>($L, $L)", NativeBehavior.Bind.class, slot, value.program());
                }
                case NativeStatement.SetLocal assignment -> {
                    int slot = 0;
                    while (slot < locals.size() && !locals.get(slot).name().equals(assignment.target().name())) slot++;
                    if (slot == locals.size() || !locals.get(slot).mutable())
                        throw error(at, "Assignment requires a mutable local declared with 'let mut'");
                    var local = locals.get(slot);
                    var value = resolve(assignment.value());
                    if (!local.type().equals(value.type()) || local.optional() != value.optional())
                        throw error(assignment.value(), "Assignment must preserve the local's type and optionality");
                    yield CodeBlock.of("new $T<>($L, $L)", NativeBehavior.Bind.class, slot, value.program());
                }
                case NativeStatement.While loop -> {
                    var condition = compile(loop.condition());
                    var block = compileBranch(loop.body(), canModify, returns, optionalResult, compoundResult);
                    localCount = Math.max(localCount, block.localCount());
                    yield CodeBlock.of("new $T<>($L, $T.of($L))", NativeBehavior.While.class, condition,
                            List.class, CodeBlock.join(block.instructions(), ",\n"));
                }
                case NativeStatement.ForEach loop -> {
                    var collection = resolve(loop.collection());
                    ResolvedType element = collection.type() instanceof ResolvedType.WorkValue work
                            && work.kind() == ResolvedType.WorkValue.Kind.DEQUE
                            ? work.arguments().getFirst() : NativeKeywordMessages.collectionElement(project, collection.type());
                    if (collection.optional() || element == null)
                        throw error(loop.collection(), "do: requires a non-optional list, set or deque");
                    checkBindingName(loop.element());
                    var loopLocals = new java.util.ArrayList<>(locals);
                    int slot = loopLocals.size();
                    loopLocals.add(new LocalSlot(loop.element().name(), element, false, false));
                    var block = nested(bindings, loopLocals)
                            .compileBlock(loop.body(), canModify, returns, optionalResult, compoundResult);
                    localCount = Math.max(localCount, block.localCount());
                    yield CodeBlock.of("new $T<>($L, $L, $T.of($L))", NativeBehavior.ForEach.class, slot,
                            collection.program(), List.class, CodeBlock.join(block.instructions(), ",\n"));
                }
                case NativeStatement.Require rule -> CodeBlock.of("new $T<>($L, $S)", NativeBehavior.Require.class,
                        compile(rule.predicate()), rule.rejection());
                case NativeStatement.Assign assignment -> {
                    if (!canModify || !(owner instanceof EntityNode || owner instanceof AggregateNode))
                        throw error(at, "Only modify behaviors may assign state");
                    var field = fields(owner).stream().filter(f -> f.name().equals(assignment.field()) && f.isMutable())
                            .findFirst().orElseThrow(() -> error(at, "Unknown mutable field '" + assignment.field() + "'"));
                    reference(at, assignment.field(), field.location());
                    var type = project.typeOf(field.type());
                    var value = assignment.value().map(this::resolve);
                    if (value.isEmpty() && !field.type().isOptional())
                        throw error(at, "Only optional fields can be cleared");
                    if (value.isPresent() && (!value.get().type().equals(type)
                            || value.get().optional() && !field.type().isOptional()))
                        throw error(assignment.value().orElseThrow(), "Expression does not match the declared field type");
                    var program = value.map(Typed::program).orElseGet(() ->
                            CodeBlock.of("$T.literal($T.empty())", NativeValidation.class, Optional.class));
                    var setterValue = value.isEmpty() || value.get().optional()
                            ? unwrapOptional(CodeBlock.of("value")) : CodeBlock.of("value");
                    yield CodeBlock.of("new $T<>($L, (target, value) -> target.$N(($T) $L))",
                            NativeBehavior.Assign.class, program, field.name(),
                            ResolvedJavaTypes.javaType(type), setterValue);
                }
                case NativeStatement.Send send -> {
                    if (send.expression() instanceof KeywordExpression.UnaryMessage unary && atCursor(unary.location()))
                        completeReceiver(unary.receiver(), MethodNode.Mode.MODIFY);
                    else if (send.expression() instanceof KeywordExpression.Message message)
                        completeNativeSelector(message, MethodNode.Mode.MODIFY);
                    var work = workSend(send.expression());
                    if (work != null) yield CodeBlock.of("new $T<>($L)", NativeBehavior.Send.class, work.program());
                    if (!canModify)
                        throw error(at, "Only modify behaviors may send modification messages");
                    var command = switch (send.expression()) {
                        case KeywordExpression.Message message -> call(message, MethodNode.Mode.MODIFY);
                        case KeywordExpression.UnaryMessage message -> {
                            yield unaryCommand(message);
                        }
                        default -> throw error(at, "Expected a behavior message");
                    };
                    yield CodeBlock.of("new $T<>($L)", NativeBehavior.Send.class, command.program());
                }
                case NativeStatement.Branch branch -> {
                    var condition = compile(branch.condition());
                    var onTrue = compileBranch(branch.onTrue(), canModify, returns, optionalResult, compoundResult);
                    var onFalse = compileBranch(branch.onFalse(), canModify, returns, optionalResult, compoundResult);
                    localCount = Math.max(localCount, Math.max(onTrue.localCount(), onFalse.localCount()));
                    returned = onTrue.returns() && onFalse.returns();
                    yield CodeBlock.of("new $T<>($L, $T.of($L), $T.of($L))", NativeBehavior.Branch.class, condition,
                            List.class, CodeBlock.join(onTrue.instructions(), ",\n"),
                            List.class, CodeBlock.join(onFalse.instructions(), ",\n"));
                }
                case NativeStatement.Return result -> {
                    returned = true;
                    CodeBlock value;
                    if (result.value().isEmpty()) {
                        if (!optionalResult) throw error(at, "Only an optional result can return absent");
                        value = CodeBlock.of("$T.literal($T.empty())", NativeValidation.class, Optional.class);
                    } else {
                        var expression = result.value().orElseThrow();
                        if (compoundResult != null) {
                            value = compileResult(expression, (UseCaseNode) owner, compoundResult, optionalResult);
                        } else {
                            if (returns instanceof ResolvedType.VoidReturn)
                                throw error(at, "Void native behavior cannot return a value");
                            value = compileValue(expression, returns, optionalResult);
                        }
                    }
                    yield CodeBlock.of("new $T<>($L)", NativeBehavior.Return.class, value);
                }
            });
        }
        return new CompiledBlock(instructions, returned, Math.max(localCount, locals.size()));
    }

    private CodeBlock compileResult(KeywordExpression result, UseCaseNode useCase, ClassName resultType, boolean optional) {
        if (!(result instanceof KeywordExpression.Message message)
                || !(message.receiver() instanceof KeywordExpression.Name name) || !name.name().equals("Result")) {
            var type = compositeResult(useCase, project);
            return compileValue(result, type, optional);
        }
        if (!useCase.resultFields().stream().map(FieldNode::name).toList()
                .equals(message.parts().stream().map(KeywordExpression.KeywordPart::name).toList()))
            throw error(result, "Result selector must name each declared field in order");
        referenceFields(message, useCase.resultFields());
        var arguments = arguments(message, useCase.resultFields());
        return CodeBlock.of("$T.call($T.of($L), (context, values) -> $T.of($L))",
                NativeValidation.class, List.class, CodeBlock.join(arguments.programs(), ", "),
                resultType, arguments.values());
    }

    private CodeBlock compileValue(KeywordExpression value, ResolvedType expected) {
        return compileValue(value, expected, false);
    }

    private CodeBlock compileValue(KeywordExpression value, ResolvedType expected, boolean optional) {
        var result = resolve(value);
        if (!result.type().equals(expected) || result.optional() && !optional)
            throw error(value, "Expression does not match the declared " + (optional ? "optional" : "non-optional") + " type");
        return result.program();
    }

    CodeBlock compile(KeywordExpression predicate) {
        var result = resolve(predicate);
        require(predicate, result, BOOL);
        return result.program();
    }

    private record Typed(CodeBlock program, ResolvedType type, boolean optional) { }
    private record Read(CodeBlock code, FieldNode field) { }

    static CodeBlock compileMapping(TopLevelDefinition owner, ResolvedProject project, ResolvedMapping mapping) {
        return compileMapping(owner, project, mapping, null);
    }

    private static CodeBlock compileMapping(TopLevelDefinition owner, ResolvedProject project, ResolvedMapping mapping,
                                            Editor editor) {
        var source = project.project().sources().stream().filter(file -> file.unit().definitions().contains(owner))
                .findFirst().orElseThrow();
        String namespace = source.unit().namespace();
        var scope = project.scopes().get(source.path());
        var types = new MappingResolver(project.project(), project.types(), new java.util.ArrayList<>());
        if (owner instanceof OutboundAdapterNode adapter) {
            types.context(adapter, namespace, scope, project.schemas().get(adapter));
        } else if (owner instanceof InboundHttpAdapterNode adapter) {
            var inbound = project.inboundAdapters().get(adapter);
            types.context(adapter.name(), namespace, scope, inbound.schemas(), namespace + ".adapter.inbound.http.dto");
            if (mapping.input().kind() == ResolvedMapping.Kind.RESULT) {
                inbound.dependencies().stream()
                        .filter(dependency -> (dependency.symbol().identity().qualifiedName() + ".Result").equals(mapping.input().identity()))
                        .findFirst().ifPresent(dependency -> types.register(mapping.input(),
                                dependency.usecase().resultFields().stream().map(field -> new ResolvedMapping.Field(
                                        field.name(), types.domain(project.typeOf(field.type()), field.location()),
                                        field.type().isOptional(), false)).toList()));
            }
        }
        var compiler = new NativeValidationCompiler(owner, project, List.of(), List.of(), List.of(),
                false, editor, new ComputedMapping(mapping, types));
        var target = new ResolvedMapping.Field("$", mapping.target(), mapping.source().targetType().isOptional(), false);
        return compiler.mappingValue(mapping.source().computed().orElseThrow(), target).program();
    }

    private ResolvedType mappingType(ResolvedMapping.Type type) {
        if (type.kind() == ResolvedMapping.Kind.SCALAR) {
            String name = type.javaType().toString();
            return new ResolvedType.Builtin(org.vernac.compiler.symbols.BuiltinTypes.find(
                    name.substring(name.lastIndexOf('.') + 1)).orElseThrow());
        }
        if (type.symbol() != null) return new ResolvedType.Declared(type.symbol());
        return new ResolvedType.MappingValue(type, false, false);
    }

    private ResolvedType mappingFieldType(ResolvedMapping.Field field) {
        return field.patch() ? new ResolvedType.MappingValue(field.type(), true, field.optional()) : mappingType(field.type());
    }

    private Typed readMappingField(KeywordExpression.UnaryMessage message) {
        var receiver = resolve(message.receiver());
        if (receiver.optional()) throw error(message.receiver(), "Match an optional mapper value before reading its fields");
        if (receiver.type() instanceof ResolvedType.MappingValue value && value.patch())
            throw error(message.receiver(), "Match a PATCH field before reading or transforming its set value");
        var type = receiver.type() instanceof ResolvedType.MappingValue value ? value.type()
                : computedMapping.types().domain(receiver.type(), message.location());
        if (type == null) throw error(message, "Expected a structured mapper value");
        var fields = computedMapping.types().fields(type);
        var schema = type.schema();
        if (atCursor(message.location())) fields.forEach(field -> offer(new Completion(field.name(), List.of(), false)));
        var field = fields.stream().filter(candidate -> candidate.name().equals(message.selector()))
                .findFirst().orElseThrow(() -> error(message, "Unknown mapper source field '" + message.selector() + "'"));
        if (schema != null) schema.fields().stream().filter(candidate -> candidate.source().name().equals(field.name()))
                .findFirst().ifPresent(candidate -> reference(message.location(), field.name(), candidate.source().location()));
        return callProgram(List.of(receiver.program()), CodeBlock.of("(($T) values.get(0)).$N()", type.javaType(), field.name()),
                mappingFieldType(field), field.optional() && !field.patch());
    }

    private Typed mappingValue(KeywordExpression expression, ResolvedMapping.Field target) {
        var expected = mappingFieldType(target);
        var type = target.type();
        if (expression instanceof KeywordExpression.Match match) return mappingMatch(match, target);
        if (expression instanceof KeywordExpression.Name name && name.name().equals("absent") && !hasBinding("absent")) {
            if (!target.optional() || target.patch())
                throw error(expression, "Absent requires an ordinary optional mapper target; use an explicit PATCH state for PATCH fields");
            return new Typed(CodeBlock.of("$T.literal($T.empty())", NativeValidation.class, Optional.class), expected, true);
        }
        if (target.patch()) {
            var patch = patchConstructor(expression, target);
            if (patch != null) return patch;
        }
        if (!target.patch() && expression instanceof KeywordExpression.Message message
                && message.receiver() instanceof KeywordExpression.Name name && !hasBinding(name.name())
                && (type.kind() == ResolvedMapping.Kind.DTO || type.kind() == ResolvedMapping.Kind.DOMAIN)
                && name.name().equals(((ClassName) type.javaType()).simpleName())) {
            var fields = computedMapping.types().fields(type);
            var selected = new java.util.HashMap<String, Typed>();
            int next = 0;
            for (var part : message.parts()) {
                int index = 0;
                while (index < fields.size() && !fields.get(index).name().equals(part.name())) index++;
                if (index == fields.size())
                    throw error(part.location(), "Unknown computed mapper target selector '" + part.name() + ":'");
                if (index < next)
                    throw error(part.location(), "Duplicate or out-of-order computed mapper target selector '" + part.name() + ":'");
                for (int skipped = next; skipped < index; skipped++) {
                    var field = fields.get(skipped);
                    if (!field.optional() && !field.patch())
                        throw error(part.location(), "Missing required computed mapper target field '" + field.name() + "'");
                }
                var field = fields.get(index);
                if (type.schema() != null)
                    referencePart(part, type.schema().fields().get(index).source().location());
                selected.put(part.name(), mappingValue(part.argument(), field));
                next = index + 1;
            }
            var programs = new java.util.ArrayList<CodeBlock>();
            var arguments = new java.util.ArrayList<CodeBlock>();
            for (var field : fields) {
                var value = selected.get(field.name());
                if (value == null) {
                    if (!field.optional() && !field.patch())
                        throw error(message, "Missing required computed mapper target field '" + field.name() + "'");
                    arguments.add(field.patch() ? CodeBlock.of("$T.unchanged()", org.vernac.runtime.ports.PatchField.class)
                            : CodeBlock.of("null"));
                    continue;
                }
                var item = CodeBlock.of("values.get($L)", programs.size());
                programs.add(value.program());
                if (field.patch()) arguments.add(CodeBlock.of("($T) $L",
                        ParameterizedTypeName.get(ClassName.get(org.vernac.runtime.ports.PatchField.class), field.type().javaType().box()), item));
                else arguments.add(CodeBlock.of("($T) $L", field.type().javaType(),
                        value.optional() ? unwrapOptional(item) : item));
            }
            var constructed = callProgram(programs, CodeBlock.of("$T.of($L)", type.javaType(), CodeBlock.join(arguments, ", ")),
                    expected, false);
            return liftMapping(constructed, target);
        }
        var value = resolve(expression);
        if (target.patch() && value.type() instanceof ResolvedType.MappingValue patch && patch.patch()
                && patch.type().identity().equals(type.identity()) && (!patch.clearable() || target.optional())) return value;
        if (target.patch() || value.type() instanceof ResolvedType.MappingValue patch && patch.patch())
            throw error(expression, "PATCH intent must match the target; handle set, clear and unchanged explicitly");
        if (!expected.equals(value.type()) && !type.javaType().equals(ResolvedJavaTypes.javaType(value.type()))
                || value.optional() && !target.optional())
            throw error(expression, "Computed mapper expression does not match the declared target type for '" + target.name() + "'");
        return liftMapping(value, target);
    }

    private Typed liftMapping(Typed value, ResolvedMapping.Field target) {
        if (!target.optional() || target.patch() || value.optional()) return value;
        return callProgram(List.of(value.program()), CodeBlock.of("$T.of(values.get(0))", Optional.class), value.type(), true);
    }

    private Typed patchConstructor(KeywordExpression expression, ResolvedMapping.Field target) {
        var patch = org.vernac.runtime.ports.PatchField.class;
        var type = mappingFieldType(target);
        if (expression instanceof KeywordExpression.UnaryMessage message
                && message.receiver() instanceof KeywordExpression.Name name && name.name().equals("Patch")) {
            if (message.selector().equals("unchanged"))
                return new Typed(CodeBlock.of("$T.literal($T.unchanged())", NativeValidation.class, patch), type, false);
            if (message.selector().equals("clear")) {
                if (!target.optional()) throw error(message, "Cannot clear a non-clearable PATCH target");
                return new Typed(CodeBlock.of("$T.literal($T.clear())", NativeValidation.class, patch), type, false);
            }
        }
        if (expression instanceof KeywordExpression.Message message && message.selector().equals("set:")
                && message.receiver() instanceof KeywordExpression.Name name && name.name().equals("Patch")) {
            var value = mappingValue(message.parts().getFirst().argument(), new ResolvedMapping.Field(target.name(), target.type(), false, false));
            return callProgram(List.of(value.program()), CodeBlock.of("$T.set(values.get(0))", patch), type, false);
        }
        return null;
    }

    private Typed mappingMatch(KeywordExpression.Match expression, ResolvedMapping.Field target) {
        var subject = resolve(expression.subject());
        boolean patch = expression.onClear().isPresent();
        ResolvedType element;
        if (patch) {
            if (!(subject.type() instanceof ResolvedType.MappingValue state) || !state.patch())
                throw error(expression.subject(), "PATCH match requires a PATCH field");
            element = mappingType(state.type());
        } else {
            if (!subject.optional()) throw error(expression.subject(), "Match requires an optional value");
            element = subject.type();
        }
        checkBindingName(expression.binding());
        var nestedBindings = new java.util.ArrayList<>(bindings);
        nestedBindings.add(new Binding(expression.binding().name(), element));
        var matched = nested(nestedBindings, locals);
        var present = target == null ? matched.resolve(expression.onPresent()) : matched.mappingValue(expression.onPresent(), target);
        var absent = mappingAlternative(expression.onAbsent(), target, present);
        var program = patch ? CodeBlock.of("$T.patchMatch($L, $L, $L, $L)", NativeValidation.class, subject.program(),
                present.program(), mappingAlternative(expression.onClear().orElseThrow(), target, present).program(), absent.program())
                : CodeBlock.of("$T.match($L, $L, $L)", NativeValidation.class, subject.program(), present.program(), absent.program());
        return new Typed(program, target == null ? present.type() : mappingFieldType(target),
                target == null ? present.optional() : target.optional() && !target.patch());
    }

    private Typed mappingAlternative(KeywordExpression branch, ResolvedMapping.Field target, Typed present) {
        if (target != null) return mappingValue(branch, target);
        var alternative = resolve(branch);
        if (!present.type().equals(alternative.type()) || present.optional() != alternative.optional())
            throw error(branch, "PATCH match alternatives must have the same type and optionality");
        return alternative;
    }

    private Typed resolve(KeywordExpression expression) {
        return switch (expression) {
            case KeywordExpression.Literal literal -> literal(literal);
            case KeywordExpression.Name name -> {
                if (computedMapping != null && name.name().equals("source"))
                    yield new Typed(CodeBlock.of("$T.access(context -> $L)", NativeValidation.class, context(bindings.size())),
                            mappingType(computedMapping.mapping().input()), false);
                if (invocation && name.name().equals("self") && !hasBinding("self")) {
                    var receiverName = switch (owner) {
                        case ValueObjectNode value -> value.name();
                        case CollectionDeclaration collection -> collection.name();
                        default -> null;
                    };
                    if (receiverName != null) {
                        requireSelf(name);
                        var type = scopeFor(owner).resolve(receiverName, name.location()).type().orElseThrow();
                        yield new Typed(CodeBlock.of("$T.access(context -> $L)", NativeValidation.class, self()), type, false);
                    }
                }
                var binding = binding(name);
                yield new Typed(CodeBlock.of("$T.access(context -> $L)", NativeValidation.class, binding.code()),
                        binding.type(), binding.optional());
            }
            case KeywordExpression.Match match -> match(match);
            case KeywordExpression.Block block -> throw error(block, "A block requires a collection message");
            case KeywordExpression.Message message -> readMessage(message);
            case KeywordExpression.UnaryMessage message -> {
                if (atCursor(message.location())) completeReceiver(message.receiver(), MethodNode.Mode.READ);
                var constant = computedMapping == null || !(message.receiver() instanceof KeywordExpression.Name root && root.name().equals("source"))
                        ? enumConstant(message) : null;
                if (constant != null) yield constant;
                if (invocation && message.selector().equals("empty") && message.receiver() instanceof KeywordExpression.Name name
                        && name.name().equals("TextBuffer") && !hasBinding(name.name())
                        && scopeFor(owner).resolve(name.name(), name.location()).type().isEmpty()) {
                    yield newWork(ResolvedType.WorkValue.Kind.TEXT, List.of());
                }
                var work = workRead(message, message.receiver(), message.selector(), List.of());
                if (work != null) yield work;
                if (message.selector().equals("empty") && message.receiver() instanceof KeywordExpression.Name name
                        && !hasBinding(name.name()) && !name.name().equals("self")) {
                    var type = scopeFor(owner).resolve(name.name(), name.location()).type().orElse(null);
                    if (type instanceof ResolvedType.Declared declared
                            && declared.symbol().kind() == TypeSymbol.Kind.COLLECTION) {
                        reference(name.location(), name.name(), declared.symbol().location());
                        yield callProgram(List.of(), CodeBlock.of("$T.empty()", ResolvedJavaTypes.javaType(type)), type, false);
                    }
                }
                if (NativeKeywordMessages.COLLECTION_READS.contains(message.selector())) {
                    var receiver = scalarReceiver(message.receiver());
                    if (receiver != null && NativeKeywordMessages.collectionElement(project, receiver.type()) != null) {
                        if (receiver.optional()) throw error(message.receiver(), "Match the optional collection before reading it");
                        yield callProgram(List.of(receiver.program()), CodeBlock.of("(($T) values.get(0)).$N()",
                                ResolvedJavaTypes.javaType(receiver.type()), message.selector()),
                                message.selector().equals("size") ? INT : BOOL, false);
                    }
                }
                if (message.selector().equals(NativeKeywordMessages.AS_DECIMAL)) {
                    var operand = scalarReceiver(message.receiver());
                    if (operand != null && (operand.type().equals(INT) || operand.type().equals(LONG))) {
                        require(message.receiver(), operand, numericType(operand.type()));
                        yield new Typed(CodeBlock.of("new $T<>($L)", NativeValidation.ToDecimal.class, operand.program()),
                                DECIMAL, false);
                    }
                }
                if (Set.of("isBlank", "length").contains(message.selector())) {
                    var operand = scalarReceiver(message.receiver());
                    var stringType = new ResolvedType.Builtin(String.class);
                    if (operand != null && operand.type().equals(stringType)) {
                        require(message.receiver(), operand, stringType);
                        yield callProgram(List.of(operand.program()),
                                CodeBlock.of("(($T) values.get(0)).$N()", String.class, message.selector()),
                                message.selector().equals("isBlank") ? BOOL : INT, false);
                    }
                }
                if (computedMapping != null)
                    yield readMappingField(message);
                if (invocation) {
                    var call = unaryOperation(message, MethodNode.Mode.READ);
                    if (call != null) yield call;
                }
                if (owner instanceof UseCaseNode && computedReceiver(message.receiver()))
                    yield computedField(message);
                if (owner instanceof UseCaseNode && message.selector().equals("persistedVersion")) {
                    var target = readTarget(message);
                    if (target.definition() instanceof AggregateNode aggregate
                            && aggregate.fields().stream().noneMatch(field -> field.name().equals(message.selector()))) {
                        reference(message.location(), message.selector(), aggregate.location());
                        yield new Typed(CodeBlock.of("$T.access(context -> $L.persistenceState().version())",
                                NativeValidation.class, target.code()), new ResolvedType.Builtin(long.class), false);
                    }
                }
                var read = read(message);
                yield new Typed(CodeBlock.of("$T.access(context -> $L)", NativeValidation.class, read.code()),
                        project.typeOf(read.field().type()), read.field().type().isOptional());
            }
            case KeywordExpression.Prefix prefix -> {
                var result = resolve(prefix.operand());
                var expected = prefix.operator().equals("!") ? BOOL : numericType(result.type());
                require(prefix.operand(), result, expected);
                yield new Typed(CodeBlock.of("$T.prefix($S, $L)", NativeValidation.class,
                        prefix.operator(), result.program()), expected, false);
            }
            case KeywordExpression.Binary binary -> binary(binary);
        };
    }

    private Typed enumConstant(KeywordExpression.UnaryMessage message) {
        if (!(message.receiver() instanceof KeywordExpression.Name receiver)
                || receiver.name().equals("self") || hasBinding(receiver.name())) return null;
        var candidate = scopeFor(owner).resolve(receiver.name(), receiver.location()).type().orElse(null);
        if (!(candidate instanceof ResolvedType.Declared type) || type.symbol().kind() != TypeSymbol.Kind.ENUM) return null;
        var enumeration = (ValueObjectNode) readValueType(message, type);
        var member = enumeration.enumConstants().stream().filter(constant -> constant.name().equals(message.selector()))
                .findFirst().orElseThrow(() -> error(message, "Unknown enum member '" + message.selector() + "'"));
        reference(message.location(), message.selector(), member.location());
        return new Typed(CodeBlock.of("$T.literal($T.$L)", NativeValidation.class,
                ResolvedJavaTypes.javaType(type), message.selector()), type, false);
    }

    private Typed scalarReceiver(KeywordExpression receiver) {
        if (receiver instanceof KeywordExpression.Name name && !hasBinding(name.name())
                && !(computedMapping != null && name.name().equals("source"))
                && !(invocation && name.name().equals("self")
                && (owner instanceof CollectionDeclaration || owner instanceof ValueObjectNode))) return null;
        return resolve(receiver);
    }

    private Typed workConstructor(KeywordExpression.Name receiver, KeywordExpression.Message message) {
        var kind = switch (receiver.name() + " " + message.selector()) {
            case "Map key:value:" -> ResolvedType.WorkValue.Kind.MAP;
            case "Deque of:" -> ResolvedType.WorkValue.Kind.DEQUE;
            default -> null;
        };
        if (kind == null || scopeFor(owner).resolve(receiver.name(), receiver.location()).type().isPresent()) return null;
        var arguments = message.parts().stream().map(part -> {
            if (!(part.argument() instanceof KeywordExpression.Name name))
                throw error(part.argument(), "Expected a modeled type name");
            var scope = scopeFor(owner);
            if (atCursor(name.location())) {
                org.vernac.compiler.symbols.BuiltinTypes.names().forEach(type -> offer(nativeSelector(type)));
                project.project().sources().stream().map(source -> source.unit().namespace()).distinct()
                        .flatMap(namespace -> project.project().symbols().inNamespace(namespace).stream())
                        .map(symbol -> symbol.identity().name()).distinct()
                        .filter(type -> scope.resolve(type, name.location()).type().isPresent())
                        .forEach(type -> offer(nativeSelector(type)));
            }
            var type = scope.resolve(name.name(), name.location()).type()
                    .orElseThrow(() -> error(name, "Unknown working value type '" + name.name()
                            + "'. Use a visible Vernac type such as String or long."));
            if (type instanceof ResolvedType.Declared declared)
                reference(name.location(), name.name(), declared.symbol().location());
            return type;
        }).toList();
        return newWork(kind, arguments);
    }

    private static Typed newWork(ResolvedType.WorkValue.Kind kind, List<ResolvedType> arguments) {
        var type = new ResolvedType.WorkValue(kind, arguments);
        return new Typed(CodeBlock.of("$T.access(context -> new $T())",
                NativeValidation.class, ResolvedJavaTypes.javaType(type)), type, false);
    }

    private record WorkOperation(String method, List<ResolvedType> parameters, ResolvedType result, boolean optional) { }

    private Typed workRead(KeywordExpression source, KeywordExpression receiver, String selector, List<KeywordExpression> arguments) {
        var local = workReceiver(receiver);
        if (local == null || !(local.type() instanceof ResolvedType.WorkValue work)) return null;
        var element = work.arguments().isEmpty() ? null : work.arguments().getFirst();
        var string = new ResolvedType.Builtin(String.class);
        var operation = switch (work.kind()) {
            case MAP -> switch (selector) {
                case "at:" -> new WorkOperation("at", List.of(element), work.arguments().getLast(), true);
                case "includesKey:" -> new WorkOperation("includesKey", List.of(element), BOOL, false);
                case "keys" -> new WorkOperation("keys", List.of(),
                        new ResolvedType.WorkValue(ResolvedType.WorkValue.Kind.DEQUE, List.of(element)), false);
                default -> null;
            };
            case DEQUE -> switch (selector) {
                case "first", "last" -> new WorkOperation(selector, List.of(), element, true);
                case "includes:" -> new WorkOperation("includes", List.of(element), BOOL, false);
                default -> null;
            };
            case TEXT -> selector.equals("contents") ? new WorkOperation("contents", List.of(), string, false) : null;
        };
        if (operation == null) {
            operation = switch (selector) {
                case "size" -> new WorkOperation("size", List.of(), INT, false);
                case "isEmpty" -> new WorkOperation("isEmpty", List.of(), BOOL, false);
                default -> null;
            };
        }
        if (operation == null) throw error(source, "Unknown read selector '" + selector
                + "'. Available: " + supportedWorkSelectors(work.kind(), false));
        return workCall(local, operation, arguments);
    }

    private Typed workSend(KeywordExpression expression) {
        var receiver = switch (expression) {
            case KeywordExpression.Message message -> message.receiver();
            case KeywordExpression.UnaryMessage message -> message.receiver();
            default -> null;
        };
        var local = workReceiver(receiver);
        if (local == null || !(local.type() instanceof ResolvedType.WorkValue work)) return null;
        var selector = expression instanceof KeywordExpression.Message message ? message.selector()
                : ((KeywordExpression.UnaryMessage) expression).selector();
        var parameters = work.arguments();
        var operation = switch (work.kind()) {
            case MAP -> switch (selector) {
                case "at:put:" -> new WorkOperation("put", parameters, BOOL, false);
                case "removeKey:" -> new WorkOperation("removeKey", List.of(parameters.getFirst()), BOOL, false);
                default -> null;
            };
            case DEQUE -> switch (selector) {
                case "addFirst:" -> new WorkOperation("addFirst", parameters, BOOL, false);
                case "addLast:" -> new WorkOperation("addLast", parameters, BOOL, false);
                case "removeFirst", "removeLast" -> new WorkOperation(selector, List.of(), BOOL, false);
                default -> null;
            };
            case TEXT -> selector.equals("append:") ? new WorkOperation("append",
                    List.of(new ResolvedType.Builtin(String.class)), BOOL, false) : null;
        };
        if (operation == null) throw error(expression, "Unknown command selector '" + selector
                + "'. Available: " + supportedWorkSelectors(work.kind(), true));
        var arguments = expression instanceof KeywordExpression.Message message
                ? message.parts().stream().map(KeywordExpression.KeywordPart::argument).toList() : List.<KeywordExpression>of();
        return workCall(local, operation, arguments);
    }

    private Typed workReceiver(KeywordExpression receiver) {
        if (receiver instanceof KeywordExpression.Name name
                && locals.stream().anyMatch(local -> local.name().equals(name.name())
                        && local.type() instanceof ResolvedType.WorkValue)) return resolve(name);
        return null;
    }

    private Typed workCall(Typed receiver, WorkOperation operation, List<KeywordExpression> arguments) {
        var programs = new java.util.ArrayList<CodeBlock>();
        var values = new java.util.ArrayList<CodeBlock>();
        programs.add(receiver.program());
        for (int i = 0; i < arguments.size(); i++) {
            var type = operation.parameters().get(i);
            programs.add(compileValue(arguments.get(i), type));
            values.add(CodeBlock.of("($T) values.get($L)", ResolvedJavaTypes.javaType(type), i + 1));
        }
        return callProgram(programs, CodeBlock.of("(($T) values.get(0)).$N($L)",
                ResolvedJavaTypes.javaType(receiver.type()), operation.method(), CodeBlock.join(values, ", ")),
                operation.result(), operation.optional());
    }

    private Typed readMessage(KeywordExpression.Message message) {
        String selector = message.selector();
        completeNativeSelector(message, MethodNode.Mode.READ);
        if (message.receiver() instanceof KeywordExpression.Name name && !hasBinding(name.name())) {
            var factory = NativeKeywordMessages.temporalFactory(name.name(), selector);
            if (factory != null) return temporalMessage(message, factory, null);
            if (invocation) {
                var local = workConstructor(name, message);
                if (local != null) return local;
                var constructor = constructor(name, message);
                if (constructor != null) return constructor;
            }
        }
        var work = workRead(message, message.receiver(), selector, message.parts().stream().map(KeywordExpression.KeywordPart::argument).toList());
        if (work != null) return work;
        if (selector.equals("by:")) {
            var receiver = scalarReceiver(message.receiver());
            if (receiver != null) {
                var element = NativeKeywordMessages.collectionElement(project, receiver.type());
                if (element != null && definition(element) instanceof EntityNode entity) {
                    if (receiver.optional()) throw error(message.receiver(), "Unwrap the optional collection before lookup");
                    var idType = project.typeOf(entity.idDefinition().type());
                    var id = compileValue(message.parts().getFirst().argument(), idType);
                    referencePart(message.parts().getFirst(), entity.location());
                    return callProgram(List.of(receiver.program(), id), CodeBlock.of(
                            "(($T) values.get(0)).by(($T) values.get(1))",
                            ResolvedJavaTypes.javaType(receiver.type()), ResolvedJavaTypes.javaType(idType)), element, true);
                }
            }
        }
        if (selector.equals("orReject:")) {
            var receiver = scalarReceiver(message.receiver());
            if (receiver == null) return call(message, MethodNode.Mode.READ);
            if (!receiver.optional()) throw error(message.receiver(), "orReject: requires an optional receiver");
            var argument = message.parts().getFirst().argument();
            if (!(argument instanceof KeywordExpression.Name rejection))
                throw error(argument, "orReject: requires a rejection code");
            return callProgram(List.of(receiver.program()),
                    CodeBlock.of("(($T<?>) values.get(0)).orElseThrow(() -> new $T($S))",
                            java.util.Optional.class, NativeValidation.Rejection.class, rejection.name()),
                    receiver.type(), false);
        }
        if (selector.equals(NativeKeywordMessages.COLLECT)) {
            var receiver = scalarReceiver(message.receiver());
            if (receiver != null && receiver.type() instanceof ResolvedType.Page page)
                return pageProjection(message, receiver, page);
        }
        if (selector.equals(NativeKeywordMessages.STARTS_WITH) || selector.equals(NativeKeywordMessages.MATCHES)) {
            var receiver = scalarReceiver(message.receiver());
            var stringType = new ResolvedType.Builtin(String.class);
            if (receiver != null && receiver.type().equals(stringType)) {
                require(message.receiver(), receiver, stringType);
                var argument = message.parts().getFirst().argument();
                if (selector.equals(NativeKeywordMessages.MATCHES)) {
                    String pattern = NativeKeywordMessages.regexPattern(argument);
                    return new Typed(CodeBlock.of("new $T<>($L, $T.compile($S))",
                            NativeValidation.RegexMatch.class, receiver.program(), java.util.regex.Pattern.class, pattern),
                            BOOL, false);
                }
                return callProgram(List.of(receiver.program(), compileValue(argument, stringType)),
                        CodeBlock.of("(($T) values.get(0)).startsWith(($T) values.get(1))", String.class, String.class),
                        BOOL, false);
            }
        }
        boolean conditional = selector.equals(NativeKeywordMessages.CONDITIONAL);
        boolean round = selector.equals(NativeKeywordMessages.ROUNDED);
        boolean divide = selector.equals(NativeKeywordMessages.DIVIDED);
        if (conditional || round || divide || NativeKeywordMessages.isTemporalSelector(selector)
                || NativeKeywordMessages.isCollectionSelector(selector) || NativeKeywordMessages.isCollectionOperation(selector)) {
            var receiver = scalarReceiver(message.receiver());
            if (receiver != null && (NativeKeywordMessages.isCollectionSelector(selector)
                    || NativeKeywordMessages.isCollectionOperation(selector))) {
                var element = NativeKeywordMessages.collectionElement(project, receiver.type());
                if (element != null) {
                    if (NativeKeywordMessages.isCollectionSelector(selector)) return collectionMessage(message, receiver, element);
                    var operation = NativeKeywordMessages.collectionOperation(selector, project, receiver.type(), element);
                    if (operation == null) throw error(message, "This operation requires a declared list");
                    if (receiver.optional()) throw error(message.receiver(), "Match the optional collection before reading it");
                    var argument = compileValue(message.parts().getFirst().argument(), operation.argument());
                    return callProgram(List.of(receiver.program(), argument),
                            CodeBlock.of("(($T) values.get(0)).$N(($T) values.get(1))",
                                    ResolvedJavaTypes.javaType(receiver.type()), operation.method(),
                                    ResolvedJavaTypes.javaType(operation.argument())), operation.result(), false);
                }
            }
            if (receiver != null && receiver.type() instanceof ResolvedType.Builtin builtin) {
                var operation = NativeKeywordMessages.temporalInstance(builtin.javaType(), selector);
                if (operation != null) return temporalMessage(message, operation, receiver);
            }
            if (receiver != null && conditional && receiver.type().equals(BOOL)) {
                require(message.receiver(), receiver, BOOL);
                var onTrue = resolve(message.parts().getFirst().argument());
                var alternative = message.parts().get(1).argument();
                var onFalse = resolve(alternative);
                if (!onTrue.type().equals(onFalse.type()) || onTrue.optional() != onFalse.optional()) {
                    throw error(alternative, "Conditional alternatives must have the same type and optionality");
                }
                return new Typed(CodeBlock.of("new $T<>($L, $L, $L)", NativeValidation.Conditional.class,
                        receiver.program(), onTrue.program(), onFalse.program()), onTrue.type(), onTrue.optional());
            }
            if (receiver != null && (round || divide) && receiver.type().equals(DECIMAL)) {
                require(message.receiver(), receiver, DECIMAL);
                var parts = message.parts();
                var scale = compileValue(parts.get(round ? 0 : 1).argument(), INT);
                var mode = NativeKeywordMessages.roundingMode(parts.getLast().argument());
                var roundingMode = CodeBlock.of("$T.$L", java.math.RoundingMode.class, mode.name());
                var code = round ? CodeBlock.of("new $T<>($L, $L, $L)", NativeValidation.RoundDecimal.class,
                        receiver.program(), scale, roundingMode)
                        : CodeBlock.of("new $T<>($L, $L, $L, $L)", NativeValidation.DivideDecimal.class,
                                receiver.program(), compileValue(parts.getFirst().argument(), DECIMAL), scale, roundingMode);
                return new Typed(code, DECIMAL, false);
            }
        }
        if (invocation) {
            var valueCall = valueMessage(message);
            if (valueCall != null) return valueCall;
        }
        return call(message, MethodNode.Mode.READ);
    }

    private Typed constructor(KeywordExpression.Name name, KeywordExpression.Message message) {
        var candidate = scopeFor(owner).resolve(name.name(), name.location()).type().orElse(null);
        if (!(candidate instanceof ResolvedType.Declared type)) return null;
        var declaration = switch (type.symbol().kind()) {
            case AGGREGATE -> owner instanceof UseCaseNode && hasSelf ? definition(type) : null;
            case VALUE_OBJECT -> readValueType(name, type);
            default -> null;
        };
        if (declaration == null) return null;
        var fields = fields(declaration).stream().filter(field -> !field.type().isOptional()).toList();
        if (!fields.stream().map(FieldNode::name).toList()
                .equals(message.parts().stream().map(KeywordExpression.KeywordPart::name).toList()))
            throw error(message, "Constructor selector must name each required field in declaration order");
        reference(name.location(), name.name(), declaration.location());
        referenceFields(message, fields);
        var args = arguments(message, fields);
        return callProgram(args.programs(), CodeBlock.of("$T.$N($L)", ResolvedJavaTypes.javaType(type),
                declaration instanceof AggregateNode ? "create" : "of", args.values()), type, false);
    }

    private Typed pageProjection(KeywordExpression.Message message, Typed receiver, ResolvedType.Page page) {
        var block = NativeKeywordMessages.requireBlock(message.parts().getFirst().argument());
        checkBindingName(block.binding());
        var nested = new java.util.ArrayList<>(bindings);
        nested.add(new Binding(block.binding().name(), page.element()));
        var projected = nested(nested, locals)
                .resolve(block.body());
        var output = NativeKeywordMessages.collectionTarget(message.parts().getLast().argument(), scopeFor(owner));
        var element = NativeKeywordMessages.collectionElement(project, output);
        if (NativeKeywordMessages.collectionDeclaration(project, output).definition().kind()
                != CollectionDefinitionNode.Kind.LIST)
            throw error(message.parts().getLast().argument(), "A page projection requires a list target");
        if (element == null || projected.optional() || !element.equals(projected.type()))
            throw error(block.body(), "Page projection must return a non-optional element of the target collection");
        if (receiver.optional())
            throw error(message, "Native page projection requires a non-optional page");
        var code = CodeBlock.of("$T.mapPage($L, $L, $T::of, $T.class)",
                NativeValidation.class, receiver.program(), projected.program(),
                ResolvedJavaTypes.javaType(output), ResolvedJavaTypes.javaType(element));
        return new Typed(code, new ResolvedType.Page(page.kind(), output, element), false);
    }

    private Typed unaryCommand(KeywordExpression.UnaryMessage message) {
        var call = unaryOperation(message, MethodNode.Mode.MODIFY);
        if (call != null) return call;
        if (!(owner instanceof UseCaseNode) || !(message.receiver() instanceof KeywordExpression.Name name)
                || !hasBinding(name.name()))
            throw error(message, "A zero-argument command requires an aggregate in a usecase");
        var receiver = binding(name);
        if (receiver.optional() || !(receiver.type() instanceof ResolvedType.Declared declared)
                || !(definition(declared) instanceof AggregateNode aggregate))
            throw error(message, "A zero-argument command requires a non-optional aggregate");
        var method = domainMethods(aggregate, MethodNode.Mode.MODIFY).stream()
                .filter(item -> item.name().equals(message.selector()) && item.parameters().isEmpty())
                .findFirst().orElseThrow(() -> error(message, "Unknown zero-argument modifying behavior"));
        reference(message.location(), message.selector(), method.location());
        if (editor != null && editor.relations() != null) editor.relations().accept(new ModelRelation(owner, "modifies", aggregate.location(),
                message.location(), message.selector()));
        return new Typed(CodeBlock.of("$T.access(context -> { (($T) $L).$N(); return true; })",
                NativeValidation.class, ResolvedJavaTypes.javaType(declared), receiver.code(), method.name()),
                new ResolvedType.VoidReturn(), false);
    }

    private Typed collectionMessage(KeywordExpression.Message message, Typed receiver, ResolvedType.Declared element) {
        if (receiver.optional()) throw error(message.receiver(), "Match an optional collection before querying it");
        var block = NativeKeywordMessages.requireBlock(message.parts().getFirst().argument());
        checkBindingName(block.binding());
        var nested = new java.util.ArrayList<>(bindings);
        nested.add(new Binding(block.binding().name(), element));
        var projection = nested(nested, locals).resolve(block.body());
        if (message.selector().equals(NativeKeywordMessages.COLLECT)) {
            var output = NativeKeywordMessages.collectionTarget(message.parts().getLast().argument(), scopeFor(owner));
            var outputElement = NativeKeywordMessages.collectionElement(project, output);
            if (projection.optional() || !projection.type().equals(outputElement)) {
                throw error(block.body(), "Collection block must return a non-optional " + outputElement.symbol().identity().qualifiedName());
            }
            return collectionQuery(NativeValidation.CollectionOperator.COLLECT, receiver, projection, output, outputElement);
        }
        boolean sum = message.selector().equals(NativeKeywordMessages.SUM);
        boolean select = message.selector().equals(NativeKeywordMessages.SELECT);
        if (sum) require(block.body(), projection, numericType(projection.type()));
        else require(block.body(), projection, BOOL);
        var operation = select ? NativeValidation.CollectionOperator.SELECT : !sum ? NativeValidation.CollectionOperator.ANY
                : projection.type().equals(DECIMAL) ? NativeValidation.CollectionOperator.SUM_DECIMAL
                : projection.type().equals(LONG) ? NativeValidation.CollectionOperator.SUM_LONG
                : NativeValidation.CollectionOperator.SUM_INTEGER;
        return collectionQuery(operation, receiver, projection, select ? receiver.type() : projection.type(), select ? element : null);
    }

    private Typed collectionQuery(NativeValidation.CollectionOperator operation, Typed receiver, Typed projection,
                                  ResolvedType output, ResolvedType.Declared outputElement) {
        var rebuild = outputElement == null ? CodeBlock.of("null")
                : CodeBlock.of("items -> $T.of(items.stream().map($T.class::cast).toList())",
                        ResolvedJavaTypes.javaType(output), ResolvedJavaTypes.javaType(outputElement));
        return new Typed(CodeBlock.of("new $T<>($T.$L, $L, $L, $L)", NativeValidation.CollectionQuery.class,
                NativeValidation.CollectionOperator.class, operation.name(), receiver.program(), projection.program(), rebuild),
                output, false);
    }

    private Typed temporalMessage(KeywordExpression.Message message, NativeKeywordMessages.TemporalMessage operation,
                                  Typed receiver) {
        if (receiver != null) require(message.receiver(), receiver, new ResolvedType.Builtin(operation.owner()));
        var argument = compileValue(message.parts().getFirst().argument(), new ResolvedType.Builtin(operation.argument()));
        var code = CodeBlock.of("new $T<>($T.$L, $L, $L)", NativeValidation.Temporal.class,
                NativeValidation.TemporalOperator.class, operation.operator().name(),
                receiver == null ? argument : receiver.program(), receiver == null ? CodeBlock.of("null") : argument);
        return new Typed(code, new ResolvedType.Builtin(operation.result()), false);
    }

    private record Binding(String name, ResolvedType type) { }

    private record LocalSlot(String name, ResolvedType type, boolean optional, boolean mutable) { }

    private record Local(CodeBlock code, ResolvedType type, boolean optional) { }

    private Local binding(KeywordExpression.Name name) {
        for (int index = bindings.size() - 1; index >= 0; index--) {
            var binding = bindings.get(index);
            if (binding.name().equals(name.name())) {
                var scope = context(bindings.size() - 1 - index);
                return new Local(CodeBlock.of("$L.value()", scope), binding.type(), false);
            }
        }
        for (int index = 0; index < parameters.size(); index++) {
            var parameter = parameters.get(index);
            if (parameter.name().equals(name.name())) {
                var access = invocation
                        ? CodeBlock.of("$L.arguments().get($L)", context(bindings.size()), index)
                        : CodeBlock.of("$L.$N()", self(), parameter.name());
                return new Local(access,
                        project.typeOf(parameter.type()), parameter.type().isOptional());
            }
        }
        for (int index = 0; index < locals.size(); index++) {
            var local = locals.get(index);
            if (local.name().equals(name.name())) {
                return new Local(CodeBlock.of("$L.local($L)", context(bindings.size()), index),
                        local.type(), local.optional());
            }
        }
        throw error(name, "Unknown native binding '" + name.name() + "'");
    }

    private boolean hasBinding(String name) {
        return parameters.stream().anyMatch(parameter -> parameter.name().equals(name))
                || bindings.stream().anyMatch(binding -> binding.name().equals(name))
                || locals.stream().anyMatch(local -> local.name().equals(name));
    }

    private void checkBindingName(KeywordExpression.Name binding) {
        String name = binding.name();
        if (name.equals("self") || computedMapping != null && name.equals("source")
                || !org.vernac.language.VernacNames.isIdentifier(name) || hasBinding(name)
                || owner instanceof UseCaseNode useCase && (name.equals("events")
                        || useCase.injections().stream().anyMatch(field -> field.name().equals(name)))) {
            throw error(binding, "Invalid or duplicate native binding '" + name + "'");
        }
    }

    private static String context(int depth) {
        return "context" + ".outer()".repeat(depth);
    }

    private Typed match(KeywordExpression.Match expression) {
        if (expression.onClear().isPresent()) {
            if (computedMapping == null) throw error(expression, "PATCH match is available in computed mappings");
            return mappingMatch(expression, null);
        }
        var optional = resolve(expression.subject());
        if (!optional.optional()) throw error(expression.subject(), "Match requires an optional value");
        checkBindingName(expression.binding());
        var nested = new java.util.ArrayList<>(bindings);
        nested.add(new Binding(expression.binding().name(), optional.type()));
        var present = nested(nested, locals).resolve(expression.onPresent());
        var absent = resolve(expression.onAbsent());
        if (!present.type().equals(absent.type()) || present.optional() != absent.optional())
            throw error(expression.onAbsent(), "Match alternatives must have the same type and optionality");
        return new Typed(CodeBlock.of("$T.match($L, $L, $L)", NativeValidation.class,
                optional.program(), present.program(), absent.program()), present.type(), present.optional());
    }

    private ResolvedType.Declared rowListParameter(KeywordExpression receiver) {
        if (!(owner instanceof UseCaseNode) || !(receiver instanceof KeywordExpression.Name name)) return null;
        var parameter = parameters.stream().filter(field -> field.name().equals(name.name())).findFirst().orElse(null);
        if (parameter == null || parameter.type().isOptional()
                || !(project.typeOf(parameter.type()) instanceof ResolvedType.Declared list)
                || list.symbol().kind() != TypeSymbol.Kind.COLLECTION) return null;
        return NativeKeywordMessages.collectionDeclaration(project, list).definition().kind()
                == CollectionDefinitionNode.Kind.LIST ? list : null;
    }

    private Typed rejectRows(KeywordExpression.Message message, ResolvedType.Declared list) {
        var name = (KeywordExpression.Name) message.receiver();
        var receiver = resolve(name);
        var block = NativeKeywordMessages.requireBlock(message.parts().getFirst().argument());
        var element = NativeKeywordMessages.collectionElement(project, list);
        checkBindingName(block.binding());
        var nested = new java.util.ArrayList<>(bindings);
        nested.add(new Binding(block.binding().name(), element));
        var predicate = nested(nested, locals)
                .resolve(block.body());
        require(block.body(), predicate, BOOL);
        return new Typed(CodeBlock.of("new $T<>($S, $L, $L)", NativeValidation.RejectRows.class,
                name.name(), receiver.program(), predicate.program()), new ResolvedType.VoidReturn(), false);
    }

    private Typed call(KeywordExpression.Message message, MethodNode.Mode effect) {
        if (computedMapping != null)
            throw error(message, "Computed mappings can only send pure expression messages or construct the declared target");
        if (!invocation && (owner instanceof DomainServiceNode || owner instanceof UseCaseNode))
            throw error(message, "A native precondition cannot call an application dependency or behavior");
        if (message.receiver() instanceof KeywordExpression.Name name && helperReceiver(name))
            return helperCall(message, effect);
        if (effect == MethodNode.Mode.MODIFY) {
            var rows = rowListParameter(message.receiver());
            if (rows != null && atCursor(message.parts().getFirst().location()))
                offer(new Completion("rejectRowsWhere", List.of("predicate"), true));
            if (message.selector().equals("rejectRowsWhere:")) {
                if (rows == null) throw error(message.receiver(), "rejectRowsWhere: requires a non-optional usecase list parameter");
                return rejectRows(message, rows);
            }
        }
        if (message.receiver() instanceof KeywordExpression.Name name && name.name().equals("self")) {
            requireSelf(name);
            return domainCall(owner, self(), message, effect);
        }
        var dependencies = applicationDependencies();
        if (dependencies != null) return applicationCall(dependencies, message, effect);
        if (effect == MethodNode.Mode.READ || owner instanceof AggregateNode) {
            var receiver = entityReceiver(message.receiver());
            if (receiver != null) {
                if (effect == MethodNode.Mode.MODIFY && !containsEntity(owner, receiver.entity(), new java.util.HashSet<>()))
                    throw error(message.receiver(), "This entity type is not contained by the aggregate");
                return domainCall(receiver.entity(), receiver.target(), message, effect);
            }
        }
        throw error(message.receiver(), "Expected self or a non-optional entity receiver. Unwrap optional entities before sending a message");
    }

    private boolean containsEntity(TopLevelDefinition container, EntityNode requested,
                                   java.util.Set<TopLevelDefinition> visited) {
        if (!visited.add(container)) return false;
        for (var field : fields(container)) {
            var type = project.typeOf(field.type());
            var element = NativeKeywordMessages.collectionElement(project, type);
            var childType = element == null ? type : element;
            if (childType instanceof ResolvedType.Declared declared
                    && definition(declared) instanceof EntityNode child
                    && (child == requested || containsEntity(child, requested, visited))) return true;
        }
        return false;
    }

    private record EntityReceiver(EntityNode entity, CodeBlock target) { }

    private EntityReceiver entityReceiver(KeywordExpression expression) {
        Local receiver;
        if (expression instanceof KeywordExpression.Name name && hasBinding(name.name())) {
            receiver = binding(name);
        } else if (expression instanceof KeywordExpression.UnaryMessage path) {
            var field = read(path);
            receiver = new Local(field.code(), project.typeOf(field.field().type()), field.field().type().isOptional());
        } else {
            return null;
        }
        if (!(receiver.type() instanceof ResolvedType.Declared type)
                || !(definition(type) instanceof EntityNode entity)) return null;
        if (receiver.optional()) return null;
        return new EntityReceiver(entity, CodeBlock.of("(($T) $L)", ResolvedJavaTypes.javaType(type), receiver.code()));
    }

    private Typed valueMessage(KeywordExpression.Message message) {
        if (message.receiver() instanceof KeywordExpression.Name name && name.name().equals("self")) {
            return null;
        }
        var receiver = scalarReceiver(message.receiver());
        if (receiver == null || !(receiver.type() instanceof ResolvedType.Declared type)
                || !Set.of(TypeSymbol.Kind.VALUE_OBJECT, TypeSymbol.Kind.ENUM, TypeSymbol.Kind.COLLECTION).contains(type.symbol().kind()))
            return null;
        if (receiver.optional()) throw error(message.receiver(), "Match an optional value before sending a message");
        return domainCall(readValueType(message, type), CodeBlock.of("(($T) values.get(0))",
                ResolvedJavaTypes.javaType(type)), message, MethodNode.Mode.READ, List.of(receiver.program()));
    }

    private List<FieldNode> applicationDependencies() {
        return switch (owner) {
            case UseCaseNode operation -> operation.injections();
            case DomainServiceNode service -> service.injections();
            case OutboundAdapterNode adapter -> adapter.dependencies();
            default -> null;
        };
    }

    private boolean helperReceiver(KeywordExpression.Name name) {
        if (!name.name().equals("helper") || hasBinding(name.name())) return false;
        var dependencies = applicationDependencies();
        return dependencies == null || dependencies.stream().noneMatch(field -> field.name().equals(name.name()));
    }

    private Typed unaryOperation(KeywordExpression.UnaryMessage message, MethodNode.Mode effect) {
        if (!(message.receiver() instanceof KeywordExpression.Name name)) return null;
        List<MethodNode> available;
        CodeBlock target;
        if (helperReceiver(name)) {
            available = methods(owner).stream().filter(method -> method.accessModifier().equals("private")).toList();
            target = CodeBlock.of("");
        } else if (name.name().equals("self") && effect == MethodNode.Mode.MODIFY) {
            requireSelf(name);
            available = domainMethods(owner, effect);
            target = CodeBlock.of("$L.", self());
        } else {
            var dependencies = applicationDependencies();
            if (dependencies == null || hasBinding(name.name())) return null;
            var input = dependencies.stream().filter(field -> field.name().equals(name.name())).findFirst().orElse(null);
            if (input == null || !(project.typeOf(input.type()) instanceof ResolvedType.Declared type)) return null;
            requireSelf(name);
            available = switch (definition(type)) {
                case PortNode port -> port.methods().stream().map(PortMethodNode::method).toList();
                case DomainServiceNode service -> domainMethods(service, effect);
                case null, default -> List.of();
            };
            target = CodeBlock.of("$L.$N().", self(), name.name());
            reference(name.location(), name.name(), input.location());
        }
        var method = available.stream().filter(candidate -> candidate.name().equals(message.selector())
                && candidate.parameters().isEmpty()).findFirst().orElse(null);
        if (method == null) return null;
        var result = behaviorResult(owner, method, project);
        boolean nothing = result instanceof ResolvedType.VoidReturn;
        if (nothing && effect == MethodNode.Mode.READ) throw error(message, "Void operations must be statements");
        reference(message.location(), message.selector(), method.location());
        var call = CodeBlock.of("$L$N()", target, method.name());
        if (nothing) call = CodeBlock.of("{ $L; return true; }", call);
        return callProgram(List.of(), call, result, method.returnType().isOptional());
    }

    private void requireSelf(KeywordExpression receiver) {
        if (!hasSelf) throw error(receiver, "A private helper has no implicit self or dependencies; pass arguments explicitly");
    }

    private Typed helperCall(KeywordExpression.Message message, MethodNode.Mode effect) {
        if (!invocation) throw error(message, "A validation cannot call a private helper");
        var candidates = methods(owner).stream().filter(method -> method.accessModifier().equals("private"))
                .filter(method -> selectorMatches(method.name(), method.parameters(), message)).toList();
        if (candidates.size() != 1) throw error(message, "Unknown or ambiguous private helper selector '" + message.selector() + "'");
        var method = candidates.getFirst();
        var result = behaviorResult(owner, method, project);
        boolean nothing = result instanceof ResolvedType.VoidReturn;
        if (nothing && effect == MethodNode.Mode.READ) throw error(message, "Void helper calls must be statements");
        referenceSelector(message, method.location(), method.parameters());
        var args = arguments(message, method.parameters());
        var call = CodeBlock.of("$N($L)", method.name(), args.values());
        if (nothing) call = CodeBlock.of("{ $L; return true; }", call);
        return callProgram(args.programs(), call, result, method.returnType().isOptional());
    }

    private Typed domainCall(TopLevelDefinition receiver, CodeBlock target, KeywordExpression.Message message,
                             MethodNode.Mode effect) {
        return domainCall(receiver, target, message, effect, List.of());
    }

    private Typed domainCall(TopLevelDefinition receiver, CodeBlock target, KeywordExpression.Message message,
                             MethodNode.Mode effect, List<CodeBlock> receiverPrograms) {
        var available = domainMethods(receiver, effect);
        if (editor != null && editor.cursor() != null)
            available.forEach(method -> completeSelector(message, method.name(), method.parameters()));
        var candidates = available.stream()
                .filter(method -> selectorMatches(method.name(), method.parameters(), message))
                .toList();
        if (candidates.size() != 1)
            throw error(message, "Expected one " + (effect == MethodNode.Mode.READ ? "readable" : "modifying")
                    + " behavior for selector '" + message.selector() + "'");
        var method = candidates.getFirst();
        var result = project.typeOf(method.returnType());
        boolean nothing = result instanceof ResolvedType.VoidReturn;
        if (nothing && effect == MethodNode.Mode.READ)
            throw error(message, "Native keyword read must return a value");
        referenceSelector(message, method.location(), method.parameters());
        relation(method.mode() == MethodNode.Mode.MODIFY ? "modifies" : "calls", receiver.location(), message);
        var args = arguments(message, method.parameters(), receiverPrograms.size());
        var programs = new java.util.ArrayList<>(receiverPrograms);
        programs.addAll(args.programs());
        var invocation = CodeBlock.of("$L.$N($L)", target, method.name(), args.values());
        var lambdaBody = nothing ? CodeBlock.of("{ $L; return true; }", invocation) : invocation;
        return callProgram(programs, lambdaBody, result, method.returnType().isOptional());
    }

    private Typed applicationCall(List<FieldNode> dependencies, KeywordExpression.Message message, MethodNode.Mode effect) {
        if (!invocation) throw error(message, "A native precondition cannot call an application dependency or behavior");
        if (!(message.receiver() instanceof KeywordExpression.Name name))
            throw error(message, "Native execute calls require a named port or event receiver");
        if (hasBinding(name.name())) {
            var local = binding(name);
            if (local.optional() || !(local.type() instanceof ResolvedType.Declared declared)
                    || declared.symbol().kind() != TypeSymbol.Kind.AGGREGATE
                    || !(definition(declared) instanceof AggregateNode aggregate))
                throw error(name, "Expected a non-optional aggregate receiver");
            return domainCall(aggregate, CodeBlock.of("(($T) $L)", ResolvedJavaTypes.javaType(declared),
                    local.code()), message, effect);
        }
        requireSelf(name);
        var injected = dependencies.stream().filter(field -> field.name().equals(name.name())).findFirst();
        if (injected.isEmpty() && !(owner instanceof OutboundAdapterNode) && name.name().equals("events") && message.selector().equals("emit:")) {
            if (effect != MethodNode.Mode.MODIFY) throw error(message, "Event emission must be a statement");
            var data = resolve(message.parts().getFirst().argument());
            if (data.optional() || !(data.type() instanceof ResolvedType.Declared type)
                    || type.symbol().kind() != TypeSymbol.Kind.EVENT)
                throw error(message, "Expected a Vernac event");
            relation("emits", type.symbol().location(), message);
            var send = CodeBlock.of("{ $L.emit(($T) values.get(0)); return true; }",
                    self(), ResolvedJavaTypes.javaType(type));
            return callProgram(List.of(data.program()), send, new ResolvedType.VoidReturn(), false);
        }
        if (injected.isPresent()) {
            var field = injected.orElseThrow();
            reference(name.location(), name.name(), field.location());
            var type = project.typeOf(field.type());
            if (!(type instanceof ResolvedType.Declared declared))
                throw error(message, "Native execute requires a declared port or repository dependency");
            var dependency = definition(declared);
            if (dependency instanceof RepositoryNode repository)
                return repositoryCall(name, message, effect, repository);
            var available = switch (dependency) {
                case PortNode port -> port.methods().stream().map(PortMethodNode::method).toList();
                case DomainServiceNode service -> domainMethods(service, effect);
                default -> throw error(message, "Expected a declared port, service or repository dependency");
            };
            available.forEach(method -> completeSelector(message, method.name(), method.parameters()));
            var targets = available.stream().filter(method -> selectorMatches(method.name(),
                    method.parameters(), message)).toList();
            if (targets.size() != 1) throw error(message, "Unknown port selector '" + message.selector() + "'");
            var selected = targets.getFirst();
            var result = project.typeOf(selected.returnType());
            boolean nothing = result instanceof ResolvedType.VoidReturn;
            if (nothing && effect == MethodNode.Mode.READ) throw error(message, "Void port calls must be statements");
            referenceSelector(message, selected.location(), selected.parameters());
            relation("calls", dependency.location(), message);
            var args = arguments(message, selected.parameters());
            var send = CodeBlock.of("$L.$N().$N($L)", self(), name.name(), selected.name(), args.values());
            if (nothing) send = CodeBlock.of("{ $L; return true; }", send);
            return callProgram(args.programs(), send, result, selected.returnType().isOptional());
        }
        var scope = scopeFor(owner);
        var candidate = scope.resolve(name.name(), name.location()).type().orElse(null);
        if (candidate instanceof ResolvedType.Declared declared && declared.symbol().kind() == TypeSymbol.Kind.EVENT
                && definition(declared) instanceof EventNode event) {
            if (!event.fields().stream().map(FieldNode::name).toList()
                    .equals(message.parts().stream().map(KeywordExpression.KeywordPart::name).toList()))
                throw error(message, "Event selector must name each declared field in order");
            reference(name.location(), name.name(), event.location());
            referenceFields(message, event.fields());
            var args = arguments(message, event.fields());
            return callProgram(args.programs(), CodeBlock.of("$T.create($L)",
                    ResolvedJavaTypes.javaType(declared), args.values()), declared, false);
        }
        throw error(name, "Unknown native dependency or event receiver '" + name.name() + "'");
    }

    private Typed repositoryCall(KeywordExpression.Name name, KeywordExpression.Message message,
                                 MethodNode.Mode effect, RepositoryNode repository) {
        completeRepository(message, effect);
        String selector = message.selector();
        if (effect == MethodNode.Mode.READ && message.parts().size() >= 2
                && (message.parts().getFirst().name().endsWith("Page") || message.parts().getFirst().name().endsWith("After"))
                && message.parts().get(1).name().equals("size"))
            return repositoryPage(name, message, repository);
        boolean checkVersion = selector.equals("byId:expectedVersion:");
        if (!Set.of("byId:", "save:", "delete:").contains(selector)
                && !(checkVersion && effect == MethodNode.Mode.READ))
            throw error(message, "Unknown native repository selector '" + selector + "'");
        var scope = scopeFor(repository);
        var type = scope.resolve(repository.aggregateName(), repository.location()).type().orElse(null);
        if (!(type instanceof ResolvedType.Declared aggregateType)
                || !(definition(aggregateType) instanceof AggregateNode aggregate))
            throw error(message, "Repository aggregate is unavailable in this compilation");
        boolean delete = selector.equals("delete:");
        if (delete && effect == MethodNode.Mode.READ)
            throw error(message, "Repository deletion must be a statement");
        referencePart(message.parts().getFirst(), repository.location());
        relation("calls", repository.location(), message);
        boolean load = selector.equals("byId:") || checkVersion;
        if (effect == MethodNode.Mode.MODIFY && !load)
            relation("writes", aggregate.location(), message);
        var expected = load ? project.typeOf(aggregate.idDefinition().type()) : aggregateType;
        var parameter = compileValue(message.parts().getFirst().argument(), expected);
        var send = CodeBlock.of("$L.$N().$N(($T) values.get(0))", self(), name.name(),
                message.parts().getFirst().name(), ResolvedJavaTypes.javaType(expected));
        if (checkVersion) {
            var part = message.parts().getLast();
            referencePart(part, repository.location());
            var version = compileValue(part.argument(), new ResolvedType.Builtin(long.class));
            return callProgram(List.of(parameter, version), CodeBlock.of(
                    "{ var aggregate = $L; aggregate.persistenceState().requireVersion((long) values.get(1)); return aggregate; }",
                    send), aggregateType, false);
        }
        if (delete) send = CodeBlock.of("{ $L; return true; }", send);
        return callProgram(List.of(parameter), send,
                delete ? new ResolvedType.VoidReturn() : aggregateType, false);
    }

    private static String nativePageSelector(RepositoryMethodNode method) {
        return method.name() + (method.cursor() ? "After" : "Page");
    }

    private Typed repositoryPage(KeywordExpression.Name receiver, KeywordExpression.Message message,
                                 RepositoryNode repository) {
        var parts = message.parts();
        var query = repository.methods().stream().filter(RepositoryMethodNode::paginated)
                .filter(method -> parts.getFirst().name().equals(nativePageSelector(method))
                        && parts.subList(2, parts.size()).stream().map(KeywordExpression.KeywordPart::name).toList()
                                .equals(method.parameters().stream().map(FieldNode::name).toList()))
                .findFirst().orElseThrow(() -> error(message, "Expected a paginated query and its declared filter arguments"));
        var collection = (ResolvedType.Declared) project.typeOf(query.returnType());
        var element = NativeKeywordMessages.collectionElement(project, collection);
        if (element == null) throw error(message, "Expected a repository query returning a collection");
        referencePart(parts.getFirst(), query.location());
        relation("calls", repository.location(), message);
        var values = new java.util.ArrayList<CodeBlock>();
        CodeBlock request;
        if (query.cursor()) {
            var token = resolve(parts.getFirst().argument());
            values.add(token.program());
            var value = cursorToken(parts.getFirst().argument(), token);
            request = CodeBlock.of("$T.fromToken($L, (int) values.get(1))",
                    org.vernac.runtime.pagination.CursorRequest.class, value);
        } else {
            values.add(compileValue(parts.getFirst().argument(), INT));
            request = CodeBlock.of("$T.ofPage((int) values.get(0), (int) values.get(1))",
                    org.vernac.runtime.pagination.OffsetRequest.class);
        }
        values.add(compileValue(parts.get(1).argument(), INT));
        var filters = new java.util.ArrayList<CodeBlock>();
        for (int i = 0; i < query.parameters().size(); i++) {
            var parameter = query.parameters().get(i);
            var part = parts.get(i + 2);
            var argument = resolve(part.argument());
            var type = project.typeOf(parameter.type());
            if (!argument.type().equals(type) || argument.optional() && !parameter.type().isOptional())
                throw error(part.argument(), "The filter argument must match the declared query parameter");
            referencePart(part, parameter.location());
            values.add(argument.program());
            var wire = argument.optional() ? CodeBlock.of("(($T<?>) values.get($L)).orElse(null)", java.util.Optional.class, i + 2)
                    : CodeBlock.of("values.get($L)", i + 2);
            filters.add(CodeBlock.of("($T) $L", ResolvedJavaTypes.javaType(type), wire));
        }
        var kind = query.cursor() ? TypeNode.PageKind.CURSOR
                : query.counting() ? TypeNode.PageKind.COUNTED_OFFSET : TypeNode.PageKind.OFFSET;
        return callProgram(values, CodeBlock.of("$L.$N().$N($L).page($L)",
                self(), receiver.name(), query.name(), CodeBlock.join(filters, ", "), request),
                new ResolvedType.Page(kind, collection, element), false);
    }

    private CodeBlock cursorToken(KeywordExpression expression, Typed token) {
        var string = new ResolvedType.Builtin(String.class);
        CodeBlock value = token.optional() ? CodeBlock.of("(($T<?>) values.get(0)).orElse(null)", java.util.Optional.class)
                : CodeBlock.of("values.get(0)");
        if (token.type().equals(string)) return CodeBlock.of("($T) $L", String.class, value);
        var declaration = readValueType(expression, token.type());
        if (!(declaration instanceof ValueObjectNode wrapper) || wrapper.fields().size() != 1
                || wrapper.fields().getFirst().type().isOptional()
                || !string.equals(project.typeOf(wrapper.fields().getFirst().type())))
            throw error(expression, "A cursor argument must be a String or a String-backed value");
        String accessor = wrapper.fields().getFirst().name();
        var type = ResolvedJavaTypes.javaType(token.type());
        return token.optional()
                ? CodeBlock.of("(($T<?>) values.get(0)).map(item -> (($T) item).$N()).orElse(null)",
                        java.util.Optional.class, type, accessor)
                : CodeBlock.of("(($T) $L).$N()", type, value, accessor);
    }

    private org.vernac.compiler.symbols.FileTypeScope scopeFor(TopLevelDefinition definition) {
        return project.project().sources().stream().filter(s -> s.unit().definitions().stream().anyMatch(node -> node.equals(definition)
                || node instanceof OutboundAdapterNode adapter && adapter.behavior().equals(definition)
                || node instanceof ListenerNode listener && listener.operation().equals(definition)
                || CollectionDeclaration.of(node).contains(definition)))
                .findFirst().map(s -> project.scopes().get(s.path())).orElseThrow();
    }

    private TopLevelDefinition definition(ResolvedType.Declared type) {
        var identity = type.symbol().identity();
        return project.project().sources().stream().filter(s -> s.unit().namespace().equals(identity.namespace()))
                .flatMap(s -> s.unit().definitions().stream()).filter(node -> switch (node) {
                    case PortNode port -> port.name().equals(identity.name());
                    case DomainServiceNode service -> service.name().equals(identity.name());
                    case RepositoryNode repository -> repository.name().equals(identity.name());
                    case EventNode event -> event.name().equals(identity.name());
                    case AggregateNode aggregate -> aggregate.name().equals(identity.name());
                    case EntityNode entity -> entity.name().equals(identity.name());
                    default -> false;
                }).findFirst().orElse(null);
    }

    private static boolean selectorMatches(String name, List<FieldNode> parameters, KeywordExpression.Message message) {
        return name.equals(message.parts().getFirst().name()) && parameters.size() == message.parts().size()
                && java.util.stream.IntStream.range(1, parameters.size()).allMatch(
                        index -> parameters.get(index).name().equals(message.parts().get(index).name()));
    }

    private boolean atCursor(SourceLocation location) {
        return editor != null && location.equals(editor.cursor());
    }

    private static List<MethodNode> domainMethods(TopLevelDefinition receiver, MethodNode.Mode effect) {
        return methods(receiver).stream()
                .filter(method -> (method.mode() == effect || method.mode() == MethodNode.Mode.DEFAULT
                        && (receiver instanceof DomainServiceNode || receiver instanceof OutboundAdapterNode
                        || effect == MethodNode.Mode.READ && (receiver instanceof ValueObjectNode || receiver instanceof CollectionDeclaration)))
                        && method.accessModifier().equals("public"))
                .toList();
    }

    private List<PortMethodNode> portMethods(PortNode port, MethodNode.Mode effect) {
        return port.methods().stream().filter(method -> !method.parameters().isEmpty())
                .filter(method -> effect == MethodNode.Mode.MODIFY
                        || !(project.typeOf(method.returnType()) instanceof ResolvedType.VoidReturn))
                .toList();
    }

    private void completeNativeSelector(KeywordExpression.Message message, MethodNode.Mode effect) {
        if (message.parts().stream().noneMatch(part -> atCursor(part.location()))) return;
        for (var candidate : nativeSelectors(message.receiver(), effect)) {
            var names = candidate.arguments();
            for (int index = 0; index < Math.min(names.size(), message.parts().size()); index++) {
                if (!atCursor(message.parts().get(index).location())) continue;
                boolean matches = true;
                for (int prefix = 0; prefix < index; prefix++) {
                    if (!(prefix == 0 ? candidate.name() : names.get(prefix)).equals(message.parts().get(prefix).name()))
                        matches = false;
                }
                if (matches) offer(new Completion(index == 0 ? candidate.name() : names.get(index), List.of(), true));
            }
        }
    }

    private static Completion nativeSelector(String name, String... arguments) {
        return new Completion(name, List.of(arguments), arguments.length != 0);
    }

    private static Completion iterationCompletion() {
        return new Completion("do", List.of(), true, "do: [${1:item} |\n    $0\n]", true);
    }

    private static String supportedWorkSelectors(ResolvedType.WorkValue.Kind kind, boolean command) {
        return workSelectors(kind, command).stream()
                .filter(item -> !item.statement())
                .map(item -> item.keyword() ? item.name() + ":"
                        + item.arguments().stream().skip(1).map(part -> part + ":").collect(java.util.stream.Collectors.joining())
                        : item.name())
                .collect(java.util.stream.Collectors.joining(", "));
    }

    private static List<Completion> workSelectors(ResolvedType.WorkValue.Kind kind, boolean command) {
        if (command) return switch (kind) {
            case MAP -> List.of(nativeSelector("at", "key", "put"), nativeSelector("removeKey", "key"));
            case DEQUE -> List.of(nativeSelector("addFirst", "element"), nativeSelector("addLast", "element"),
                    nativeSelector("removeFirst"), nativeSelector("removeLast"), iterationCompletion());
            case TEXT -> List.of(nativeSelector("append", "text"));
        };
        var result = new java.util.ArrayList<>(List.of(nativeSelector("size"), nativeSelector("isEmpty")));
        result.addAll(switch (kind) {
            case MAP -> List.of(nativeSelector("at", "key"), nativeSelector("includesKey", "key"), nativeSelector("keys"));
            case DEQUE -> List.of(nativeSelector("first"), nativeSelector("last"), nativeSelector("includes", "element"));
            case TEXT -> List.of(nativeSelector("contents"));
        });
        return result;
    }

    private List<Completion> nativeSelectors(KeywordExpression receiver, MethodNode.Mode effect) {
        boolean command = effect == MethodNode.Mode.MODIFY;
        if (receiver instanceof KeywordExpression.Name name && !hasBinding(name.name())) {
            if (invocation && helperReceiver(name)) return methods(owner).stream()
                    .filter(method -> method.accessModifier().equals("private"))
                    .filter(method -> command == (project.typeOf(method.returnType()) instanceof ResolvedType.VoidReturn))
                    .map(method -> nativeSelector(method.name(), method.parameters().stream().map(FieldNode::name).toArray(String[]::new)))
                    .toList();
            var modeled = scopeFor(owner).resolve(name.name(), name.location()).type().orElse(null);
            if (!command && modeled instanceof ResolvedType.Declared declared
                    && declared.symbol().kind() == TypeSymbol.Kind.COLLECTION) return List.of(nativeSelector("empty"));
            if (!command && !(modeled instanceof ResolvedType.Declared)) return switch (name.name()) {
                case "Map" -> invocation ? List.of(nativeSelector("key", "KeyType", "value")) : List.of();
                case "Deque" -> invocation ? List.of(nativeSelector("of", "ElementType")) : List.of();
                case "TextBuffer" -> invocation ? List.of(nativeSelector("empty")) : List.of();
                case "LocalDate" -> List.of(nativeSelector("fromIso", "date"));
                case "Duration" -> List.of(nativeSelector("ofDays", "days"));
                default -> List.of();
            };
        }
        try {
            var value = scalarReceiver(receiver);
            if (value == null) return List.of();
            if (value.optional()) return command ? List.of() : List.of(nativeSelector("orReject", "code"));
            if (value.type() instanceof ResolvedType.WorkValue work) return workSelectors(work.kind(), command);
            if (NativeKeywordMessages.collectionElement(project, value.type()) != null) {
                if (command) return List.of(iterationCompletion());
                var collection = (ResolvedType.Declared) value.type();
                var result = new java.util.ArrayList<>(List.of(nativeSelector("size"), nativeSelector("isEmpty"),
                        nativeSelector("plus", "element"), nativeSelector("minus", "element"), nativeSelector("contains", "element"),
                        new Completion("select", List.of(), true, "select: [${1:item} | ${0:predicate}]", false),
                        new Completion("anySatisfy", List.of(), true, "anySatisfy: [${1:item} | ${0:predicate}]", false),
                        new Completion("sumBy", List.of(), true, "sumBy: [${1:item} | ${0:amount}]", false),
                        new Completion("collect", List.of("projection", "into"), true,
                                "collect: [${1:item} | ${2:projection}] into: ${0:CollectionType}", false)));
                if (NativeKeywordMessages.collectionDeclaration(project, collection).definition().kind()
                        == CollectionDefinitionNode.Kind.LIST) result.add(nativeSelector("at", "index"));
                return result;
            }
            if (command || !(value.type() instanceof ResolvedType.Builtin builtin)) return List.of();
            if (builtin.javaType() == String.class)
                return List.of(nativeSelector("isBlank"), nativeSelector("length"), nativeSelector("startsWith", "prefix"),
                        nativeSelector("matches", "pattern"));
            if (value.type().equals(INT) || value.type().equals(LONG)) return List.of(nativeSelector("asDecimal"));
            if (value.type().equals(BOOL)) return List.of(nativeSelector("ifTrue", "onTrue", "ifFalse"));
            if (value.type().equals(DECIMAL)) return List.of(nativeSelector("roundedTo", "scale", "mode"),
                    nativeSelector("dividedBy", "divisor", "scale", "mode"));
            if (builtin.javaType() == java.time.LocalDate.class)
                return List.of(nativeSelector("isBefore", "date"), nativeSelector("isAfter", "date"),
                        nativeSelector("plusDays", "days"), nativeSelector("daysUntil", "date"));
            if (builtin.javaType() == java.time.Instant.class)
                return List.of(nativeSelector("isBefore", "instant"), nativeSelector("isAfter", "instant"));
            if (builtin.javaType() == java.time.Duration.class)
                return List.of(nativeSelector("plus", "duration"), nativeSelector("minus", "duration"));
        } catch (SemanticValidationException ignored) {
            // The surrounding compiler probe can still resolve modeled members.
        }
        return List.of();
    }

    private void completeReceiver(KeywordExpression receiver, MethodNode.Mode effect) {
        nativeSelectors(receiver, effect).forEach(this::offer);
        if (effect == MethodNode.Mode.MODIFY && rowListParameter(receiver) != null)
            offer(new Completion("rejectRowsWhere", List.of("predicate"), true));
        if (receiver instanceof KeywordExpression.Name name) {
            if (owner instanceof UseCaseNode useCase) {
                if (hasBinding(name.name())) {
                    var local = binding(name);
                    if (!local.optional() && local.type() instanceof ResolvedType.Declared declared
                            && definition(declared) instanceof AggregateNode aggregate) {
                        completeDomain(aggregate, effect);
                        if (effect == MethodNode.Mode.MODIFY) domainMethods(aggregate, effect).stream()
                                .filter(method -> method.parameters().isEmpty())
                                .forEach(method -> offer(new Completion(method.name(), List.of(), false)));
                        else {
                            offer(new Completion("id", List.of(), false));
                            offer(new Completion("persistedVersion", List.of(), false));
                        }
                    }
                } else {
                    var dependency = useCase.injections().stream().filter(field -> field.name().equals(name.name()))
                            .findFirst().map(field -> project.typeOf(field.type())).orElse(null);
                    if (dependency instanceof ResolvedType.Declared declared) {
                        switch (definition(declared)) {
                            case PortNode port -> portMethods(port, effect)
                                    .forEach(method -> offerMethod(method.name(), method.parameters()));
                            case RepositoryNode repository -> {
                                repositorySelectors(effect).forEach(selector -> offer(new Completion(selector, List.of("value"), true)));
                                if (effect == MethodNode.Mode.READ)
                                    offer(new Completion("byId", List.of("id", "expectedVersion"), true));
                                if (effect == MethodNode.Mode.READ) repository.methods().stream()
                                        .filter(RepositoryMethodNode::paginated)
                                        .forEach(method -> {
                                            var names = new java.util.ArrayList<>(List.of(method.cursor() ? "cursor" : "number", "size"));
                                            method.parameters().forEach(parameter -> names.add(parameter.name()));
                                            offer(new Completion(nativePageSelector(method), names, true));
                                        });
                            }
                            case null, default -> { }
                        }
                    }
                }
            } else if (name.name().equals("self")) {
                completeDomain(owner, effect);
            }
            if (!name.name().equals("self") && !hasBinding(name.name())) {
                var type = scopeFor(owner).resolve(name.name(), name.location()).type().orElse(null);
                if (type instanceof ResolvedType.Declared declared && declared.symbol().kind() == TypeSymbol.Kind.ENUM) {
                    var enumeration = (ValueObjectNode) readValueType(receiver, declared);
                    enumeration.enumConstants().forEach(constant -> offer(new Completion(constant.name(), List.of(), false)));
                }
            }
        }
        if (!(owner instanceof UseCaseNode) && (effect == MethodNode.Mode.READ || owner instanceof AggregateNode)) {
            try {
                var entity = entityReceiver(receiver);
                if (entity != null && (effect == MethodNode.Mode.READ
                        || containsEntity(owner, entity.entity(), new java.util.HashSet<>())))
                    completeDomain(entity.entity(), effect);
                if (effect == MethodNode.Mode.READ) {
                    var value = scalarReceiver(receiver);
                    if (value != null && value.optional()) offer(new Completion("orReject", List.of("code"), true));
                    if (value != null && !value.optional()) {
                        var element = NativeKeywordMessages.collectionElement(project, value.type());
                        if (element != null && definition(element) instanceof EntityNode)
                            offer(new Completion("by", List.of("id"), true));
                    }
                }
            } catch (SemanticValidationException ignored) {
                // The normal resolver reports an invalid or incomplete receiver.
            }
        }
        if (effect == MethodNode.Mode.MODIFY) return;
        try {
            var probe = new KeywordExpression.UnaryMessage(editor.cursor(), receiver, "");
            var declaration = owner instanceof UseCaseNode && computedReceiver(receiver)
                    ? computedReadDefinition(receiver, resolve(receiver)) : readTarget(probe).definition();
            fields(declaration).forEach(field -> offer(new Completion(field.name(), List.of(), false)));
            if (invocation && declaration instanceof ValueObjectNode) {
                completeDomain(declaration, effect);
                domainMethods(declaration, MethodNode.Mode.READ).stream()
                        .filter(method -> method.parameters().isEmpty())
                        .filter(method -> !(project.typeOf(method.returnType()) instanceof ResolvedType.VoidReturn))
                        .forEach(method -> offer(new Completion(method.name(), List.of(), false)));
            }
            if (declaration instanceof AggregateNode)
                offer(new Completion("id", List.of(), false));
        } catch (SemanticValidationException ignored) {
            // Ports, scalar receivers and optional values have no readable field path.
        }
    }

    private void completeDomain(TopLevelDefinition receiver, MethodNode.Mode effect) {
        domainMethods(receiver, effect).stream().filter(method -> !method.parameters().isEmpty())
                .filter(method -> effect == MethodNode.Mode.MODIFY
                        || !(project.typeOf(method.returnType()) instanceof ResolvedType.VoidReturn))
                .forEach(method -> offerMethod(method.name(), method.parameters()));
    }

    private void completeSelector(KeywordExpression.Message message, String name, List<FieldNode> parameters) {
        for (int index = 0; index < Math.min(message.parts().size(), parameters.size()); index++) {
            if (!atCursor(message.parts().get(index).location())) continue;
            boolean matches = true;
            for (int prefix = 0; prefix < index; prefix++) {
                String expected = prefix == 0 ? name : parameters.get(prefix).name();
                if (!expected.equals(message.parts().get(prefix).name())) matches = false;
            }
            if (matches) offer(new Completion(index == 0 ? name : parameters.get(index).name(), List.of(), true));
        }
    }

    private static List<String> repositorySelectors(MethodNode.Mode effect) {
        return effect == MethodNode.Mode.READ ? List.of("byId", "save") : List.of("byId", "save", "delete");
    }

    private void completeRepository(KeywordExpression.Message message, MethodNode.Mode effect) {
        if (atCursor(message.parts().getFirst().location()))
            repositorySelectors(effect).forEach(selector -> offer(new Completion(selector, List.of(), true)));
    }

    private void offerMethod(String name, List<FieldNode> parameters) {
        offer(new Completion(name, parameters.stream().map(FieldNode::name).toList(), true));
    }

    private void offer(Completion completion) {
        editor.completions().accept(completion);
    }

    private void referenceSelector(KeywordExpression.Message message, SourceLocation declaration,
                                   List<FieldNode> parameters) {
        if (editor == null || editor.references() == null) return;
        referencePart(message.parts().getFirst(), declaration);
        for (int index = 1; index < parameters.size(); index++) {
            referencePart(message.parts().get(index), parameters.get(index).location());
        }
    }

    private void referenceFields(KeywordExpression.Message message, List<FieldNode> fields) {
        if (editor == null || editor.references() == null) return;
        for (int index = 0; index < fields.size(); index++) {
            referencePart(message.parts().get(index), fields.get(index).location());
        }
    }

    private void referencePart(KeywordExpression.KeywordPart part, SourceLocation declaration) {
        reference(part.location(), part.name() + ":", declaration);
    }

    private void reference(SourceLocation source, String name, SourceLocation declaration) {
        if (editor != null && editor.references() != null) {
            editor.references().accept(new Reference(source, name.codePointCount(0, name.length()), declaration));
        }
    }

    private record Arguments(List<CodeBlock> programs, CodeBlock values) { }

    private Arguments arguments(KeywordExpression.Message message, List<FieldNode> parameters) {
        return arguments(message, parameters, 0);
    }

    private Arguments arguments(KeywordExpression.Message message, List<FieldNode> parameters, int offset) {
        var programs = new java.util.ArrayList<CodeBlock>();
        var values = new java.util.ArrayList<CodeBlock>();
        for (int index = 0; index < parameters.size(); index++) {
            var parameter = parameters.get(index);
            var expected = project.typeOf(parameter.type());
            var expression = message.parts().get(index).argument();
            var argument = resolve(expression);
            if (!argument.type().equals(expected) || argument.optional() && !parameter.type().isOptional())
                throw error(expression, "Expression does not match the declared parameter type");
            programs.add(argument.program());
            var value = CodeBlock.of("values.get($L)", offset + index);
            values.add(CodeBlock.of("($T) $L", ResolvedJavaTypes.javaType(expected),
                    argument.optional() ? unwrapOptional(value) : value));
        }
        return new Arguments(programs, CodeBlock.join(values, ", "));
    }

    private static CodeBlock unwrapOptional(CodeBlock value) {
        return CodeBlock.of("(($T<?>) $L).orElse(null)", Optional.class, value);
    }

    private static Typed callProgram(List<CodeBlock> programs, CodeBlock invocation, ResolvedType type, boolean optional) {
        return new Typed(CodeBlock.of("$T.call($T.of($L), (context, values) -> $L)",
                NativeValidation.class, List.class, CodeBlock.join(programs, ", "), invocation), type, optional);
    }

    private CodeBlock self() {
        return CodeBlock.of("$L$L", context(bindings.size()), invocation ? ".self()" : "");
    }

    private static List<MethodNode> methods(TopLevelDefinition definition) {
        return switch (definition) {
            case ValueObjectNode value -> value.methods();
            case CollectionDeclaration collection -> collection.definition().customMethods();
            case DomainServiceNode service -> service.methods().stream().map(ServiceMethodNode::method).toList();
            case OutboundAdapterNode adapter -> adapter.methods().stream().map(ServiceMethodNode::method).toList();
            case UseCaseNode operation -> operation.methods();
            case EntityNode entity -> entity.methods();
            case AggregateNode aggregate -> aggregate.methods();
            default -> List.of();
        };
    }

    private Typed binary(KeywordExpression.Binary expression) {
        var left = resolve(expression.left());
        var right = resolve(expression.right());
        if (left.type() instanceof ResolvedType.MappingValue l && l.patch()
                || right.type() instanceof ResolvedType.MappingValue r && r.patch())
            throw error(expression, "Match PATCH intent before comparing or transforming values");
        String op = expression.operator();
        ResolvedType resultType;
        var stringType = new ResolvedType.Builtin(String.class);
        if (op.equals("+") && left.type().equals(stringType)) {
            require(expression.left(), left, stringType);
            require(expression.right(), right, stringType);
            return new Typed(CodeBlock.of("$T.binary($S, $L, $L)", NativeValidation.class,
                    op, left.program(), right.program()), stringType, false);
        }
        switch (op) {
            case "==", "!=" -> {
                if (!left.type().equals(right.type()) || left.optional() != right.optional())
                    throw error(expression.right(), "Equality requires operands of the same type and optionality");
                resultType = BOOL;
            }
            case "&&", "||" -> {
                require(expression.left(), left, BOOL);
                require(expression.right(), right, BOOL);
                resultType = BOOL;
            }
            default -> {
                var number = numericType(left.type());
                require(expression.left(), left, number);
                if (right.type().equals(INT) && number.equals(LONG)
                        && expression.right() instanceof KeywordExpression.Literal literal
                        && literal.kind() == KeywordExpression.Literal.Kind.INTEGER)
                    throw error(literal, "Expected long for '" + op + "'. Write " + literal.spelling() + "L.");
                require(expression.right(), right, number);
                resultType = Set.of("<", ">", "<=", ">=").contains(op) ? BOOL : number;
            }
        }
        return new Typed(CodeBlock.of("$T.binary($S, $L, $L)", NativeValidation.class,
                op, left.program(), right.program()), resultType, false);
    }

    private static ResolvedType.Builtin numericType(ResolvedType type) {
        if (type.equals(DECIMAL)) return DECIMAL;
        return type.equals(LONG) ? LONG : INT;
    }

    private static boolean computedReceiver(KeywordExpression expression) {
        return expression instanceof KeywordExpression.Message || expression instanceof KeywordExpression.Match
                || expression instanceof KeywordExpression.UnaryMessage unary && computedReceiver(unary.receiver());
    }

    private Typed computedField(KeywordExpression.UnaryMessage message) {
        var receiver = resolve(message.receiver());
        var definition = computedReadDefinition(message.receiver(), receiver);
        var read = readField(message, new ReadTarget(
                CodeBlock.of("(($T) values.get(0))", ResolvedJavaTypes.javaType(receiver.type())), definition));
        return callProgram(List.of(receiver.program()), read.code(), project.typeOf(read.field().type()),
                read.field().type().isOptional());
    }

    private TopLevelDefinition computedReadDefinition(KeywordExpression expression, Typed receiver) {
        if (receiver.optional()) throw error(expression, "Match an optional value before reading its fields");
        if (receiver.type() instanceof ResolvedType.Declared declared
                && definition(declared) instanceof AggregateNode aggregate) return aggregate;
        return readValueType(expression, receiver.type());
    }

    private record ReadTarget(CodeBlock code, TopLevelDefinition definition) { }

    private Read read(KeywordExpression.UnaryMessage expression) {
        return readField(expression, readTarget(expression));
    }

    private Read readField(KeywordExpression.UnaryMessage expression, ReadTarget target) {
        if (expression.selector().equals("id") && target.definition() instanceof AggregateNode aggregate) {
            var id = aggregate.idDefinition();
            reference(expression.location(), expression.selector(), id.location());
            return new Read(CodeBlock.of("$L.id()", target.code()),
                    new FieldNode(id.location(), id.type(), "id", false));
        }
        var readable = target.definition() == owner && owner instanceof DomainServiceNode ? parameters : fields(target.definition());
        var field = readable.stream().filter(f -> f.name().equals(expression.selector())).findFirst().orElse(null);
        if (field == null && invocation && !(target.definition() instanceof UseCaseNode)) {
            var value = target.definition();
            var method = domainMethods(value, MethodNode.Mode.READ).stream()
                    .filter(candidate -> candidate.name().equals(expression.selector()) && candidate.parameters().isEmpty())
                    .filter(candidate -> !(project.typeOf(candidate.returnType()) instanceof ResolvedType.VoidReturn))
                    .findFirst().orElse(null);
            if (method != null) {
                reference(expression.location(), expression.selector(), method.location());
                relation("calls", value.location(), expression.location(), expression.selector());
                return new Read(CodeBlock.of("$L.$N()", target.code(), method.name()),
                        new FieldNode(method.location(), method.returnType(), method.name(), false));
            }
        }
        if (field == null) throw error(expression, "Unknown readable field '" + expression.selector() + "'");
        reference(expression.location(), expression.selector(), field.location());
        return new Read(CodeBlock.of("$L.$N()", target.code(), field.name()), field);
    }

    private ReadTarget readTarget(KeywordExpression.UnaryMessage expression) {
        CodeBlock target;
        TopLevelDefinition definition;
        if (expression.receiver() instanceof KeywordExpression.Name name && name.name().equals("self")) {
            if (owner instanceof UseCaseNode && invocation)
                throw error(expression, "Use case inputs are named directly and dependencies use keyword messages");
            requireSelf(expression.receiver());
            target = self();
            definition = owner;
        } else if (expression.receiver() instanceof KeywordExpression.Name name) {
            var local = binding(name);
            if (local.optional()) throw error(expression, "Match an optional value before reading its fields");
            if (owner instanceof UseCaseNode && local.type() instanceof ResolvedType.Declared declared
                    && declared.symbol().kind() == TypeSymbol.Kind.AGGREGATE
                    && definition(declared) instanceof AggregateNode aggregate) {
                definition = aggregate;
            } else {
                definition = readValueType(expression, local.type());
            }
            target = CodeBlock.of("(($T) $L)", ResolvedJavaTypes.javaType(local.type()), local.code());
        } else if (expression.receiver() instanceof KeywordExpression.UnaryMessage parent) {
            var read = read(parent);
            if (read.field().type().isOptional()) throw error(expression, "Match an optional value before reading its fields");
            definition = readValueType(expression, project.typeOf(read.field().type()));
            target = read.code();
        } else {
            throw error(expression, "Expected self or a readable value");
        }
        return new ReadTarget(target, definition);
    }

    private TopLevelDefinition readValueType(KeywordExpression expression, ResolvedType type) {
        if (type instanceof ResolvedType.Declared declared) {
            if (declared.symbol().kind() == TypeSymbol.Kind.COLLECTION)
                return NativeKeywordMessages.collectionDeclaration(project, declared);
            var definition = definition(declared);
            if (definition instanceof EntityNode || definition instanceof EventNode) return definition;
            return project.project().sources().stream()
                    .filter(source -> source.unit().namespace().equals(declared.symbol().identity().namespace()))
                    .flatMap(source -> source.unit().valueObjects().stream())
                    .filter(value -> value.name().equals(declared.symbol().identity().name()))
                    .findFirst().orElseThrow(() -> error(expression, "Expected a value object or entity for a nested field read"));
        }
        throw error(expression, "Expected a value object or entity for a nested field read");
    }

    private static List<FieldNode> validationParameters(TopLevelDefinition owner) {
        return owner instanceof UseCaseNode useCase ? useCase.parameters() : List.of();
    }

    private static List<FieldNode> fields(TopLevelDefinition owner) {
        return switch (owner) {
            case ValueObjectNode value -> value.fields();
            case EntityNode entity -> entity.fields();
            case AggregateNode aggregate -> aggregate.fields();
            case EventNode event -> event.fields();
            case UseCaseNode useCase -> useCase.parameters();
            case CollectionDeclaration ignored -> List.of();
            case DomainServiceNode ignored -> List.of();
            case OutboundAdapterNode ignored -> List.of();
            default -> throw new IllegalArgumentException("Unsupported native validation owner " + owner);
        };
    }

    private Typed literal(KeywordExpression.Literal literal) {
        var spelling = literal.spelling();
        try {
            return switch (literal.kind()) {
                case BOOLEAN -> new Typed(CodeBlock.of("$T.literal($L)", NativeValidation.class, spelling), BOOL, false);
                case INTEGER -> new Typed(CodeBlock.of("$T.literal($L)", NativeValidation.class,
                        Integer.parseInt(spelling)), INT, false);
                case LONG -> new Typed(CodeBlock.of("$T.literal($LL)", NativeValidation.class,
                        Long.parseLong(spelling, 0, spelling.length() - 1, 10)), LONG, false);
                case STRING -> new Typed(CodeBlock.of("$T.literal($S)", NativeValidation.class,
                        spelling.substring(1, spelling.length() - 1).translateEscapes()),
                        new ResolvedType.Builtin(String.class), false);
                case DECIMAL -> new Typed(CodeBlock.of("$T.literal(new $T($S))", NativeValidation.class,
                        BigDecimal.class, spelling), DECIMAL, false);
            };
        } catch (IllegalArgumentException failure) {
            throw error(literal, "Invalid literal '" + spelling + "'");
        }
    }

    private static void require(KeywordExpression at, Typed actual, ResolvedType.Builtin expected) {
        if (actual.optional() || !actual.type().equals(expected))
            throw error(at, "Expected a non-optional " + expected.javaType().getSimpleName());
    }

    private static SemanticValidationException error(KeywordExpression at, String message) {
        String token = switch (at) {
            case KeywordExpression.Name name -> name.name();
            case KeywordExpression.Literal literal -> literal.spelling();
            case KeywordExpression.UnaryMessage unary -> unary.selector();
            case KeywordExpression.Message send -> send.parts().getFirst().name() + ":";
            default -> "";
        };
        var location = at.location();
        var end = token.isEmpty() || token.contains("\n") ? null : new SourceLocation(location.sourceName(),
                location.line(), location.column() + token.codePointCount(0, token.length()));
        return new SemanticValidationException(List.of(CompilerDiagnostic.error("vernac.native.expression", location, end, message)));
    }

    private static SemanticValidationException error(SourceLocation at, String message) {
        return new SemanticValidationException(List.of(CompilerDiagnostic.error(at, message)));
    }
}
