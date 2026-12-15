// SPDX-License-Identifier: Apache-2.0
package org.concordia.babycdf;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.ZoneOffset;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class OpeningIdentityTest {
    @TempDir Path root;
    @Test void independentJournalsAdoptSameCanonicalReceiptWithoutSecondSubmission() throws Exception {
        var fixture = new SourceOpenerQueueTest();
        var ready = fixture.ready(1);
        var binding = fixture.binding(ready);
        var ledger = new SourceOpenerQueueTest.Ledger();
        ledger.landed = true;
        Path first = Files.createDirectory(root.resolve("batch"));
        Path second = Files.createDirectory(root.resolve("all"));
        try (var queue = new SourceOpenerQueue(first.toRealPath(), ledger)) {
            queue.enqueue(ready, binding);
            assertEquals("opened", queue.tickScoped(java.util.Set.of(binding.roundId())));
        }
        try (var queue = new SourceOpenerQueue(second.toRealPath(), ledger)) {
            queue.enqueue(ready, binding);
            queue.tickScoped(java.util.Set.of(binding.roundId()));
            assertEquals(1, ledger.opens);
            assertTrue(ledger.proof(binding).isPresent());
        }
    }
}
