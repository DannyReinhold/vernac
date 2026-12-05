// Copyright 2026 Danny Reinhold
// SPDX-License-Identifier: Apache-2.0

package org.vernac.compiler.analyzer;

import org.vernac.compiler.ast.SourceLocation;
import com.fasterxml.jackson.annotation.JsonInclude;

public record CompilerDiagnostic(
        SourceLocation location,
        String message,
        Severity severity,
        String code,
        @JsonInclude(JsonInclude.Include.NON_NULL) SourceLocation end
) {
    public CompilerDiagnostic(SourceLocation location, String message, Severity severity) {
        this(location, message, severity, severity == Severity.ERROR ? "vernac.model.error" : "vernac.model.warning", null);
    }

    public static CompilerDiagnostic error(String code, SourceLocation location, SourceLocation end, String message) {
        return new CompilerDiagnostic(location, message, Severity.ERROR, code, end);
    }

    public static CompilerDiagnostic error(SourceLocation location, String message) {
        return new CompilerDiagnostic(location, message, Severity.ERROR);
    }

    public static CompilerDiagnostic warning(SourceLocation location, String message) {
        return new CompilerDiagnostic(location, message, Severity.WARNING);
    }

    @Override
    public String toString() {
        return "[" + severity + "] " + location + " - " + message + " [" + code + "]";
    }

    public enum Severity {
        ERROR,
        WARNING
    }
}