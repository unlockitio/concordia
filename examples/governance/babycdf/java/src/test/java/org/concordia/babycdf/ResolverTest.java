// SPDX-License-Identifier: Apache-2.0
package org.concordia.babycdf;

import org.junit.jupiter.api.Test;
import java.time.Instant;
import static org.junit.jupiter.api.Assertions.*;

class ResolverTest {
    @Test void onlyThreePrimaryYesPermitEarlyResolution() {
        var deadline = Instant.parse("2026-12-01T00:00:00Z");
        for (int yes = 0; yes <= 5; yes++) {
            assertEquals(yes >= 3, Resolver.ready(yes, deadline.minusSeconds(1), deadline));
            assertTrue(Resolver.ready(yes, deadline, deadline));
        }
        assertThrows(IllegalArgumentException.class, () -> Resolver.ready(6, deadline, deadline));
    }
}
