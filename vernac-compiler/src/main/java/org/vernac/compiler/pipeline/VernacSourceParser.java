// Copyright 2026 Danny Reinhold
// SPDX-License-Identifier: Apache-2.0
package org.vernac.compiler.pipeline;

import org.antlr.v4.runtime.*;
import org.vernac.compiler.analyzer.CompilerDiagnostic;
import org.vernac.compiler.analyzer.SemanticValidationException;
import org.vernac.compiler.ast.AstBuilderVisitor;
import org.vernac.compiler.ast.CompilationUnitNode;
import org.vernac.compiler.ast.SourceLocation;
import org.vernac.compiler.parser.VernacLexer;
import org.vernac.compiler.parser.VernacParser;
import java.util.List;
import java.util.ArrayList;
import org.antlr.v4.runtime.tree.ParseTree;
import org.vernac.language.VernacNames;

/** Parses one named source without resolving imports or references. */
public final class VernacSourceParser {
    public CompilationUnitNode parse(String sourceName, String source) {
        var diagnostics = new ArrayList<CompilerDiagnostic>();
        var tree = parser(sourceName, source, diagnostics).compilationUnit();
        if (!diagnostics.isEmpty()) throw new SemanticValidationException(diagnostics);
        validateNames(sourceName, tree);
        return new AstBuilderVisitor(sourceName).visitCompilationUnit(tree);
    }

    VernacParser parser(String sourceName, String source) {
        return parser(sourceName, source, null);
    }

    private VernacParser parser(String sourceName, String source, List<CompilerDiagnostic> diagnostics) {
        var errors = new BaseErrorListener() {
            @Override
            public void syntaxError(Recognizer<?, ?> recognizer, Object offendingSymbol,
                                    int line, int column, String message, RecognitionException cause) {
                var diagnostic = syntaxDiagnostic(sourceName, offendingSymbol, line, column, message);
                if (diagnostics == null) throw new SemanticValidationException(List.of(diagnostic));
                if (diagnostics.stream().noneMatch(previous -> previous.location().line() == line)) diagnostics.add(diagnostic);
                if (diagnostics.size() >= 8) throw new SemanticValidationException(diagnostics);
            }
        };
        var lexer = new VernacLexer(CharStreams.fromString(source, sourceName));
        lexer.removeErrorListeners();
        lexer.addErrorListener(errors);
        var parser = new VernacParser(new CommonTokenStream(lexer));
        parser.removeErrorListeners();
        parser.addErrorListener(errors);
        return parser;
    }

    static CompilerDiagnostic syntaxDiagnostic(String sourceName, Object offendingSymbol, int line, int column, String message) {
        var location = new SourceLocation(sourceName, line, column + 1);
        SourceLocation end = null;
        String code = "vernac.syntax";
        if (offendingSymbol instanceof Token token && token.getType() != Token.EOF && token.getText() != null) {
            String text = token.getText();
            var lines = text.split("\n", -1);
            String last = lines[lines.length - 1];
            end = new SourceLocation(sourceName, line + lines.length - 1,
                    (lines.length == 1 ? column : 0) + last.codePointCount(0, last.length()) + 1);
            if (text.codePoints().anyMatch(VernacNames::isForbidden)) {
                code = "vernac.name.invalid";
                message = VernacNames.invalidNameMessage(text);
            } else if (text.equals("from")) {
                code = "vernac.name.reserved";
                message = "'from' is reserved here. Choose a different name, for example 'fromRole'.";
            }
        }
        return CompilerDiagnostic.error(code, location, end, "Syntax error: " + message);
    }

    void validateNames(String sourceName, ParseTree tree) {
        if (tree instanceof VernacParser.RawJavaBlockContext) return;
        if (tree instanceof VernacParser.TypeNameContext
                || tree instanceof VernacParser.VariableNameContext
                || tree instanceof VernacParser.MethodNameContext
                || tree instanceof VernacParser.QualifiedNameSegmentContext) {
            String name = tree.getText();
            // Primitive type keywords are valid in qualifiedNameSegment type contexts.
            // Keyword restrictions are checked by namespace/type/member semantic validation.
            if (name.codePoints().anyMatch(point -> !VernacNames.isPart(point))) {
                Token token = ((ParserRuleContext) tree).getStart();
                throw new SemanticValidationException(List.of(CompilerDiagnostic.error(
                        new SourceLocation(sourceName, token.getLine(), token.getCharPositionInLine() + 1),
                        VernacNames.invalidNameMessage(name))));
            }
        }
        // Enum names are tokens, not typeName/variableName rule contexts.
        if (tree instanceof VernacParser.EnumConstantContext constant
                && !VernacNames.isIdentifier(constant.name.getText())) {
            throw new SemanticValidationException(List.of(CompilerDiagnostic.error(
                    new SourceLocation(sourceName, constant.name.getStart().getLine(), constant.name.getStart().getCharPositionInLine() + 1),
                    VernacNames.invalidNameMessage(constant.name.getText()))));
        }
        for (int i = 0; i < tree.getChildCount(); i++) validateNames(sourceName, tree.getChild(i));
    }
}
