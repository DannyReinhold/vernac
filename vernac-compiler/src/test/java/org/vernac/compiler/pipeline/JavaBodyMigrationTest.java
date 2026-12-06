// Copyright 2026 Danny Reinhold
// SPDX-License-Identifier: Apache-2.0
package org.vernac.compiler.pipeline;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.vernac.compiler.analyzer.SemanticValidationException;

class JavaBodyMigrationTest {
    private final JavaBodyMigration migration = new JavaBodyMigration();

    @ParameterizedTest
    @ValueSource(strings = {"\n", "\r\n"})
    void upgradeGuideShowsStrictAndIdempotentJavaQualification(String lineEnding) throws Exception {
        String guide = Files.readString(Path.of("../docs/maintainers/upgrading-0.8-to-0.9.md"))
                .replace("\r\n", "\n").replace("\n", lineEnding);
        String before = example(guide, "vernac-before");
        String after = example(guide, "vernac");
        assertThrows(SemanticValidationException.class, () -> new VernacCompiler().compileSource(before));
        assertEquals(after, migration.rewrite("guide.vernac", before));
        assertEquals(after, migration.rewrite("guide.vernac", after));
        assertFalse(new VernacCompiler().compileSource(after).generatedFiles().isEmpty());
    }

    private static String example(String guide, String language) {
        var block = Pattern.compile("^```" + Pattern.quote(language) + "\\R(.*?)^```\\h*$",
                Pattern.MULTILINE | Pattern.DOTALL).matcher(guide);
        assertTrue(block.find(), "Missing fenced " + language + " example in the upgrade guide");
        return block.group(1);
    }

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
                    public String label(Name name) validates {
                        require(!self.name().string().isBlank(), "Required");
                    } /* keep */ { return name.legacy(); }
                };
                usecase Refresh() behavior {
                    execute{ }
                    private Name helper(Name name) { return name; }
                };
                usecase NativeRefresh() behavior {
                    execute vernac { let valueText = "hi". }
                };
                usecase BareNativeRefresh() behavior {
                    execute { let valueText = "hi". }
                };
                id CounterId;
                value Count(int);
                aggregate Counter[CounterId](mut Count count) behavior {
                    modify void change(Count next) { self count = next. }
                };
                """.replace("\n", "\r\n");
        String expected = source
                .replace("legacy(){", "legacy() java {")
                .replace("require(", "require java (")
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
        var scenario = nested.resolve("scenarios.vernac");
        String scenarioSource = "namespace example; suite Checks { scenario smoke { expect (true); } }";
        Files.writeString(scenario, scenarioSource);

        var preview = migration.preview(List.of(nested, root, nested));
        assertEquals(4, preview.filesScanned());
        assertEquals(scenarioSource, migration.rewrite(scenario.toString(), scenarioSource));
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
    void appliesLegacyValidationMarkersAndCanBeRerun(@TempDir Path root) throws Exception {
        var file = root.resolve("model.vernac");
        String source = """
                namespace example;
                value Name(String) validates {
                    require /* preserve */ (!self.string().isBlank(), "Required");
                    require java (self.string().length() < 30, "Too long");
                    require self string length > 0 else EmptyName.
                } behavior {
                    public String copyName() { return self.string(); }
                };
                """;
        Files.writeString(file, source);
        var preview = migration.preview(List.of(root));
        assertEquals(List.of(file.toString()), migration.apply(preview).changedFiles());
        assertEquals(source.replace("/* preserve */ (", "/* preserve */ java (")
                        .replace("copyName() {", "copyName() java {"), Files.readString(file));
        assertTrue(migration.apply(migration.preview(List.of(root))).changedFiles().isEmpty());
    }

    @Test
    void stalePreviewLeavesAllSourcesIntact(@TempDir Path root) throws Exception {
        String legacy = "namespace example; usecase Refresh() behavior { execute{} };";
        var first = Files.writeString(root.resolve("a.vernac"), legacy);
        var second = Files.writeString(root.resolve("b.vernac"), legacy);
        var preview = migration.preview(List.of(root));
        Files.writeString(second, legacy + "\n// Concurrent change");
        assertThrows(java.io.IOException.class, () -> migration.apply(preview));
        assertEquals(legacy, Files.readString(first));
        assertEquals(legacy + "\n// Concurrent change", Files.readString(second));
    }

    @Test
    void generatesNoCandidateForInvalidSource() {
        var failure = assertThrows(SemanticValidationException.class,
                () -> migration.rewrite("broken.vernac", "namespace example; usecase Broken("));
        assertTrue(failure.diagnostics().stream().anyMatch(diagnostic ->
                diagnostic.location().sourceName().equals("broken.vernac")));
    }
}
