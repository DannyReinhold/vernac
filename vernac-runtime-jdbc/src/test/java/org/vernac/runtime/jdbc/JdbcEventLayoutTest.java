// Copyright 2026 Danny Reinhold
// SPDX-License-Identifier: Apache-2.0
package org.vernac.runtime.jdbc;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.vernac.runtime.VernacTechnicalException;

class JdbcEventLayoutTest {
    @Test
    void reportsMissingEventTableAlongsideIncompatibleOriginColumnsAndRls() {
        var jdbc = catalog(Map.of("existing_event", List.of(
                column(false, false, "@tenantId", "text", true))));
        var failure = assertThrows(VernacTechnicalException.class, () -> JdbcEventLayout.verify(jdbc,
                List.of(table("missing_event"), table("existing_event")), true));

        assertTrue(failure.getMessage().contains("missing_event: missing table"));
        assertTrue(failure.getMessage().contains("existing_event: expected enabled and forced row-level security"));
        assertTrue(failure.getMessage().contains("existing_event.\"@tenantId\": expected uuid nullable, observed text NOT NULL"));
        assertTrue(failure.getMessage().contains("existing_event.\"@scopeKey\": missing column, expected text NOT NULL"));
    }

    @Test
    void reportsDeliveryRlsAndMissingTenantColumnAndAcceptsCompatibleMetadata() {
        String table = JdbcEventStore.DELIVERY_TABLE;
        var bad = catalog(Map.of(table, List.of(Map.of("kind", "r", "rls", true, "forced", false))));
        var failure = assertThrows(VernacTechnicalException.class, () -> JdbcEventDeliveryLayout.verify(bad));
        assertTrue(failure.getMessage().contains(table + ": expected row-level security"));
        assertTrue(failure.getMessage().contains(table + ".\"tenantId\": missing column"));

        var compatible = catalog(Map.of(table, List.of(column(false, false, "tenantId", "uuid", false))));
        assertDoesNotThrow(() -> JdbcEventDeliveryLayout.verify(compatible));
    }

    @Test
    void rejectsNewOriginColumnsInLegacyLayoutAndRedactsCatalogFailures() {
        var jdbc = catalog(Map.of("event", List.of(column(true, true, "@tenantId", "uuid", false))));
        var failure = assertThrows(VernacTechnicalException.class,
                () -> JdbcEventLayout.verify(jdbc, List.of(table("event")), false));
        assertTrue(failure.getMessage().contains("unexpected column for the legacy event layout"));

        var inaccessible = new NamedParameterJdbcTemplate(new DriverManagerDataSource()) {
            @Override
            public List<Map<String, Object>> queryForList(String sql, Map<String, ?> parameters) {
                throw new DataAccessResourceFailureException("private connection detail");
            }
        };
        var unavailable = assertThrows(VernacTechnicalException.class, () -> JdbcEventDeliveryLayout.verify(inaccessible));
        assertTrue(unavailable.getMessage().contains("PostgreSQL catalog could not be read"));
        assertFalse(unavailable.getMessage().contains("private connection detail"));
        assertNull(unavailable.getCause());
    }

    private static JdbcMapping.Table table(String name) {
        return new JdbcMapping.Table(name, "", 0, List.of(), List.of(), false);
    }

    private static Map<String, Object> column(boolean rls, boolean forced, String name, String type, boolean required) {
        return Map.of("kind", "r", "rls", rls, "forced", forced, "name", name, "type", type, "required", required);
    }

    private static NamedParameterJdbcTemplate catalog(Map<String, List<Map<String, Object>>> rows) {
        return new NamedParameterJdbcTemplate(new DriverManagerDataSource()) {
            @Override
            public List<Map<String, Object>> queryForList(String sql, Map<String, ?> parameters) {
                return rows.getOrDefault(parameters.get("table"), List.of());
            }
        };
    }
}
