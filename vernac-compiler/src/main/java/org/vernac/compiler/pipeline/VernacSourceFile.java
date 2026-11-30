// Copyright 2026 Danny Reinhold
// SPDX-License-Identifier: Apache-2.0
package org.vernac.compiler.pipeline;

import org.vernac.compiler.ast.CompilationUnitNode;
import java.nio.file.Path;
import java.util.Objects;
import java.util.Set;

/** A parsed source and its filesystem origin. */
public record VernacSourceFile(Path path, CompilationUnitNode unit, boolean external, Set<String> membershipTypes) {
    public VernacSourceFile(Path path, CompilationUnitNode unit, boolean external) { this(path, unit, external, Set.of()); }
    public VernacSourceFile(Path path,CompilationUnitNode unit) { this(path,unit,false); }
    public VernacSourceFile {
        path = Objects.requireNonNull(path).toAbsolutePath().normalize();
        Objects.requireNonNull(unit);
        membershipTypes = Set.copyOf(membershipTypes);
    }
}
