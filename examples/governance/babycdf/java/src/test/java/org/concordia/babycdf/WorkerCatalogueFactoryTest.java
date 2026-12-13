// SPDX-License-Identifier: Apache-2.0
package org.concordia.babycdf;

import java.io.IOException;
import java.nio.file.*;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class WorkerCatalogueFactoryTest {
    @TempDir Path root;
    @Test void realCatalogueCheckpointAllowsCataloguerAndRejectsEveryOtherRoleBeforeRpc() throws Exception {
        for (var role : WorkerRole.values()) {
            var journal = Files.createDirectory(root.resolve(role.command()));
            var server = new SourceCatalogueLedgerTest.Server();
            var factory = new WorkerRoleFactory(role,"opener",Set.of(),Set.of(SourceCatalogueLedgerTest.PKG));
            try (var ledger = factory.catalogue("opener",SourceCatalogueLedgerTest.PKG,"user",journal,server)) {
                if (role == WorkerRole.CATALOGUER) {
                    ledger.checkpoint(); assertEquals(1,server.sends);
                    ledger.checkpoint(); assertEquals(1,server.sends);
                } else {
                    assertThrows(IOException.class,ledger::checkpoint);
                    assertEquals(0,server.sends,role.toString());
                }
            }
        }
    }
}
