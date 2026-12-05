// Copyright 2026 Danny Reinhold
// SPDX-License-Identifier: Apache-2.0
package org.vernac.runtime.jdbc;

import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

/** Control-plane metadata must be upgraded before a new producer or worker writes jobs. */
final class JdbcEventDeliveryLayout {
    private JdbcEventDeliveryLayout() {}

    static void verify(NamedParameterJdbcTemplate jdbc) {
        JdbcEventLayout.verifyDelivery(jdbc, JdbcEventStore.DELIVERY_TABLE);
    }
}
