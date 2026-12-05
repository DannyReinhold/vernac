// Copyright 2026 Danny Reinhold
// SPDX-License-Identifier: Apache-2.0
package org.vernac.compiler.pipeline;

import org.junit.jupiter.api.Test;
import org.vernac.compiler.tooling.BehaviorJavaProjection;
import java.nio.file.Path;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class BehaviorJavaProjectionTest {
    private List<BehaviorJavaProjection.Block> project(String text, String... others) {
        Path root = Path.of(".").toAbsolutePath();
        var parser = new VernacSourceParser();
        var file = new VernacSourceFile(root.resolve("source.vernac"), parser.parse("source.vernac", text));
        var sources = new ArrayList<VernacSourceFile>();
        sources.add(file);
        for (int i = 0; i < others.length; i++) sources.add(new VernacSourceFile(root.resolve("other" + i + ".vernac"),
                parser.parse("other" + i + ".vernac", others[i])));
        var project = new VernacProjectLoader().index(root, sources);
        return new BehaviorJavaProjection().build(project, file, text);
    }
    private String java(String source, BehaviorJavaProjection.Block block) {
        StringBuilder result = new StringBuilder();
        for (var fragment : block.fragments()) result.append(fragment.prefix())
                .append(source, fragment.start(), fragment.end()).append(fragment.suffix());
        return result.toString();
    }

    @Test void termsDoNotDisableOrShiftJavaContexts() {
        String source = """
                namespace model;
                term Label { description "A parcel's human-readable label."; }
                value Label(String) behavior {
                    public String decorate(String suffix) java {
                        String normalized = self.string().strip();
                        return normalized.toUpperCase(java.util.Locale.ROOT) + suffix;
                    }
                    public String withMarker() java { return self.string() + marker(); }
                    private String marker() java { return "!"; }
                    public String externallyDecorated()
                        implemented by example.debug.handwritten.LabelFormatting;
                };
                term "Second concept" { description "Another term between types."; }
                value Second(String) validates {
                    require java (!self.string().isBlank(), "blank");
                };
                """;
        var blocks = project(source);
        assertEquals(2, blocks.size());
        String behavior = java(source, blocks.getFirst());
        assertTrue(behavior.contains("self.string().strip()"));
        assertTrue(behavior.contains("normalized.toUpperCase(java.util.Locale.ROOT)"));
        assertTrue(behavior.contains("marker()"));
        assertTrue(behavior.contains("private static java.lang.String marker()"));
        assertTrue(java(source, blocks.getLast()).contains("SecondRead self"));
        Map<String, String> sources = new LinkedHashMap<>();
        new VernacCompiler().compileSource(source).generatedFiles().forEach(f ->
                sources.put(f.packageName() + "." + f.typeSpec().name(), f.toString()));
        sources.put("example.debug.handwritten.LabelFormatting", """
                package example.debug.handwritten;
                public final class LabelFormatting {
                    public static String externallyDecorated(model.domain.Label self) {
                        return self.string();
                    }
                }
                """);
        sources.put("model.domain.__VernacEditorBehavior_Label", behavior);
        sources.put("model.domain.__VernacEditorValidation_Second", java(source, blocks.getLast()));
        var compiled = org.vernac.compiler.testutil.InMemoryJavaCompiler.compile(sources);
        assertTrue(compiled.success(), compiled.diagnostics().toString());
        for (var block : blocks) for (var fragment : block.fragments()) {
            assertTrue(fragment.start() >= 0 && fragment.end() <= source.length());
            assertFalse(source.substring(fragment.start(), fragment.end()).contains("term "));
        }
    }

    @Test void eventAndListenerProjectionMatchesGeneratedAccess() {
        String source="""
            namespace model; value Title(String);
            event Changed(Title) validates { require java (!self.title().string().isBlank(), "blank"); };
            synchronous listener Observe on Changed behavior {
                execute java { System.out.println(event.title()); }
                private String suffix() java { return "!"; }
            }
            """;
        var blocks=project(source);
        assertEquals(2,blocks.size());
        String code=blocks.stream().map(b -> java(source,b)).reduce("",String::concat);
        assertTrue(code.contains("model.domain.access.ChangedRead self"));
        assertTrue(code.contains("model.adapter.inbound.event.access.ObserveAccess self, model.domain.Changed event"));
        assertTrue(code.contains("private static java.lang.String suffix()"));
    }

    @Test void serviceProjectionUsesAccessAndSeparateInputViews() {
        String text = """
                namespace model; value Title(String);
                // 😀 verifies UTF-16 offsets
                service Planning behavior {
                    public Title? choose(Title? title)
                    validates { require java (self.title().isPresent(), "required"); } java { return title; }
                }
                """;
        var blocks = project(text);
        assertEquals(2, blocks.size());
        String all = blocks.stream().map(b -> java(text, b)).reduce("", String::concat);
        assertTrue(all.contains("model.domain.access.PlanningAccess self"));
        assertTrue(all.contains("PlanningAccess.Input0 self"));
        assertTrue(all.contains("model.domain.@org.jspecify.annotations.Nullable Title title"));
        assertTrue(all.contains("return title;"));
    }

    @Test void usecaseFragmentsExposeInputsDependenciesAndReadOnlyValidation() {
        String source="""
            namespace model; id TourId;
            usecase Echo(TourId? id) returns TourId? validates { require java (self.id().isPresent(), "id"); }
            behavior { execute java { return helper(id); } private TourId? helper(TourId? id) java { return id; } }
            """;
        var blocks=project(source);
        assertEquals(2,blocks.size());
        String implementation=java(source,blocks.getFirst());
        assertTrue(implementation.contains("model.domain.@org.jspecify.annotations.Nullable TourId id"));
        assertTrue(implementation.contains("return helper(id);"));
        assertTrue(implementation.contains("model.usecase.access.EchoAccess self"));
        assertTrue(java(source,blocks.getLast()).contains("model.usecase.access.EchoRead self"));
    }
    @Test void validationFragmentsUseReadSelfAndUtf16Ranges() {
        String text = """
            // 😀 before validation
            namespace model;
            value Größe(String) validates {
                require java (!self.string().isBlank(), "blank");
                require java (self.string().toUpperCase(Locale.ROOT).length() > 0, "length");
            } behavior { java imports { java.util.Locale; } };
            """;
        var block = project(text).getFirst();
        assertEquals("GrößeValidation", block.owner());
        assertEquals("!self.string().isBlank()", text.substring(block.fragments().getFirst().start(), block.fragments().getFirst().end()));
        String code = java(text, block);
        assertTrue(code.contains("model.domain.access.GrößeRead self"));
        assertTrue(code.contains("if (!self.string().isBlank()) {}"));
        assertFalse(code.contains("if (!(!"));
        Map<String,String> sources = new LinkedHashMap<>();
        new VernacCompiler().compileSource(text).generatedFiles().forEach(f -> sources.put(f.packageName()+"."+f.typeSpec().name(), f.toString()));
        sources.put("model.domain.__VernacEditorValidation_Größe", code);
        var result = org.vernac.compiler.testutil.InMemoryJavaCompiler.compile(sources);
        assertTrue(result.success(), result.diagnostics().toString());
    }

    @Test void methodsShareOneContextAndOriginalDeclarationNames() {
        String text = """
                namespace model;
                value Name(String) behavior {
                    java imports { java.util.Locale; }
                    public String upper() java { return self.string().toUpperCase(Locale.ROOT) + suffix(); }
                    private String suffix() java { return "!"; }
                    public String? alternative(String? candidate) java { return Optional.ofNullable(candidate); }
                };
                """;
        var blocks = project(text);
        assertEquals(1, blocks.size());
        var block = blocks.getFirst();
        String code = java(text, block);
        assertTrue(code.contains("import java.util.Locale;"));
        assertTrue(code.contains("static java.lang.String upper(model.domain.Name self)"));
        assertTrue(code.contains("private static java.lang.String suffix()"));
        assertTrue(code.contains("java.util.Optional<java.lang.String> alternative(model.domain.Name self, java.lang.@org.jspecify.annotations.Nullable String candidate)"));
        assertEquals("suffix", text.substring(block.fragments().get(2).start(), block.fragments().get(2).end()));
        assertTrue(code.contains("+ suffix();"));
        Map<String, String> sources = new LinkedHashMap<>();
        new VernacCompiler().compileSource(text).generatedFiles().forEach(f ->
                sources.put(f.packageName() + "." + f.typeSpec().name(), f.toString()));
        sources.put("model.domain.__VernacEditorBehavior_Name", code);
        var compiled = org.vernac.compiler.testutil.InMemoryJavaCompiler.compile(sources);
        assertTrue(compiled.success(), compiled.diagnostics().toString());
    }

    @Test void unicodeAndBracesInStringsPreserveExactHostRanges() {
        String text = """
                // 😀 Supplementary characters before the injected code
                namespace größe;
                value Größe(String) behavior {
                    public String größer() java { return "😀 { }" + self.string(); /* } */ }
                    private String leer() java {}
                };
                """;
        var block = project(text).getFirst();
        assertEquals("größer", text.substring(block.fragments().getFirst().start(), block.fragments().getFirst().end()));
        assertTrue(java(text, block).contains("return \"😀 { }\" + self.string(); /* } */"));
        var emptyBody = block.fragments().get(3);
        assertEquals(emptyBody.start(), emptyBody.end());
    }

    @Test void collectionsAndEnumsHaveSeparateReceiversAndImportsDoNotLeak() {
        String text = """
                namespace model;
                value State = OPEN | CLOSED behavior {
                    java imports { java.util.Locale; }
                    public String label() java { return self.name().toLowerCase(Locale.ROOT); }
                } list States behavior {
                    public int total() java { return self.size(); }
                };
                id TaskId set TaskIds behavior { public boolean none() java { return self.isEmpty(); } };
                """;
        var blocks = project(text);
        assertEquals(List.of("State", "States", "TaskIds"), blocks.stream().map(BehaviorJavaProjection.Block::owner).toList());
        assertTrue(java(text, blocks.get(1)).contains("model.domain.States self"));
        assertFalse(java(text, blocks.get(1)).contains("java.util.Locale"));
        assertTrue(java(text, blocks.get(2)).contains("model.domain.TaskIds self"));
    }

    @Test void usesCompilerNamespaceResolutionIncludingBodyOnlyReferences() {
        String text = """
                namespace view;
                import model.*;
                value Text(String) behavior {
                    public Name name() java { return Name.of(self.string()); }
                };
                """;
        var code = java(text, project(text, "namespace model; value Name(String);").getFirst());
        assertTrue(code.contains("import model.domain.Name;"));
        assertTrue(code.contains("static model.domain.Name name(view.domain.Text self)"));
    }

    @Test void ambiguousAndConflictingImportsDoNotProduceMisleadingJavaContexts() {
        String text = "namespace view; import one.*; import two.*; value Text(String) behavior { public Name name() java { return null; } };";
        assertTrue(project(text, "namespace one; value Name(String);", "namespace two; value Name(String);").isEmpty());
        assertTrue(project("namespace model; value Name(String) behavior { java imports { foreign.String; } public String label() java { return null; } };").isEmpty());
    }

    @Test void externalOnlyBehaviorDoesNotInjectAnEmptyJavaFile() {
        assertTrue(project("namespace model; value Name(String) behavior { public String label() implemented by app.Impl; };").isEmpty());
    }

    @Test void entityBehaviorProjectsTheCorrectReceiverInterfaces() {
        String source = """
            namespace model;
            id TaskId; value Count(int);
            entity Task[TaskId](mut Count count) behavior {
                read int current() java { return self.count().intValue(); }
                modify void increase() java { self.count(Count.of(self.count().intValue() + 1)); }
                private int one() java { return 1; }
            };
            """;
        var block = project(source).getFirst();
        String code = java(source, block);
        assertTrue(code.contains("current(model.domain.access.TaskRead self)"));
        assertTrue(code.contains("increase(model.domain.access.TaskAccess self)"));
        Map<String, String> sources = new LinkedHashMap<>();
        new VernacCompiler().compileSource(source).generatedFiles().forEach(f -> sources.put(f.packageName() + "." + f.typeSpec().name(), f.toString()));
        sources.put("model.domain.__VernacEditorBehavior_Task", code);
        var compiled = org.vernac.compiler.testutil.InMemoryJavaCompiler.compile(sources);
        assertTrue(compiled.success(), compiled.diagnostics().toString());
    }

    @Test void eachCollectionProjectsItsOwnReceiverImportsAndHelpers() {
        String source = """
                namespace model;
                value Name(String) list History behavior {
                    java imports { java.util.Locale; }
                    public String role() java { return helper().toUpperCase(Locale.ROOT); }
                    private String helper() java { return "history"; }
                }, set Selection behavior {
                    public String role() java { return "selection"; }
                };
                """;
        var blocks = project(source);
        assertEquals(List.of("History", "Selection"), blocks.stream().map(BehaviorJavaProjection.Block::owner).toList());
        String first = java(source, blocks.getFirst()), second = java(source, blocks.getLast());
        assertTrue(first.contains("model.domain.History self"));
        assertTrue(first.contains("import java.util.Locale;"));
        assertTrue(first.contains("private static java.lang.String helper()"));
        assertTrue(second.contains("model.domain.Selection self"));
        assertFalse(second.contains("import java.util.Locale;"));
        assertFalse(second.contains("helper()"));
    }


    @Test void mutableBehaviorAndValidationContextsUseTheirExactAccessRole() {
        String source = """
            namespace model;
            id ItemId; value Label(String);
            entity Item[ItemId](mut Label) validates {require java (!self.label().string().isBlank());} behavior {
                read Label display() java {return self.label();}
                modify void rename(Label label) java {self.label(label);}
            };
            """;
        var blocks = project(source);
        var behavior = java(source, blocks.stream().filter(b -> b.owner().equals("Item")).findFirst().orElseThrow());
        assertTrue(behavior.contains("display(model.domain.access.ItemRead self)"));
        assertTrue(behavior.contains("rename(model.domain.access.ItemAccess self, model.domain.Label label)"));
        var validation = java(source, blocks.stream().filter(b -> b.owner().equals("ItemValidation")).findFirst().orElseThrow());
        assertTrue(validation.contains("validate(model.domain.access.ItemRead self)"));
        assertFalse(validation.contains("ItemAccess self"));
    }
}
