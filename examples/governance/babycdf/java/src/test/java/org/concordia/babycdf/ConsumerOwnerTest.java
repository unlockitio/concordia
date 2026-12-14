// SPDX-License-Identifier: Apache-2.0
package org.concordia.babycdf;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Path;
import java.io.IOException;
import static org.junit.jupiter.api.Assertions.*;

class ConsumerOwnerTest {
    @TempDir Path root;
    @Test void rolesAreIndependentAndRestartReleasesOwnership() throws Exception {
        try (var importer = new ConsumerOwner(root, WorkerRole.VOTE_IMPORTER);
             var attestor = new ConsumerOwner(root, WorkerRole.HISTORICAL_ATTESTOR)) {
            assertThrows(IOException.class, () -> new ConsumerOwner(root, WorkerRole.VOTE_IMPORTER));
        }
        try (var restarted = new ConsumerOwner(root, WorkerRole.VOTE_IMPORTER)) { assertNotNull(restarted); }
    }
}
