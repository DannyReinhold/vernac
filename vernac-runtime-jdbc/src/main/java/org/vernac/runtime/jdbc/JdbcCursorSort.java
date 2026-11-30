// Copyright 2026 Danny Reinhold
// SPDX-License-Identifier: Apache-2.0
package org.vernac.runtime.jdbc;

import java.util.List;
import java.util.Objects;
import org.jspecify.annotations.NullMarked;

/** Compiler-resolved ordering components; boundary equality follows SQL ordering, not domain equality. */
@NullMarked
public record JdbcCursorSort(String scalar, List<String> columns, boolean descending, List<ProjectedKey> projected) {
    public record ProjectedKey(String expression, String sqlType) {}

    public JdbcCursorSort(String scalar, List<String> columns, boolean descending) {
        this(scalar, columns, descending, List.of());
    }
    public JdbcCursorSort {
        Objects.requireNonNull(scalar); columns=List.copyOf(columns); projected = List.copyOf(projected);
        if (!projected.isEmpty() && projected.size() != columns.size())
            throw new IllegalArgumentException("Projected cursor keys must match their storage columns");
        if(columns.isEmpty()) throw new IllegalArgumentException("A cursor sort requires storage columns");
    }
    public List<String> orderedColumns() { return scalar.equals("BigDecimal") ? columns.subList(0,1) : columns; }
    public String sql() {
        if (projected.isEmpty()) return ScalarQuery.order(scalar, columns, descending);
        var expressions = projected.iterator();
        return ScalarQuery.order(scalar, columns, descending, ignored -> expressions.next().expression());
    }
}
