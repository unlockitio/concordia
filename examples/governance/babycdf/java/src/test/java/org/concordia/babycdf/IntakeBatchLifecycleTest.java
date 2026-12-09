// SPDX-License-Identifier: Apache-2.0
package org.concordia.babycdf;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import static org.junit.jupiter.api.Assertions.*;

/**
 * The BATCH lifecycle through the real {@code Intake.explicitLifecycle} entry point.
 *
 * <p>Covers the two things only the entry point can show: that a batch writes NO FULL checkpoint
 * and requires none, and that the batch's exit code actually reaches the process-exit seam.
 */
class IntakeBatchLifecycleTest {
    @TempDir Path journal;

    /** Adapters fake recording what the entry point drove. */
    static final class Adapters implements Intake.LifecycleAdapters {
        final List<String> calls = new ArrayList<>();
        final IntakeBatchOutcome.Summary summary;
        final IOException failure;
        boolean closed;
        Adapters(IntakeBatchOutcome.Summary summary) { this(summary, null); }
        Adapters(IntakeBatchOutcome.Summary summary, IOException failure) {
            this.summary = summary; this.failure = failure;
        }
        public boolean catalogueReady() { return true; }
        public void sweep() { calls.add("sweep"); }
        public String openCycle() { calls.add("open"); return "idle"; }
        public IntakeLifecycleState.LedgerAnchor anchor() {
            calls.add("anchor");
            return new IntakeLifecycleState.LedgerAnchor() {
                public String snapshot() { return "anchor"; }
                public void verify(String recorded) { }
            };
        }
        public IntakeBatchOutcome.Summary batch(IntakeBatchConfig config) throws IOException {
            calls.add("batch:" + config.kind() + ":" + config.index() + ":" + config.size());
            if (failure != null) throw failure;
            return summary;
        }
        public IntakeComposition composition(IntakeActions.Catalogue catalogue) {
            calls.add("composition");
            return IntakeComposition.configured(Map.of(), 6865, "opener", "impl", "governor", "user",
                    Path.of(System.getProperty("java.io.tmpdir")), catalogue);
        }
        public void close() { closed = true; calls.add("close"); }
    }

    private String[] args() throws Exception {
        return new String[]{"--automatic-source", "6865", "opener", "impl", "demo", "governor", "user",
                journal.toRealPath().toString()};
    }

    private static Map<String, String> env(String kind, String index, String size) {
        var values = new java.util.HashMap<String, String>();
        values.put("INTAKE_LIFECYCLE", "batch");
        values.put("INTAKE_DISCOVERY_MODE", "live");
        if (kind != null) values.put(IntakeBatchConfig.KIND, kind);
        if (index != null) values.put(IntakeBatchConfig.INDEX, index);
        if (size != null) values.put(IntakeBatchConfig.SIZE, size);
        return values;
    }

    private static IntakeBatchOutcome.Summary summary(IntakeBatchOutcome outcome) {
        var partition = new IntakeBatchPartition("proposal", List.of(100L), Map.of(100L, Instant.EPOCH), 50);
        var summary = new IntakeBatchOutcome.Summary(partition, 1);
        summary.record(100L, outcome == IntakeBatchOutcome.SKIPPED
                ? IntakeBatchOutcome.SourceOutcome.skipped(IntakeBatchOutcome.SkipReason.UNREADABLE_PIN)
                : IntakeBatchOutcome.SourceOutcome.of(outcome));
        return summary;
    }

    @Test void catalogueBecomingReadyDuringWaitRunsBatchWithoutSweeping() throws Exception {
        var reads=new java.util.concurrent.atomic.AtomicInteger();var pauses=new ArrayList<Long>();
        var adapters=new Intake.LifecycleAdapters() {
            public boolean catalogueReady() { return reads.incrementAndGet()>=3; }
            public void sweep() { fail("no batch catalogue writes"); }
            public String openCycle() { return "idle"; }
            public IntakeLifecycleState.LedgerAnchor anchor() { throw new AssertionError("no lifecycle anchor"); }
            public IntakeComposition composition(IntakeActions.Catalogue catalogue) { throw new AssertionError("no composition"); }
            public void close() {}
        };
        assertTrue(Intake.awaitCatalogue(adapters,Map.of("INTAKE_BATCH_CATALOGUE_WAIT_MILLIS","2500"),pauses::add,line->fail(line)));
        assertEquals(List.of(1000L,1000L),pauses);
    }
    @Test void unavailableCatalogueWaitIsBoundedAndNeverSweeps() throws Exception {
        var pauses=new ArrayList<Long>(); var logs=new ArrayList<String>();
        var adapters=new Intake.LifecycleAdapters() {
            public void sweep() { fail("BATCH must never sweep"); }
            public String openCycle() { return "idle"; }
            public IntakeLifecycleState.LedgerAnchor anchor() { throw new AssertionError("no lifecycle anchor"); }
            public IntakeComposition composition(IntakeActions.Catalogue catalogue) { throw new AssertionError("no composition"); }
            public void close() {}
        };
        assertFalse(Intake.awaitCatalogue(adapters,Map.of("INTAKE_BATCH_CATALOGUE_WAIT_MILLIS","2500"),pauses::add,logs::add));
        assertEquals(List.of(1000L,1000L,500L),pauses);
        assertEquals(List.of("[Intake] batch catalogue unavailable: no completed full generation; start up or INCREMENTAL; exit 4"),logs);
        var exits=new ArrayList<Integer>();
        var environment=new java.util.HashMap<>(env("proposals","1","50"));
        environment.put("INTAKE_BATCH_CATALOGUE_WAIT_MILLIS","1");
        assertTrue(Intake.explicitLifecycle(args(),environment,c->adapters,pauses::add,exits::add));
        assertEquals(List.of(4),exits);
    }
    @Test void batchRunsTheChunkAndExitsWithItsCode() throws Exception {
        var adapters = new Adapters(summary(IntakeBatchOutcome.OPENED));
        var exits = new ArrayList<Integer>();
        assertTrue(Intake.explicitLifecycle(args(), env("proposals", "1", "50"),
                config -> adapters, millis -> fail("BATCH must not pause"), exits::add));
        assertEquals(List.of("batch:proposals:1:50", "close"), adapters.calls);
        assertEquals(List.of(0), exits);
        assertTrue(adapters.closed);
    }

    @Test void theExitCodeReachingTheSeamIsTheSummaryExitCode() throws Exception {
        var cases = new java.util.LinkedHashMap<IntakeBatchOutcome, Integer>();
        cases.put(IntakeBatchOutcome.OPENED, 0);
        cases.put(IntakeBatchOutcome.OPENED_ELSEWHERE_DIVERGED, 0);
        cases.put(IntakeBatchOutcome.SKIPPED, 0);
        cases.put(IntakeBatchOutcome.SUBMISSION_UNCERTAIN, 2);
        cases.put(IntakeBatchOutcome.BLOCKED, 3);
        cases.put(IntakeBatchOutcome.IDENTITY_MISMATCH, 5);
        for (var entry : cases.entrySet()) {
            var exits = new ArrayList<Integer>();
            var summary = summary(entry.getKey());
            assertTrue(Intake.explicitLifecycle(args(), env("proposals", "1", "50"),
                    config -> new Adapters(summary), millis -> fail("no pause"), exits::add));
            assertEquals(List.of(entry.getValue()), exits, entry.getKey().name());
        }
    }

    @Test void batchWritesNoFullCheckpointAndRequiresNone() throws Exception {
        var adapters = new Adapters(summary(IntakeBatchOutcome.OPENED));
        var exits = new ArrayList<Integer>();
        // No prior FULL exists in this journal, yet BATCH runs: it requires no checkpoint.
        assertTrue(Intake.explicitLifecycle(args(), env("proposals", "1", "50"),
                config -> adapters, millis -> fail("no pause"), exits::add));
        // The anchor is never consulted, because no lifecycle state is touched at all.
        assertFalse(adapters.calls.contains("anchor"), adapters.calls.toString());
        // And the batch leaves no completed checkpoint behind: INCREMENTAL still refuses.
        var state = new IntakeLifecycleState(journal.toRealPath(),
                "opener\nimpl\ndemo\ngovernor", adapters.anchor());
        assertThrows(IOException.class, state::requireCompleted,
                "a batch must not satisfy INCREMENTAL's completed-FULL precondition");
    }

    @Test void repeatedBatchRunsNeverCompleteTheFullCheckpoint() throws Exception {
        for (int run = 0; run < 3; run++) {
            var exits = new ArrayList<Integer>();
            assertTrue(Intake.explicitLifecycle(args(), env("proposals", "1", "50"),
                    config -> new Adapters(summary(IntakeBatchOutcome.OPENED)), millis -> fail("no pause"), exits::add));
            assertEquals(List.of(0), exits);
        }
        var anchor = new IntakeLifecycleState.LedgerAnchor() {
            public String snapshot() { return "anchor"; }
            public void verify(String recorded) { }
        };
        assertThrows(IOException.class,
                () -> new IntakeLifecycleState(journal.toRealPath(), "opener\nimpl\ndemo\ngovernor", anchor)
                        .requireCompleted());
    }

    @Test void invalidBatchConfigurationFailsBeforeAdaptersOpen() throws Exception {
        for (Map<String, String> invalid : List.of(env("proposal", "1", null), env(null, "1", null),
                env("proposals", null, null), env("proposals", "0", null), env("proposals", "1", "1001"))) {
            assertThrows(IllegalArgumentException.class, () -> Intake.explicitLifecycle(args(), invalid,
                    config -> { throw new IOException("adapters must not be built"); },
                    millis -> fail("no pause"), status -> fail("no exit")));
        }
    }

    @Test void aBatchFailureDoesNotExitZero() throws Exception {
        var adapters = new Adapters(null, new IOException("chunk collection failed"));
        var failure = assertThrows(IOException.class, () -> Intake.explicitLifecycle(args(),
                env("proposals", "1", "50"), config -> adapters, millis -> fail("no pause"),
                status -> fail("a failed batch must not reach the exit seam")));
        assertEquals("chunk collection failed", failure.getMessage());
        assertTrue(adapters.closed, "adapters must close on failure");
    }

    @Test void fullAndIncrementalRemainUnchangedByTheBatchBranch() throws Exception {
        // FULL still sweeps, opens, checkpoints and never builds delegated adapters.
        var full = new IntakeLifecycleTest.WiringFake(
                new java.util.concurrent.atomic.AtomicReference<>("anchor-a"),
                List.of("opened", "idle"), journal.toRealPath());
        assertTrue(Intake.explicitLifecycle(args(),
                Map.of("INTAKE_LIFECYCLE", "full", "INTAKE_DISCOVERY_MODE", "live"),
                config -> full, millis -> fail("FULL must not pause")));
        assertEquals(List.of("sweep", "open:opened", "open:idle", "close"), full.calls);
        assertEquals(0, full.compositions);
        // And the FULL checkpoint it wrote is what INCREMENTAL consumes.
        new IntakeLifecycleState(journal.toRealPath(), "opener\nimpl\ndemo\ngovernor",
                full.anchor()).requireCompleted();
    }

    @Test void runLifecycleRefusesTheBatchLifecycle() throws Exception {
        var state = new IntakeLifecycleState(journal.toRealPath(), "governor",
                new IntakeLifecycleState.LedgerAnchor() {
                    public String snapshot() { return "anchor"; }
                    public void verify(String recorded) { }
                });
        var failure = assertThrows(IllegalArgumentException.class,
                () -> IntakeComposition.runLifecycle(IntakeLifecycle.BATCH, state,
                        () -> fail("no catalogue cycle"), millis -> fail("no pause"), 30000, line -> { }));
        assertTrue(failure.getMessage().contains("IntakeBatchDriver"), failure.getMessage());
    }

    @Test void batchEnablesTheVoteActionThatFullDisables() {
        var full = IntakeComposition.configured(Map.of("INTAKE_LIFECYCLE", "full"), "opener", "impl",
                "governor", "user", Path.of(System.getProperty("java.io.tmpdir")), () -> "catalogued",
                () -> { throw new IOException("no rpc"); },
                () -> { throw new IOException("no collector"); }, java.time.Clock.systemUTC());
        assertTrue(full.voteStatus().contains("disabled during FULL"), full.voteStatus());
        // BATCH does not take the FULL disable branch; it fails only for missing configuration.
        var batch = IntakeComposition.configured(Map.of("INTAKE_LIFECYCLE", "batch"), "opener", "impl",
                "governor", "user", Path.of(System.getProperty("java.io.tmpdir")), () -> "catalogued",
                () -> { throw new IOException("no rpc"); },
                () -> { throw new IOException("no collector"); }, java.time.Clock.systemUTC());
        assertFalse(batch.voteStatus().contains("disabled during FULL"), batch.voteStatus());
        assertTrue(batch.voteStatus().contains("not configured"), batch.voteStatus());
    }
}
