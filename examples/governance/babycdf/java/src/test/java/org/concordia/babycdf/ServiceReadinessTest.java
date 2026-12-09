package org.concordia.babycdf;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Path;
import static org.junit.jupiter.api.Assertions.*;

class ServiceReadinessTest {
    @TempDir Path journal;

    @Test void emptyCycleCompletesButFailedCycleDoesNot() throws Exception {
        var readiness = new ServiceReadiness(journal, "empty");
        assertThrows(java.io.IOException.class, () -> readiness.cycle(() -> { throw new java.io.IOException("unavailable"); }));
        assertThrows(java.io.IOException.class, readiness::requireCompleted);
        assertEquals(0, readiness.cycle(() -> 0));
        readiness.requireCompleted();
    }

    @Test void firstCycleIsRequiredIncludingAfterRestart() throws Exception {
        var readiness = new ServiceReadiness(journal, "roundless-ledger:governor:resolver");
        assertThrows(java.io.IOException.class, readiness::requireCompleted);
        readiness.complete();
        readiness.requireCompleted();
        new ServiceReadiness(journal, "roundless-ledger:governor:resolver").requireCompleted();
        assertThrows(java.io.IOException.class, new ServiceReadiness(journal, "other-ledger")::requireCompleted);
        readiness.reset();
        assertThrows(java.io.IOException.class, readiness::requireCompleted);
        readiness.complete();
        readiness.requireCompleted();
    }
}
