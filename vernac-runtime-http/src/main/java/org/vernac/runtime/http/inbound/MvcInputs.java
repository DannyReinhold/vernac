// Copyright 2026 Danny Reinhold
// SPDX-License-Identifier: Apache-2.0
package org.vernac.runtime.http.inbound;

import jakarta.servlet.http.HttpServletRequest;

import org.jspecify.annotations.*;
import org.vernac.runtime.DomainValidationException;
import org.springframework.web.servlet.HandlerMapping;

import java.util.*;
import java.util.function.Supplier;

/** Declared input values only. Never exposes the servlet request, headers or sensitive fields. */
@NullMarked
public final class MvcInputs {
    public record Binding(String kind, String name, String externalName, boolean sensitive,
                          boolean blankAbsent, int maximum, List<MvcFormRows.Column> columns, String rowScope) {
        public Binding { columns = List.copyOf(columns); }
        public Binding(String kind, String name, String externalName, boolean sensitive,
                       boolean blankAbsent, int maximum) {
            this(kind, name, externalName, sensitive, blankAbsent, maximum, List.of(), "");
        }
        public Binding(String kind, String name, String externalName, boolean sensitive) {
            this(kind, name, externalName, sensitive, false, 0);
        }
    }

    private final Map<String, String> values;
    private final Map<String, String> publicValues;
    private final Map<String, List<String>> repeated;
    private final Map<String, List<String>> publicSelections;
    private final Set<String> duplicates;
    private final Set<String> excessive;
    private final Set<String> publicFields;
    private final Map<String, MvcFormRows> formRows;

    private MvcInputs(
            Map<String, String> values, Map<String, String> publicValues,
            Map<String, List<String>> repeated, Map<String, List<String>> publicSelections,
            Set<String> duplicates, Set<String> excessive, Set<String> publicFields, Map<String, MvcFormRows> formRows) {
        this.values = Map.copyOf(values);
        this.publicValues = Map.copyOf(publicValues);
        this.repeated = Map.copyOf(repeated);
        this.publicSelections = Map.copyOf(publicSelections);
        this.duplicates = Set.copyOf(duplicates);
        this.excessive = Set.copyOf(excessive);
        this.publicFields = Set.copyOf(publicFields);
        this.formRows = Map.copyOf(formRows);
    }

    public static MvcInputs empty() {
        return new MvcInputs(Map.of(), Map.of(), Map.of(), Map.of(), Set.of(), Set.of(), Set.of(), Map.of());
    }

    public static MvcInputs capture(HttpServletRequest request, List<Binding> bindings) {
        Map<String, String> values = new LinkedHashMap<>(), publicValues = new LinkedHashMap<>();
        Map<String, List<String>> repeated = new LinkedHashMap<>(), publicSelections = new LinkedHashMap<>();
        Set<String> duplicates = new HashSet<>(), excessive = new HashSet<>(), publicFields = new HashSet<>();
        var rows = new LinkedHashMap<String, MvcFormRows>();
        Object paths = request.getAttribute(HandlerMapping.URI_TEMPLATE_VARIABLES_ATTRIBUTE);
        for (var binding : bindings) {
            if (!binding.columns().isEmpty()) {
                rows.put(binding.rowScope(), MvcFormRows.capture(request, binding));
                continue;
            }
            List<String> candidates;
            if (binding.kind().equals("path")) {
                Object value =
                        paths instanceof Map<?, ?> map ? map.get(binding.externalName()) : null;
                candidates = value instanceof String text ? List.of(text) : List.of();
            } else if (binding.kind().equals("header")) {
                candidates = Collections.list(request.getHeaders(binding.externalName()));
            } else {
                var parameters = request.getParameterValues(binding.externalName());
                candidates = parameters == null ? List.of() : Arrays.asList(parameters);
            }
            String key = normalize(binding.kind() + "." + binding.externalName());
            if (binding.maximum() > 0) {
                if (candidates.size() > binding.maximum()) excessive.add(key);
                else {
                    var selection = List.copyOf(candidates);
                    repeated.put(key, selection);
                    if (!binding.sensitive()) publicSelections.put(binding.kind() + "." + binding.name(), selection);
                }
                continue;
            }
            if (candidates.size() > 1) {
                duplicates.add(normalize(binding.kind() + "." + binding.externalName()));
                continue;
            }
            if (!binding.sensitive() && !binding.kind().equals("header"))
                publicFields.add(binding.kind() + "." + binding.name());
            if (candidates.isEmpty()) continue;
            String value = candidates.getFirst();
            if (!binding.blankAbsent() || !value.isBlank())
                values.put(normalize(binding.kind() + "." + binding.externalName()), value);
            if (!binding.sensitive() && !binding.kind().equals("header"))
                publicValues.put(binding.kind() + "." + binding.name(), value);
        }
        return new MvcInputs(values, publicValues, repeated, publicSelections, duplicates, excessive, publicFields, rows);
    }

    /** A page loader validates only its declared inputs, never the failed form's other fields. */
    public MvcInputs forLoader(List<Binding> bindings) {
        Map<String, String> selected = new LinkedHashMap<>();
        Map<String, List<String>> selectedRepeated = new LinkedHashMap<>();
        Set<String> duplicateKeys = new HashSet<>(), excessiveKeys = new HashSet<>();
        for (var binding : bindings) {
            String key = normalize(binding.kind() + "." + binding.externalName());
            String value = values.get(normalize(key));
            if (value != null) selected.put(key, value);
            if (duplicates.contains(key)) duplicateKeys.add(key);
            if (excessive.contains(key)) excessiveKeys.add(key);
            var selection = repeated.get(key);
            if (selection != null) {
                if (binding.maximum() > 0 && selection.size() <= binding.maximum()) selectedRepeated.put(key, selection);
                else excessiveKeys.add(key);
            }
        }
        return new MvcInputs(selected, Map.of(), selectedRepeated, Map.of(), duplicateKeys, excessiveKeys, Set.of(), Map.of());
    }

    /** Collect independent binding failures before a generated endpoint invokes its usecase. */
    public Validation validation() {
        return new Validation();
    }

    public final class Validation {
        private final Map<String, String> fieldErrors = new LinkedHashMap<>();
        private boolean invalid;

        private Validation() {}

        public <T> @Nullable T read(
                String key, @Nullable String field, Supplier<T> binding) {
            String normalized = normalize(key);
            if (duplicates.contains(normalized)) {
                reject(field, "Submit only one value.");
            } else if (excessive.contains(normalized)) {
                reject(field, "Choose fewer values.");
            } else {
                try {
                    return binding.get();
                } catch (WireValueException error) {
                    reject(field, "Enter a valid value.");
                }
            }
            return null;
        }

        private void reject(@Nullable String field, String message) {
            invalid = true;
            if (field != null) fieldErrors.put(field, message);
        }

        public void check() {
            if (invalid) throw WireValueException.invalidInputs(fieldErrors);
        }
    }

    public static final class DomainInputs {
        private final Map<String, String> fieldErrors = new LinkedHashMap<>();

        public <T extends @Nullable Object> @Nullable T read(String field, Supplier<T> conversion) {
            try {
                return conversion.get();
            } catch (DomainValidationException error) {
                fieldErrors.put(field, "The value does not meet the field requirements.");
                return null;
            }
        }

        public void check() {
            if (!fieldErrors.isEmpty()) throw new RejectedFormValues(fieldErrors);
        }
    }

    static final class RejectedFormValues extends DomainValidationException {
        private final Map<String, String> fieldErrors;

        RejectedFormValues(Map<String, String> fieldErrors) {
            super("Invalid declared MVC form values");
            this.fieldErrors = Map.copyOf(fieldErrors);
        }

        Map<String, String> fieldErrors() {
            return fieldErrors;
        }
    }

    public void check() {
        if (!duplicates.isEmpty()) throw new WireValueException("duplicate scalar input");
        if (!excessive.isEmpty()) throw new WireValueException("too many repeated inputs");
    }

    public String required(String key, @Nullable String defaultValue) {
        String value = values.get(normalize(key));
        if (value != null) return value;
        if (defaultValue != null) return defaultValue;
        throw new WireValueException("required input " + key);
    }

    public Optional<String> optional(String key) {
        return Optional.ofNullable(values.get(normalize(key)));
    }

    public List<String> repeated(String key) {
        return repeated.getOrDefault(normalize(key), List.of());
    }

    public Map<String, List<String>> publicSelections() {
        return publicSelections;
    }

    public Set<String> publicFields() {
        return publicFields;
    }

    public Exception mapRowRejection(Exception error, Map<String, String> formBindings) {
        if (!(error instanceof org.vernac.runtime.NativeValidation.RowRejection rejected)) return error;
        String scope = formBindings.get(rejected.parameter());
        if (scope == null) return error;
        var rows = formRows.get(scope);
        if (rows == null) return error;
        var indices = List.copyOf(rows.submitted().keySet());
        var keys = new ArrayList<String>();
        for (int position : rejected.positions()) {
            if (position < 0 || position >= indices.size()) return error;
            keys.add(scope + "[" + indices.get(position) + "]");
        }
        return new RejectedRows(keys);
    }

    static final class RejectedRows extends DomainValidationException {
        private final List<String> keys;

        private RejectedRows(List<String> keys) {
            super("One or more submitted rows were rejected.");
            this.keys = List.copyOf(keys);
        }

        List<String> keys() { return keys; }
    }

    public MvcFormRows rows(String binding) {
        return Objects.requireNonNull(formRows.get(binding));
    }

    public Map<String, Map<Integer, Map<String, String>>> publicRows() {
        var rows = new LinkedHashMap<String, Map<Integer, Map<String, String>>>();
        formRows.forEach((name, values) -> rows.put(name, values.submitted()));
        return Map.copyOf(rows);
    }

    private static String normalize(String key) {
        return key.startsWith("header.")
                ? "header." + key.substring(7).toLowerCase(Locale.ROOT)
                : key;
    }

    public Map<String, String> publicValues() {
        return publicValues;
    }

    @Override
    public String toString() {
        return "MvcInputs[declared=" + values.size() + ", duplicate=" + duplicates.size() + "]";
    }
}
