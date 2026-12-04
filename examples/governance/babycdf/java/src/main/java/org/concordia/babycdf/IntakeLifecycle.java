// SPDX-License-Identifier: Apache-2.0
package org.concordia.babycdf;

import java.util.Map;

/** Lifecycle selection is independent of source discovery selection. */
public enum IntakeLifecycle {
    DEFAULT, FULL, INCREMENTAL;

    public static IntakeLifecycle configured(Map<String, String> environment) {
        String value = environment.get("INTAKE_LIFECYCLE");
        if (value == null) return DEFAULT;
        return switch (value) {
            case "full" -> FULL;
            case "incremental" -> INCREMENTAL;
            default -> throw new IllegalArgumentException("INTAKE_LIFECYCLE must be full or incremental (or unset for legacy behavior)");
        };
    }
}
