// Copyright 2026 Danny Reinhold
// SPDX-License-Identifier: Apache-2.0
package org.vernac.compiler.pipeline;

import org.junit.jupiter.api.Test;
import org.vernac.compiler.analyzer.SemanticValidationException;
import static org.junit.jupiter.api.Assertions.*;

class VernacSourceParserTest {
    private final VernacSourceParser parser = new VernacSourceParser();

    @Test
    void requiresNamespaceAndRejectsTheOldFileLevelPackageSyntax() {
        for (String source : new String[]{"id TaskId;", "package org.example; id TaskId;", ""}) {
            var error = assertThrows(SemanticValidationException.class, () -> parser.parse("model.vernac", source));
            assertTrue(error.getMessage().contains("namespace"));
            assertEquals("model.vernac", error.diagnostics().getFirst().location().sourceName());
        }
    }

    @Test
    void propagatesSourceNameAndOneBasedCoordinatesIntoNestedNodes() {
        var unit = parser.parse("model.vernac", "namespace org.example;\nvalue Title(String value);");
        assertEquals("org.example", unit.namespace());
        assertEquals("model.vernac", unit.location().sourceName());
        var value = unit.valueObjects().getFirst();
        assertEquals(2, value.location().line());
        assertEquals(1, value.location().column());
        assertEquals("model.vernac", value.fields().getFirst().type().location().sourceName());
        assertEquals(13, value.fields().getFirst().type().location().column());
    }

    @Test
    void reportsSyntaxErrorColumnAsOneBased() {
        var error = assertThrows(SemanticValidationException.class,
                () -> parser.parse("broken.vernac", "namespace org.example;\n  id ;"));
        var location = error.diagnostics().getFirst().location();
        assertEquals("broken.vernac", location.sourceName());
        assertEquals(2, location.line());
        assertEquals(6, location.column());
    }

    @Test
    void reportsIndependentSyntaxErrorsWithCodesAndExclusiveRanges() {
        var failure = assertThrows(SemanticValidationException.class,
                () -> parser.parse("broken.vernac", """
                        namespace org.example;
                        value Route(String from);
                        id ;
                        value Good(int);
                        """));
        var reserved = failure.diagnostics().stream().filter(issue -> issue.code().equals("vernac.name.reserved"))
                .findFirst().orElseThrow();
        assertEquals(2, reserved.location().line());
        assertEquals(4, reserved.end().column() - reserved.location().column());
        assertTrue(failure.diagnostics().stream().anyMatch(issue -> issue.location().line() == 3));
    }

    @Test
    void explainsPositionalConstructionInNativeBodies() {
        var failure = assertThrows(SemanticValidationException.class,
                () -> parser.parse("task.vernac", """
                        namespace example;
                        usecase AddTask() behavior {
                            execute vernac { let task = Task(title, status). }
                        }
                        """));
        var diagnostic = failure.diagnostics().getFirst();
        assertEquals("vernac.syntax", diagnostic.code());
        assertEquals(3, diagnostic.location().line());
        assertTrue(diagnostic.message().contains("construct with keyword messages"), diagnostic.message());
    }

    @Test
    void suggestsKeywordLoopSyntaxAtTheStartOfAnImplicitBody() {
        for (String legacy : new String[] {"while self amount > 0", "for item in items"}) {
            var failure = assertThrows(SemanticValidationException.class, () -> parser.parse("loop.vernac", """
                    namespace example;
                    value Count(int amount) behavior {
                        public int valueOf() {
                            %s { return 1. }
                            return 0.
                        }
                    };
                    """.formatted(legacy)));
            var diagnostic = failure.diagnostics().getFirst();
            assertEquals(4, diagnostic.location().line());
            assertEquals(9, diagnostic.location().column());
            assertTrue(diagnostic.message().contains(legacy.startsWith("while") ? "whileTrue:" : "do:"),
                    diagnostic.message());
        }
    }

    @Test
    void handlesKeywordSegmentsInImportsAndQualifiedTypeReferences() {
        var unit = parser.parse("model.vernac", """
                namespace org.example;
                import org.custom.value.Title;
                value Label(org.custom.value.Title title);
                """);
        assertEquals("org.custom.value.Title", unit.imports().getFirst().text());
        assertEquals("org.custom.value.Title", unit.valueObjects().getFirst().fields().getFirst().type().name());
    }
}
