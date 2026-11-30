// Copyright 2026 Danny Reinhold
// SPDX-License-Identifier: Apache-2.0
package org.vernac.compiler.inbound;
import java.util.ArrayList;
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
            Redirect redirect, Map<String, FormRow> rows, Upload upload) {
        public Endpoint { rows = Map.copyOf(rows); }
    }
    public record Upload(Dependency reservation, List<Argument> arguments) {
        public Upload { arguments = List.copyOf(arguments); }
    }
    public record FormRow(ResolvedMapping.Type valueType, List<ResolvedMapping.Field> fields,
                          Map<String, FormRow> groups) {
        public FormRow {
            fields = List.copyOf(fields);
            groups = Map.copyOf(groups);
        }

        public List<FormColumn> columns() {
            var columns = new ArrayList<FormColumn>();
            for (var field : fields) {
                var group = groups.get(field.name());
                if (group == null) columns.add(new FormColumn(List.of(field)));
                else for (var child : group.columns()) {
                    var path = new ArrayList<ResolvedMapping.Field>();
                    path.add(field);
                    path.addAll(child.path());
                    columns.add(new FormColumn(path));
                }
            }
            return List.copyOf(columns);
        }
    }

    public record FormColumn(List<ResolvedMapping.Field> path) {
        public FormColumn { path = List.copyOf(path); }
        public ResolvedMapping.Field leaf() { return path.getLast(); }
        public String name() {
            return path.stream().map(ResolvedMapping.Field::name).collect(java.util.stream.Collectors.joining("."));
        }
        public List<String> optionalGroups() {
            var groups = new ArrayList<String>();
            String prefix = "";
            for (var step : path.subList(0, path.size() - 1)) {
                prefix = prefix.isEmpty() ? step.name() : prefix + "." + step.name();
                if (step.optional()) groups.add(prefix);
            }
            return List.copyOf(groups);
        }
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
