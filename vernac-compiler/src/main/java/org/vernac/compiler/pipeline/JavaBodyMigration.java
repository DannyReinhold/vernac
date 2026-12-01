// Copyright 2026 Danny Reinhold
// SPDX-License-Identifier: Apache-2.0
package org.vernac.compiler.pipeline;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.TreeSet;
import org.antlr.v4.runtime.Token;
import org.vernac.compiler.analyzer.CompilerDiagnostic;
import org.vernac.compiler.analyzer.SemanticValidationException;
import org.vernac.compiler.parser.VernacBaseVisitor;
import org.vernac.compiler.parser.VernacParser;

/** Qualifies bodies that the 0.8 grammar interpreted as implicit Java. */
final class JavaBodyMigration {
    record Change(String path, String originalSource, String migratedSource) { }

    record Preview(int filesScanned, List<Change> changes) {
        Preview {
            changes = List.copyOf(changes);
        }
    }

    Preview preview(List<Path> sourceRoots) throws IOException {
        var paths = new TreeSet<Path>();
        for (var root : sourceRoots) {
            var absolute = root.toAbsolutePath().normalize();
            if (!Files.isDirectory(absolute, LinkOption.NOFOLLOW_LINKS))
                throw new IOException("Vernac source root is not a directory: " + absolute);
            paths.addAll(VernacProjectLoader.sourceFiles(absolute));
        }
        var changes = new ArrayList<Change>();
        var diagnostics = new ArrayList<CompilerDiagnostic>();
        for (var path : paths) {
            String source = Files.readString(path);
            try {
                String migrated = rewrite(path.toString(), source);
                if (!source.equals(migrated))
                    changes.add(new Change(path.toString(), source, migrated));
            } catch (SemanticValidationException invalid) {
                diagnostics.addAll(invalid.diagnostics());
            }
        }
        if (!diagnostics.isEmpty()) throw new SemanticValidationException(diagnostics);
        return new Preview(paths.size(), changes);
    }

    String rewrite(String sourceName, String source) {
        var tree = new VernacSourceParser().parser(sourceName, source).compilationUnit();
        var insertions = new ArrayList<Integer>();
        new BodyVisitor(insertions).visit(tree);

        if (insertions.isEmpty()) return source;

        var migrated = new StringBuilder(source.length());
        int previousOffset = 0;
        int previousCodePointOffset = 0;
        for (int codePointOffset : insertions) {
            int offset = source.offsetByCodePoints(previousOffset, codePointOffset - previousCodePointOffset);
            migrated.append(source, previousOffset, offset);
            if (offset > 0 && !Character.isWhitespace(source.charAt(offset - 1))) migrated.append(' ');
            migrated.append("java ");
            previousOffset = offset;
            previousCodePointOffset = codePointOffset;
        }
        return migrated.append(source, previousOffset, source.length()).toString();
    }

    private static final class BodyVisitor extends VernacBaseVisitor<Void> {
        private final List<Integer> insertions;

        private BodyVisitor(List<Integer> insertions) {
            this.insertions = insertions;
        }

        @Override
        public Void visitBehaviorMethod(VernacParser.BehaviorMethodContext method) {
            qualify(method.javaLanguage, method.javaOpen);
            return null;
        }

        @Override
        public Void visitServiceMethod(VernacParser.ServiceMethodContext method) {
            qualify(method.javaLanguage, method.javaOpen);
            return null;
        }

        @Override
        public Void visitUsecaseBehaviorMember(VernacParser.UsecaseBehaviorMemberContext member) {
            qualify(member.javaLanguage, member.javaOpen);
            return member.behaviorMethod() == null ? null : visit(member.behaviorMethod());
        }

        private void qualify(Token language, Token openingBrace) {
            if (openingBrace != null && language == null) insertions.add(openingBrace.getStartIndex());
        }
    }
}
