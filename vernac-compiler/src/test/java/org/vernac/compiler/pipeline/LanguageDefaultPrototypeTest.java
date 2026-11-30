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
            """;

    @Test
    void nativeDefaultAndExplicitJavaRunThroughTheGeneratedAggregate() throws Exception {
        var source = new VernacSourceParser();
        var parser = source.parser("prototype.vernac", MODEL);
        parser.enableNativeMethodDefault();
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
        change.invoke(instance, of.invoke(null, 4));
        assertEquals(4, current.invoke(instance));
        for (int rejected : new int[]{-1, 11}) {
            var failure = assertThrows(InvocationTargetException.class, () -> change.invoke(instance, of.invoke(null, rejected)));
            assertInstanceOf(DomainValidationException.class, failure.getCause());
            assertEquals(4, current.invoke(instance));
        }
    }

    @Test
    void prototypeModeDoesNotFallBackToJavaForAnUnmarkedMethod() {
        var parser = new VernacSourceParser().parser("prototype.vernac", MODEL.replace("current() java", "current()"));
        parser.enableNativeMethodDefault();
        assertThrows(SemanticValidationException.class, parser::compilationUnit);
    }
}
