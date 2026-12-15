// SPDX-License-Identifier: Apache-2.0
package org.concordia.babycdf;

import org.junit.jupiter.api.Test;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;

class ProposalRangeTest {
    private static CatalogueGenerationView.Source source(long number) {
        return new CatalogueGenerationView.Source(number, "cid-" + number, "a".repeat(64));
    }

    @Test void sparseRangesDoNotFillGaps() {
        var observed = List.of(source(1), source(3), source(50), source(51), source(100));
        assertEquals(List.of(source(1), source(3), source(50)), ProposalRange.batch("1", "50").select(observed));
        assertEquals(List.of(source(51), source(100)), ProposalRange.batch("2", "50").select(observed));
        assertTrue(ProposalRange.batch("3", "50").select(observed).isEmpty());
        assertEquals(List.of(source(100)), ProposalRange.batch("2", "50").select(List.of(source(100))));
    }

    @Test void rejectsNoncanonicalNonpositiveAndOverflowValues() {
        for (String value : List.of("", "0", "00", "01", "-1", "+1", " 1", "1 ", "1.0", "9223372036854775808")) {
            assertThrows(IllegalArgumentException.class, () -> ProposalRange.batch(value, "50"));
            assertThrows(IllegalArgumentException.class, () -> ProposalRange.batch("1", value));
        }
        assertThrows(IllegalArgumentException.class, () -> ProposalRange.batch("184467440737095517", "50"));
        assertEquals(new ProposalRange(Long.MAX_VALUE, Long.MAX_VALUE), ProposalRange.batch(Long.toString(Long.MAX_VALUE), "1"));
    }
}
