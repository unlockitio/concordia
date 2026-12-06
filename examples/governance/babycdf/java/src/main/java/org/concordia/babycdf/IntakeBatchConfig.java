// SPDX-License-Identifier: Apache-2.0
package org.concordia.babycdf;

import java.util.Map;
import java.util.Set;

/**
 * Explicit BATCH selection read from the environment: which catalogue kind to partition, which
 * 1-based chunk to process, and how large a chunk is.
 *
 * <p>Validation is deliberately eager and separate from the ledger read, so a typo fails before any
 * adapter is opened and before any GitHub or ledger request is issued. The index cannot be fully
 * validated here, because the number of batches depends on the catalogue; {@link
 * IntakeBatchPartition#batch(int)} reports the valid range once the inventory is known.
 */
public record IntakeBatchConfig(String kind, int index, int size) {
    public static final String KIND = "INTAKE_BATCH_KIND";
    public static final String INDEX = "INTAKE_BATCH_INDEX";
    public static final String SIZE = "INTAKE_BATCH_SIZE";
    /** The two catalogue kinds the opener inventories; mirrors SourceOpenerLedger.inventory. */
    public static final Set<String> KINDS = Set.of("proposals", "milestones");

    public IntakeBatchConfig {
        if (!KINDS.contains(kind))
            throw new IllegalArgumentException(KIND + " must be proposals or milestones, not " + token(kind));
        if (index < 1) throw new IllegalArgumentException(INDEX + " must be a 1-based batch index, not " + index);
        if (size < 1 || size > IntakeBatchPartition.MAX_BATCH_SIZE)
            throw new IllegalArgumentException(SIZE + " must be 1.." + IntakeBatchPartition.MAX_BATCH_SIZE
                    + ", not " + size);
    }

    /** The inventory kind token {@code SourceOpenerLedger.inventory} expects (singular). */
    public String inventoryKind() { return kind.equals("proposals") ? "proposal" : "milestone"; }
    public boolean milestones() { return kind.equals("milestones"); }

    public static IntakeBatchConfig configured(Map<String, String> environment) {
        String kind = environment.get(KIND);
        if (kind == null)
            throw new IllegalArgumentException(KIND + " is required for INTAKE_LIFECYCLE=batch"
                    + " and must be proposals or milestones");
        String rawIndex = environment.get(INDEX);
        if (rawIndex == null)
            throw new IllegalArgumentException(INDEX + " is required for INTAKE_LIFECYCLE=batch"
                    + " and must be a 1-based batch index");
        return new IntakeBatchConfig(kind, integer(INDEX, rawIndex),
                environment.get(SIZE) == null ? IntakeBatchPartition.DEFAULT_BATCH_SIZE
                        : integer(SIZE, environment.get(SIZE)));
    }

    private static int integer(String name, String value) {
        try { return Integer.parseInt(value.strip()); }
        catch (NumberFormatException invalid) {
            throw new IllegalArgumentException(name + " must be an integer, not " + token(value));
        }
    }

    /** Bounded echo of rejected configuration: never reflects raw source content unescaped. */
    private static String token(String value) {
        if (value == null) return "(unset)";
        String bounded = value.length() > 64 ? value.substring(0, 64) + "..." : value;
        return "'" + bounded.replaceAll("[^\\x20-\\x7e]", "?") + "'";
    }
}
