// Copyright 2026 Danny Reinhold
// SPDX-License-Identifier: Apache-2.0
package org.vernac.compiler.pipeline;

import org.vernac.compiler.analyzer.CompilerDiagnostic;
import org.vernac.compiler.ast.*;
import org.vernac.compiler.inbound.InboundResolver;
import org.vernac.compiler.inbound.ResolvedInbound;
import org.vernac.compiler.mapping.MappingResolver;
import org.vernac.compiler.mapping.ResolvedMapping.Field;
import org.vernac.compiler.mapping.ResolvedMapping.Kind;
import org.vernac.compiler.mapping.ResolvedMapping.Type;

import java.util.*;

/** Resolves presentation bindings and emits server-rendered templates. */
public final class WebViews {
    private final ResolvedProject project;
    private final List<CompilerDiagnostic> diagnostics;
    private final Map<String, String> templates = new LinkedHashMap<>();
    private final Map<String, WebViewNode> declared = new LinkedHashMap<>();
    private final Set<String> activeComponents = new HashSet<>();
    private int variableSequence;

    public WebViews(ResolvedProject project, List<CompilerDiagnostic> diagnostics) {
        this.project = project;
        this.diagnostics = diagnostics;
    }

    public Map<String, String> compile() {
        for (var source : project.project().sources()) {
            if (source.external()) continue;
            for (var definition : source.unit().definitions()) {
                if (definition instanceof WebViewNode view) {
                    var key = WebViewNode.template(source.unit().namespace(), view.name());
                    if (declared.putIfAbsent(key, view) != null)
                        error(view.location(), "Duplicate view or component " + view.name());
                }
            }
        }
        for (var source : project.project().sources()) {
            if (source.external()) continue;
            String namespace = source.unit().namespace();
            for (var definition : source.unit().definitions()) {
                if (!(definition instanceof WebViewNode view)) continue;
                var scope = project.scopes().get(source.path());
                if (scope == null) continue;
                String template = WebViewNode.template(namespace, view.name());
                if (declared.get(template) != view) continue;
                var bindings = project.inboundAdapters().entrySet().stream()
                        .flatMap(adapter -> adapter.getValue().endpoints().stream()
                                .filter(endpoint -> endpoint.source().view()
                                        .map(reply -> reply.generated() && reply.template().equals(template)).orElse(false))
                                .map(endpoint -> new Binding(adapter.getKey(), adapter.getValue(), endpoint)))
                        .toList();
                var projection = bindings.stream().filter(binding -> binding.endpoint().response() != null)
                        .findFirst().orElse(null);
                var mapping = new MappingResolver(project.project(), project.types(), diagnostics);
                if (projection == null) mapping.context(view.name(), namespace, scope, List.of(), namespace);
                else mapping.context(projection.adapter().name(), namespace, scope, projection.plan().schemas(),
                        namespace + ".adapter.inbound.http.dto");
                for (var binding : bindings) {
                    var endpoint = binding.endpoint();
                    if (endpoint.result() == null || endpoint.result().kind() != Kind.RESULT) continue;
                    var usecase = endpoint.dependency().usecase();
                    var fields = new ArrayList<Field>();
                    for (var field : usecase.resultFields()) {
                        var resolved = project.types().get(field.type());
                        if (resolved == null) continue;
                        var type = mapping.domain(resolved, field.location());
                        if (type != null) fields.add(new Field(field.name(), type, field.type().isOptional(), false));
                    }
                    var result = endpoint.result();
                    mapping.register(result, fields, result.identity(), usecase.name() + ".Result");
                }
                Map<String, Type> model = new HashMap<>();
                view.model().ifPresent(field -> {
                    if (reserved(field.name())) {
                        error(field.location(), "Reserved view model name " + field.name());
                        return;
                    }
                    Type type = mapping.resolveType(field.type());
                    if (type != null) model.put(field.name(), type);
                });
                if (view.component()) {
                    var componentScope = new HashMap<String, Expression>();
                    model.forEach((name, type) -> componentScope.put(name, new Expression(name, type)));
                    activeComponents.add(template);
                    elements(new StringBuilder(), view.elements(), namespace, mapping, componentScope, false, new SlotScope(null, null, Map.of(), new HashSet<>()));
                    activeComponents.remove(template);
                    continue;
                }
                for (var binding : bindings) {
                    var endpoint = binding.endpoint();
                    String name = endpoint.source().view().orElseThrow().modelName().orElse("");
                    Type expected = model.get(name);
                    Type actual = endpoint.response() == null ? endpoint.result() : endpoint.response().target();
                    if (view.model().isPresent()
                            ? expected == null || actual == null || !expected.identity().equals(actual.identity())
                                || !expected.javaType().equals(actual.javaType())
                            : actual != null || !name.isEmpty()) {
                        error(endpoint.source().location(), "Render model must match the name and type declared by view " + view.name());
                    }
                }
                var html = new StringBuilder("<!doctype html>\n<html xmlns:th=\"http://www.thymeleaf.org\"><head>")
                        .append("<meta charset=\"utf-8\"><meta name=\"viewport\" content=\"width=device-width, initial-scale=1\">")
                        .append("<title>").append(escape(view.title())).append("</title>");
                view.theme().ifPresent(theme -> {
                    if (!theme.matches("/[A-Za-z0-9/_-]+[.]css"))
                        error(view.location(), "A theme must be an application-local CSS resource.");
                    else html.append("<link rel=\"stylesheet\" th:href=\"@{").append(theme).append("}\">");
                });
                html.append("</head><body><main th:fragment=\"content\"");
                view.layout().ifPresent(layout -> html.append(" class=\"").append(escape(layout)).append('\"'));
                html.append(">\n").append("<p role=\"status\" th:if=\"${notice != null}\" th:text=\"${notice}\"></p>\n")
                        .append("<p role=\"alert\" th:if=\"${error != null}\" th:text=\"${error.message()}\"></p>\n");
                var viewScope = new HashMap<String, Expression>();
                model.forEach((name, type) -> viewScope.put(name, new Expression(name, type)));
                elements(html, view.elements(), namespace, mapping, viewScope, false, null);
                templates.put(template + ".html", html.append("</main></body></html>\n").toString());
            }
        }
        for (var source : project.project().sources()) for (var definition : source.unit().definitions()) {
            if (!(definition instanceof InboundHttpAdapterNode adapter) || source.external()) continue;
            adapter.errorView().ifPresent(name -> checkErrorView(name, adapter.location()));
            for (var rule : adapter.errorRules()) rule.view().flatMap(InboundHttpAdapterNode.ErrorView::template)
                    .ifPresent(name -> checkErrorView(name, rule.location()));
            for (var endpoint : adapter.endpoints()) {
                for (var rule : endpoint.errorRules()) rule.view().flatMap(InboundHttpAdapterNode.ErrorView::template)
                        .ifPresent(name -> checkErrorView(name, rule.location()));
                endpoint.view().ifPresent(reply -> {
                    if (!reply.generated()) return;
                    var view = declared.get(reply.template());
                    if (view == null || view.component())
                        error(endpoint.location(), "Unknown Vernac page view: " + reply.template());
                    else if (endpoint.dependency().isEmpty() && view.model().isPresent())
                        error(endpoint.location(), "A template-only endpoint cannot render a view with a model.");
                });
            }
        }
        return Map.copyOf(templates);
    }

    private void checkErrorView(String name, SourceLocation location) {
        if (!name.startsWith(WebViewNode.TEMPLATE_PREFIX)) return;
        var view = declared.get(name.endsWith(" :: content")
                ? name.substring(0, name.length() - " :: content".length()) : name);
        if (view == null || view.component() || view.model().isPresent())
            error(location, "An MVC error view requires a declared page without a model: " + name);
    }

    private record SlotScope(Map<String, Expression> caller, SlotScope outer,
                             Map<String, WebViewNode.Fill> fills, Set<String> seen) {}

    private void elements(StringBuilder html, List<WebViewNode.Element> elements, String namespace,
                          MappingResolver mapping, Map<String, Expression> model, boolean repeated, SlotScope slots) {
        for (var element : elements) {
            switch (element) {
                case WebViewNode.Group group -> {
                    if (!Set.of("header", "section", "aside", "footer", "div", "h1").contains(group.tag())) {
                        error(group.location(), "Unsupported view group element: " + group.tag());
                        continue;
                    }
                    html.append('<').append(group.tag()).append(style(Optional.of(group.style()))).append(">\n");
                    elements(html, group.body(), namespace, mapping, model, repeated, slots);
                    html.append("</").append(group.tag()).append(">\n");
                }
                case WebViewNode.Copy copy -> {
                    if (!Set.of("h1", "h2", "h3", "p", "span", "em", "strong").contains(copy.tag()))
                        error(copy.location(), "Unsupported view copy element: " + copy.tag());
                    else text(html, copy.text(), copy.tag(), Optional.of(copy.style()), model, mapping);
                }
                case WebViewNode.Count count -> {
                    var value = expression(count.path(), count.location(), model, mapping);
                    if (value == null) continue;
                    if (value.type().kind() != Kind.PAGE || value.type().pageTransport()
                            || value.type().pageKind() != TypeNode.PageKind.COUNTED_OFFSET) {
                        error(count.location(), "A view count requires a counted offset model.");
                        continue;
                    }
                    html.append("<span").append(style(Optional.of(count.style())))
                            .append(" th:text=\"${").append(value.java()).append(".totalElements()}\"></span>\n");
                }
                case WebViewNode.Text text -> text(html, text, text.heading() ? "h1" : "p", Optional.empty(), model, mapping);
                case WebViewNode.Repeat repeat -> {
                    var value = expression(repeat.path(), repeat.location(), model, mapping);
                    if (value == null) continue;
                    if (value.type().kind() != Kind.SEQUENCE && value.type().kind() != Kind.PAGE) {
                        error(repeat.location(), "A view list requires a value collection.");
                        continue;
                    }
                    if (model.containsKey(repeat.item()) || reserved(repeat.item())) {
                        error(repeat.location(), "Invalid or duplicate list variable " + repeat.item());
                        continue;
                    }
                    var scope = new HashMap<>(model);
                    String variable = "vernacViewItem" + ++variableSequence;
                    String collection = value.java() + (value.type().kind() == Kind.PAGE ? ".items()" : "");
                    scope.put(repeat.item(), new Expression(variable, value.type().element()));
                    html.append("<ul").append(style(repeat.style())).append("><li th:each=\"").append(variable).append(" : ${").append(collection)
                            .append("}\">\n");
                    elements(html, repeat.body(), namespace, mapping, scope, true, slots);
                    html.append("</li></ul>\n");
                    if (!repeat.empty().isEmpty()) {
                        html.append("<div th:if=\"${").append(collection).append(".isEmpty()}\">\n");
                        elements(html, repeat.empty(), namespace, mapping, model, repeated, slots);
                        html.append("</div>\n");
                    }
                }
                case WebViewNode.Include include -> {
                    var key = WebViewNode.template(namespace, include.component());
                    var component = declared.get(key);
                    var value = expression(include.argument(), include.location(), model, mapping);
                    if (component == null || !component.component()) {
                        error(include.location(), "Unknown view component " + include.component());
                    } else if (value != null && activeComponents.add(key)) {
                        var parameter = component.model().orElseThrow();
                        var type = mapping.resolveType(parameter.type());
                        if (type != null && type.javaType().equals(value.type().javaType())) {
                            var fills = new LinkedHashMap<String, WebViewNode.Fill>();
                            for (var fill : include.fills())
                                if (fills.putIfAbsent(fill.name(), fill) != null)
                                    error(fill.location(), "Duplicate slot fill " + fill.name());
                            var scope = new SlotScope(model, slots, fills, new HashSet<>());
                            elements(html, component.elements(), namespace, mapping, Map.of(parameter.name(), value), repeated, scope);
                            for (var fill : fills.values())
                                if (!scope.seen().contains(fill.name()))
                                    error(fill.location(), "Unknown component slot " + fill.name());
                        } else if (type != null)
                            error(include.location(), "Component argument does not match " + parameter.type().name());
                        activeComponents.remove(key);
                    } else if (value != null) {
                        error(include.location(), "Cyclic view component " + include.component());
                    }
                }
                case WebViewNode.Slot placeholder -> {
                    if (slots == null) {
                        error(placeholder.location(), "A slot belongs to a view component.");
                    } else if (!slots.seen().add(placeholder.name())) {
                        error(placeholder.location(), "Duplicate component slot " + placeholder.name());
                    } else {
                        var fill = slots.fills().get(placeholder.name());
                        if (fill != null)
                            elements(html, fill.body(), namespace, mapping, slots.caller(), repeated, slots.outer());
                        else if (placeholder.fallback().isPresent())
                            elements(html, placeholder.fallback().orElseThrow(), namespace, mapping, model, repeated, slots);
                        else if (slots.caller() != null)
                            error(placeholder.location(), "Missing required slot " + placeholder.name());
                    }
                }
                case WebViewNode.Conditional conditional -> {
                    var value = expression(conditional.path(), conditional.location(), model, mapping);
                    if (value == null) continue;
                    var symbol = value.type().symbol();
                    boolean hasConstant = symbol != null
                            && symbol.kind() == org.vernac.compiler.symbols.TypeSymbol.Kind.ENUM
                            && project.project().sources().stream()
                                    .filter(source -> source.unit().namespace().equals(symbol.identity().namespace()))
                                    .flatMap(source -> source.unit().valueObjects().stream())
                                    .filter(type -> type.name().equals(symbol.identity().name()))
                                    .flatMap(type -> type.enumConstants().stream())
                                    .anyMatch(constant -> constant.name().equals(conditional.constant()));
                    boolean valid = conditional.booleanCondition()
                            ? value.type().identity().equals("java.lang.Boolean") : hasConstant;
                    if (!valid) {
                        error(conditional.location(), conditional.booleanCondition()
                                ? "A true/false view condition requires a boolean field."
                                : "A view condition requires a declared enum constant.");
                        continue;
                    }
                    String predicate = value.java() + (conditional.booleanCondition()
                            ? " == " + conditional.constant() : ".name() == '" + conditional.constant() + "'");
                    html.append("<div th:if=\"${").append(predicate).append("}\">\n");
                    elements(html, conditional.body(), namespace, mapping, model, repeated, slots);
                    html.append("</div>\n");
                    if (!conditional.alternative().isEmpty()) {
                        html.append("<div th:unless=\"${").append(predicate).append("}\">\n");
                        elements(html, conditional.alternative(), namespace, mapping, model, repeated, slots);
                        html.append("</div>\n");
                    }
                }
                case WebViewNode.Pagination paging -> pagination(html, paging, namespace, model, mapping);
                case WebViewNode.Link link -> link(html, link, namespace, model, mapping);
                case WebViewNode.Form form -> form(html, form, namespace, model, mapping);
            }
        }
    }

    private void text(StringBuilder html, WebViewNode.Text text, String tag, Optional<String> style,
                      Map<String, Expression> model, MappingResolver mapping) {
        if (text.literal().isPresent()) {
            html.append('<').append(tag).append(style(style)).append('>').append(escape(text.literal().get()))
                    .append("</").append(tag).append(">\n");
        } else {
            var value = expression(text.path().orElseThrow(), text.location(), model, mapping);
            if (value != null && value.type().kind() != Kind.SCALAR) {
                var fields = mapping.fields(value.type());
                if (fields.size() == 1 && fields.getFirst().type().kind() == Kind.SCALAR
                        && !fields.getFirst().optional())
                    value = new Expression(value.java() + "." + fields.getFirst().name() + "()", fields.getFirst().type());
                else {
                    error(text.location(), "Text requires a scalar or a single-scalar value.");
                    value = null;
                }
            }
            if (value != null) html.append('<').append(tag).append(style(style)).append(" th:text=\"${").append(value.java())
                    .append("}\"></").append(tag).append(">\n");
        }
    }

    private static String style(Optional<String> style) {
        return style.map(value -> " class=\"" + escape(value) + "\"").orElse("");
    }

    private void pagination(StringBuilder html, WebViewNode.Pagination paging, String namespace,
                            Map<String, Expression> model, MappingResolver mapping) {
        var value = expression(paging.path(), paging.location(), model, mapping);
        if (value == null) return;
        if (value.type().kind() != Kind.PAGE || value.type().pageTransport()) {
            error(paging.location(), "Pagination requires a completed domain page.");
            return;
        }
        boolean cursor = value.type().pageKind() == TypeNode.PageKind.CURSOR;
        boolean counted = value.type().pageKind() == TypeNode.PageKind.COUNTED_OFFSET;
        var arguments = new LinkedHashMap<String, String>();
        String route = paging.route();
        String parameter = "page";
        if (paging.destination().isPresent()) {
            var target = paging.destination().orElseThrow();
            var adapter = localMvcAdapter(namespace, target.adapter());
            var endpoint = adapter == null ? null : adapter.endpoints().stream()
                    .filter(candidate -> candidate.name().equals(target.endpoint()) && candidate.verb().equals("GET"))
                    .findFirst().orElse(null);
            var query = endpoint == null ? null : endpoint.bindings().stream()
                    .filter(binding -> binding.kind().equals("query") && binding.name().equals(paging.pageBinding().orElseThrow()))
                    .findFirst().orElse(null);
            var types = cursor ? Set.of("String") : Set.of("int", "Integer", "long", "Long");
            if (query == null || query.sensitive() || query.repeated() || !types.contains(query.type().name())
                    || !query.externalName().matches("[A-Za-z_][A-Za-z0-9_-]*")) {
                error(paging.location(), "Pagination requires a named GET endpoint with a compatible query binding.");
                return;
            }
            parameter = query.externalName();
            route = InboundResolver.join(adapter.base(), endpoint.route());
            arguments.put(parameter, "");
            actionParameters(arguments, target.paths(), "path", endpoint, model, mapping);
            actionParameters(arguments, target.queries(), "query", endpoint, model, mapping);
            if (!staticRoute(route.replaceAll("\\{[A-Za-z_][A-Za-z0-9_]*}", "x"))
                    || endpoint.bindings().stream().anyMatch(binding -> !binding.repeated() && !binding.type().isOptional()
                        && binding.defaultValue().isEmpty()
                        && (!Set.of("path", "query").contains(binding.kind()) || !arguments.containsKey(binding.externalName())))) {
                error(paging.location(), "Pagination must supply every required path and query value.");
                return;
            }
        } else if (!counted || !staticRoute(route)) {
            error(paging.location(), "A static pagination route requires a counted offset page.");
            return;
        }
        html.append("<nav").append(style(paging.style())).append(" aria-label=\"Pages\"");
        if (cursor) {
            html.append(" th:if=\"${").append(value.java()).append(".nextCursor().isPresent()}\">");
            pagingLink(html, "next", "Next", route, arguments, parameter,
                    value.java() + ".nextCursor().orElseThrow().value()", "");
        } else {
            String page = value.java() + ".pageNumber().orElseThrow()";
            html.append(" th:if=\"${").append(value.java()).append(".pageNumber().isPresent()");
            if (counted) html.append(" and ").append(value.java()).append(".totalPages() > 1");
            html.append("}\">");
            pagingLink(html, "prev", "Previous", route, arguments, parameter, page + " - 1", page + " > 1");
            if (counted)
                html.append("<span th:text=\"${'Page ' + ").append(page).append(" + ' of ' + ")
                        .append(value.java()).append(".totalPages()}\"></span> ");
            pagingLink(html, "next", "Next", route, arguments, parameter, page + " + 1", value.java() + ".hasNext()");
        }
        html.append("</nav>\n");
    }

    private static void pagingLink(StringBuilder html, String rel, String label, String route,
                                   Map<String, String> arguments, String parameter, String position, String condition) {
        html.append("<a rel=\"").append(rel).append('"');
        if (!condition.isEmpty()) html.append(" th:if=\"${").append(condition).append("}\"");
        arguments.put(parameter, parameter + "=${" + position + "}");
        html.append(" th:href=\"@{").append(route);
        appendUrlParameters(html, arguments);
        html.append("}\">").append(label).append("</a> ");
    }

    private static boolean staticRoute(String route) {
        return route.matches("/[A-Za-z0-9/_-]*") && !route.contains("//");
    }

    private record Binding(InboundHttpAdapterNode adapter, ResolvedInbound plan, ResolvedInbound.Endpoint endpoint) {}

    private record Expression(String java, Type type) {}

    private Expression expression(String path, SourceLocation location, Map<String, Expression> model, MappingResolver mapping) {
        return expression(path, location, model, mapping, false);
    }

    private Expression expression(String path, SourceLocation location, Map<String, Expression> model,
                                  MappingResolver mapping, boolean optionalLeaf) {
        String[] parts = path.split("\\.");
        Expression binding = model.get(parts[0]);
        if (binding == null || reserved(parts[0])) {
            error(location, "Unknown view binding " + parts[0]);
            return null;
        }
        Type type = binding.type();
        var java = new StringBuilder(binding.java());
        for (int i = 1; i < parts.length; i++) {
            String name = parts[i];
            var field = mapping.fields(type).stream().filter(f -> f.name().equals(name)).findFirst().orElse(null);
            if (field == null || field.patch() || field.optional() && (!optionalLeaf || i != parts.length - 1)) {
                error(location, "View binding requires a declared, non-optional field: " + path);
                return null;
            }
            java.append('.').append(name).append("()");
            if (field.optional()) java.append(".orElse(null)");
            type = field.type();
        }
        return new Expression(java.toString(), type);
    }

    private InboundHttpAdapterNode localMvcAdapter(String namespace, String name) {
        return project.project().sources().stream()
                .filter(source -> source.unit().namespace().equals(namespace))
                .flatMap(source -> source.unit().definitions().stream())
                .filter(InboundHttpAdapterNode.class::isInstance)
                .map(InboundHttpAdapterNode.class::cast)
                .filter(candidate -> candidate.name().equals(name) && candidate.mvc())
                .findFirst().orElse(null);
    }

    private void link(StringBuilder html, WebViewNode.Link link, String namespace,
                      Map<String, Expression> model, MappingResolver mapping) {
        String route = link.route();
        Map<String, String> values = new LinkedHashMap<>();
        if (link.destination().isPresent()) {
            var destination = link.destination().orElseThrow();
            var adapter = localMvcAdapter(namespace, destination.adapter());
            var endpoint = adapter == null ? null : adapter.endpoints().stream()
                    .filter(e -> e.name().equals(destination.endpoint()) && e.verb().equals("GET"))
                    .findFirst().orElse(null);
            if (endpoint == null) {
                error(link.location(), "A named view link requires a local MVC GET endpoint.");
                return;
            }
            route = InboundResolver.join(adapter.base(), endpoint.route());
            actionParameters(values, destination.paths(), "path", endpoint, model, mapping);
            actionParameters(values, destination.queries(), "query", endpoint, model, mapping);
            if (!staticRoute(route.replaceAll("\\{[A-Za-z_][A-Za-z0-9_]*}", "x"))
                    || endpoint.bindings().stream().anyMatch(binding -> !binding.repeated()
                        && !binding.type().isOptional() && binding.defaultValue().isEmpty()
                        && (!Set.of("path", "query").contains(binding.kind()) || !values.containsKey(binding.externalName())))) {
                error(link.location(), "A named view link must supply every required path and query value.");
                return;
            }
        } else if (!staticRoute(route)) {
            error(link.location(), "A link requires a static application path.");
            return;
        }
        html.append("<a").append(style(link.style())).append(" th:href=\"@{").append(route);
        appendUrlParameters(html, values);
        html.append("}\">").append(escape(link.label())).append("</a>\n");
    }

    private static void appendUrlParameters(StringBuilder html, Map<String, String> values) {
        if (!values.isEmpty()) html.append('(').append(String.join(",", values.values())).append(')');
    }

    private void form(StringBuilder html, WebViewNode.Form form, String namespace,
                      Map<String, Expression> model, MappingResolver mapping) {
        var adapter = localMvcAdapter(namespace, form.adapter());
        if (adapter == null) {
            error(form.location(), "A form requires a local MVC adapter: " + form.adapter());
            return;
        }
        var endpoint = adapter.endpoints().stream().filter(e -> e.name().equals(form.endpoint())).findFirst().orElse(null);
        if (endpoint == null || !Set.of("GET", "POST").contains(endpoint.verb())) {
            error(form.location(), "A form requires an MVC GET or POST endpoint: " + form.endpoint());
            return;
        }
        boolean read = endpoint.verb().equals("GET");
        String controlGroup = read ? "query" : "form";
        String route = InboundResolver.join(adapter.base(), endpoint.route());
        if (!staticRoute(route.replaceAll("\\{[A-Za-z_][A-Za-z0-9_]*}", "x"))
                || endpoint.bindings().stream().anyMatch(b -> b.kind().equals("header")
                        && !b.type().isOptional() && b.defaultValue().isEmpty())
                || read && !form.queries().isEmpty()) {
            error(form.location(), "A form action requires a local route and self-contained request bindings.");
            return;
        }
        Map<String, String> pathValues = new LinkedHashMap<>();
        actionParameters(pathValues, form.paths(), "path", endpoint, model, mapping);
        actionParameters(pathValues, form.queries(), "query", endpoint, model, mapping);
        if (endpoint.bindings().stream().anyMatch(b -> (b.kind().equals("path")
                || !read && b.kind().equals("query") && !b.repeated() && !b.type().isOptional() && b.defaultValue().isEmpty())
                && !pathValues.containsKey(b.externalName()))) {
            error(form.location(), "The form must bind required path and action query parameters.");
            return;
        }
        if (!read && endpoint.bindings().stream().anyMatch(b -> b.kind().equals("form")
                && pathValues.containsKey(b.externalName()))) {
            error(form.location(), "Action parameters and submitted form fields must use distinct wire names.");
            return;
        }
        html.append("<form").append(style(form.style())).append(" method=\"")
                .append(read ? "get" : "post").append('"');
        if (endpoint.upload().isPresent()) html.append(" enctype=\"multipart/form-data\"");
        html.append(" th:action=\"@{").append(route);
        appendUrlParameters(html, pathValues);
        html.append("}\">\n");
        Set<String> fields = new HashSet<>();
        Set<String> buttonFields = new HashSet<>();
        boolean fileProvided = false;
        for (var control : form.controls()) {
            if (control.kind().equals("fileField")) {
                var part = control.field().orElseThrow();
                if (fileProvided || endpoint.upload().filter(upload -> upload.part().equals(part)).isEmpty()) {
                    error(control.location(), "File field must match the endpoint's single multipart file part.");
                    continue;
                }
                fileProvided = true;
                html.append("<label>").append(escape(control.label()))
                        .append("<input type=\"file\" name=\"").append(escape(part))
                        .append("\" required></label>\n");
                continue;
            }
            if (control.kind().equals("button")) {
                var binding = control.field().flatMap(field -> endpoint.bindings().stream()
                        .filter(b -> b.kind().equals(controlGroup) && b.name().equals(field)).findFirst()).orElse(null);
                if (control.submitValue().isPresent()) {
                    if (binding == null || binding.repeated() || binding.sensitive()
                            || !binding.externalName().matches("[A-Za-z_][A-Za-z0-9_-]*")) {
                        error(control.location(), "A submit button requires a non-sensitive scalar binding.");
                        continue;
                    }
                    try {
                        org.vernac.runtime.WireScalars.parse(binding.type().name(), control.submitValue().orElseThrow());
                    } catch (IllegalArgumentException invalid) {
                        error(control.location(), "Submit button value does not match the binding type.");
                        continue;
                    }
                    buttonFields.add(binding.name());
                }
                html.append("<button type=\"submit\"");
                if (binding != null)
                    html.append(" name=\"").append(binding.externalName()).append("\" value=\"")
                            .append(escape(control.submitValue().orElseThrow())).append('"');
                control.variant().ifPresent(v -> html.append(" class=\"").append(escape(v)).append("\""));
                html.append('>').append(escape(control.label())).append("</button>\n");
                continue;
            }
            String field = control.field().get();
            var binding = endpoint.bindings().stream().filter(b -> b.kind().equals(controlGroup) && b.name().equals(field)).findFirst().orElse(null);
            if (control.kind().equals("rows") && binding != null && binding.structured() && fields.add(field)) {
                var plan = project.inboundAdapters().get(adapter).endpoints().stream()
                        .filter(candidate -> candidate.source() == endpoint).findFirst().orElse(null);
                if (plan == null) return;
                rowControls(html, control, binding, plan.rows().get(field), adapter.name() + "." + endpoint.name(),
                        model, mapping);
                continue;
            }
            if (binding == null || binding.structured() || control.kind().equals("rows") || !fields.add(field) || !binding.externalName().matches("[A-Za-z_][A-Za-z0-9_-]*")) {
                error(control.location(), "Unknown, unsupported or duplicate form field: " + field);
                continue;
            }
            boolean fieldFeedback = controlGroup.equals("form") && endpoint.errorRules().stream()
                    .anyMatch(rule -> rule.view().filter(view -> view.reload().isPresent())
                            .filter(view -> rule.selector().equals("invalidrequest") || rule.selector().equals("validation")
                                    || view.fields().contains(field)).isPresent());
            if (!fieldFeedback) {
                formControl(html, control, binding, model, mapping, "");
                continue;
            }
            String feedbackId = "vernacFeedback" + ++variableSequence;
            String message = "vernacFieldErrors['" + adapter.name() + "." + endpoint.name() + "." + field + "']";
            String invalid = "vernacFieldErrors != null and " + message + " != null";
            html.append("<div th:with=\"").append(feedbackId).append("=${#ids.seq('")
                    .append(feedbackId).append("')}\">");
            String feedback = " th:aria-invalid=\"${" + invalid + " ? 'true' : null}\""
                    + " th:aria-describedby=\"${" + invalid + " ? " + feedbackId + " : null}\"";
            formControl(html, control, binding, model, mapping, feedback);
            html.append("<p th:if=\"${").append(invalid).append("}\" th:id=\"${").append(feedbackId)
                    .append("}\" th:text=\"${").append(message).append("}\"></p></div>\n");
        }
        if (endpoint.upload().isPresent() && !fileProvided)
            error(form.location(), "A multipart submission requires its declared fileField.");
        for (String field : buttonFields) {
            if (fields.contains(field))
                error(form.location(), "A submit binding cannot also be supplied by a form field: " + field);
        }
        for (var binding : endpoint.bindings()) {
            if (binding.kind().equals(controlGroup) && !binding.repeated() && !binding.type().isOptional()
                    && binding.defaultValue().isEmpty() && !fields.contains(binding.name())
                    && (!buttonFields.contains(binding.name()) || form.controls().stream()
                        .anyMatch(control -> control.kind().equals("button") && !control.field().filter(binding.name()::equals).isPresent())))
                error(form.location(), "Every submission must supply required field " + binding.name());
        }
        html.append("</form>\n");
    }

    private void actionParameters(Map<String, String> values, List<MappingAssignmentNode> parameters, String kind,
                                  InboundHttpAdapterNode.Endpoint endpoint, Map<String, Expression> model,
                                  MappingResolver mapping) {
        for (var assignment : parameters) {
            var binding = endpoint.bindings().stream()
                    .filter(b -> b.kind().equals(kind) && b.name().equals(assignment.target())).findFirst().orElse(null);
            if (binding == null || binding.sensitive() || binding.repeated() || values.containsKey(binding.externalName())
                    || !binding.externalName().matches("[A-Za-z_][A-Za-z0-9_-]*")) {
                error(assignment.location(), "Unknown, sensitive or duplicate form " + kind + " binding " + assignment.target());
                continue;
            }
            var value = expression(assignment.path().getFirst(), assignment.location(), model, mapping);
            var target = mapping.resolveType(new TypeNode(binding.type().location(), binding.type().name()));
            if (value == null || target == null) continue;
            if (!value.type().identity().equals(target.identity())) {
                error(assignment.location(), "Form " + kind + " value must match " + binding.type().name());
                continue;
            }
            values.put(binding.externalName(), binding.externalName() + "=${" + value.java() + "}");
        }
    }

    private void rowControls(StringBuilder html, WebViewNode.Control control, InboundHttpAdapterNode.Binding binding,
                             ResolvedInbound.FormRow row, String scope, Map<String, Expression> model, MappingResolver mapping) {
        if (row == null) return;
        var columns = new LinkedHashMap<String, WebViewNode.RowColumn>();
        for (var column : control.columns()) {
            if (columns.putIfAbsent(column.name(), column) != null)
                error(column.location(), "Duplicate row column: " + column.name());
        }
        if (!columns.keySet().equals(row.columns().stream().map(ResolvedInbound.FormColumn::name).collect(java.util.stream.Collectors.toSet()))) {
            error(control.location(), "Row editor fields must match the declared value object fields.");
            return;
        }
        String initial = null;
        if (control.initial().isPresent()) {
            var expression = expression(control.initial().orElseThrow(), control.location(), model, mapping);
            if (expression == null) return;
            if (expression.type().kind() != Kind.SEQUENCE
                    || !expression.type().element().identity().equals(row.valueType().identity())) {
                error(control.location(), "Initial rows require a collection of " + row.valueType().identity());
                return;
            }
            initial = expression.java() + (expression.type().symbol() == null ? "" : ".asList()");
        }

        String feedback = scope + "." + binding.name();
        String submitted = "vernacFormRows != null ? vernacFormRows['" + feedback + "'] : null";
        html.append("<fieldset data-vernac-rows=\"").append(binding.maximum())
                .append("\" th:with=\"vernacSubmitted=${").append(submitted).append("}\"><legend>")
                .append(escape(control.label())).append("</legend>");
        rowFeedback(html, "'" + feedback + "'", null);
        html.append("<div data-vernac-row-list>");
        html.append("<th:block th:if=\"${vernacSubmitted != null}\">");
        html.append("<div th:each=\"vernacRow : ${vernacSubmitted}\" th:attr=\"data-vernac-row=${vernacRow.key}\">");
        rowCells(html, row, columns, binding.externalName(), feedback, "vernacRow.key", true);
        html.append("</div></th:block>");
        if (initial != null) {
            html.append("<th:block th:if=\"${vernacSubmitted == null}\"><th:block th:each=\"vernacRow,vernacRowState : ${")
                    .append(initial).append("}\"><div th:attr=\"data-vernac-row=${vernacRowState.index}\">");
            rowCells(html, row, columns, binding.externalName(), feedback, "vernacRowState.index", false);
            html.append("</div></th:block></th:block>");
        }
        html.append("</div><template><div data-vernac-row=\"\">");
        rowCells(html, row, columns, binding.externalName(), feedback, null, false);
        html.append("</div></template><button type=\"button\" data-vernac-add-row>Add row</button></fieldset>");
        html.append(ROW_SCRIPT);
    }

    private void rowCells(StringBuilder html, ResolvedInbound.FormRow row, Map<String, WebViewNode.RowColumn> columns,
                          String prefix, String feedback, String index, boolean submitted) {
        String rowKey = "'" + feedback + "[' + " + index + " + ']'";
        if (submitted) rowFeedback(html, rowKey, null);
        for (var field : row.columns()) {
            String name = field.name();
            html.append("<label>").append(escape(columns.get(name).label())).append("<input type=\"text\"");
            if (index == null) {
                html.append(" data-vernac-name=\"").append(prefix).append("[#].").append(name).append('"');
            } else {
                html.append(" th:name=\"${'").append(prefix).append("[' + ").append(index)
                        .append(" + '].").append(name).append("'}\" th:value=\"${")
                        .append(submitted ? "vernacRow.value['" + name + "']" : initialRowCell(field)).append("}\"");
                if (submitted) html.append(" th:aria-invalid=\"${vernacFieldErrors != null and vernacFieldErrors[")
                        .append(rowKey).append(" + '.").append(name).append("'] != null ? 'true' : null}\"")
                        .append(" th:aria-describedby=\"${vernacFieldErrors != null and vernacFieldErrors[")
                        .append(rowKey).append(" + '.").append(name).append("'] != null ? '")
                        .append(prefix).append("-").append(name).append("-' + ").append(index).append(" : null}\"");
            }
            if (!field.leaf().optional() && field.optionalGroups().isEmpty()) html.append(" required");
            html.append(">");
            if (submitted) rowFeedback(html, rowKey + " + '." + name + "'", "'" + prefix + "-" + name + "-' + " + index);
            html.append("</label>");
        }
        html.append("<button type=\"button\" data-vernac-remove-row>Remove row</button>");
    }

    private String initialRowCell(ResolvedInbound.FormColumn column) {
        var access = new StringBuilder("vernacRow");
        for (var field : column.path()) {
            access.append("?.").append(field.name()).append("()");
            if (field.optional()) access.append("?.orElse(null)");
        }
        return access.toString();
    }

    private void rowFeedback(StringBuilder html, String key, String id) {
        html.append("<p th:if=\"${vernacFieldErrors != null and vernacFieldErrors[").append(key)
                .append("] != null}\" th:text=\"${vernacFieldErrors[").append(key).append("]}\"");
        if (id != null) html.append(" th:id=\"${").append(id).append("}\"");
        html.append("></p>");
    }

    private static final String ROW_SCRIPT = """
            <script>
            (() => {
              const editor = document.currentScript.previousElementSibling;
              const list = editor.querySelector('[data-vernac-row-list]');
              const add = editor.querySelector('[data-vernac-add-row]');
              const max = Number(editor.dataset.vernacRows);
              const update = () => { add.disabled = list.children.length >= max; };
              add.addEventListener('click', () => {
                const used = new Set(Array.from(list.children, row => Number(row.dataset.vernacRow)));
                let index = 0;
                while (used.has(index)) index++;
                if (index >= max) return;
                const row = editor.querySelector('template').content.firstElementChild.cloneNode(true);
                row.dataset.vernacRow = index;
                for (const control of row.querySelectorAll('[data-vernac-name]'))
                  control.name = control.dataset.vernacName.replace('#', index);
                const next = Array.from(list.children).find(item => Number(item.dataset.vernacRow) > index);
                list.insertBefore(row, next || null);
                row.querySelector('input').focus();
                update();
              });
              list.addEventListener('click', event => {
                if (!event.target.matches('[data-vernac-remove-row]')) return;
                event.target.closest('[data-vernac-row]').remove();
                update();
                add.focus();
              });
              editor.closest('form').addEventListener('submit', () => {
                Array.from(list.children).forEach((row, index) => {
                  for (const control of row.querySelectorAll('input[name]'))
                    control.name = control.name.replace(/\\[[0-9]+\\]/, '[' + index + ']');
                });
              });
              update();
            })();
            </script>
            """;

    private void formControl(StringBuilder html, WebViewNode.Control control, InboundHttpAdapterNode.Binding binding,
                             Map<String, Expression> model, MappingResolver mapping, String feedback) {
        String kind = control.kind();
        String wireType = binding.type().name();
        String name = binding.externalName();
        String label = escape(control.label());
        boolean multiple = kind.equals("multiSelect") || kind.equals("checkboxGroup");
        boolean required = !binding.repeated() && !binding.type().isOptional() && binding.defaultValue().isEmpty();
        if (binding.repeated() != multiple) {
            error(control.location(), "Repeated fields require multiSelect or checkboxGroup and vice versa.");
            return;
        }
        if (binding.sensitive() && (binding.kind().equals("query")
                || !kind.equals("textField") || control.initial().isPresent())) {
            error(control.location(), "Sensitive bindings require an unpopulated textField.");
            return;
        }
        if (kind.equals("checkbox") && (!(wireType.equals("boolean") || wireType.equals("Boolean"))
                || binding.defaultValue().filter("false"::equals).isEmpty())) {
            error(control.location(), "Checkboxes require a boolean form binding with default \"false\".");
            return;
        }
        if (kind.equals("textarea") && !wireType.equals("String")) {
            error(control.location(), "A textarea requires a String form binding.");
            return;
        }
        if (control.rows().isPresent() && !kind.equals("textarea")
                || control.inputType().isPresent() && !kind.equals("inputField")) {
            error(control.location(), "rows belongs to textarea and as belongs to inputField.");
            return;
        }
        var type = mapping.resolveType(new TypeNode(binding.type().location(), wireType));
        if (type == null) return;
        String fallback = binding.defaultValue().map(WebViews::literalExpression).orElse("null");
        if (control.initial().isPresent()) {
            var initial = expression(control.initial().orElseThrow(), control.location(), model, mapping, !multiple);
            if (initial == null) return;
            if (multiple && initial.type().kind() != Kind.SEQUENCE) {
                error(control.location(), "Initial values for a repeated control require a collection.");
                return;
            }
            Type valueType = multiple ? initial.type().element() : initial.type();
            String accessor = "";
            if (!valueType.identity().equals(type.identity())) {
                var fields = mapping.fields(valueType);
                if (fields.size() != 1 || fields.getFirst().optional()
                        || !fields.getFirst().type().identity().equals(type.identity())) {
                    error(control.location(), "Initial form values must match " + wireType);
                    return;
                }
                accessor = "." + fields.getFirst().name() + "()";
            }
            if (multiple) {
                String list = initial.java() + (initial.type().symbol() == null ? "" : ".asList()");
                fallback = list + ".![#this" + accessor + ".toString()]";
            } else if (accessor.isEmpty()) {
                fallback = "#strings.toString(" + initial.java() + ")";
            } else {
                fallback = "#strings.toString(" + initial.java() + "?" + accessor + ")";
            }
        }
        String key = binding.kind() + "." + binding.name();
        if (kind.equals("checkbox"))
            fallback = "(vernacFormFields != null and vernacFormFields.contains('" + key + "') ? 'false' : " + fallback + ")";
        String inputs = multiple ? "vernacFormSelections" : "inputs";
        String current = inputs + " != null and " + inputs + ".containsKey('" + key + "') ? "
                + inputs + "['" + key + "'] : " + fallback;
        if (multiple || kind.equals("selectField") || kind.equals("radioGroup")) {
            if (kind.equals("selectField") && binding.type().isOptional()
                    && !wireType.equals("String") && !binding.blankAbsent()) {
                error(control.location(), "An optional non-String select requires blank absent.");
                return;
            }
            choices(html, control, model, mapping, name, label, type, wireType, required,
                    binding.type().isOptional(), binding.blankAbsent(), multiple, current, feedback);
            return;
        }
        if (kind.equals("textarea")) {
            html.append("<label>").append(label).append("<textarea name=\"").append(name).append('"');
            html.append(feedback);
            numericAttribute(html, "rows", control.rows(), control.location());
            textAttributes(html, control);
            if (required) html.append(" required");
            html.append(" th:text=\"${").append(current).append("}\"></textarea></label>\n");
            return;
        }
        String inputType = switch (kind) {
            case "checkbox" -> "checkbox";
            case "hiddenField" -> "hidden";
            case "inputField" -> checkedInputType(control, wireType);
            default -> binding.sensitive() ? "password" : "text";
        };
        if (inputType == null) return;
        if (!kind.equals("hiddenField")) html.append("<label>").append(label);
        html.append("<input type=\"").append(inputType).append("\" name=\"").append(name).append('"');
        if (!kind.equals("hiddenField")) html.append(feedback);
        if (kind.equals("checkbox")) html.append(" value=\"true\" th:checked=\"${(").append(current).append(") == 'true'}\"");
        else if (!binding.sensitive()) html.append(" th:value=\"${").append(current).append("}\"");
        if (!kind.equals("hiddenField") && !kind.equals("checkbox")) {
            if (required) html.append(" required");
            if (inputType.equals("number") || inputType.equals("time") || inputType.equals("datetime-local"))
                html.append(" step=\"any\"");
            textAttributes(html, control);
        }
        html.append(kind.equals("hiddenField") ? ">\n" : "></label>\n");
    }

    private void textAttributes(StringBuilder html, WebViewNode.Control control) {
        control.placeholder().ifPresent(value -> html.append(" placeholder=\"").append(escape(value)).append('"'));
        numericAttribute(html, "maxlength", control.maxLength(), control.location());
    }

    private void numericAttribute(StringBuilder html, String attribute, Optional<String> value, SourceLocation location) {
        value.ifPresent(text -> {
            try {
                int number = Integer.parseInt(text);
                if (number < 1) throw new NumberFormatException();
                html.append(' ').append(attribute).append("=\"").append(number).append('"');
            } catch (NumberFormatException invalid) {
                error(location, attribute + " must be a positive integer.");
            }
        });
    }

    private String checkedInputType(WebViewNode.Control control, String wireType) {
        String kind = control.inputType().orElse("");
        var type = org.vernac.compiler.symbols.BuiltinTypes.find(wireType).orElse(null);
        boolean valid = switch (kind) {
            case "email", "tel", "url", "search" -> wireType.equals("String");
            case "number" -> type != null && (Number.class.isAssignableFrom(type)
                    || Set.of(byte.class, short.class, int.class, long.class, float.class, double.class).contains(type));
            case "date" -> wireType.equals("LocalDate");
            case "time" -> wireType.equals("LocalTime");
            case "dateTime" -> wireType.equals("LocalDateTime");
            default -> false;
        };
        if (!valid) {
            error(control.location(), "Unsupported inputField type " + kind + " for " + wireType);
            return null;
        }
        return kind.equals("dateTime") ? "datetime-local" : kind;
    }

    private void choices(StringBuilder html, WebViewNode.Control control, Map<String, Expression> model,
                         MappingResolver mapping, String name, String label, Type type, String wireType, boolean required, boolean optional, boolean blankAbsent, boolean multiple, String current, String feedback) {
        boolean group = control.kind().equals("radioGroup") || control.kind().equals("checkboxGroup");
        if (group) {
            html.append("<fieldset").append(feedback).append("><legend>").append(label).append("</legend>");
            if (blankAbsent) choice(html, name, true, false, false, "", "value=\"\"", "None", "",
                    current, "null or (" + current + ") == ''");
        } else {
            html.append("<label>").append(label).append("<select name=\"").append(name).append('"').append(feedback);
            if (required) html.append(" required");
            if (multiple) html.append(" multiple");
            html.append('>');
            if (!multiple && (required || optional)) {
                html.append("<option value=\"\"");
                if (required) html.append(" disabled");
                html.append(" th:selected=\"${(").append(current).append(") == null or (")
                        .append(current).append(") == ''}\">Choose…</option>");
            }
        }
        Set<String> seen = new HashSet<>();
        for (var option : control.options()) {
            if (option.value().isEmpty() || !seen.add(option.value())) {
                error(control.location(), "Choice values must be nonempty and unique.");
                continue;
            }
            try {
                org.vernac.runtime.WireScalars.parse(wireType, option.value());
            } catch (IllegalArgumentException invalid) {
                error(control.location(), "Option value does not match the form binding type.");
                continue;
            }
            choice(html, name, group, required, multiple, "", "value=\"" + escape(option.value()) + "\"",
                    escape(option.label()), "", current, literalExpression(option.value()));
        }
        control.dynamicOptions().ifPresent(options -> {
            var list = expression(options.collection(), control.location(), model, mapping);
            if (list == null) return;
            if (list.type().kind() != Kind.SEQUENCE) {
                error(control.location(), "Options require a typed collection.");
                return;
            }
            String item = "vernacViewItem" + ++variableSequence;
            var scope = Map.of("optionItem", new Expression(item, list.type().element()));
            var value = expression("optionItem." + options.value(), control.location(), scope, mapping);
            var text = expression("optionItem." + options.label(), control.location(), scope, mapping);
            if (value == null || text == null) return;
            if (!value.type().identity().equals(type.identity()) || !text.type().identity().equals("java.lang.String")) {
                error(control.location(), "Option values must match the binding type and labels must be String.");
                return;
            }
            if (group) html.append("<div th:each=\"").append(item).append(" : ${").append(list.java()).append("}\">");
            choice(html, name, group, required, multiple, group ? "" : " th:each=\"" + item + " : ${" + list.java() + "}\"",
                    "th:value=\"${" + value.java() + "}\"", "",
                    "th:text=\"${" + text.java() + "}\"", current, "#strings.toString(" + value.java() + ")");
            if (group) html.append("</div>");
        });
        html.append(group ? "</fieldset>\n" : "</select></label>\n");
    }

    private static void choice(StringBuilder html, String name, boolean group, boolean required, boolean multiple, String repeat,
                               String value, String text, String textAttribute, String current, String comparison) {
        if (group) html.append("<label><input type=\"").append(multiple ? "checkbox" : "radio")
                .append("\" name=\"").append(name).append('"');
        else html.append("<option").append(repeat);
        html.append(' ').append(value);
        if (group && required) html.append(" required");
        html.append(group ? " th:checked=\"${" : " th:selected=\"${");
        if (multiple) html.append("#lists.contains((").append(current).append(") ?: {}, ").append(comparison).append(')');
        else html.append('(').append(current).append(") == ").append(comparison);
        html.append("}\"");
        if (group) html.append("><span ").append(textAttribute).append('>').append(text).append("</span></label>");
        else html.append(' ').append(textAttribute).append('>').append(text).append("</option>");
    }

    private static String literalExpression(String value) {
        return "'" + escape(value.replace("'", "''")) + "'";
    }

    private static boolean reserved(String name) {
        return name.startsWith("__") || name.startsWith("vernacViewItem") || Set.of("notice", "error", "inputs", "class", "vernacFormSelections", "vernacFormFields", "vernacInvalidField", "vernacFieldErrors", "vernacFormRows").contains(name);
    }

    private static String escape(String text) {
        return text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;");
    }

    private void error(SourceLocation location, String message) {
        diagnostics.add(CompilerDiagnostic.error(location, message));
    }
}
