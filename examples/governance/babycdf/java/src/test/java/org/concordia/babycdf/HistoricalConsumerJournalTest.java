// SPDX-License-Identifier: Apache-2.0
package org.concordia.babycdf;

import com.daml.ledger.api.v2.CommandServiceOuterClass;
import com.daml.ledger.api.v2.CommandsOuterClass;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Path;
import java.io.IOException;
import static org.junit.jupiter.api.Assertions.*;

class HistoricalConsumerJournalTest {
    @TempDir Path root;
    @Test void restartNeverAuthorizesBlindResubmissionAndIndependentIntentCanProceed() throws Exception {
        var first = command("first");
        HistoricalConsumerJournal.beforeSubmit(root, first);
        assertThrows(IOException.class, () -> HistoricalConsumerJournal.beforeSubmit(root, first));
        HistoricalConsumerJournal.beforeSubmit(root, command("second"));
    }
    @Test void shutdownRemainsBlockedUntilExactAuthoritativeCompletionIsDurable() throws Exception {
        var ledger=new HistoricalDecisionLedgerTest.Ledger();
        var members=java.util.Set.of("m1","m2");
        var adapter=new HistoricalDecisionLedger(ledger, "user", HistoricalDecisionLedgerTest.OPENER,HistoricalDecisionLedgerTest.PKG,
                "authorization-1",HistoricalDecisionLedgerTest.OPENER,members);
        var evidence=HistoricalDecisionEvidence.of(SourceEvidenceCollector.REPO,184,HistoricalDecisionEvidence.Outcome.DECIDED_MERGED,
                java.time.Instant.parse("2026-04-01T00:00:00Z"),HistoricalDecisionInputs.DECIDER_GITHUB_ID,9001L,"a".repeat(40),"c".repeat(64));
        byte[] command=adapter.command(evidence);
        HistoricalConsumerJournal.beforeSubmit(root,command);
        HistoricalConsumerJournal.reconcile(root,ledger,HistoricalDecisionLedgerTest.OPENER,members);
        assertEquals(2,guard());
        ledger.submit(command);
        assertThrows(IOException.class,()->HistoricalConsumerJournal.reconcile(root,ledger,HistoricalDecisionLedgerTest.OPENER,java.util.Set.of("foreign")));
        assertEquals(2,guard());
        HistoricalConsumerJournal.reconcile(root,ledger,HistoricalDecisionLedgerTest.OPENER,members);
        assertEquals(0,guard());
        var receipt=java.nio.file.Files.list(root).filter(p->p.toString().endsWith(".receipt")).findFirst().orElseThrow();
        java.nio.file.Files.writeString(receipt,"corrupt");
        assertEquals(2,guard());
        assertThrows(IOException.class,()->HistoricalConsumerJournal.reconcile(root,ledger,HistoricalDecisionLedgerTest.OPENER,members));
        var intent=java.nio.file.Files.list(root).filter(p->p.toString().endsWith(".intent")).findFirst().orElseThrow();
        java.nio.file.Files.writeString(intent,"corrupt");
        assertEquals(2,guard());
    }
    @Test void copiedIntentIsNotVerifiedCompletion() throws Exception {
        HistoricalConsumerJournal.beforeSubmit(root,command("copied"));
        var intent=java.nio.file.Files.list(root).filter(p->p.toString().endsWith(".intent")).findFirst().orElseThrow();
        java.nio.file.Files.copy(intent,root.resolve(intent.getFileName().toString().replace(".intent",".receipt")));
        assertEquals(2,guard());
    }
    @Test void corruptIntentCannotBeReconciledOrPassShutdown() throws Exception {
        var first=command("first");HistoricalConsumerJournal.beforeSubmit(root,first);
        var intent=java.nio.file.Files.list(root).filter(p->p.toString().endsWith(".intent")).findFirst().orElseThrow();
        java.nio.file.Files.writeString(intent,"corrupt");
        assertEquals(2,guard());
        assertThrows(IOException.class,()->HistoricalConsumerJournal.reconcile(root,new HistoricalDecisionLedgerTest.Ledger(),"owner",java.util.Set.of("m1")));
    }
    private int guard() throws Exception {
        return new ProcessBuilder("sh","../demo/compose/check-journal.sh",root.toString()).inheritIO().start().waitFor();
    }
    private byte[] command(String identity) {
        return CommandServiceOuterClass.SubmitAndWaitRequest.newBuilder().setCommands(
                CommandsOuterClass.Commands.newBuilder().setCommandId(identity).addActAs("owner")).build().toByteArray();
    }
}
