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
 * The durable {@code admit=new} admission boundary: where it is set, that it survives a restart,
 * that it never moves, and the upgrade path for a journal whose receipt predates it.
 *
 * <p>Fakes only: no ledger, no GitHub, no sleeps. The lifecycle-state fakes mirror
 * {@link IntakeIncrementalBootstrapTest}, so the two files make the same assumptions about anchors.
 */
class IntakeAdmissionBoundaryTest {
    @TempDir Path journal;

    private final List<Long> openedRounds = new ArrayList<>();

    private Intake.CatalogueState catalogue() {
        return new Intake.CatalogueState() {
            public List<SourceOpenerQueue.Row> rows() {
                return openedRounds.stream()
                        .map(number -> new SourceOpenerQueue.Row(IntakeLifecycleTest.binding(number),
                                SourceOpenerQueue.State.proven_open, ""))
                        .toList();
            }
            public boolean attested(SourceOpenerQueue.Binding binding) { return true; }
            public boolean governorActive() { return true; }
        };
    }

    private IntakeLifecycleState state() throws Exception {
        return new IntakeLifecycleState(journal.toRealPath(), "governor", Intake.ledgerAnchor(catalogue()));
    }

    private Path boundaryFile() throws Exception {
        return journal.toRealPath().resolve("incremental-admission-v1.boundary");
    }

    private static Map<String, String> admit(String mode) {
        return Map.of(IntakeIncrementalAdmit.VARIABLE, mode);
    }

    /**
     * Adapters reporting a catalogue high-water and recording what boundary was pushed.
     *
     * <p>The high-water is an {@link java.util.OptionalLong} because EMPTY is a distinct, important
     * answer: it is what the real {@code SourceCatalogueLedger.completedHighWater()} returns while
     * a sweep is in progress or before any full generation has completed. Tests use
     * {@link #incomplete()} for that case and a value for a completed catalogue.
     */
    private static final class BoundaryAdapters implements Intake.LifecycleAdapters {
        private java.util.OptionalLong highWater;
        final List<Long> applied = new ArrayList<>();
        int highWaterReads;
        int sweeps;
        BoundaryAdapters(long highWater) { this.highWater = java.util.OptionalLong.of(highWater); }
        private BoundaryAdapters(java.util.OptionalLong highWater) { this.highWater = highWater; }
        /** A catalogue whose sweep is in progress or has never completed a full generation. */
        static BoundaryAdapters incomplete() { return new BoundaryAdapters(java.util.OptionalLong.empty()); }
        /** Simulates a sweep completing, so a trustworthy high-water becomes available. */
        void sweepCompletes(long completed) { this.highWater = java.util.OptionalLong.of(completed); }
        public void sweep() { sweeps++; }
        public String openCycle() { return "idle"; }
        public IntakeLifecycleState.LedgerAnchor anchor() {
            return new IntakeLifecycleState.LedgerAnchor() {
                public String snapshot() { return "anchor"; }
                public void verify(String recorded) { }
            };
        }
        public java.util.OptionalLong catalogueHighWater() { highWaterReads++; return highWater; }
        public void admissionBoundary(long boundary) { applied.add(boundary); }
        public IntakeComposition composition(IntakeActions.Catalogue catalogue) {
            return IntakeComposition.configured(Map.of(), 6865, "opener", "impl", "governor", "user",
                    journalOf(), catalogue);
        }
        private static Path journalOf() { return Path.of(System.getProperty("java.io.tmpdir")); }
        public void close() { }
    }

    // ----- where the boundary is set -----

    /**
     * The boundary is established at the first INCREMENTAL start under {@code new}, from the
     * ledger's catalogue high-water mark, and is reported in the start narration.
     */
    @Test void theFirstIncrementalStartUnderNewRecordsTheBoundaryFromTheCatalogueHighWater() throws Exception {
        openedRounds.add(184L);
        state().complete();
        var adapters = new BoundaryAdapters(3500);
        var log = new ArrayList<String>();
        Intake.incrementalStart(state(), admit("new"), log::add, adapters);
        assertEquals(3500, state().recordedBoundary().orElseThrow());
        assertEquals(List.of(3500L), adapters.applied, "the boundary must reach the scheduler");
        assertTrue(log.stream().anyMatch(line -> line.contains("admission boundary established at proposal number 3500")),
                log.toString());
        // One ledger read, no collection: establishing the boundary costs no GitHub request at all.
        assertEquals(1, adapters.highWaterReads);
    }

    /** It is also established on a cold bootstrap, where INCREMENTAL writes its own checkpoint. */
    @Test void aColdBootstrapUnderNewAlsoRecordsTheBoundary() throws Exception {
        openedRounds.add(184L);
        var adapters = new BoundaryAdapters(2500);
        var log = new ArrayList<String>();
        Intake.incrementalStart(state(), admit("new"), log::add, adapters);
        assertTrue(log.stream().anyMatch(line -> line.contains("INCREMENTAL bootstrap")), log.toString());
        assertEquals(2500, state().recordedBoundary().orElseThrow());
        assertEquals(List.of(2500L), adapters.applied);
        // The bootstrap narration says plainly that the pre-existing catalogue stays the batches'.
        assertTrue(log.stream().anyMatch(line -> line.contains("the pre-existing")
                && line.contains("batches")), log.toString());
    }

    // ----- durability and immovability -----

    /** Across a restart the boundary is re-read, not re-derived, even as the catalogue grows. */
    @Test void theBoundaryIsDurableAcrossARestartAndNeverMovesForward() throws Exception {
        openedRounds.add(184L);
        state().complete();
        Intake.incrementalStart(state(), admit("new"), line -> { }, new BoundaryAdapters(3000));
        byte[] recorded = Files.readAllBytes(boundaryFile());
        // Restart against a LARGER catalogue: the boundary must not follow it, or the proposals
        // that were new a moment ago would silently become old and never open.
        var later = new BoundaryAdapters(4000);
        var log = new ArrayList<String>();
        Intake.incrementalStart(state(), admit("new"), log::add, later);
        assertEquals(3000, state().recordedBoundary().orElseThrow());
        assertArrayEquals(recorded, Files.readAllBytes(boundaryFile()), "the boundary file must be untouched");
        assertEquals(List.of(3000L), later.applied, "the recorded boundary is the one in force");
        assertTrue(log.stream().anyMatch(line -> line.contains("recorded earlier, never moved")), log.toString());
        // And the high-water was never even consulted, because a recorded boundary ends the question.
        assertEquals(0, later.highWaterReads);
    }

    /** It never moves backwards either, which would re-admit the whole old catalogue. */
    @Test void theBoundaryNeverMovesBackwards() throws Exception {
        openedRounds.add(184L);
        state().complete();
        Intake.incrementalStart(state(), admit("new"), line -> { }, new BoundaryAdapters(3000));
        var shrunk = new BoundaryAdapters(10);
        Intake.incrementalStart(state(), admit("new"), line -> { }, shrunk);
        assertEquals(3000, state().recordedBoundary().orElseThrow());
        assertEquals(List.of(3000L), shrunk.applied);
        // Directly, too: establishBoundary is idempotent and ignores a smaller candidate.
        assertEquals(3000, state().establishBoundary(5));
        assertEquals(3000, state().recordedBoundary().orElseThrow());
    }

    @Test void repeatedStartsUnderNewAreIdempotent() throws Exception {
        openedRounds.add(184L);
        state().complete();
        for (int start = 0; start < 3; start++)
            Intake.incrementalStart(state(), admit("new"), line -> { }, new BoundaryAdapters(3000));
        assertEquals(3000, state().recordedBoundary().orElseThrow());
    }

    // ----- the upgrade path for an older journal -----

    /**
     * A journal whose receipt predates the boundary entirely: it has a valid FULL checkpoint and no
     * boundary file. The first start under {@code new} must set the boundary once, without touching
     * the receipt, which is what makes the receipt format change-free.
     */
    @Test void aReceiptWithoutABoundaryGetsOneAtTheFirstStartUnderNew() throws Exception {
        openedRounds.add(184L);
        var state = state();
        state.complete();
        byte[] receiptBefore = Files.readAllBytes(journal.toRealPath().resolve("full-catalogue-v1.receipt"));
        // The pre-boundary state of the world: a checkpoint exists, no boundary does.
        assertTrue(state.checkpointPresent());
        assertFalse(state.boundaryPresent(), "an older journal has no boundary file");
        assertTrue(state.recordedBoundary().isEmpty());
        var adapters = new BoundaryAdapters(3200);
        var log = new ArrayList<String>();
        Intake.incrementalStart(state(), admit("new"), log::add, adapters);
        assertEquals(3200, state().recordedBoundary().orElseThrow());
        assertTrue(log.stream().anyMatch(line -> line.contains("admission boundary established")), log.toString());
        // The receipt itself was not rewritten: the boundary is a separate durable file.
        assertArrayEquals(receiptBefore,
                Files.readAllBytes(journal.toRealPath().resolve("full-catalogue-v1.receipt")));
        // Set ONCE: the second start reuses it.
        var second = new BoundaryAdapters(9999);
        Intake.incrementalStart(state(), admit("new"), line -> { }, second);
        assertEquals(3200, state().recordedBoundary().orElseThrow());
        assertEquals(0, second.highWaterReads);
    }

    // ----- other modes never write a boundary -----

    /** Only {@code new} consults a boundary, so {@code none} and {@code all} write none. */
    @Test void noneAndAllNeverRecordOrConsultABoundary() throws Exception {
        openedRounds.add(184L);
        state().complete();
        for (String mode : List.of("none", "all")) {
            var adapters = new BoundaryAdapters(3000);
            Intake.incrementalStart(state(), admit(mode), line -> { }, adapters);
            assertFalse(state().boundaryPresent(), mode + " must record no boundary");
            assertEquals(0, adapters.highWaterReads, mode + " must not read the high-water mark");
            assertTrue(adapters.applied.isEmpty(), mode + " must push no boundary");
        }
    }

    /** Switching modes leaves an already-recorded boundary exactly as it was. */
    @Test void switchingThroughNoneAndAllLeavesTheRecordedBoundaryIntact() throws Exception {
        openedRounds.add(184L);
        state().complete();
        Intake.incrementalStart(state(), admit("new"), line -> { }, new BoundaryAdapters(3000));
        byte[] recorded = Files.readAllBytes(boundaryFile());
        Intake.incrementalStart(state(), admit("none"), line -> { }, new BoundaryAdapters(4000));
        Intake.incrementalStart(state(), admit("all"), line -> { }, new BoundaryAdapters(4000));
        assertArrayEquals(recorded, Files.readAllBytes(boundaryFile()));
        var back = new BoundaryAdapters(4000);
        Intake.incrementalStart(state(), admit("new"), line -> { }, back);
        assertEquals(List.of(3000L), back.applied, "the original boundary is still the one in force");
    }

    // ----- failing closed -----

    /**
     * An EMPTY catalogue records nothing. Recording 0 would make every catalogued source new, so
     * the first swept cycle would recollect the whole catalogue, which is the cost {@code new}
     * exists to avoid. Declining admits nothing instead, and says so.
     */
    @Test void anEmptyCatalogueRecordsNoBoundaryAndSaysSo() throws Exception {
        openedRounds.add(184L);
        state().complete();
        var adapters = new BoundaryAdapters(0);
        var log = new ArrayList<String>();
        Intake.incrementalStart(state(), admit("new"), log::add, adapters);
        assertFalse(state().boundaryPresent(), "an empty catalogue must record no boundary");
        assertTrue(adapters.applied.isEmpty(), "nothing may be admitted without a boundary");
        assertTrue(log.stream().anyMatch(line -> line.contains("boundary not established")
                && line.contains("catalogue is empty")), log.toString());
        // Once the catalogue is populated, a later start records it.
        var populated = new BoundaryAdapters(2600);
        Intake.incrementalStart(state(), admit("new"), line -> { }, populated);
        assertEquals(2600, state().recordedBoundary().orElseThrow());
    }

    // ----- the sweep-completeness guard (Themis revision 2) -----

    /**
     * THE REVISION-2 BUG. {@code incrementalStart} runs BEFORE the first {@code adapters.sweep()},
     * and the sweep commits page by page in ascending {@code updated} order, so an INTERRUPTED
     * sweep leaves a partial catalogue whose maximum number is arbitrary. A boundary taken from it
     * would be too LOW and, being immovable, would stay too low: every uncatalogued old proposal
     * above it would then count as new, be collected, and open if championed.
     *
     * <p>So an incomplete catalogue must record NOTHING and admit nothing. This is the test the
     * mutation proof removes the guard against.
     */
    @Test void anIncompleteSweepRecordsNoBoundaryAndAdmitsNothing() throws Exception {
        openedRounds.add(184L);
        state().complete();
        var adapters = BoundaryAdapters.incomplete();
        var log = new ArrayList<String>();
        Intake.incrementalStart(state(), admit("new"), log::add, adapters);
        assertFalse(state().boundaryPresent(), "an incomplete sweep must record no boundary");
        assertTrue(state().recordedBoundary().isEmpty());
        // Nothing was pushed to the scheduler, so admit=new admits nothing and costs nothing. The
        // scheduler-side proof that an unset boundary admits nothing is
        // IncrementalAdmitNewSchedulerTest.newWithNoBoundarySetAdmitsNothingAndCostsNothing.
        assertTrue(adapters.applied.isEmpty(), "no boundary may reach the scheduler");
        assertTrue(log.stream().anyMatch(line -> line.contains("boundary not established")
                && line.contains("catalogue sweep incomplete")), log.toString());
    }

    /**
     * Within ONE process, a later COMPLETE sweep records the boundary. Without this retry a cold
     * INCREMENTAL that started before its first sweep would wait for a process restart.
     */
    @Test void aLaterCompleteSweepInTheSameProcessRecordsTheBoundary() throws Exception {
        openedRounds.add(184L);
        state().complete();
        var adapters = BoundaryAdapters.incomplete();
        var log = new ArrayList<String>();
        // Start: incomplete, so nothing recorded.
        Intake.incrementalStart(state(), admit("new"), log::add, adapters);
        assertFalse(state().boundaryPresent());
        // The sweep completes, which is what makes the high-water trustworthy.
        adapters.sweepCompletes(3100);
        assertTrue(Intake.establishAdmissionBoundary(state(), IntakeIncrementalAdmit.NEW, log::add, adapters),
                "a completed sweep must establish the boundary");
        assertEquals(3100, state().recordedBoundary().orElseThrow());
        assertEquals(List.of(3100L), adapters.applied);
        assertTrue(log.stream().anyMatch(line -> line.contains("boundary established at proposal number 3100")
                && line.contains("completed catalogue sweep")), log.toString());
        // And once it exists it is never touched again, even as the catalogue grows.
        adapters.sweepCompletes(9999);
        assertTrue(Intake.establishAdmissionBoundary(state(), IntakeIncrementalAdmit.NEW, line -> { }, adapters));
        assertEquals(3100, state().recordedBoundary().orElseThrow(), "the boundary must never move");
    }

    /**
     * A RESTART after an interrupted sweep still records nothing. The danger is a cold journal with
     * no FULL receipt: bootstrap writes the checkpoint, so a naive implementation would treat the
     * next start as "already started" and happily take the partial high-water.
     */
    @Test void aRestartAfterAnInterruptedSweepRecordsNothingUntilTheCatalogueIsComplete() throws Exception {
        openedRounds.add(184L);
        // Start 1: COLD journal, no FULL receipt, and the sweep never completed.
        var first = BoundaryAdapters.incomplete();
        var log = new ArrayList<String>();
        Intake.incrementalStart(state(), admit("new"), log::add, first);
        assertTrue(state().checkpointPresent(), "the bootstrap still wrote its checkpoint");
        assertFalse(state().boundaryPresent(), "but no boundary, because the sweep was incomplete");
        // Start 2: restart, catalogue STILL incomplete. Nothing recorded, and this is the case that
        // would otherwise pin an immovable too-low boundary.
        var second = BoundaryAdapters.incomplete();
        Intake.incrementalStart(state(), admit("new"), log::add, second);
        assertFalse(state().boundaryPresent(), "a restart must not record a partial high-water");
        assertTrue(second.applied.isEmpty());
        // Start 3: the catalogue is finally complete, so the boundary is recorded once.
        var third = new BoundaryAdapters(3300);
        Intake.incrementalStart(state(), admit("new"), log::add, third);
        assertEquals(3300, state().recordedBoundary().orElseThrow());
        assertEquals(List.of(3300L), third.applied);
    }

    /** The FULL-checkpoint-present path is unchanged by the completeness guard. */
    @Test void theFullCheckpointPresentPathIsUnchanged() throws Exception {
        openedRounds.add(184L);
        var state = state();
        state.complete();
        byte[] receiptBefore = Files.readAllBytes(journal.toRealPath().resolve("full-catalogue-v1.receipt"));
        var log = new ArrayList<String>();
        // Incomplete catalogue: the start still succeeds and the receipt is untouched. The boundary
        // is simply withheld; nothing about the checkpoint path changes.
        Intake.incrementalStart(state(), admit("new"), log::add, BoundaryAdapters.incomplete());
        assertArrayEquals(receiptBefore,
                Files.readAllBytes(journal.toRealPath().resolve("full-catalogue-v1.receipt")));
        assertTrue(log.stream().anyMatch(line -> line.contains("INCREMENTAL admit=new")), log.toString());
        assertTrue(log.stream().noneMatch(line -> line.contains("bootstrap")), log.toString());
        // And the anchor upgrade still runs on this path, with an incomplete catalogue.
        openedRounds.add(500L);
        var upgradeLog = new ArrayList<String>();
        Intake.incrementalStart(state(), admit("new"), upgradeLog::add, BoundaryAdapters.incomplete());
        assertTrue(upgradeLog.stream().anyMatch(line -> line.contains("anchor upgraded")), upgradeLog.toString());
        // A moved-ledger receipt still fails closed regardless of catalogue completeness.
        openedRounds.clear();
        openedRounds.add(900L);
        var refusal = assertThrows(IOException.class,
                () -> Intake.incrementalStart(state(), admit("new"), line -> { }, BoundaryAdapters.incomplete()));
        assertTrue(refusal.getMessage().contains("absent or unattested"), refusal.getMessage());
    }

    /** A recorded 0 is refused on READ: it would otherwise admit the entire catalogue. */
    @Test void aRecordedZeroBoundaryIsRefusedOnRead() throws Exception {
        openedRounds.add(184L);
        state().complete();
        Intake.incrementalStart(state(), admit("new"), line -> { }, new BoundaryAdapters(3000));
        Files.writeString(boundaryFile(), "babycdf-admission-v1\ngovernor\n0\n");
        var refusal = assertThrows(IOException.class, () -> state().recordedBoundary());
        assertTrue(refusal.getMessage().contains("must be a positive number"), refusal.getMessage());
        assertTrue(refusal.getMessage().contains("admit the entire catalogue"), refusal.getMessage());
        // Refused, not repaired.
        assertEquals("babycdf-admission-v1\ngovernor\n0\n", Files.readString(boundaryFile()));
        // And 0 can never be WRITTEN either, so the file cannot legitimately come to hold it.
        Files.delete(boundaryFile());
        var write = assertThrows(IOException.class, () -> state().establishBoundary(0));
        assertTrue(write.getMessage().contains("must be a positive number"), write.getMessage());
        assertFalse(state().boundaryPresent());
    }

    /** A boundary written for another governor/package is refused, never adopted. */
    @Test void aForeignBoundaryIsRefused() throws Exception {
        openedRounds.add(184L);
        state().complete();
        Intake.incrementalStart(state(), admit("new"), line -> { }, new BoundaryAdapters(3000));
        var foreign = new IntakeLifecycleState(journal.toRealPath(), "attacker", Intake.ledgerAnchor(catalogue()));
        var refusal = assertThrows(IOException.class, foreign::recordedBoundary);
        assertTrue(refusal.getMessage().contains("incompatible INCREMENTAL admission boundary"),
                refusal.getMessage());
    }

    /** A tampered boundary fails closed rather than being read as a number or silently repaired. */
    @Test void aTamperedBoundaryFailsClosed() throws Exception {
        openedRounds.add(184L);
        state().complete();
        Intake.incrementalStart(state(), admit("new"), line -> { }, new BoundaryAdapters(3000));
        String original = Files.readString(boundaryFile());
        for (String tampered : List.of(
                "babycdf-admission-v1\ngovernor\nnot-a-number\n",
                "babycdf-admission-v1\ngovernor\n-5\n",
                "babycdf-admission-v1\ngovernor\n3000 injected\n",
                "babycdf-admission-v1\ngovernor\n007\n",
                "babycdf-admission-v9\ngovernor\n3000\n",
                "")) {
            Files.writeString(boundaryFile(), tampered);
            assertThrows(IOException.class, () -> state().recordedBoundary(),
                    "tampered boundary must fail closed: " + tampered);
            // Refused, never rewritten into something acceptable.
            assertEquals(tampered, Files.readString(boundaryFile()));
        }
        Files.writeString(boundaryFile(), original);
        assertEquals(3000, state().recordedBoundary().orElseThrow());
    }

    @Test void anOversizedBoundaryFileIsRefused() throws Exception {
        openedRounds.add(184L);
        state().complete();
        Intake.incrementalStart(state(), admit("new"), line -> { }, new BoundaryAdapters(3000));
        Files.writeString(boundaryFile(), "x".repeat(4097));
        var refusal = assertThrows(IOException.class, () -> state().recordedBoundary());
        assertTrue(refusal.getMessage().contains("unusable INCREMENTAL admission boundary file"),
                refusal.getMessage());
    }

    @Test void aNegativeCandidateBoundaryIsRefused() throws Exception {
        openedRounds.add(184L);
        state().complete();
        var refusal = assertThrows(IOException.class, () -> state().establishBoundary(-1));
        assertTrue(refusal.getMessage().contains("must be a positive number"), refusal.getMessage());
        assertFalse(state().boundaryPresent());
    }

    /** An invalid admit value still fails before any boundary or checkpoint work. */
    @Test void anInvalidAdmitValueWritesNoBoundary() throws Exception {
        openedRounds.add(184L);
        assertThrows(IllegalArgumentException.class, () -> Intake.incrementalStart(state(),
                admit("newer"), line -> fail("no narration"), new BoundaryAdapters(3000)));
        assertFalse(state().boundaryPresent(), "a rejected configuration must write no boundary");
        assertFalse(state().checkpointPresent(), "a rejected configuration must write no checkpoint");
    }

    /** Without adapters the start still works; it simply establishes no boundary. */
    @Test void aStartWithoutAdaptersEstablishesNoBoundary() throws Exception {
        openedRounds.add(184L);
        state().complete();
        Intake.incrementalStart(state(), admit("new"), line -> { });
        assertFalse(state().boundaryPresent());
    }

    // ----- the retry as the real lifecycle actually runs it -----

    /**
     * Adapters that record the ORDER of everything the lifecycle drives.
     *
     * <p>{@link BoundaryAdapters} proves the retry in isolation, by calling
     * {@code establishAdmissionBoundary} directly. That cannot see the thing most likely to break:
     * the retry lives inside the catalogue lambda {@code explicitLifecycle} builds, between
     * {@code sweep()} and the open cycle, and ordering there is the whole point. A boundary pushed
     * AFTER the cycle it is supposed to govern would leave that first cycle admitting on an unset
     * boundary, and every assertion in this file would still pass. So this fake records one ordered
     * trace and the tests below assert positions in it.
     *
     * <p>The high-water flips to complete when the sweep runs, which is exactly the real sequencing:
     * {@code incrementalStart} runs BEFORE the first sweep, so the first read is necessarily
     * incomplete, and the sweep is what makes a trustworthy mark exist.
     */
    private static final class OrderedAdapters implements Intake.LifecycleAdapters {
        final List<String> trace = new ArrayList<>();
        final List<Long> applied = new ArrayList<>();
        private java.util.OptionalLong highWater = java.util.OptionalLong.empty();
        private final long completesAt;
        private final int sweepsBeforeComplete;
        int highWaterReads;
        int sweeps;
        /** @param sweepsBeforeComplete how many sweeps must run before the catalogue is complete */
        OrderedAdapters(long completesAt, int sweepsBeforeComplete) {
            this.completesAt = completesAt; this.sweepsBeforeComplete = sweepsBeforeComplete;
        }
        public void sweep() {
            trace.add("sweep");
            if (++sweeps >= sweepsBeforeComplete) highWater = java.util.OptionalLong.of(completesAt);
        }
        public String openCycle() { trace.add("open"); return "idle"; }
        public IntakeLifecycleState.LedgerAnchor anchor() {
            return new IntakeLifecycleState.LedgerAnchor() {
                public String snapshot() { return "anchor"; }
                public void verify(String recorded) { }
            };
        }
        public java.util.OptionalLong catalogueHighWater() {
            highWaterReads++;
            trace.add(highWater.isPresent() ? "high-water:" + highWater.getAsLong() : "high-water:empty");
            return highWater;
        }
        public void admissionBoundary(long boundary) {
            trace.add("boundary:" + boundary); applied.add(boundary);
        }
        public IntakeComposition composition(IntakeActions.Catalogue catalogue) {
            // Empty environment: the delegated action is disabled before any RPC is opened.
            return IntakeComposition.configured(Map.of(), 6865, "opener", "impl", "governor", "user",
                    Path.of(System.getProperty("java.io.tmpdir")), catalogue);
        }
        public void close() { trace.add("close"); }
    }

    private String[] lifecycleArgs() throws Exception {
        return new String[]{"--automatic-source", "6865", "opener", "impl", "demo", "governor", "user",
                journal.toRealPath().toString()};
    }

    /**
     * The same state binding the real entry point derives from {@link #lifecycleArgs()}.
     *
     * <p>Two things must match {@code explicitLifecycle}, and both caused a real refusal before any
     * cycle ran. It binds the journal to {@code party\nimpl\ndemo\ngovernor}, so the plain
     * {@link #state()} above, bound to {@code "governor"} alone, is a DIFFERENT journal identity.
     * And it builds the state from {@code adapters.anchor()}, so the recorded anchor must be the
     * adapters' own, not a catalogue-derived one, or the monotone upgrade check refuses it.
     */
    private IntakeLifecycleState productionState() throws Exception {
        return new IntakeLifecycleState(journal.toRealPath(), "opener\nimpl\ndemo\ngovernor",
                new OrderedAdapters(0, 1).anchor());
    }

    private static Map<String, String> incrementalNew() {
        return Map.of("INTAKE_LIFECYCLE", "incremental", "INTAKE_DISCOVERY_MODE", "live",
                IntakeIncrementalAdmit.VARIABLE, "new");
    }

    /**
     * An injectable pause that stops the lifecycle loop after a bounded number of cycles.
     *
     * <p>No real sleep and no {@code System.exit}: the loop is ended by interrupting it, which is
     * the mechanism the existing lifecycle tests use, so the adapters still close normally.
     */
    private static Intake.Pause cycles(int allowed) {
        var remaining = new java.util.concurrent.atomic.AtomicInteger(allowed);
        return millis -> {
            if (remaining.decrementAndGet() <= 0) throw new InterruptedException("bounded test cycles");
        };
    }

    /**
     * THE RETRY, through the real entry point. The first high-water read is incomplete, the sweep
     * makes it complete, and the boundary is then recorded and pushed WITHIN THE SAME PROCESS.
     *
     * <p>The ordering assertions are the substance. The boundary must be pushed before the open
     * cycle it governs, because a cycle that opens first would admit against an unset boundary.
     */
    @Test void theRetryInsideTheCatalogueLambdaEstablishesTheBoundaryBeforeTheOpenCycle() throws Exception {
        openedRounds.add(184L);
        productionState().complete();
        // Completes on the first sweep, which is the earliest the retry can succeed.
        var adapters = new OrderedAdapters(3400, 1);
        assertThrows(InterruptedException.class, () -> Intake.explicitLifecycle(lifecycleArgs(),
                incrementalNew(), config -> adapters, cycles(1)));
        // Recorded in THIS process: no restart was needed.
        assertEquals(3400, productionState().recordedBoundary().orElseThrow());
        assertEquals(List.of(3400L), adapters.applied);
        // The start read an incomplete catalogue, because it runs before the first sweep.
        assertEquals("high-water:empty", adapters.trace.getFirst(), adapters.trace.toString());
        int boundary = adapters.trace.indexOf("boundary:3400");
        int firstOpen = adapters.trace.indexOf("open");
        int sweep = adapters.trace.indexOf("sweep");
        assertTrue(boundary >= 0, adapters.trace.toString());
        assertTrue(firstOpen >= 0, adapters.trace.toString());
        // Sweep, then boundary, then open: the boundary governs the very first cycle that opens.
        assertTrue(sweep < boundary, "the boundary must be taken after a sweep: " + adapters.trace);
        assertTrue(boundary < firstOpen, "the boundary must be pushed before the open cycle: " + adapters.trace);
        // Exactly two reads: the incomplete one at start and the successful retry. Not one per cycle.
        assertEquals(2, adapters.highWaterReads, adapters.trace.toString());
    }

    /**
     * While the catalogue stays incomplete the retry keeps trying and nothing is admitted, then the
     * sweep that finally completes records the boundary, still inside one process.
     */
    @Test void theRetryKeepsWithholdingTheBoundaryUntilASweepCompletes() throws Exception {
        openedRounds.add(184L);
        productionState().complete();
        // Three sweeps are needed, so the first two cycles must record and admit nothing.
        var adapters = new OrderedAdapters(3600, 3);
        assertThrows(InterruptedException.class, () -> Intake.explicitLifecycle(lifecycleArgs(),
                incrementalNew(), config -> adapters, cycles(3)));
        assertEquals(3, adapters.sweeps, adapters.trace.toString());
        assertEquals(3600, productionState().recordedBoundary().orElseThrow());
        assertEquals(List.of(3600L), adapters.applied, "the boundary is pushed exactly once");
        // Two cycles opened with no boundary in force, which admits nothing, and that is the
        // intended wait: the scheduler-side proof that an unset boundary admits nothing is
        // IncrementalAdmitNewSchedulerTest.newWithNoBoundarySetAdmitsNothingAndCostsNothing.
        int boundary = adapters.trace.indexOf("boundary:3600");
        assertTrue(boundary > adapters.trace.indexOf("open"), adapters.trace.toString());
        // Still ordered correctly on the cycle that does establish it.
        assertTrue(adapters.trace.lastIndexOf("sweep") < boundary, adapters.trace.toString());
        assertTrue(boundary < adapters.trace.lastIndexOf("open"), adapters.trace.toString());
    }

    /**
     * Once established the retry stops: no further high-water read happens on later cycles, and the
     * boundary is never pushed twice. Without the pending flag this would re-read every cycle.
     */
    @Test void theRetryStopsOnceTheBoundaryExistsAndNeverPushesItTwice() throws Exception {
        openedRounds.add(184L);
        productionState().complete();
        var adapters = new OrderedAdapters(3700, 1);
        assertThrows(InterruptedException.class, () -> Intake.explicitLifecycle(lifecycleArgs(),
                incrementalNew(), config -> adapters, cycles(4)));
        assertEquals(4, adapters.sweeps, adapters.trace.toString());
        // Two reads only: the incomplete start and the one successful retry, across four cycles.
        assertEquals(2, adapters.highWaterReads, adapters.trace.toString());
        assertEquals(List.of(3700L), adapters.applied, "the boundary must be pushed once, not per cycle");
        assertEquals(1, adapters.trace.stream().filter(entry -> entry.startsWith("boundary:")).count(),
                adapters.trace.toString());
    }

    /**
     * The empty-catalogue reason is stated ONCE per process, not once per cycle.
     *
     * <p>A legitimately empty catalogue keeps the boundary pending forever, so the retry runs on
     * every cycle and used to restate the same sentence every time. The retry is unchanged; only
     * the narration is deduplicated, so the operator still learns the reason, once.
     */
    @Test void theUnchangedWithheldReasonIsStatedOncePerProcessNotOncePerCycle() throws Exception {
        openedRounds.add(184L);
        productionState().complete();
        var output = new java.io.ByteArrayOutputStream();
        var original = System.out;
        // An empty catalogue: completedHighWater reports 0, so the boundary is withheld every cycle.
        var adapters = new OrderedAdapters(0, 1);
        try {
            System.setOut(new java.io.PrintStream(output, true, java.nio.charset.StandardCharsets.UTF_8));
            assertThrows(InterruptedException.class, () -> Intake.explicitLifecycle(lifecycleArgs(),
                    incrementalNew(), config -> adapters, cycles(4)));
        } finally {
            System.setOut(original);
        }
        assertFalse(productionState().boundaryPresent(), "an empty catalogue must still record no boundary");
        assertTrue(adapters.applied.isEmpty(), "nothing may be admitted without a boundary");
        // The retry itself still ran every cycle: four sweeps, and a read for each plus the start.
        assertEquals(4, adapters.sweeps, adapters.trace.toString());
        assertEquals(5, adapters.highWaterReads, adapters.trace.toString());
        String printed = output.toString(java.nio.charset.StandardCharsets.UTF_8);
        long stated = printed.lines().filter(line -> line.contains("the ledger catalogue is empty")).count();
        assertEquals(1, stated, "the unchanged reason must be stated once, not per cycle:\n" + printed);
    }
}
