// Copyright 2026 Danny Reinhold
// SPDX-License-Identifier: Apache-2.0
package org.vernac.intellij;

import org.vernac.language.VernacNames;

import java.nio.file.*;
import java.util.Optional;

/** Path selection shared by the action's availability and execution. */
public record DiagramSelection(Path projectRoot, Path sourceRoot, String namespace) {
    public static Optional<DiagramSelection> from(Path selection) {
        Path path = selection.toAbsolutePath().normalize();
        Path directory = Files.isDirectory(path) ? path : path.getParent();
        for (Path project = directory; project != null; project = project.getParent()) {
            if (!Files.isRegularFile(project.resolve("pom.xml"))) continue;
            try {
                var source = org.vernac.compiler.pipeline.MavenScenarioClasspath.read(project).sourceRoots(project).main();
                if (!directory.startsWith(source)) return Optional.empty();
                String namespace = source.relativize(directory).toString().replace(source.getFileSystem().getSeparator(), ".");
                return VernacNames.isNamespace(namespace)
                        ? Optional.of(new DiagramSelection(project, source, namespace)) : Optional.empty();
            } catch (java.io.IOException invalid) {
                return Optional.empty();
            }
        }
        return Optional.empty();
    }
}
