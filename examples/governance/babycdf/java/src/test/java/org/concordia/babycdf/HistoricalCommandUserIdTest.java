// SPDX-License-Identifier: Apache-2.0
package org.concordia.babycdf;

import com.daml.ledger.api.v2.CommandServiceOuterClass;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class HistoricalCommandUserIdTest {
    private static HistoricalDecisionEvidence evidence() {
        return HistoricalDecisionEvidence.of(SourceEvidenceCollector.REPO, 184,
                HistoricalDecisionEvidence.Outcome.DECIDED_MERGED, Instant.parse("2026-04-01T00:00:00Z"),
                HistoricalDecisionInputs.DECIDER_GITHUB_ID, 9001L, "a".repeat(40), "c".repeat(64));
    }

    @Test void historicalCommandCarriesTheConfiguredUserId() throws Exception {
        var ledger = new HistoricalDecisionLedgerTest.Ledger();
        var adapter = new HistoricalDecisionLedger(ledger, "cdf-historical-attestor", HistoricalDecisionLedgerTest.OPENER,
                HistoricalDecisionLedgerTest.PKG, "authorization-1", HistoricalDecisionLedgerTest.OPENER,
                HistoricalDecisionLedgerTest.MEMBERS);
        adapter.record(List.of(evidence()));
        assertEquals("cdf-historical-attestor", ledger.sent.getFirst().getCommands().getUserId());
        var wire = CommandServiceOuterClass.SubmitAndWaitRequest.parseFrom(adapter.command(evidence()));
        assertFalse(wire.getCommands().getUserId().isEmpty(), "an empty user_id is INVALID_ARGUMENT on an unauthenticated participant");
    }

    @Test void blankUserIsRefusedBeforeAnySubmission() {
        for (String user : new String[]{null, "", "  "})
            assertThrows(IllegalArgumentException.class, () -> new HistoricalDecisionLedger(new HistoricalDecisionLedgerTest.Ledger(),
                    user, HistoricalDecisionLedgerTest.OPENER, HistoricalDecisionLedgerTest.PKG, "authorization-1",
                    HistoricalDecisionLedgerTest.OPENER, HistoricalDecisionLedgerTest.MEMBERS));
    }
}
