// SPDX-License-Identifier: Apache-2.0
package org.concordia.babycdf;

import java.util.Locale;
import java.util.Map;

/**
 * Whether a running INCREMENTAL cycle may admit NEW sources for opening.
 *
 * <p>Before batches existed, INCREMENTAL was the only continuous lifecycle, so it both maintained
 * existing rounds and opened every newly eligible catalogued source. That behaviour is retained
 * verbatim as {@link #ALL}. With bounded independent batches doing the opening, the opening half is
 * no longer INCREMENTAL's job, so {@link #NONE} is the default: INCREMENTAL maintains what is
 * already on the ledger or in the journal and opens nothing new.
 *
 * <p>This is an ADMISSION setting only. It never changes collection, the watermark selector, the
 * parent gate, proof requirements, vote registration or any failure handling: a source that is not
 * admitted is simply not enqueued for opening, and is reported as
 * {@code incremental_admit_disabled}.
 */
public enum IntakeIncrementalAdmit {
    /**
     * Admit no new source for opening. Rounds already known to the journal are still collected,
     * revalidated and drained, verdicts are still refreshed and delegated votes are still
     * registered. Opening new rounds is the batches' job.
     */
    NONE,
    /**
     * Admit every eligible catalogued source, which is exactly what INCREMENTAL did before
     * batches. Retained so a deployment without batch runs keeps a single continuous opener.
     */
    ALL;

    public static final String VARIABLE = "INTAKE_INCREMENTAL_ADMIT";

    public String key() { return name().toLowerCase(Locale.ROOT); }

    /** True when a cycle under this mode may enqueue a source that has no journal row yet. */
    public boolean admitsNew() { return this == ALL; }

    /**
     * Reads the mode, defaulting to {@link #NONE}. An unset variable is the default; an empty or
     * unrecognized value is a configuration error rather than a silent fallback, so a typo can
     * never quietly re-enable opening.
     */
    public static IntakeIncrementalAdmit configured(Map<String, String> environment) {
        String value = environment.get(VARIABLE);
        if (value == null) return NONE;
        return switch (value) {
            case "none" -> NONE;
            case "all" -> ALL;
            default -> throw new IllegalArgumentException(VARIABLE + " must be none or all, not "
                    + token(value) + "; unset means none");
        };
    }

    /** Bounded echo of rejected configuration; never reflects raw source content unescaped. */
    private static String token(String value) {
        String bounded = value.length() > 64 ? value.substring(0, 64) + "..." : value;
        return "'" + bounded.replaceAll("[^\\x20-\\x7e]", "?") + "'";
    }
}
