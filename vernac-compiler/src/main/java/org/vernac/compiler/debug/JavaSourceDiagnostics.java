// Copyright 2026 Danny Reinhold
// SPDX-License-Identifier: Apache-2.0
package org.vernac.compiler.debug;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.vernac.compiler.ast.SourceLocation;

/** Maps a generated Java diagnostic only where the compiler has verified source correspondence. */
public final class JavaSourceDiagnostics {
    private JavaSourceDiagnostics() { }

    public record Origin(SourceLocation location, SourceLocation end) { }

    public static Origin locate(Path root, String file, long line, long column, long width,
                                Path vernacRoot, BehaviorSourceMap sourceMap) {
        var entries = sourceMap.entries().stream().filter(entry -> entry.javaFile().equals(file)
                && entry.javaLine() == line).distinct().toList();
        if (entries.size() != 1) return new Origin(null, null);
        var entry = entries.getFirst();
        Path original = vernacRoot.resolve(entry.source());
        try {
            String text = Files.readString(original);
            if (!BehaviorSourceMap.hash(text).equals(entry.sourceHash())) return new Origin(null, null);
            String sourceLine = text.lines().toList().get(entry.sourceLine() - 1);
            String generated = Files.readString(root.resolve(file));
            if (!BehaviorSourceMap.hash(generated).equals(entry.javaHash())) return new Origin(null, null);
            String javaLine = generated.lines().toList().get(entry.javaLine() - 1);
            String copied = javaLine.stripLeading();
            long start = column - 1 - (javaLine.length() - copied.length());
            if (!sourceLine.stripLeading().equals(copied) || start < 0 || start > copied.length())
                return new Origin(new SourceLocation(original.toString(), entry.sourceLine(), 0), null);
            int indent = sourceLine.length() - copied.length();
            var location = new SourceLocation(original.toString(), entry.sourceLine(),
                    sourceLine.codePointCount(0, indent + (int) start) + 1);
            long end = start + width;
            return new Origin(location, end > start && end <= copied.length()
                    ? new SourceLocation(original.toString(), entry.sourceLine(),
                            sourceLine.codePointCount(0, indent + (int) end) + 1) : null);
        } catch (IOException | IndexOutOfBoundsException unavailable) {
            return new Origin(null, null);
        }
    }
}
