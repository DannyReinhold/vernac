// Copyright 2026 Danny Reinhold
// SPDX-License-Identifier: Apache-2.0
package org.vernac.runtime.http.inbound;

import jakarta.servlet.http.HttpServletRequest;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;
import org.vernac.runtime.DomainValidationException;

import java.util.*;
import java.util.function.Function;
import java.util.regex.Pattern;

/** Bounded indexed form input. A row is identified by its submitted index. */
@NullMarked
public final class MvcFormRows {
    public record Column(String name, String type, boolean optional, List<String> optionalGroups) {
        public Column { optionalGroups = List.copyOf(optionalGroups); }
        public Column(String name, String type, boolean optional) { this(name, type, optional, List.of()); }
    }

    public record Row(Map<String, Object> values) {
        public Object required(String name) { return Objects.requireNonNull(values.get(name)); }
        public @Nullable Object optional(String name) { return values.get(name); }
        public boolean hasGroup(String name) {
            return values.keySet().stream().anyMatch(path -> path.startsWith(name + "."));
        }
    }

    private final Map<Integer, Map<String, String>> submitted;
    private final SortedMap<Integer, Row> parsed;
    private final Map<String, String> errors;

    private MvcFormRows(Map<Integer, Map<String, String>> submitted, SortedMap<Integer, Row> parsed,
                        Map<String, String> errors) {
        this.submitted = Collections.unmodifiableMap(new TreeMap<>(submitted));
        this.parsed = Collections.unmodifiableSortedMap(new TreeMap<>(parsed));
        this.errors = Map.copyOf(errors);
    }

    static MvcFormRows capture(HttpServletRequest request, MvcInputs.Binding binding) {
        String prefix = binding.externalName();
        var key = Pattern.compile(Pattern.quote(prefix) + "\\[(0|[1-9][0-9]{0,2})]\\.([A-Za-z_][A-Za-z0-9_]*(?:\\.[A-Za-z_][A-Za-z0-9_]*)*)");
        var columns = new LinkedHashMap<String, Column>();
        for (var column : binding.columns()) columns.put(column.name(), column);
        var submitted = new TreeMap<Integer, Map<String, String>>();
        var errors = new LinkedHashMap<String, String>();
        for (var entry : request.getParameterMap().entrySet()) {
            String name = entry.getKey();
            if (!name.equals(prefix) && !name.startsWith(prefix + "[")) continue;
            var match = key.matcher(name);
            if (!match.matches() || Integer.parseInt(match.group(1)) >= binding.maximum()
                    || !columns.containsKey(match.group(2))) {
                errors.put("", "Use the declared form fields and row limit.");
                continue;
            }
            int index = Integer.parseInt(match.group(1));
            String column = match.group(2);
            var row = submitted.computeIfAbsent(index, ignored -> new LinkedHashMap<>());
            if (entry.getValue().length == 1) row.put(column, entry.getValue()[0]);
            else errors.put("[" + index + "]." + column, "Submit only one value.");
        }

        var values = new TreeMap<Integer, Row>();
        submitted.replaceAll((index, fields) -> {
            var parsed = new LinkedHashMap<String, Object>();
            var activeGroups = new HashSet<String>();
            fields.forEach((name, value) -> {
                if (!value.isBlank()) activeGroups.addAll(columns.get(name).optionalGroups());
            });
            for (var column : columns.values()) {
                String location = "[" + index + "]." + column.name();
                if (errors.containsKey(location) || !activeGroups.containsAll(column.optionalGroups())) continue;
                String value = fields.get(column.name());
                if (column.optional() && (value == null || value.isBlank())) continue;
                if (!column.optionalGroups().isEmpty() && value != null && value.isBlank()) value = null;
                try {
                    if (value == null) throw new WireValueException(column.type());
                    parsed.put(column.name(), WireValues.parse(column.type(), value));
                } catch (WireValueException invalid) {
                    errors.put(location, "Enter a valid value.");
                }
            }
            values.put(index, new Row(Map.copyOf(parsed)));
            return Map.copyOf(fields);
        });
        return new MvcFormRows(submitted, values, errors);
    }

    Map<Integer, Map<String, String>> submitted() { return submitted; }

    public <T> List<T> construct(String fieldScope, Function<Row, T> constructor) {
        var feedback = new LinkedHashMap<String, String>();
        errors.forEach((field, message) -> feedback.put(fieldScope + field, message));
        if (!feedback.isEmpty()) throw WireValueException.invalidInputs(feedback);
        var result = new ArrayList<T>();
        parsed.forEach((index, row) -> {
            try {
                result.add(constructor.apply(row));
            } catch (DomainValidationException invalid) {
                feedback.put(fieldScope + "[" + index + "]", "The row does not meet the value requirements.");
            }
        });
        if (!feedback.isEmpty()) throw new MvcInputs.RejectedFormValues(feedback);
        return List.copyOf(result);
    }
}
