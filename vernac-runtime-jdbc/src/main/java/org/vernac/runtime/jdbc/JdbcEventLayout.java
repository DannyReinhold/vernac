// Copyright 2026 Danny Reinhold
// SPDX-License-Identifier: Apache-2.0
package org.vernac.runtime.jdbc;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.vernac.runtime.VernacTechnicalException;

/** Reject mismatched old/new storage artifacts before payload SQL, even for an owner connection. */
final class JdbcEventLayout {
    private JdbcEventLayout() {}

    private record Column(String name, String type, boolean required) {
        String definition() { return type + (required ? " NOT NULL" : " nullable"); }
    }

    private static final List<Column> ORIGIN = List.of(
            new Column("@tenantId", "uuid", false), new Column("@scopeKey", "text", true));

    static void verify(NamedParameterJdbcTemplate jdbc, List<JdbcMapping.Table> tables, boolean originSchema) {
        var problems = new ArrayList<String>();
        for (var table : tables)
            inspect(jdbc, table.name(), ORIGIN, originSchema, originSchema, problems);
        reject(problems);
    }

    static void verifyDelivery(NamedParameterJdbcTemplate jdbc, String table) {
        var problems = new ArrayList<String>();
        inspect(jdbc, table, List.of(new Column("tenantId", "uuid", false)), true, false, problems);
        reject(problems);
    }

    private static void inspect(NamedParameterJdbcTemplate jdbc, String table, List<Column> columns,
                                boolean expectColumns, boolean expectForcedRls, List<String> problems) {
        List<Map<String, Object>> rows;
        try {
            rows = jdbc.queryForList("""
                    SELECT c.relkind::text AS kind, c.relrowsecurity AS rls, c.relforcerowsecurity AS forced,
                           a.attname AS name, format_type(a.atttypid, a.atttypmod) AS type,
                           a.attnotnull AS required
                    FROM pg_class c LEFT JOIN pg_attribute a ON a.attrelid=c.oid AND NOT a.attisdropped
                        AND a.attname IN (:columns) AND a.attnum>0
                    WHERE c.oid=to_regclass(:table)
                    """, Map.of("table", table, "columns", columns.stream().map(Column::name).toList()));
        } catch (DataAccessException unavailable) {
            problems.add(table + ": PostgreSQL catalog could not be read");
            return;
        }

        if (rows.isEmpty()) {
            problems.add(table + ": missing table");
            return;
        }
        var relation = rows.getFirst();
        if (!"r".equals(relation.get("kind"))) {
            problems.add(table + ": expected an ordinary PostgreSQL table");
            return;
        }
        boolean rls = Boolean.TRUE.equals(relation.get("rls"));
        boolean forced = Boolean.TRUE.equals(relation.get("forced"));
        if (expectForcedRls && (!rls || !forced))
            problems.add(table + ": expected enabled and forced row-level security (RLS)");
        if (expectColumns && !expectForcedRls && (rls || forced))
            problems.add(table + ": expected row-level security (RLS) disabled and not forced");
        for (var column : columns) {
            var match = rows.stream().filter(row -> column.name().equals(row.get("name"))).findFirst();
            String label = table + ".\"" + column.name() + "\"";
            if (!expectColumns) {
                if (match.isPresent()) problems.add(label + ": unexpected column for the legacy event layout");
            } else if (match.isEmpty()) {
                problems.add(label + ": missing column, expected " + column.definition());
            } else {
                var row = match.get();
                var observed = new Column(column.name(), (String) row.get("type"), Boolean.TRUE.equals(row.get("required")));
                if (!column.equals(observed))
                    problems.add(label + ": expected " + column.definition() + ", observed " + observed.definition());
            }
        }
    }

    private static void reject(List<String> problems) {
        if (!problems.isEmpty())
            throw new VernacTechnicalException("Event storage schema capability mismatch: "
                    + String.join("; ", problems)
                    + ". Check database access, rebuild the application/modules and apply the reviewed event migrations.");
    }
}
