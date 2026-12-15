// SPDX-License-Identifier: Apache-2.0
package org.concordia.babycdf;

import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class RoundOpenerWorkerTest {
    @TempDir Path root;
    @Test void ledgerCliRejectsInvalidRangesBeforeConnectionsOrJournalWrites() throws Exception {
        var connections = new RoundOpenerCli.Connections() {
            public SourceCatalogueLedger catalogue(int p,String o,String i,String d,String u,Path j) {
                fail("invalid selection must not connect"); return null;
            }
            public SourceOpenerLedger opener(WorkerRoleFactory f,int p,String o,String i,String d,String g,String u,Path j) {
                fail("invalid selection must not open"); return null;
            }
        };
        String pkg = "a".repeat(64);
        for (String[] flags : List.of(new String[]{"--limit","3"}, new String[]{"--batch","01","--size","50"},
                new String[]{"--batch","9223372036854775807","--size","50"}, new String[]{"--all","--size","50"})) {
            var args = new java.util.ArrayList<>(List.of("--ledger","6865","owner",pkg,pkg,"gov","user",
                    root.resolve("must-not-be-created").toString(),"proposals"));
            args.addAll(List.of(flags));
            assertThrows(IllegalArgumentException.class, () -> RoundOpenerCli.run(args.toArray(String[]::new), java.util.Map.of(), connections));
        }
        assertFalse(java.nio.file.Files.exists(root.resolve("must-not-be-created")));
    }
    @Test void actualOpenerSubmissionCreatesReceiptActionAndDeadlineBoundProof() throws Exception {
        var fixture = new SourceOpenerRealProofFixture(root.toRealPath());
        assertTrue(fixture.attestWithDeadline());
        assertNotNull(fixture.openedRound());
        assertEquals(184, fixture.openedRound().number());
        var credential = fixture.createdRows("SourceObservationCredential").getFirst();
        assertEquals(fixture.openedRound().credentialCid(), credential.getContractId());
        assertEquals(fixture.openedRound().fingerprint(), IntakeLedger.text(credential.getCreateArguments(), "fingerprint"));
        assertFalse(fixture.createdRows("AgendaProposal").getFirst().getContractId().isBlank());
    }
    @Test void staleCredentialBlocksScopedQueueWithoutSubmission() throws Exception {
        var fixtures = new SourceOpenerQueueTest();
        var ready = fixtures.ready(1);
        var ledger = new SourceOpenerQueueTest.Ledger();
        ledger.invalid = true;
        try (var queue = new SourceOpenerQueue(root.toRealPath(), ledger)) {
            queue.enqueue(ready, fixtures.binding(ready));
            assertEquals("blocked", queue.tickScoped(java.util.Set.of(ready.roundId())));
            assertEquals(0, ledger.opens);
        }
    }
}
