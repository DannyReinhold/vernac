// Copyright 2026 Danny Reinhold
// SPDX-License-Identifier: Apache-2.0
package org.vernac.compiler.ast;

import java.util.List;
import java.util.Optional;

public record WebViewNode(SourceLocation location, String name, Optional<FieldNode> model,
                          boolean component, String title, Optional<String> layout, Optional<String> theme, List<Element> elements) implements TopLevelDefinition {
    public static final String TEMPLATE_PREFIX = "vernac-generated/";

    public static String template(String namespace, String name) {
        return TEMPLATE_PREFIX + namespace.replace('.', '/') + "/" + name;
    }

    public sealed interface Element permits Text, Repeat, Form, Include, Conditional, Pagination, Link, Group, Copy, Count { SourceLocation location(); }
    public record Group(SourceLocation location, String tag, String style, List<Element> body) implements Element {}
    public record Copy(SourceLocation location, String tag, String style, Text text) implements Element {}
    public record Count(SourceLocation location, String path, String style) implements Element {}
    public record Include(SourceLocation location, String component, String argument) implements Element {}
    public record Text(SourceLocation location, boolean heading, Optional<String> literal,
                       Optional<String> path) implements Element {}
    public record Repeat(SourceLocation location, String path, String item, List<Element> body,
                         List<Element> empty, Optional<String> style) implements Element {}
    public record Form(SourceLocation location, String adapter, String endpoint,
                       List<MappingAssignmentNode> paths, List<MappingAssignmentNode> queries, List<Control> controls, Optional<String> style) implements Element {}
    public record Conditional(SourceLocation location, String path, String constant, List<Element> body) implements Element {}
    public record Pagination(SourceLocation location, String path, String route, Optional<String> style) implements Element {}
    public record Link(SourceLocation location, String label, String route, Optional<String> style) implements Element {}
    public record Option(String value, String label) {}
    public record Options(String collection, String value, String label) {}
    public record Control(SourceLocation location, String kind, Optional<String> field, String label,
                          Optional<String> variant, Optional<String> placeholder, Optional<String> maxLength,
                          Optional<String> inputType, Optional<String> rows, Optional<String> initial,
                          List<Option> options, Optional<Options> dynamicOptions) {}
}
