// Copyright 2026 Danny Reinhold
// SPDX-License-Identifier: Apache-2.0
package org.vernac.runtime.http.inbound;
import java.util.Map;

import org.jspecify.annotations.NullMarked;
import org.vernac.runtime.VernacTechnicalException;
/** Transport parsing failure; does not capture the supplied value. */
@NullMarked
public final class WireValueException extends VernacTechnicalException {
    private final Map<String, String> fieldErrors;

    public WireValueException(String type) {
        this(type, Map.of());
    }

    static WireValueException invalidInputs(Map<String, String> fieldErrors) {
        return new WireValueException("declared MVC inputs", fieldErrors);
    }

    private WireValueException(String type, Map<String, String> fieldErrors) {
        super("Invalid HTTP wire value for " + type);
        this.fieldErrors = Map.copyOf(fieldErrors);
    }

    public Map<String, String> fieldErrors() {
        return fieldErrors;
    }
}
