// Copyright 2026 Danny Reinhold
// SPDX-License-Identifier: Apache-2.0
package org.vernac.runtime;

/** A submitted edit was based on an earlier aggregate version. */
@org.jspecify.annotations.NullMarked
public final class StaleAggregateVersionException extends VernacTechnicalException {
    public StaleAggregateVersionException() {
        super("The aggregate was changed after it was read.");
    }
}
