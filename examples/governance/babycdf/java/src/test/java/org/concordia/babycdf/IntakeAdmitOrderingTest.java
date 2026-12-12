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
 * S6: the admit vocabulary reaching the batch summary, and the S5 carry-over that adapters must
 * close BEFORE the process-exit seam is invoked.
 */
class IntakeAdmitOrderingTest {
    @TempDir Path journal;

    // ----- close-before-exit ordering (S5 carry-over a) -----

    /**
     * Adapters recording into a SHARED ordering log together with the exit seam, which is the only
     * way to observe their relative order. The previous test recorded closes and exits in two
     * separate lists, so it could assert that both happened but never that close came first.
     */
    static final class OrderingAdapters implements Intake.LifecycleAdapters {
        private final List<String> order;
        private final IntakeBatchOutcome.Summary summary;
        private final IOException failure;
        OrderingAdapters(List<String> order, IntakeBatchOutcome.Summary summary, IOException failure) {
            this.order = order; this.summary = summary; this.failure = failure;
        }
        public boolean catalogueReady() { return true; }
        public void sweep() { order.add("sweep"); }
        public String openCycle() { order.add("open"); return "idle"; }
        public IntakeLifecycleState.LedgerAnchor anchor() {
            order.add("anchor");
            return new IntakeLifecycleState.LedgerAnchor() {
                public String snapshot() { return "anchor"; }
                public void verify(String recorded) { }
            };
        }
        public IntakeBatchOutcome.Summary batch(IntakeBatchConfig config) throws IOException {
            order.add("batch");
            if (failure != null) throw failure;
            return summary;
        }
        public IntakeComposition composition(IntakeActions.Catalogue catalogue) {
            order.add("composition");
            return IntakeComposition.configured(Map.of(), 6865, "opener", "impl", "governor", "user",
                    Path.of(System.getProperty("java.io.tmpdir")), catalogue);
        }
        public void close() { order.add("close"); }
    }

    private String[] args() throws Exception {
        return new String[]{"--automatic-source", "6865", "opener", "impl", "demo", "governor", "user",
                journal.toRealPath().toString()};
    }

    private static Map<String, String> batchEnv() {
        return Map.of("INTAKE_LIFECYCLE", "batch", "INTAKE_DISCOVERY_MODE", "live",
                IntakeBatchConfig.KIND, "proposals", IntakeBatchConfig.INDEX, "1", IntakeBatchConfig.SIZE, "50");
    }

    private static IntakeBatchOutcome.Summary summary(IntakeBatchOutcome outcome) {
        var partition = new IntakeBatchPartition("proposal", List.of(100L), Map.of(100L, Instant.EPOCH), 50);
        var summary = new IntakeBatchOutcome.Summary(partition, 1);
        summary.record(100L, IntakeBatchOutcome.SourceOutcome.of(outcome));
        return summary;
    }

    /**
     * In production the exit seam is {@code System::exit}, which never returns. Calling it inside
     * the try-with-resources block would therefore terminate the JVM before {@code close()} ran,
     * leaving the opener journal lock and the ledger channel behind.
     */
    @Test void replayEnabledNormalEntrypointStillDispatchesBatch() throws Exception {
        var environment=new java.util.HashMap<>(batchEnv());
        environment.put(HistoricalDecisionReplay.ENABLED,"true");
        environment.put(HistoricalDecisionReplay.AUTHORIZATION_CID,"authorization");
        environment.put(HistoricalDecisionReplay.DELEGATE,"opener");
        var arguments=args();
        assertFalse(Intake.historicalReplay(arguments,environment));
        var order=new ArrayList<String>();
        assertTrue(Intake.explicitLifecycle(arguments,environment,
                config->new OrderingAdapters(order,summary(IntakeBatchOutcome.OPENED),null),
                millis->fail("batch must not pause"),status->order.add("exit:"+status)));
        assertEquals(List.of("batch","close","exit:0"),order);
    }

    @Test void adaptersCloseBeforeTheExitSeamIsInvoked() throws Exception {
        var order = new ArrayList<String>();
        assertTrue(Intake.explicitLifecycle(args(), batchEnv(),
                config -> new OrderingAdapters(order, summary(IntakeBatchOutcome.OPENED), null),
                millis -> fail("BATCH must not pause"),
                status -> order.add("exit:" + status)));
        // The exact sequence, which is what proves the ordering rather than mere co-occurrence.
        assertEquals(List.of("batch", "close", "exit:0"), order);
        assertTrue(order.indexOf("close") < order.indexOf("exit:0"), order.toString());
    }

    /** The ordering must hold for a non-zero exit too, not only the happy path. */
    @Test void theOrderingHoldsForEveryExitCode() throws Exception {
        var codes = new java.util.LinkedHashMap<IntakeBatchOutcome, Integer>();
        codes.put(IntakeBatchOutcome.OPENED, 0);
        codes.put(IntakeBatchOutcome.SUBMISSION_UNCERTAIN, 2);
        codes.put(IntakeBatchOutcome.BLOCKED, 3);
        codes.put(IntakeBatchOutcome.IDENTITY_MISMATCH, 5);
        for (var entry : codes.entrySet()) {
            var order = new ArrayList<String>();
            assertTrue(Intake.explicitLifecycle(args(), batchEnv(),
                    config -> new OrderingAdapters(order, summary(entry.getKey()), null),
                    millis -> fail("no pause"), status -> order.add("exit:" + status)));
            assertEquals(List.of("batch", "close", "exit:" + entry.getValue()), order, entry.getKey().name());
        }
    }

    /** A failed batch still closes, and still never reaches the exit seam. */
    @Test void aFailedBatchClosesAndNeverExits() throws Exception {
        var order = new ArrayList<String>();
        var failure = assertThrows(IOException.class, () -> Intake.explicitLifecycle(args(), batchEnv(),
                config -> new OrderingAdapters(order, null, new IOException("chunk collection failed")),
                millis -> fail("no pause"), status -> order.add("exit:" + status)));
        assertEquals("chunk collection failed", failure.getMessage());
        assertEquals(List.of("batch", "close"), order);
    }

    /** FULL and INCREMENTAL never touch the exit seam at all. */
    @Test void nonBatchLifecyclesNeverInvokeTheExitSeam() throws Exception {
        var order = new ArrayList<String>();
        var full = new IntakeLifecycleTest.WiringFake(
                new java.util.concurrent.atomic.AtomicReference<>("anchor-a"),
                List.of("opened", "idle"), journal.toRealPath());
        assertTrue(Intake.explicitLifecycle(args(),
                Map.of("INTAKE_LIFECYCLE", "full", "INTAKE_DISCOVERY_MODE", "live"),
                config -> full, millis -> fail("FULL must not pause"), status -> order.add("exit:" + status)));
        assertTrue(order.isEmpty(), order.toString());
        assertTrue(full.closed);
    }

    // ----- the admit skip reason reaches the summary (S5 carry-over d vocabulary) -----

    @Test void theAdmitDisabledSkipReasonIsReportedUnderItsOwnKey() {
        var partition = new IntakeBatchPartition("proposal", List.of(100L, 200L),
                Map.of(100L, Instant.EPOCH, 200L, Instant.EPOCH.plusSeconds(1)), 50);
        var summary = new IntakeBatchOutcome.Summary(partition, 1);
        summary.record(100L, IntakeBatchOutcome.SourceOutcome.skipped(
                IntakeBatchOutcome.SkipReason.INCREMENTAL_ADMIT_DISABLED));
        summary.record(200L, IntakeBatchOutcome.SourceOutcome.of(IntakeBatchOutcome.OPENED));
        assertTrue(summary.complete());
        assertTrue(summary.summaryLine().contains(" skipped_incremental_admit_disabled=1"), summary.summaryLine());
        assertEquals(0, summary.exitCode(), "a withheld admission is not a failure");
    }

    /** The scheduler's own reason string must match the enum key, as the vocabulary test requires. */
    @Test void theInvalidPinAndConflictReasonsMapToTheirOwnSkipReasons() {
        assertEquals(IntakeBatchOutcome.SkipReason.INVALID_PIN_SCHEMA,
                SourceOpenerScheduler.skipReason("invalid_pin_schema"));
        assertEquals(IntakeBatchOutcome.SkipReason.ROUND_EVIDENCE_CONFLICT,
                SourceOpenerScheduler.skipReason("round_evidence_conflict"));
        assertEquals(IntakeBatchOutcome.SkipReason.INCREMENTAL_ADMIT_DISABLED,
                SourceOpenerScheduler.skipReason("incremental_admit_disabled"));
        // An unknown reason still degrades to the incomplete-pin default rather than throwing.
        assertEquals(IntakeBatchOutcome.SkipReason.NO_COMPLETE_READY_PIN,
                SourceOpenerScheduler.skipReason("something_new"));
        assertEquals(IntakeBatchOutcome.SkipReason.NO_COMPLETE_READY_PIN,
                SourceOpenerScheduler.skipReason(null));
    }
}
