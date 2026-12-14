// SPDX-License-Identifier: Apache-2.0
package org.concordia.babycdf;

import org.junit.jupiter.api.Test;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.jupiter.api.Assertions.*;

class IndependentConsumerPollingTest {
    @Test void idleDoesNotEndWatchAndLaterRoundIsConsumed() throws Exception {
        var scans = new AtomicInteger();
        var consumed = new AtomicInteger();
        AgentPolling.run(1, () -> {
            if (scans.incrementAndGet() > 1) consumed.incrementAndGet();
        }, millis -> {
            if (scans.get() == 2) throw new InterruptedException();
        });
        assertTrue(Thread.interrupted());
        assertEquals(2, scans.get());
        assertEquals(1, consumed.get());
    }

    @Test void runOnceReturnsSuccessfullyWhenIdle() throws Exception {
        var scans = new AtomicInteger();
        AgentPolling.run(0, scans::incrementAndGet, millis -> fail("run-once must not sleep"));
        assertEquals(1, scans.get());
    }
}
