// Copyright 2026 Danny Reinhold
// SPDX-License-Identifier: Apache-2.0
package org.vernac.compiler.generator;
import org.junit.jupiter.api.Test;
import org.vernac.compiler.pipeline.VernacCompiler;
import static org.assertj.core.api.Assertions.*;

class UseCaseGeneratorTest {
    @Test void shouldGenerateUseCaseService() {
        var result=new VernacCompiler().compileSource("""
            namespace demo;
            id TourId; value Title(String);
            usecase Rename(TourId, Title? title) returns (TourId, Title? title)
            validates { require java (self.title().isPresent(), "Title needed"); }
            behavior {
                execute java { return resultFor(tourId, title); }
                private Result resultFor(TourId id, Title? title) java { return Result.of(id,title); }
            }
            """);
        String code=result.generatedFiles().stream().map(Object::toString).reduce("",String::concat);
        assertThat(code).contains("Propagation.REQUIRED", "Optional<Title>", "interface RenameRead", "private static Rename.Result resultFor", "@NullMarked");
        assertThat(code).doesNotContain("Object execute", "titleRaw");
    }
    @Test void resolvesDependencyAndExternalOperation() {
        var result=new VernacCompiler().compileSource("""
            namespace demo;
            id TourId;
            usecase Inner(TourId) returns TourId behavior { execute java { return tourId; } }
            usecase Outer(TourId) returns TourId uses Inner
            behavior { execute implemented by custom.OuterImplementation; }
            """);
        String code=result.generatedFiles().stream().map(Object::toString).reduce("",String::concat);
        assertThat(code).contains("private final Inner inner", "custom.OuterImplementation.execute(self, tourId)", "requireResult");
    }
    @Test void rejectsInvalidContracts() {
        String prefix="namespace demo; id TourId; value Title(String); ";
        for(String declaration: java.util.List.of(
                "usecase Bad(String) behavior { execute java {} }",
                "usecase Bad(TourId, TourId) behavior { execute java {} }",
                "usecase Bad(Title getClass) behavior { execute java {} }",
                "usecase Bad() behavior {}",
                "usecase Bad() behavior { execute java {} execute java {} }",
                "usecase Bad() behavior { execute java {} public void extra() java {} }",
                "usecase Bad(TourId) uses TourId behavior { execute java {} }"))
            assertThatThrownBy(() -> new VernacCompiler().compileSource(prefix+declaration))
                    .isInstanceOf(org.vernac.compiler.analyzer.SemanticValidationException.class);
    }
}
