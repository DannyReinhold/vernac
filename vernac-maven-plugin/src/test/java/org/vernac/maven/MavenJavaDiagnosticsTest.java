// Copyright 2026 Danny Reinhold
// SPDX-License-Identifier: Apache-2.0
package org.vernac.maven;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.vernac.compiler.pipeline.VernacCompiler;

class MavenJavaDiagnosticsTest {
    @TempDir Path project;

    @Test
    void annotatesOnlyOwnedJavaAndVerifiesBothSourceHashes() throws Exception {
        Path input = project.resolve("dsl");
        Path model = Files.createDirectories(input.resolve("demo")).resolve("values.vernac");
        Files.writeString(model, """
                namespace demo;
                value Counter(int) behavior {
                    public int compute() java {
                        return missing;
                    }
                };
                """);
        var compilation = new VernacCompiler().compileProject(input);
        Path output = project.resolve("custom-build/generated");
        compilation.writeTo(output);
        var sources = MavenJavaDiagnostics.Sources.read(input, output, compilation.debugMap());
        var entry = compilation.debugMap().entries().getFirst();
        Path java = output.resolve(entry.javaFile());
        String diagnostics = project.resolve("src/main/java/demo/Handwritten.java") + ":[2,5] handwritten error\n"
                + java + ":[" + entry.javaLine() + ",16] cannot find symbol\n"
                + "  symbol: variable missing\n";
        var mapped = MavenJavaDiagnostics.diagnostics(project, sources, diagnostics);
        assertEquals(1, mapped.size());
        assertTrue(mapped.getFirst().startsWith("[vernac.java.compile] " + model + ":4:16"), mapped.toString());
        assertTrue(mapped.getFirst().contains(java.toString()));

        Files.writeString(java, Files.readString(java) + "\n// edited generated source");
        assertTrue(MavenJavaDiagnostics.diagnostics(project, sources, diagnostics).getFirst()
                .startsWith("[vernac.java.generated] "));
    }
}
