// SPDX-License-Identifier: Apache-2.0
package org.concordia.babycdf;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import static org.junit.jupiter.api.Assertions.*;

/**
 * S6: INCREMENTAL after batches. Bootstrap without a FULL checkpoint, the unchanged path when one
 * exists, the admit modes, and the monotone anchor upgrade that makes an adopted receipt survive a
 * restart while tampering still fails closed.
 *
 * <p>Fakes only: no ledger, no GitHub, no journals beyond the temporary directory, no sleeps.
 */
class IntakeIncrementalBootstrapTest {
    @TempDir Path journal;

    /** Ledger-derived anchor over a mutable round set, like the real catalogue view. */
    private final List<Long> openedRounds = new ArrayList<>();
    private boolean governorActive = true;

    private Intake.CatalogueState catalogue() {
        return new Intake.CatalogueState() {
            public List<SourceOpenerQueue.Row> rows() {
                return openedRounds.stream()
                        .map(number -> new SourceOpenerQueue.Row(IntakeLifecycleTest.binding(number),
                                SourceOpenerQueue.State.proven_open, ""))
                        .toList();
            }
            public boolean attested(SourceOpenerQueue.Binding binding) { return true; }
            public boolean governorActive() { return governorActive; }
        };
    }

    private IntakeLifecycleState state() throws Exception {
        return new IntakeLifecycleState(journal.toRealPath(), "governor", Intake.ledgerAnchor(catalogue()));
    }

    private Path receipt() throws Exception {
        return journal.toRealPath().resolve("full-catalogue-v1.receipt");
    }

    // ----- bootstrap without FULL -----

    @Test void coldIncrementalStartWithoutAnyFullCheckpointBootstrapsFromTheLedger() throws Exception {
        openedRounds.add(184L);
        var state = state();
        assertFalse(state.checkpointPresent(), "no FULL has run in this journal");
        var log = new ArrayList<String>();
        Intake.incrementalStart(state, Map.of(), log::add);
        // A checkpoint now exists and the ordinary strict path accepts it.
        assertTrue(state.checkpointPresent());
        state.requireCompleted();
        assertTrue(log.stream().anyMatch(line -> line.contains("INCREMENTAL bootstrap")), log.toString());
        assertTrue(log.stream().anyMatch(line -> line.contains("admit=none")), log.toString());
    }

    /**
     * The bootstrap itself must be O(1) work: it reads the ledger anchor and writes one receipt. It
     * must never collect, sweep or open, which is what would turn a cold start into an unbounded
     * cold FULL.
     */
    @Test void theBootstrapCollectsNothingAndOpensNothing() throws Exception {
        openedRounds.add(184L);
        var reads = new java.util.concurrent.atomic.AtomicInteger();
        var counting = new IntakeLifecycleState.LedgerAnchor() {
            public String snapshot() throws IOException { reads.incrementAndGet(); return Intake.catalogueAnchor(catalogue()); }
            public void verify(String recorded) { }
        };
        var state = new IntakeLifecycleState(journal.toRealPath(), "governor", counting);
        Intake.incrementalStart(state, Map.of(), line -> { });
        // Exactly one anchor read, and no catalogue cycle was available to run at all.
        assertEquals(1, reads.get(), "bootstrap must read the ledger anchor once");
    }

    @Test void theBootstrappedCheckpointIsBoundToThisConfigurationAndLedger() throws Exception {
        openedRounds.add(184L);
        Intake.incrementalStart(state(), Map.of(), line -> { });
        // A different configuration binding is refused, exactly as for a FULL-written receipt.
        assertThrows(IOException.class,
                () -> new IntakeLifecycleState(journal.toRealPath(), "foreign", Intake.ledgerAnchor(catalogue()))
                        .requireCompleted());
        // And a ledger that never opened the recorded round is refused.
        openedRounds.clear();
        var moved = assertThrows(IOException.class, () -> state().requireCompleted());
        assertTrue(moved.getMessage().contains("recorded as opened by FULL is absent or unattested"), moved.getMessage());
    }

    /** An empty anchor records nothing to re-attest, so the bound governor must be present. */
    @Test void aBootstrapWithNoOpenedRoundsStillRequiresTheBoundGovernor() throws Exception {
        governorActive = false;
        var refusal = assertThrows(IOException.class, () -> Intake.incrementalStart(state(), Map.of(), line -> { }));
        assertTrue(refusal.getMessage().contains("bound governor"), refusal.getMessage());
        assertFalse(Files.exists(receipt()), "a refused bootstrap must write no checkpoint");
    }

    @Test void bootstrapRefusesToOverwriteAnExistingCheckpoint() throws Exception {
        openedRounds.add(184L);
        var state = state();
        state.complete();
        var refusal = assertThrows(IOException.class, state::bootstrapFromLedger);
        assertTrue(refusal.getMessage().contains("must not overwrite"), refusal.getMessage());
    }

    // ----- existing FULL checkpoint: unchanged -----

    @Test void anIncrementalStartWithAnExistingFullCheckpointIsUnchanged() throws Exception {
        openedRounds.add(184L);
        var state = state();
        state.complete();
        byte[] before = Files.readAllBytes(receipt());
        var log = new ArrayList<String>();
        Intake.incrementalStart(state, Map.of(), log::add);
        // Same receipt bytes: no bootstrap, no upgrade, nothing rewritten.
        assertArrayEquals(before, Files.readAllBytes(receipt()));
        assertTrue(log.stream().noneMatch(line -> line.contains("bootstrap")), log.toString());
        assertTrue(log.stream().noneMatch(line -> line.contains("anchor upgraded")), log.toString());
    }

    @Test void anExistingCheckpointOnMovedLedgerStateStillRefusesBeforeAnyMutation() throws Exception {
        openedRounds.add(184L);
        state().complete();
        // The round the checkpoint recorded is gone: a restored, cloned or reset stack.
        openedRounds.clear();
        openedRounds.add(900L);
        var refusal = assertThrows(IOException.class, () -> Intake.incrementalStart(state(), Map.of(), line -> { }));
        assertTrue(refusal.getMessage().contains("recorded as opened by FULL is absent or unattested"), refusal.getMessage());
        assertTrue(refusal.getMessage().contains("existing state was not reset"), refusal.getMessage());
    }

    // ----- anchor upgrade -----

    /**
     * Oracle's S3 finding: a receipt adopted from another container appears as a newly opened round
     * AFTER the checkpoint was written. The anchor was write-once, so the second start compared the
     * old token against a larger ledger and the adopted round was absent from the record. The
     * monotone upgrade re-records the same receipt over the superset.
     */
    @Test void theAnchorSurvivesAReceiptAdoptedFromAnotherContainerAcrossARestart() throws Exception {
        openedRounds.add(184L);
        var state = state();
        state.complete();
        String recordedAtFull = Files.readString(receipt());
        // Another opener's round is adopted into this journal after the checkpoint.
        openedRounds.add(500L);
        var log = new ArrayList<String>();
        Intake.incrementalStart(state(), Map.of(), log::add);
        assertTrue(log.stream().anyMatch(line -> line.contains("anchor upgraded")), log.toString());
        String upgraded = Files.readString(receipt());
        assertNotEquals(recordedAtFull, upgraded, "the anchor must have been re-recorded");
        assertTrue(upgraded.contains("=" + SourceOpenerQueue.digest(IntakeLifecycleTest.binding(500))),
                "the adopted round must now be recorded");
        // The restart verifies cleanly, and repeats are idempotent.
        Intake.incrementalStart(state(), Map.of(), line -> { });
        assertEquals(upgraded, Files.readString(receipt()));
        state().requireCompleted();
    }

    @Test void theUpgradeIsMonotoneAndRefusesToDropARecordedRound() throws Exception {
        openedRounds.add(184L);
        openedRounds.add(500L);
        var state = state();
        state.complete();
        // Tampering: the journal is carried to a ledger that lost one of the recorded rounds.
        openedRounds.remove(500L);
        var refusal = assertThrows(IOException.class, () -> Intake.incrementalStart(state(), Map.of(), line -> { }));
        // requireCompleted refuses first, so the non-monotone write is never even attempted.
        assertTrue(refusal.getMessage().contains("absent or unattested"), refusal.getMessage());
        assertTrue(Files.readString(receipt()).contains(SourceOpenerQueue.digest(IntakeLifecycleTest.binding(500))),
                "the receipt must be preserved, not rewritten");
    }

    /** A tampered receipt body is refused outright; an upgrade can never launder it. */
    @Test void aTamperedCheckpointStillFailsClosed() throws Exception {
        openedRounds.add(184L);
        var state = state();
        state.complete();
        String original = Files.readString(receipt());
        for (String tampered : List.of(
                // Unrecognized anchor format.
                original.replace("babycdf-anchor-v2:", "babycdf-anchor-v9:"),
                // A recorded round digest that the ledger does not attest.
                original.replace(SourceOpenerQueue.digest(IntakeLifecycleTest.binding(184)), "0".repeat(64)),
                // A foreign configuration binding.
                original.replace("governor", "attacker"),
                // Truncated and empty bodies.
                "babycdf-full-v2\ngovernor\n", "")) {
            Files.writeString(receipt(), tampered);
            assertThrows(IOException.class, () -> Intake.incrementalStart(state(), Map.of(), line -> { }),
                    "tampered checkpoint must fail closed: " + tampered);
            // Refused, and never silently repaired into a passing checkpoint.
            assertEquals(tampered, Files.readString(receipt()));
        }
        Files.writeString(receipt(), original);
        Intake.incrementalStart(state(), Map.of(), line -> { });
    }

    /**
     * Documents a deliberate NON-detection, so nobody mistakes it for tamper-proofing. An anchor
     * body of {@code none} is what a FULL that opened no rounds legitimately records, so a receipt
     * rewritten to {@code none} is indistinguishable from that legitimate case and is accepted
     * whenever the bound governor is active. This is pre-existing behaviour, not something the
     * monotone upgrade introduced: {@code requireCompleted} already accepted an empty anchor.
     *
     * <p>The bound governor remains the fact such a receipt rests on, and the upgrade then records
     * the rounds the ledger actually attests, which is exactly the batch-era path where batches
     * opened rounds after an empty checkpoint.
     */
    @Test void anEmptyAnchorRestsOnTheBoundGovernorAndThenUpgradesToTheAttestedRounds() throws Exception {
        openedRounds.add(184L);
        state().complete();
        Files.writeString(receipt(), "babycdf-full-v2\ngovernor\nbabycdf-anchor-v2:none\n");
        // Accepted while the bound governor is active, and upgraded to the attested round set.
        var log = new ArrayList<String>();
        Intake.incrementalStart(state(), Map.of(), log::add);
        assertTrue(log.stream().anyMatch(line -> line.contains("anchor upgraded")), log.toString());
        assertTrue(Files.readString(receipt())
                .contains(SourceOpenerQueue.digest(IntakeLifecycleTest.binding(184))));
        // Without the bound governor the same empty-anchor receipt is refused.
        Files.writeString(receipt(), "babycdf-full-v2\ngovernor\nbabycdf-anchor-v2:none\n");
        governorActive = false;
        var refusal = assertThrows(IOException.class, () -> Intake.incrementalStart(state(), Map.of(), line -> { }));
        assertTrue(refusal.getMessage().contains("bound governor"), refusal.getMessage());
    }

    @Test void theUpgradeNeverRunsWithoutAnExistingCheckpoint() throws Exception {
        openedRounds.add(184L);
        assertFalse(state().upgradeAnchor(), "no checkpoint means nothing to upgrade");
        assertFalse(Files.exists(receipt()));
    }

    /**
     * O7: upgradeAnchor no longer repeats the full requireCompleted(), so it must still refuse a
     * FOREIGN receipt on its own. Otherwise a receipt written under another binding could be
     * re-recorded under ours, laundering it.
     */
    @Test void theUpgradeStillRefusesAForeignReceiptWhenCalledDirectly() throws Exception {
        openedRounds.add(184L);
        state().complete();
        String ours = Files.readString(receipt());
        // A receipt bound to a different governor/package configuration.
        var foreign = new IntakeLifecycleState(journal.toRealPath(), "attacker", Intake.ledgerAnchor(catalogue()));
        var refusal = assertThrows(IOException.class, foreign::upgradeAnchor);
        assertTrue(refusal.getMessage().contains("incompatible FULL checkpoint"), refusal.getMessage());
        assertEquals(ours, Files.readString(receipt()), "the receipt must not be rewritten");
    }

    /** O7: the cheap file-shape guard is retained too, with no ledger access required. */
    @Test void theUpgradeStillRefusesAnUnusableReceiptFile() throws Exception {
        openedRounds.add(184L);
        state().complete();
        Files.writeString(receipt(), "x".repeat(65537));
        var refusal = assertThrows(IOException.class, () -> state().upgradeAnchor());
        assertTrue(refusal.getMessage().contains("unusable FULL checkpoint file"), refusal.getMessage());
    }

    /**
     * O7: the attestation guarantee is preserved by the monotone test rather than by a repeated
     * verify(), because the candidate token comes from snapshot(), which re-attests what it reports.
     * A ledger that lost a recorded round therefore still fails, called directly.
     */
    @Test void theUpgradeAloneStillRefusesALedgerThatLostARecordedRound() throws Exception {
        openedRounds.add(184L);
        openedRounds.add(500L);
        var state = state();
        state.complete();
        String before = Files.readString(receipt());
        openedRounds.remove(500L);
        var refusal = assertThrows(IOException.class, state::upgradeAnchor);
        assertTrue(refusal.getMessage().contains("non-monotone"), refusal.getMessage());
        assertEquals(before, Files.readString(receipt()), "the receipt must be preserved");
    }

    // ----- O4: the admit value is parsed only for INCREMENTAL -----

    /**
     * O4: INTAKE_INCREMENTAL_ADMIT governs INCREMENTAL alone, so an empty or misspelled value must
     * not stop FULL or BATCH from starting. A strict parse in the shared wiring would fail a run the
     * setting cannot affect.
     */
    @Test void aBadAdmitValueDoesNotStopFullOrBatchFromStarting() throws Exception {
        for (String bad : List.of("", "sometimes", "ALL", "None")) {
            // FULL still runs to completion and writes its checkpoint.
            var fullJournal = Files.createDirectory(journal.resolve("full-" + bad.hashCode())).toRealPath();
            var full = new IntakeLifecycleTest.WiringFake(
                    new java.util.concurrent.atomic.AtomicReference<>("anchor-a"),
                    List.of("opened", "idle"), fullJournal);
            var env = new java.util.HashMap<String, String>();
            env.put("INTAKE_LIFECYCLE", "full");
            env.put("INTAKE_DISCOVERY_MODE", "live");
            env.put(IntakeIncrementalAdmit.VARIABLE, bad);
            assertTrue(Intake.explicitLifecycle(
                    new String[]{"--automatic-source", "6865", "opener", "impl", "demo", "governor", "user",
                            fullJournal.toString()},
                    env, config -> full, millis -> fail("FULL must not pause")),
                    "FULL must start with admit=" + bad);
            assertEquals(List.of("sweep", "open:opened", "open:idle", "close"), full.calls);
        }
    }

    /** O4: INCREMENTAL itself still rejects a bad value, before any checkpoint work. */
    @Test void incrementalStillRejectsABadAdmitValue() throws Exception {
        openedRounds.add(184L);
        for (String bad : List.of("", "sometimes", "ALL")) {
            assertThrows(IllegalArgumentException.class, () -> Intake.incrementalStart(state(),
                    Map.of(IntakeIncrementalAdmit.VARIABLE, bad), line -> fail("no narration")));
            assertFalse(Files.exists(receipt()), "a rejected value must write no checkpoint: " + bad);
        }
    }

    // ----- admit modes -----

    @Test void admitDefaultsToNoneAndValidatesItsValues() {
        assertEquals(IntakeIncrementalAdmit.NONE, IntakeIncrementalAdmit.configured(Map.of()));
        assertEquals(IntakeIncrementalAdmit.NONE,
                IntakeIncrementalAdmit.configured(Map.of(IntakeIncrementalAdmit.VARIABLE, "none")));
        assertEquals(IntakeIncrementalAdmit.ALL,
                IntakeIncrementalAdmit.configured(Map.of(IntakeIncrementalAdmit.VARIABLE, "all")));
        assertEquals(IntakeIncrementalAdmit.NEW,
                IntakeIncrementalAdmit.configured(Map.of(IntakeIncrementalAdmit.VARIABLE, "new")));
        assertEquals("none", IntakeIncrementalAdmit.NONE.key());
        assertEquals("all", IntakeIncrementalAdmit.ALL.key());
        assertEquals("new", IntakeIncrementalAdmit.NEW.key());
        // Only ALL skips the narrowing; NEW narrows like NONE and merely owns a wider set, which is
        // what keeps an old proposal free of requests under NEW.
        assertTrue(IntakeIncrementalAdmit.ALL.admitsEveryEligibleSource());
        assertFalse(IntakeIncrementalAdmit.NEW.admitsEveryEligibleSource());
        assertFalse(IntakeIncrementalAdmit.NONE.admitsEveryEligibleSource());
        // Only NEW consults the durable boundary.
        assertTrue(IntakeIncrementalAdmit.NEW.admitsByBoundary());
        assertFalse(IntakeIncrementalAdmit.NONE.admitsByBoundary());
        assertFalse(IntakeIncrementalAdmit.ALL.admitsByBoundary());
    }

    @Test void anUnrecognizedAdmitValueIsAConfigurationErrorNotASilentDefault() {
        for (String invalid : List.of("", " ", "None", "ALL", "every", "true", "1", "no")) {
            var failure = assertThrows(IllegalArgumentException.class,
                    () -> IntakeIncrementalAdmit.configured(Map.of(IntakeIncrementalAdmit.VARIABLE, invalid)));
            assertTrue(failure.getMessage().contains(IntakeIncrementalAdmit.VARIABLE), failure.getMessage());
            assertTrue(failure.getMessage().contains("must be none, new or all"), failure.getMessage());
        }
    }

    /** Rejected configuration is echoed bounded and sanitized, never raw. */
    @Test void aRejectedAdmitValueIsEchoedBoundedAndSanitized() {
        var failure = assertThrows(IllegalArgumentException.class, () -> IntakeIncrementalAdmit.configured(
                Map.of(IntakeIncrementalAdmit.VARIABLE, "x".repeat(200) + "\ninjected=value")));
        assertEquals(1, failure.getMessage().lines().count(), failure.getMessage());
        assertFalse(failure.getMessage().contains("injected=value"), failure.getMessage());
        assertTrue(failure.getMessage().contains("..."), failure.getMessage());
    }

    @Test void theAdmitModeIsReportedAtAnIncrementalStart() throws Exception {
        openedRounds.add(184L);
        state().complete();
        for (var mode : IntakeIncrementalAdmit.values()) {
            var log = new ArrayList<String>();
            Intake.incrementalStart(state(), Map.of(IntakeIncrementalAdmit.VARIABLE, mode.key()), log::add);
            assertTrue(log.stream().anyMatch(line -> line.contains("admit=" + mode.key())), log.toString());
        }
    }

    /** An invalid admit value stops the start before the checkpoint is touched at all. */
    @Test void anInvalidAdmitValueFailsBeforeAnyCheckpointWork() throws Exception {
        openedRounds.add(184L);
        assertThrows(IllegalArgumentException.class, () -> Intake.incrementalStart(state(),
                Map.of(IntakeIncrementalAdmit.VARIABLE, "sometimes"), line -> fail("no start narration")));
        assertFalse(Files.exists(receipt()), "a rejected configuration must write no checkpoint");
    }

    // ----- batch and FULL are untouched -----

    @Test void aBatchStillWritesNoCheckpointAndIncrementalThenBootstrapsOverIt() throws Exception {
        openedRounds.add(184L);
        // Batches only ever reached IntakeLifecycleState through INCREMENTAL/FULL; after any number
        // of batch runs the journal still holds no checkpoint.
        assertFalse(state().checkpointPresent());
        // INCREMENTAL now starts anyway, which is the whole point of S6.
        Intake.incrementalStart(state(), Map.of(), line -> { });
        state().requireCompleted();
    }

    @Test void fullKeepsItsOwnBeginAndCompleteSemantics() throws Exception {
        openedRounds.add(184L);
        var state = state();
        state.beginFull();
        assertFalse(state.checkpointPresent(), "beginFull leaves no completion observable");
        state.complete();
        state.requireCompleted();
        // A repeat FULL still invalidates the previous completion through the same path.
        state.beginFull();
        assertFalse(state.checkpointPresent());
    }
}
