// SPDX-License-Identifier: Apache-2.0
package org.concordia.babycdf;

import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class LedgerOpeningSelectionTest {
    @Test void capturesOnlyOneObservedInventoryWithoutCheckpointOrWaitApi() throws Exception {
        var calls = new AtomicInteger();
        var first = new CatalogueGenerationView.Source(1, "cid", "a".repeat(64));
        var selected = LedgerOpeningSelection.capture(OpeningSelection.parse("proposals", "--all"), kind -> {
            assertEquals("proposals", kind);
            calls.incrementAndGet();
            return List.of(first);
        });
        assertEquals(List.of(first), selected);
        assertEquals(1, calls.get());
    }
}
