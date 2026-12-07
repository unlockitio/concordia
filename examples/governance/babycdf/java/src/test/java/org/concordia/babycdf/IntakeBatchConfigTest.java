// SPDX-License-Identifier: Apache-2.0
package org.concordia.babycdf;

import org.junit.jupiter.api.Test;
import java.util.HashMap;
import java.util.Map;
import static org.junit.jupiter.api.Assertions.*;

/** Env-var validation for the BATCH lifecycle: a bad kind or index must fail clearly. */
class IntakeBatchConfigTest {
    private static Map<String, String> env(String kind, String index, String size) {
        var values = new HashMap<String, String>();
        if (kind != null) values.put(IntakeBatchConfig.KIND, kind);
        if (index != null) values.put(IntakeBatchConfig.INDEX, index);
        if (size != null) values.put(IntakeBatchConfig.SIZE, size);
        return values;
    }

    @Test void batchIsASelectableLifecycle() {
        assertEquals(IntakeLifecycle.BATCH, IntakeLifecycle.configured(Map.of("INTAKE_LIFECYCLE", "batch")));
        // The existing selections are unchanged.
        assertEquals(IntakeLifecycle.FULL, IntakeLifecycle.configured(Map.of("INTAKE_LIFECYCLE", "full")));
        assertEquals(IntakeLifecycle.INCREMENTAL, IntakeLifecycle.configured(Map.of("INTAKE_LIFECYCLE", "incremental")));
        assertEquals(IntakeLifecycle.DEFAULT, IntakeLifecycle.configured(Map.of()));
        var invalid = assertThrows(IllegalArgumentException.class,
                () -> IntakeLifecycle.configured(Map.of("INTAKE_LIFECYCLE", "Batch")));
        assertTrue(invalid.getMessage().contains("full, incremental or batch"), invalid.getMessage());
    }

    @Test void defaultSizeIsFiftyAndKindMapsToTheInventoryToken() {
        var proposals = IntakeBatchConfig.configured(env("proposals", "1", null));
        assertEquals(IntakeBatchPartition.DEFAULT_BATCH_SIZE, proposals.size());
        assertEquals(50, proposals.size());
        assertEquals("proposal", proposals.inventoryKind());
        assertFalse(proposals.milestones());
        var milestones = IntakeBatchConfig.configured(env("milestones", "2", "10"));
        assertEquals("milestone", milestones.inventoryKind());
        assertTrue(milestones.milestones());
        assertEquals(10, milestones.size());
        assertEquals(2, milestones.index());
    }

    @Test void badKindNamesTheAcceptedValues() {
        var failure = assertThrows(IllegalArgumentException.class,
                () -> IntakeBatchConfig.configured(env("proposal", "1", null)));
        assertTrue(failure.getMessage().contains(IntakeBatchConfig.KIND), failure.getMessage());
        assertTrue(failure.getMessage().contains("proposals or milestones"), failure.getMessage());
        // The singular inventory token is deliberately NOT accepted as a kind.
        assertThrows(IllegalArgumentException.class, () -> IntakeBatchConfig.configured(env("milestone", "1", null)));
        assertThrows(IllegalArgumentException.class, () -> IntakeBatchConfig.configured(env("", "1", null)));
    }

    @Test void missingKindOrIndexIsRejected() {
        var noKind = assertThrows(IllegalArgumentException.class,
                () -> IntakeBatchConfig.configured(env(null, "1", null)));
        assertTrue(noKind.getMessage().contains(IntakeBatchConfig.KIND + " is required"), noKind.getMessage());
        var noIndex = assertThrows(IllegalArgumentException.class,
                () -> IntakeBatchConfig.configured(env("proposals", null, null)));
        assertTrue(noIndex.getMessage().contains(IntakeBatchConfig.INDEX + " is required"), noIndex.getMessage());
    }

    @Test void nonIntegerAndOutOfRangeValuesAreRejectedClearly() {
        var text = assertThrows(IllegalArgumentException.class,
                () -> IntakeBatchConfig.configured(env("proposals", "first", null)));
        assertTrue(text.getMessage().contains("must be an integer"), text.getMessage());
        for (String index : java.util.List.of("0", "-1"))
            assertTrue(assertThrows(IllegalArgumentException.class,
                    () -> IntakeBatchConfig.configured(env("proposals", index, null)))
                    .getMessage().contains("1-based"));
        var size = assertThrows(IllegalArgumentException.class,
                () -> IntakeBatchConfig.configured(env("proposals", "1", "1001")));
        assertTrue(size.getMessage().contains("1..1000"), size.getMessage());
        assertThrows(IllegalArgumentException.class, () -> IntakeBatchConfig.configured(env("proposals", "1", "0")));
        // The upper bound itself is accepted.
        assertEquals(1000, IntakeBatchConfig.configured(env("proposals", "1", "1000")).size());
    }

    @Test void onlyTheCanonicalSpellingOfTheIndexIsAccepted() {
        // INTAKE_BATCH_INDEX reaches a Docker volume name
        // (babycdf-live_intake-batch-<kind>-<index>-journal in intake-batch.yaml), so " 1", "01"
        // and "+1" would select chunk 1 while naming a DIFFERENT journal volume. A direct compose
        // run could then reach a second journal for the same chunk and the exclusive opener lock
        // would not be shared. Only the canonical spelling is accepted.
        for (String index : java.util.List.of(" 1", "1 ", " 1 ", "01", "001", "+1", "\t1", "1\n")) {
            var failure = assertThrows(IllegalArgumentException.class,
                    () -> IntakeBatchConfig.configured(env("proposals", index, null)),
                    "non-canonical index must be refused: " + index);
            assertTrue(failure.getMessage().contains(IntakeBatchConfig.INDEX), failure.getMessage());
            assertTrue(failure.getMessage().contains("canonical form"), failure.getMessage());
        }
        // The canonical spellings still work, including multi-digit ones.
        assertEquals(1, IntakeBatchConfig.configured(env("proposals", "1", null)).index());
        assertEquals(10, IntakeBatchConfig.configured(env("proposals", "10", null)).index());
        assertEquals(37, IntakeBatchConfig.configured(env("proposals", "37", null)).index());
        // A canonical zero or negative is still reported as a RANGE fault, not a spelling fault, so
        // the existing 1-based message is preserved.
        for (String index : java.util.List.of("0", "-1"))
            assertTrue(assertThrows(IllegalArgumentException.class,
                    () -> IntakeBatchConfig.configured(env("proposals", index, null)))
                    .getMessage().contains("1-based"), index);
    }

    @Test void theSizeFollowsTheSameCanonicalRule() {
        // The size does NOT reach a volume name; only the index does. It shares the one parsing
        // helper, so it is held to the same rule deliberately: one spelling per configuration
        // value, and " 50" can never silently mean 50 in a place a reader compares strings.
        for (String size : java.util.List.of(" 50", "50 ", "050", "+50"))
            assertTrue(assertThrows(IllegalArgumentException.class,
                    () -> IntakeBatchConfig.configured(env("proposals", "1", size)))
                    .getMessage().contains("canonical form"), size);
        assertEquals(50, IntakeBatchConfig.configured(env("proposals", "1", "50")).size());
        assertEquals(1000, IntakeBatchConfig.configured(env("proposals", "1", "1000")).size());
        // A canonical out-of-range size keeps its range message.
        assertTrue(assertThrows(IllegalArgumentException.class,
                () -> IntakeBatchConfig.configured(env("proposals", "1", "1001")))
                .getMessage().contains("1..1000"));
    }

    @Test void rejectedValuesAreEchoedBoundedAndWithoutControlCharacters() {
        var injected = assertThrows(IllegalArgumentException.class,
                () -> IntakeBatchConfig.configured(env("proposals\n injected=1", "1", null)));
        assertEquals(1, injected.getMessage().lines().count(), injected.getMessage());
        assertFalse(injected.getMessage().contains("\n"));
        var long_ = assertThrows(IllegalArgumentException.class,
                () -> IntakeBatchConfig.configured(env("x".repeat(500), "1", null)));
        assertTrue(long_.getMessage().length() < 200, "echo must stay bounded: " + long_.getMessage().length());
    }
}
