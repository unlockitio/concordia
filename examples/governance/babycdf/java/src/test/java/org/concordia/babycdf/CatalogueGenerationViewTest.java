// SPDX-License-Identifier: Apache-2.0
package org.concordia.babycdf;

import org.junit.jupiter.api.Test;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.jupiter.api.Assertions.*;

class CatalogueGenerationViewTest {
    private static CatalogueGenerationView.Checkpoint checkpoint(String cid, boolean progress) {
        return new CatalogueGenerationView.Checkpoint(cid, 1, "a".repeat(64), progress, true);
    }
    private static CatalogueGenerationView.Source source(long number) {
        return new CatalogueGenerationView.Source(number, "source-" + number, "b".repeat(64));
    }
    @Test void activeSweepWaitsWithoutReadingSources() throws Exception {
        var reader = new CatalogueGenerationView.Reader() {
            public CatalogueGenerationView.Checkpoint checkpoint() { return CatalogueGenerationViewTest.checkpoint("cp", true); }
            public CatalogueGenerationView.Page page(String token, int limit) { fail("partial generation read"); return null; }
        };
        assertTrue(CatalogueGenerationView.capture(reader, 2).isEmpty());
    }
    @Test void interleavingCheckpointChangeRefusesCapture() throws Exception {
        var reads = new AtomicInteger();
        var reader = new CatalogueGenerationView.Reader() {
            public CatalogueGenerationView.Checkpoint checkpoint() { return CatalogueGenerationViewTest.checkpoint("cp-" + reads.incrementAndGet(), false); }
            public CatalogueGenerationView.Page page(String token, int limit) { return new CatalogueGenerationView.Page(List.of(source(1)), ""); }
        };
        assertTrue(CatalogueGenerationView.capture(reader, 2).isEmpty());
    }
    @Test void boundedCaptureNeverPublishesPartialCohort() throws Exception {
        var calls = new AtomicInteger();
        var reader = new CatalogueGenerationView.Reader() {
            public CatalogueGenerationView.Checkpoint checkpoint() { return CatalogueGenerationViewTest.checkpoint("cp", false); }
            public CatalogueGenerationView.Page page(String token, int limit) {
                int next = calls.incrementAndGet();
                assertEquals(50, limit);
                return new CatalogueGenerationView.Page(List.of(source(next)), Integer.toString(next));
            }
        };
        assertTrue(CatalogueGenerationView.capture(reader, 3).isEmpty());
        assertEquals(3, calls.get());
    }
    @Test void verifiedCaptureIsOrderedAndHasIndependentPages() throws Exception {
        var reader = new CatalogueGenerationView.Reader() {
            public CatalogueGenerationView.Checkpoint checkpoint() { return CatalogueGenerationViewTest.checkpoint("cp", false); }
            public CatalogueGenerationView.Page page(String token, int limit) { return new CatalogueGenerationView.Page(List.of(source(3), source(1), source(2)), ""); }
        };
        var cohort = CatalogueGenerationView.capture(reader, 1).orElseThrow();
        assertEquals(List.of(source(1), source(2)), cohort.page(0, 2));
        assertEquals(List.of(source(3)), cohort.page(1, 2));
        assertEquals(List.of(source(1)), cohort.page(0, 1));
        assertTrue(cohort.page(3, 2).isEmpty());
        assertThrows(UnsupportedOperationException.class, () -> cohort.sources().clear());
    }
}
