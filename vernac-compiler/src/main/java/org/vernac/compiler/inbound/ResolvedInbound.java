// Copyright 2026 Danny Reinhold
// SPDX-License-Identifier: Apache-2.0
package org.vernac.compiler.inbound;
import java.util.List;
import java.util.Map;
import org.vernac.compiler.ast.*;
import org.vernac.compiler.dto.ResolvedSchema;
import org.vernac.compiler.mapping.ResolvedMapping;
import org.vernac.compiler.symbols.TypeSymbol;

/** Closed transport/application invocation plan; generation performs no type lookup. */
public record ResolvedInbound(List<ResolvedSchema> schemas, List<ResolvedMapping> mappings,
        List<Dependency> dependencies, List<Endpoint> endpoints) {
    public record Dependency(FieldNode field, TypeSymbol symbol, UseCaseNode usecase) { }
    public record Endpoint(InboundHttpAdapterNode.Endpoint source, Dependency dependency,
            List<Argument> arguments, ResolvedMapping.Type result, ResolvedMapping response,
            Redirect redirect, Map<String, FormRow> rows) {
        public Endpoint { rows = Map.copyOf(rows); }
    }
    public record FormRow(ResolvedMapping.Type valueType, List<ResolvedMapping.Field> fields) {
        public FormRow { fields = List.copyOf(fields); }
    }
    public record Redirect(String path, boolean htmx, List<RedirectArgument> arguments, Choice choice) {
        public Redirect(String path, boolean htmx, List<RedirectArgument> arguments) {
            this(path, htmx, arguments, null);
        }
        public boolean usesArguments() {
            return !arguments.isEmpty() || choice != null && choice.fallback().usesArguments();
        }
        public Redirect { arguments = List.copyOf(arguments); }
    }
    public record Choice(String binding, String value, String defaultValue, Redirect fallback) { }
    public record RedirectArgument(String name, boolean query, ResolvedMapping.Path source,
                                   ResolvedMapping.Conversion conversion) { }
    public record Argument(FieldNode target, ResolvedMapping.Path source, ResolvedMapping.Conversion conversion) { }
}
