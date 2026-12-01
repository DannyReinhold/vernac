// Copyright 2026 Danny Reinhold
// SPDX-License-Identifier: Apache-2.0
package org.vernac.compiler.pipeline;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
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
    void previewsOverlappingSourceRootsWithoutWritingFiles(@TempDir Path root) throws Exception {
        Path nested = Files.createDirectory(root.resolve("nested"));
        var first = root.resolve("a.vernac");
        var second = nested.resolve("b.vernac");
        var unchanged = nested.resolve("c.vernac");
        String before = "namespace example; usecase Refresh() behavior { execute{} };\r\n";
        Files.writeString(first, before);
        Files.writeString(second, before);
        Files.writeString(unchanged, before.replace("execute{", "execute java {"));
        Files.writeString(nested.resolve("ignored.txt"), "not Vernac");

        var preview = migration.preview(List.of(nested, root, nested));
        assertEquals(3, preview.filesScanned());
        assertEquals(List.of(first.toString(), second.toString()),
                preview.changes().stream().map(JavaBodyMigration.Change::path).toList());
        for (var change : preview.changes()) {
            assertEquals(before, change.originalSource());
            assertEquals(before.replace("execute{", "execute java {"), change.migratedSource());
            assertEquals(before, Files.readString(Path.of(change.path())));
        }
    }

    @Test
    void reportsAllInvalidFilesBeforeReturningAProjectPreview(@TempDir Path root) throws Exception {
        for (String file : List.of("a.vernac", "b.vernac"))
            Files.writeString(root.resolve(file), "namespace example; usecase Broken(");
        var failure = assertThrows(SemanticValidationException.class,
                () -> migration.preview(List.of(root)));
        assertEquals(List.of("a.vernac", "b.vernac"), failure.diagnostics().stream()
                .map(diagnostic -> Path.of(diagnostic.location().sourceName()).getFileName().toString()).toList());
    }

    @Test
    void generatesNoCandidateForInvalidSource() {
        var failure = assertThrows(SemanticValidationException.class,
                () -> migration.rewrite("broken.vernac", "namespace example; usecase Broken("));
        assertTrue(failure.diagnostics().stream().anyMatch(diagnostic ->
                diagnostic.location().sourceName().equals("broken.vernac")));
    }
}
