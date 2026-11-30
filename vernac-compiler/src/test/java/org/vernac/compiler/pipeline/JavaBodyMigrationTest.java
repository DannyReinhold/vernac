// Copyright 2026 Danny Reinhold
// SPDX-License-Identifier: Apache-2.0
package org.vernac.compiler.pipeline;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;
import org.vernac.compiler.analyzer.SemanticValidationException;

class JavaBodyMigrationTest {
    private final JavaBodyMigration migration = new JavaBodyMigration();

    @Test
    void qualifiesOnlyLegacyJavaAndPreservesSourceAndLineEndings() {
        String source = """
                namespace example;
                // offset after a supplementary character: 🚀
                value Name(String) behavior {
                    public String legacy(){ return self.string(); }
                    public String marked() java { return self.string(); }
                    public String external() implemented by example.NameCode;
                };
                service Names behavior {
                    public String label(Name name) /* keep */ { return name.legacy(); }
                };
                usecase Refresh() behavior {
                    execute{ }
                    private Name helper(Name name) { return name; }
                };
                usecase NativeRefresh() behavior {
                    execute vernac { let valueText = "hi". }
                };
                """.replace("\n", "\r\n");
        String expected = source
                .replace("legacy(){", "legacy() java {")
                .replace("/* keep */ {", "/* keep */ java {")
                .replace("execute{", "execute java {")
                .replace("helper(Name name) {", "helper(Name name) java {");

        String migrated = migration.rewrite("source.vernac", source);
        assertEquals(expected, migrated);
        assertEquals(migrated, migration.rewrite("source.vernac", migrated));
    }

    @Test
    void generatesNoCandidateForInvalidSource() {
        var failure = assertThrows(SemanticValidationException.class,
                () -> migration.rewrite("broken.vernac", "namespace example; usecase Broken("));
        assertTrue(failure.diagnostics().stream().anyMatch(diagnostic ->
                diagnostic.location().sourceName().equals("broken.vernac")));
    }
}
