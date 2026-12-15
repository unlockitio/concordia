// SPDX-License-Identifier: Apache-2.0
package org.concordia.babycdf;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class OpeningSelectionTest {
    private static CatalogueGenerationView.Source source(long n) {
        return new CatalogueGenerationView.Source(n, "cid-" + n, "a".repeat(64));
    }
    @Test void allIsFiniteAndDoesNotIncludeLaterArrivals() {
        var observed = new ArrayList<>(List.of(source(1), source(3)));
        var selected = OpeningSelection.parse("proposals", "--all").select(observed);
        observed.add(source(51));
        assertEquals(List.of(source(1), source(3)), selected);
        assertThrows(UnsupportedOperationException.class, () -> selected.add(source(100)));
    }
    @Test void rangeUsesNumbersNotEligibleCounts() {
        var selected = OpeningSelection.parse("proposals", "--batch", "2", "--size", "50");
        assertEquals(List.of(source(51), source(100)), selected.select(List.of(source(1), source(3), source(50), source(51), source(100))));
    }
    @Test void milestonesRemainFiniteAndRejectPrRangeFlags() {
        assertEquals(List.of(source(540)), OpeningSelection.parse("milestones", "--all").select(List.of(source(540))));
        assertThrows(IllegalArgumentException.class, () -> OpeningSelection.parse("milestones", "--batch", "1", "--size", "50"));
    }
    @Test void invalidCombinationsAndRetiredLimitFail() {
        for (String[] flags : List.of(new String[]{}, new String[]{"--limit", "3"}, new String[]{"--all", "--size", "50"}, new String[]{"--batch", "1"}, new String[]{"--batch", "01", "--size", "50"}))
            assertThrows(IllegalArgumentException.class, () -> OpeningSelection.parse("proposals", flags));
        assertThrows(IllegalArgumentException.class, () -> OpeningSelection.parse("other", "--all"));
    }
    @Test void allBoundFailsExplicitlyRatherThanTruncating() {
        assertThrows(IllegalArgumentException.class, () -> OpeningSelection.parse("proposals", "--all").select(java.util.Collections.nCopies(10001, source(1))));
    }
}
