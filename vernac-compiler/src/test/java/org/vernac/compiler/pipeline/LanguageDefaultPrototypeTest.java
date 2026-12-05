// Copyright 2026 Danny Reinhold
// SPDX-License-Identifier: Apache-2.0
package org.vernac.compiler.pipeline;

import static org.junit.jupiter.api.Assertions.*;

import java.lang.reflect.InvocationTargetException;
import org.junit.jupiter.api.Test;
import org.vernac.compiler.analyzer.SemanticValidationException;
import org.vernac.compiler.ast.AstBuilderVisitor;
import org.vernac.compiler.testutil.InMemoryJavaCompiler;
import org.vernac.runtime.DomainValidationException;

class LanguageDefaultPrototypeTest {
    private static final String MODEL = """
            namespace baseline;
            id CounterId;
            value Count(int);
            aggregate Counter[CounterId](mut Count count) validates {
                require self count intValue >= 0 else NegativeCount.
                require java (self.count().intValue() <= 10, "Too large");
            } behavior {
                modify void change(Count next) { self count = next. }
                read int current() java { return self.count().intValue(); }
            };
            service Formatting behavior {
                public Count format(Count count) java { return count; }
            };
            port CounterReader { Count format(Count count); }
            adapter LocalCounterReader implements CounterReader {
                behavior { public Count format(Count count) java { return count; } }
            };
            usecase ReadCount(Count) returns Count behavior {
                execute { return count. }
            };
            usecase ReadCountJava(Count) returns Count behavior {
                execute java { return count; }
            };
            """;

    @Test
    void nativeOptionalResultsPreserveAbsenceAndLiftPresentValues() throws Exception {
        var generated = new VernacCompiler().compileSource("""
                namespace values;
                value Count(int) behavior {
                    public Count? choose(Count next) {
                        if (next intValue > 0) { return next. } else { return absent. }
                    }
                    public Count? forward(Count next) { return self choose: next. }
                };
                usecase PassCount(Count? count) returns Count? behavior {
                    execute { return count. }
                };
                """);
        var output = InMemoryJavaCompiler.compile(generated);
        assertTrue(output.success(), output.diagnostics().toString());
        var count = output.loadClass("values.domain.Count");
        var factory = count.getMethod("of", int.class);
        var zero = factory.invoke(null, 0);
        var one = factory.invoke(null, 1);
        var forward = count.getMethod("forward", count);
        assertEquals(java.util.Optional.empty(), forward.invoke(zero, zero));
        assertEquals(java.util.Optional.of(one), forward.invoke(zero, one));
        var useCase = output.loadClass("values.usecase.PassCount");
        var handlers = new org.springframework.beans.factory.support.DefaultListableBeanFactory()
                .getBeanProvider(org.vernac.runtime.events.EventHandler.class);
        var caller = useCase.getConstructor(org.springframework.beans.factory.ObjectProvider.class)
                .newInstance(handlers);
        var execute = useCase.getMethod("execute", count);
        assertEquals(java.util.Optional.empty(), execute.invoke(caller, (Object) null));
        assertEquals(java.util.Optional.of(one), execute.invoke(caller, one));
    }

    @Test
    void returnAbsentInRequiredMethodReportsItsToken() {
        var failure = assertThrows(SemanticValidationException.class, () -> new VernacCompiler().compileSource("""
                namespace values;
                value Count(int) behavior {
                    public Count missing() { return absent. }
                };
                """));
        var diagnostic = failure.diagnostics().getFirst();
        assertTrue(diagnostic.message().contains("Only an optional result"));
        assertEquals(3, diagnostic.location().line());
        assertEquals(37, diagnostic.location().column());
    }

    @Test
    void nativeValueMethodsReadFieldsAndSendKeywordMessages() throws Exception {
        var generated = new VernacCompiler().compileSource("""
                namespace values;
                value Count(int) behavior {
                    public int plus(int amount) { return self intValue + amount. }
                    public int increase(int amount) { return self plus: amount. }
                    public int doubled() { return self intValue * 2. }
                    public int combinedDouble(Count other) { return (self doubled) + (other doubled). }
                    public int combine(Count other, int amount) {
                        return other plus: (self plus: amount).
                    }
                    public int legacy(int amount) java { return self.intValue() + amount; }
                };
                """);
        var output = InMemoryJavaCompiler.compile(generated);
        assertTrue(output.success(), output.diagnostics().toString());
        var count = output.loadClass("values.domain.Count");
        var factory = count.getMethod("of", int.class);
        var original = factory.invoke(null, 4);
        var other = factory.invoke(null, 9);
        assertEquals(7, count.getMethod("increase", int.class).invoke(original, 3));
        assertEquals(26, count.getMethod("combinedDouble", count).invoke(original, other));
        assertEquals(16, count.getMethod("combine", count, int.class).invoke(original, other, 3));
        assertEquals(7, count.getMethod("legacy", int.class).invoke(original, 3));
    }

    @Test
    void regularCompilerAcceptsBareNativeBodies() {
        var generated = new VernacCompiler().compileSource(MODEL);
        var output = InMemoryJavaCompiler.compile(generated);
        assertTrue(output.success(), output.diagnostics().toString());
    }

    @Test
    void nativeDefaultAndExplicitJavaRunThroughTheGeneratedAggregate() throws Exception {
        var source = new VernacSourceParser();
        var parser = source.parser("prototype.vernac", MODEL);
        var tree = parser.compilationUnit();
        source.validateNames("prototype.vernac", tree);
        var unit = new AstBuilderVisitor("prototype.vernac").visitCompilationUnit(tree);
        var generated = new VernacCompiler().generate(unit);
        var output = InMemoryJavaCompiler.compile(generated);
        assertTrue(output.success(), output.diagnostics().toString());

        var type = output.loadClass("baseline.domain.Counter");
        var count = output.loadClass("baseline.domain.Count");
        var of = count.getMethod("of", int.class);
        var instance = type.getMethod("create", count).invoke(null, of.invoke(null, 1));
        var change = type.getMethod("change", count);
        var current = type.getMethod("current");
        var handlers = new org.springframework.beans.factory.support.DefaultListableBeanFactory()
                .getBeanProvider(org.vernac.runtime.events.EventHandler.class);
        var input = of.invoke(null, 5);
        for (String useCaseName : new String[]{"ReadCount", "ReadCountJava"}) {
            var useCase = output.loadClass("baseline.usecase." + useCaseName);
            var caller = useCase.getConstructor(org.springframework.beans.factory.ObjectProvider.class)
                    .newInstance(handlers);
            assertSame(input, useCase.getMethod("execute", count).invoke(caller, input));
        }
        change.invoke(instance, of.invoke(null, 4));
        assertEquals(4, current.invoke(instance));
        for (int rejected : new int[]{-1, 11}) {
            var failure = assertThrows(InvocationTargetException.class, () -> change.invoke(instance, of.invoke(null, rejected)));
            assertInstanceOf(DomainValidationException.class, failure.getCause());
            assertEquals(4, current.invoke(instance));
        }
    }

    @Test
    void migrationMakesLegacyUseCasesAndValidationsExplicitBeforeParsingWithNativeDefault() {
        var legacy = MODEL.replace("change(Count next) { self count = next. }",
                        "change(Count next) { self.count(next); }")
                .replace("execute { return count. }", "execute { return count; }")
                .replace("require java (", "require (");
        var migrated = new JavaBodyMigration().rewrite("legacy.vernac", legacy);
        assertTrue(migrated.contains("execute java { return count; }"));
        assertTrue(migrated.contains("require java (self.count()"));
        var parser = new VernacSourceParser().parser("migrated.vernac", migrated);
        assertDoesNotThrow(parser::compilationUnit);
    }

    @Test
    void defaultRejectsUnmarkedJavaBodiesAndValidations() {
        for (String invalid : java.util.List.of(
                MODEL.replace("current() java", "current()"),
                MODEL.replace("execute java { return count; }", "execute { return count; }"),
                MODEL.replace("require java (", "require ("),
                MODEL.replaceFirst("public Count format\\(Count count\\) java", "public Count format(Count count)"),
                MODEL.replace("behavior { public Count format(Count count) java", "behavior { public Count format(Count count)"))) {
            var parser = new VernacSourceParser().parser("prototype.vernac", invalid);
            var failure = assertThrows(SemanticValidationException.class, parser::compilationUnit);
            assertTrue(failure.getMessage().contains("mark Java explicitly"));
            assertTrue(failure.getMessage().contains("vernac migrate-java-bodies --preview"));
            assertEquals("prototype.vernac", failure.diagnostics().getFirst().location().sourceName());
        }
    }
    @Test
    void nativePrivateHelpersHaveNoImplicitReceiver() {
        var failure = assertThrows(SemanticValidationException.class, () -> new VernacCompiler().compileSource("""
                namespace example;
                value Counter(int) behavior {
                    private int echo() { return self intValue. }
                };
                """));
        var diagnostic = failure.diagnostics().getFirst();
        assertTrue(diagnostic.message().contains("no implicit self"), diagnostic.message());
        assertEquals(3, diagnostic.location().line());
    }

    @Test
    void collectionEnumAndPrivateBodiesUseTheGeneratedCompanions() throws Exception {
        var generated = new VernacCompiler().compileSource("""
                namespace values;
                value Count(int) list Counts behavior {
                    public int total() { return self sumBy: [item | item intValue]. }
                };
                value Mode = OPEN | CLOSED behavior {
                    public int offset(int base) {
                        if (self == Mode OPEN) { return helper increase: base. }
                        return base.
                    }
                    private int increase(int base) { return base + 1. }
                };
                usecase Lookup(Count count) returns (Count count) behavior {
                    execute {
                        helper verify.
                        return helper wrap: count.
                    }
                    private void verify() { require true else Unreachable. }
                    private Result wrap(Count input) { return Result count: input. }
                };
                """);
        var output = InMemoryJavaCompiler.compile(generated);
        assertTrue(output.success(), output.diagnostics().toString());
        var count = output.loadClass("values.domain.Count");
        var counts = output.loadClass("values.domain.Counts");
        var four = count.getMethod("of", int.class).invoke(null, 4);
        var seven = count.getMethod("of", int.class).invoke(null, 7);
        var group = counts.getMethod("of", Iterable.class).invoke(null, java.util.List.of(four, seven));
        assertEquals(11, counts.getMethod("total").invoke(group));
        var mode = output.loadClass("values.domain.Mode");
        assertEquals(5, mode.getMethod("offset", int.class).invoke(mode.getField("OPEN").get(null), 4));
        assertEquals(4, mode.getMethod("offset", int.class).invoke(mode.getField("CLOSED").get(null), 4));
        var lookup = output.loadClass("values.usecase.Lookup");
        var handlers = new org.springframework.beans.factory.support.DefaultListableBeanFactory()
                .getBeanProvider(org.vernac.runtime.events.EventHandler.class);
        var bean = lookup.getConstructor(org.springframework.beans.factory.ObjectProvider.class).newInstance(handlers);
        var result = lookup.getMethod("execute", count).invoke(bean, four);
        assertEquals(four, result.getClass().getMethod("count").invoke(result));
    }

    @Test
    void nativeUseCasePreconditionsRejectApplicationCallsAtThePredicate() {
        var failure = assertThrows(SemanticValidationException.class, () -> new VernacCompiler().compileSource("""
                namespace example;
                value Count(int);
                usecase Lookup(Count) returns Count behavior { execute { return count. } }
                usecase Update(Count) uses Lookup lookup
                    validates { require (lookup find: count) == count else Rejected. }
                    behavior { execute java {} }
                """));
        var diagnostic = failure.diagnostics().getFirst();
        assertTrue(diagnostic.message().contains("cannot call an application dependency"), diagnostic.message());
        assertEquals(5, diagnostic.location().line());
    }

}
