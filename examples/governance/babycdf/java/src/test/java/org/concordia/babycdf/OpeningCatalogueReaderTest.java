// SPDX-License-Identifier: Apache-2.0
package org.concordia.babycdf;

import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class OpeningCatalogueReaderTest {
    @TempDir Path root;
    @Test void activeSourceReaderNeverQueriesCheckpointEvenWhenNoFullGenerationExists() throws Exception {
        var server = new SourceCatalogueLedgerTest.Server() {
            @Override public java.util.Iterator<com.daml.ledger.api.v2.StateServiceOuterClass.GetActiveContractsResponse> active(
                    com.daml.ledger.api.v2.StateServiceOuterClass.GetActiveContractsRequest request) {
                var entity = request.getEventFormat().getFiltersByPartyOrThrow("opener").getCumulative(0)
                        .getTemplateFilter().getTemplateId().getEntityName();
                assertEquals("SourceObservationCredential", entity, "opening must not query checkpoint");
                return super.active(request);
            }
        };
        try (var ledger = new SourceCatalogueLedger("opener", SourceCatalogueLedgerTest.PKG,
                SourceCatalogueLedgerTest.PKG, "user", root.toRealPath(), server)) {
            assertEquals(List.of(), ledger.openingSources("proposals"));
            server.active.add(SourceCatalogueLedgerTest.created("in-progress", "SourceCheckpoint",
                    SourceCatalogueLedgerTest.checkpoint(1, "next", true, 0, "", 0)));
            assertEquals(List.of(), ledger.openingSources("proposals"));
            assertEquals(0, server.sends);
        }
    }
}
