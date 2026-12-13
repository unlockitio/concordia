// SPDX-License-Identifier: Apache-2.0
package org.concordia.babycdf;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class WorkerRoleTest {
    @Test void rolesAreExplicitAndIndependentOfLifecycle() {
        for (WorkerRole role : WorkerRole.values()) {
            assertSame(role, WorkerRole.parse(role.command()));
            assertThrows(IllegalArgumentException.class, () -> WorkerRole.parse(role.command().toUpperCase()));
        }
        for (String invalid : new String[]{"", "full", "batch", "incremental", "opener", "legacy", "unknown"})
            assertThrows(IllegalArgumentException.class, () -> WorkerRole.parse(invalid));
        assertThrows(IllegalArgumentException.class, () -> WorkerRole.parse(null));
    }
}
