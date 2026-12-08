// SPDX-License-Identifier: Apache-2.0
package org.concordia.babycdf;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Amendment commitments must be restored into a freshly built opener before the lifecycle anchor is
 * checked, which is what {@code Intake.liveAdapters} now does immediately after constructing the
 * queue. Restoration inside {@code SourceOpenerScheduler.automaticCycle} happens too late: an
 * INCREMENTAL restart and a repeat FULL both verify the checkpoint first.
 *
 * <p>The amended round is opened through {@link SourceOpenerRealProofFixture}, so the receipt, the
 * linked action, the active proposal and the amendment relation are all adapter-produced. No test
 * here calls {@code restoreCommitment}: the restart uses the production ordering.
 */
class IntakeAmendmentRestartTest {
    @TempDir Path root;

    private IntakeLifecycleState lifecycle(Intake.CatalogueState state) throws IOException {
        return new IntakeLifecycleState(root.toRealPath(),"governor",Intake.ledgerAnchor(state));
    }

    @Test void incrementalRestartVerifiesAnAmendedCheckpointBeforeAnyCycle() throws Exception {
        var fixture=new SourceOpenerRealProofFixture(root.toRealPath()).amended();
        var anchor=Intake.ledgerAnchor(fixture.restartedCatalogueState(true));
        lifecycle(fixture.restartedCatalogueState(true)).complete();
        assertTrue(anchor.snapshot().contains(fixture.openedRound().roundId()),
                "the amended round must appear in the recorded anchor");
        // Fresh adapters from the journal, production ordering: this is the restart path.
        lifecycle(fixture.restartedCatalogueState(true)).requireCompleted();
    }

    @Test void repeatFullRevalidatesAnAmendedCheckpointBeforeAnyCycle() throws Exception {
        var fixture=new SourceOpenerRealProofFixture(root.toRealPath()).amended();
        lifecycle(fixture.restartedCatalogueState(true)).complete();
        // beginFull re-verifies the existing receipt, which re-attests the amended round.
        lifecycle(fixture.restartedCatalogueState(true)).beginFull();
    }

    @Test void withoutRestorationTheAmendedRoundCannotBeAttested() throws Exception {
        var fixture=new SourceOpenerRealProofFixture(root.toRealPath()).amended();
        // Identical rebuild with restoration skipped: the defect the ordering fix removes.
        var unrestored=Intake.ledgerAnchor(fixture.restartedCatalogueState(false));
        var failure=assertThrows(IOException.class,unrestored::snapshot);
        assertTrue(failure.getMessage().contains("amendment commitment unavailable"),failure.getMessage());
    }
}
