// Copyright 2026 Danny Reinhold
// SPDX-License-Identifier: Apache-2.0
package org.vernac.intellij;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.*;

class DiagramSelectionTest {
    @TempDir Path root;

    @Test
    void selectionUsesTheNearestMavenSourceRootAndAcceptsUnicodeNamespaces() throws Exception {
        Path module = root.resolve("module");
        Files.createDirectories(module);
        Files.writeString(module.resolve("pom.xml"), "<project/>");
        Path namespace = module.resolve("src/main/vernac/example/aufträge");
        Files.createDirectories(namespace);
        Path source = namespace.resolve("model.vernac");
        Files.writeString(source, "namespace example.aufträge;");
        var selected = DiagramSelection.from(source).orElseThrow();
        assertEquals("example.aufträge", selected.namespace());
        assertEquals(module, selected.projectRoot());
        assertEquals(selected, DiagramSelection.from(namespace).orElseThrow());
        assertTrue(DiagramSelection.from(root).isEmpty());
        assertTrue(DiagramSelection.from(module.resolve("src/main/vernac")).isEmpty());
    }
    @Test
    void selectionUsesMavenSnapshotForCustomSourceRoot() throws Exception {
        Files.writeString(root.resolve("pom.xml"), "<project/>");
        new org.vernac.compiler.pipeline.MavenScenarioClasspath(java.util.List.of(), java.util.List.of(),
                "dsl/models", "dsl/scenarios").write(root);
        Path namespace = Files.createDirectories(root.resolve("dsl/models/example/custom"));
        assertEquals(new DiagramSelection(root, root.resolve("dsl/models"), "example.custom"),
                DiagramSelection.from(namespace).orElseThrow());
    }
}
