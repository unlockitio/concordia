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
 * no longer INCREMENTAL's job, so {@link #NONE} maintains what is already on the ledger or in the
 * journal and opens nothing new.
 *
 * <p>{@link #NEW} is what the demo compose topology sets explicitly, because the other two leave a
 * real gap between them. Under {@code none} a proposal raised AFTER the batches ran is never opened
 * unless someone re-runs a batch by hand; under {@code all} INCREMENTAL re-collects the entire old
 * catalogue, about 3500 requests per cycle, which is the exact cost batches exist to avoid.
 * {@code new} admits only what is genuinely new, measured against a durable admission boundary, so
 * the old catalogue still costs nothing.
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
     * Admit a source only when it is NEW: its number lies beyond the durable admission boundary
     * recorded with the INCREMENTAL lifecycle state. Known rows are maintained exactly as under
     * {@link #NONE}, so this is {@code none} plus a bounded opening duty.
     *
     * <p>The boundary is a PR-NUMBER high-water mark, chosen because it is the only "is this new?"
     * signal the LEDGER catalogue can answer before any GitHub request: the catalogue observation
     * carries {@code number} but no {@code created_at}. An old proposal is therefore declined for
     * ZERO requests, which a {@code created_at} boundary could not achieve, because that field
     * exists only in the per-PR {@code /pulls/<n>} response and reading it would cost one request
     * per old proposal per cycle.
     *
     * <p>What this deliberately does NOT cover: a proposal that already existed at the boundary but
     * was never covered by any batch is never opened by {@code new}. It is old by this measure, and
     * finishing the pre-existing catalogue is the batches' job. See the {@code INCREMENTAL after
     * batches} section of {@code demo/INTAKE.md}.
     */
    NEW,
    /**
     * Admit every eligible catalogued source, which is exactly what INCREMENTAL did before
     * batches. Retained so a deployment without batch runs keeps a single continuous opener.
     */
    ALL;

    public static final String VARIABLE = "INTAKE_INCREMENTAL_ADMIT";

    public String key() { return name().toLowerCase(Locale.ROOT); }

    /**
     * True when EVERY eligible catalogued source is admitted, with no narrowing at all.
     *
     * <p>Only {@link #ALL} answers true. {@link #NONE} and {@link #NEW} both narrow the inventories
     * before collection, which is what makes an un-admitted source cost zero evidence requests;
     * they differ only in how wide the narrowed set is.
     */
    public boolean admitsEveryEligibleSource() { return this == ALL; }

    /** True when admission is decided against the durable PR-number boundary. */
    public boolean admitsByBoundary() { return this == NEW; }

    /**
     * Reads the mode, defaulting to {@link #NONE}. An unset variable is the default; an empty or
     * unrecognized value is a configuration error rather than a silent fallback, so a typo can
     * never quietly change what opens.
     *
     * <p>The DEFAULT stays {@link #NONE} rather than following the demo compose topology to
     * {@link #NEW}. {@code new} needs a durable boundary, and a deployment that never set the
     * variable never recorded one, so defaulting to it would silently start admitting on an
     * inherited journal. The compose file sets {@code new} explicitly instead.
     */
    public static IntakeIncrementalAdmit configured(Map<String, String> environment) {
        String value = environment.get(VARIABLE);
        if (value == null) return NONE;
        return switch (value) {
            case "none" -> NONE;
            case "new" -> NEW;
            case "all" -> ALL;
            default -> throw new IllegalArgumentException(VARIABLE + " must be none, new or all, not "
                    + token(value) + "; unset means none");
        };
    }

    /** Bounded echo of rejected configuration; never reflects raw source content unescaped. */
    private static String token(String value) {
        String bounded = value.length() > 64 ? value.substring(0, 64) + "..." : value;
        return "'" + bounded.replaceAll("[^\\x20-\\x7e]", "?") + "'";
    }
}
