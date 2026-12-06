// Copyright 2026 Danny Reinhold
// SPDX-License-Identifier: Apache-2.0
package org.vernac.compiler.pipeline;

import com.palantir.javapoet.ClassName;
import org.vernac.compiler.ast.AggregateNode;
import org.vernac.compiler.ast.EntityNode;
import org.vernac.compiler.ast.ServiceMethodNode;
import org.vernac.compiler.ast.OutboundAdapterNode;
import org.vernac.compiler.ast.DomainServiceNode;
import org.vernac.compiler.ast.CollectionDeclaration;
import org.vernac.compiler.ast.ValueObjectNode;
import org.vernac.compiler.ast.FieldNode;
import org.vernac.compiler.ast.KeywordExpression;
import org.vernac.compiler.ast.ListenerNode;
import org.vernac.compiler.ast.MethodNode;
import org.vernac.compiler.ast.NativeStatement;
import org.vernac.compiler.ast.UseCaseNode;
import org.vernac.compiler.generator.BehaviorGenerator;
import org.vernac.runtime.NativeBehaviorExpression;
import org.vernac.runtime.NativeBehaviorSources;
import org.vernac.runtime.NativeBehaviorLayout;
import org.vernac.runtime.NativeBehaviorLayout.Instruction;
import org.vernac.runtime.NativeBehaviorLayout.Kind;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/** Writes revision-specific statement positions and control flow alongside generated Java. */
public final class NativeBehaviorSourceMaps {
    private NativeBehaviorSourceMaps() { }

    record ProgramKey(String implementation, int index) {
        String sourceResource() { return NativeBehaviorSources.resource(implementation, index); }
        String layoutResource() { return NativeBehaviorLayout.resource(implementation, index); }
    }

    record Program(byte[] layout, byte[] sourceMap) { }

    @FunctionalInterface
    private interface Output {
        void write(ProgramKey key, String declaration, String source, List<NativeBehaviorSources.Position> positions,
                   List<Instruction> instructions) throws IOException;
    }

    public static void write(ResolvedProject project, Path output) throws IOException {
        generate(project, ignored -> { }, (key, declaration, source, positions, instructions) -> {
            var file = output.resolve(key.sourceResource());
            Files.createDirectories(file.getParent());
            try (var stream = Files.newOutputStream(file)) {
                NativeBehaviorSources.write(stream, declaration, source, positions);
            }
            try (var stream = Files.newOutputStream(output.resolve(key.layoutResource()))) {
                NativeBehaviorLayout.write(stream, instructions);
            }
        });
    }

    static void writePrograms(Map<ProgramKey, Program> programs, Path output) throws IOException {
        for (var entry : programs.entrySet()) {
            var key = entry.getKey();
            var source = output.resolve(key.sourceResource());
            Files.createDirectories(source.getParent());
            Files.write(source, entry.getValue().sourceMap());
            Files.write(output.resolve(key.layoutResource()), entry.getValue().layout());
        }
    }

    static Map<ProgramKey, Program> collect(ResolvedProject project, Consumer<KeywordExpression.Literal> literals)
            throws IOException {
        var programs = new HashMap<ProgramKey, Program>();
        generate(project, literals, (key, declaration, source, positions, instructions) -> {
            var map = new ByteArrayOutputStream();
            NativeBehaviorSources.write(map, declaration, source, positions);
            var layout = new ByteArrayOutputStream();
            NativeBehaviorLayout.write(layout, instructions);
            programs.put(key, new Program(layout.toByteArray(), map.toByteArray()));
        });
        return Map.copyOf(programs);
    }

    private static void generate(ResolvedProject project, Consumer<KeywordExpression.Literal> literals, Output output)
            throws IOException {
        for (var source : project.project().sources()) {
            if (source.external()) continue;
            String relative = project.project().sourceRoot().relativize(source.path()).toString().replace('\\', '/');
            String namespace = source.unit().namespace();
            for (var definition : source.unit().definitions()) {
                var domain = namespace + ".domain";
                switch (definition) {
                    case ValueObjectNode value -> writeMethods(output, literals, namespace, domain, value.name(), relative, value.methods(), 0);
                    case EntityNode entity -> writeMethods(output, literals, namespace, domain, entity.name(), relative, entity.methods(), 0);
                    case AggregateNode aggregate -> writeMethods(output, literals, namespace, domain, aggregate.name(), relative, aggregate.methods(), 0);
                    case DomainServiceNode service -> writeMethods(output, literals, namespace, domain, service.name(), relative,
                            service.methods().stream().map(ServiceMethodNode::method).toList(), 0);
                    case OutboundAdapterNode adapter -> writeMethods(output, literals, namespace, namespace + ".adapter.outbound", adapter.name(), relative,
                            adapter.methods().stream().map(ServiceMethodNode::method).toList(), 0);
                    case UseCaseNode useCase -> writeOperation(output, literals, namespace, namespace + ".usecase", relative, useCase);
                    case ListenerNode listener -> writeOperation(output, literals, namespace, namespace + ".adapter.inbound.event", relative, listener.operation());
                    default -> { }
                }
                for (var collection : CollectionDeclaration.of(definition))
                    writeMethods(output, literals, namespace, domain, collection.name(), relative, collection.definition().customMethods(), 0);
            }
        }
    }

    private static void writeMethods(Output output, Consumer<KeywordExpression.Literal> literals, String namespace, String pkg,
                                     String owner, String source, List<MethodNode> methods, int program) throws IOException {
        var companion = BehaviorGenerator.companion(ClassName.get(pkg, owner));
        for (var method : methods) {
            if (method.nativeBody().isEmpty()) continue;
            writeProgram(output, literals, companion, program++, namespace + "." + owner + "." + method.name(),
                    source, method.parameters(), method.nativeBody());
        }
    }

    private static void writeOperation(Output output, Consumer<KeywordExpression.Literal> literals, String namespace, String pkg,
                                       String source, UseCaseNode operation) throws IOException {
        if (!operation.nativeBody().isEmpty()) {
            var companion = BehaviorGenerator.companion(ClassName.get(pkg, operation.name()));
            writeProgram(output, literals, companion, 0, namespace + "." + operation.name() + ".execute",
                    source, operation.parameters(), operation.nativeBody());
        }
        writeMethods(output, literals, namespace, pkg, operation.name(), source, operation.methods(), 1);
    }

    private static void writeProgram(Output output, Consumer<KeywordExpression.Literal> literals, ClassName companion,
                                     int program, String declaration, String source,
                                     List<FieldNode> parameters, List<NativeStatement> statements) throws IOException {
        var positions = new ArrayList<NativeBehaviorSources.Position>();
        collect(statements, "", positions);
        var arguments = new HashMap<String, NativeBehaviorExpression>();
        for (int slot = 0; slot < parameters.size(); slot++) {
            arguments.put(parameters.get(slot).name(), new NativeBehaviorExpression.Argument(slot));
        }
        output.write(new ProgramKey(companion.canonicalName(), program), declaration, source, positions,
                instructions(statements, arguments, 0, literals));
    }

    private static List<Instruction> instructions(List<NativeStatement> statements,
                                                   Map<String, NativeBehaviorExpression> enclosing, int nextLocal,
                                                   Consumer<KeywordExpression.Literal> literals) {
        var bindings = new HashMap<>(enclosing);
        var steps = new ArrayList<Instruction>(statements.size());
        for (var statement : statements) {
            switch (statement) {
                case NativeStatement.Let let -> {
                    steps.add(new Instruction(Kind.BIND, operand(let.value(), bindings, literals)));
                    bindings.put(let.name().name(), new NativeBehaviorExpression.Local(nextLocal++));
                }
                case NativeStatement.SetLocal assignment ->
                        steps.add(new Instruction(Kind.BIND, operand(assignment.value(), bindings, literals)));
                case NativeStatement.While loop -> steps.add(new Instruction(Kind.WHILE,
                        operand(loop.condition(), bindings, literals),
                        instructions(loop.body(), bindings, nextLocal, literals), List.of()));
                case NativeStatement.ForEach loop -> {
                    var loopBindings = new HashMap<>(bindings);
                    loopBindings.put(loop.element().name(), new NativeBehaviorExpression.Local(nextLocal));
                    steps.add(new Instruction(Kind.FOR_EACH, operand(loop.collection(), bindings, literals),
                            instructions(loop.body(), loopBindings, nextLocal + 1, literals), List.of()));
                }
                case NativeStatement.Require require -> steps.add(new Instruction(Kind.REQUIRE, operand(require.predicate(), bindings, literals)));
                case NativeStatement.Assign assign -> steps.add(new Instruction(Kind.ASSIGN,
                        assign.value().map(value -> operand(value, bindings, literals)).orElse(null)));
                case NativeStatement.Send ignored -> steps.add(new Instruction(Kind.SEND));
                case NativeStatement.Return result -> steps.add(new Instruction(Kind.RETURN, result.value().map(value -> operand(value, bindings, literals)).orElse(null)));
                case NativeStatement.Branch branch -> steps.add(new Instruction(Kind.BRANCH,
                        operand(branch.condition(), bindings, literals), instructions(branch.onTrue(), bindings, nextLocal, literals),
                        instructions(branch.onFalse(), bindings, nextLocal, literals)));
            }
        }
        return steps;
    }

    private static NativeBehaviorExpression operand(KeywordExpression expression,
                                                    Map<String, NativeBehaviorExpression> bindings,
                                                    Consumer<KeywordExpression.Literal> literals) {
        return switch (expression) {
            case KeywordExpression.Name name -> bindings.get(name.name());
            case KeywordExpression.Literal literal -> {
                literals.accept(literal);
                yield new NativeBehaviorExpression.Literal(switch (literal.kind()) {
                    case BOOLEAN -> Boolean.parseBoolean(literal.spelling());
                    case INTEGER -> Integer.parseInt(literal.spelling());
                    case LONG -> Long.parseLong(literal.spelling(), 0, literal.spelling().length() - 1, 10);
                    case DECIMAL -> new BigDecimal(literal.spelling());
                    case STRING -> literal.spelling().substring(1, literal.spelling().length() - 1).translateEscapes();
                });
            }
            case KeywordExpression.Prefix prefix -> new NativeBehaviorExpression.Prefix(prefix.operator(),
                    childOperand(prefix.operand(), bindings, literals));
            case KeywordExpression.Binary binary -> new NativeBehaviorExpression.Binary(binary.operator(),
                    childOperand(binary.left(), bindings, literals), childOperand(binary.right(), bindings, literals));
            default -> null;
        };
    }

    private static NativeBehaviorExpression childOperand(KeywordExpression expression,
                                                         Map<String, NativeBehaviorExpression> bindings,
                                                         Consumer<KeywordExpression.Literal> literals) {
        var child = operand(expression, bindings, literals);
        return child == null ? new NativeBehaviorExpression.Host() : child;
    }

    private static void collect(List<NativeStatement> statements, String prefix,
                                List<NativeBehaviorSources.Position> positions) {
        for (int index = 0; index < statements.size(); index++) {
            var statement = statements.get(index);
            String instruction = prefix + index;
            var at = statement.location();
            positions.add(new NativeBehaviorSources.Position(instruction, at.line(), at.column()));
            if (statement instanceof NativeStatement.While loop) {
                collect(loop.body(), instruction + "/loop/", positions);
            } else if (statement instanceof NativeStatement.ForEach loop) {
                collect(loop.body(), instruction + "/loop/", positions);
            } else if (statement instanceof NativeStatement.Branch branch) {
                collect(branch.onTrue(), instruction + "/t/", positions);
                collect(branch.onFalse(), instruction + "/f/", positions);
            }
        }
    }
}
