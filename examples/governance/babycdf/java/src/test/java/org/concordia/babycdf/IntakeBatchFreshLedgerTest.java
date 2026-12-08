// SPDX-License-Identifier: Apache-2.0
package org.concordia.babycdf;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.time.Instant;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * End-to-end batch behaviour over the driver, reproducing the live fresh-network failure and
 * pinning the fixed outcome.
 *
 * <p>On a fresh ledger every SourceObservationCredential is version 1, so its trailing
 * {@code previousDigest} Optional is elided from the wire and the pre-fix reconciliation threw
 * {@code BLOCKED: malformed field previousDigest} on every tick. The driver caught it, re-read the
 * snapshot and retried until the budget (chunk size + {@link IntakeBatchDriver#TICK_SLACK}) was
 * gone, so nothing opened and the run exited 2.
 */
class IntakeBatchFreshLedgerTest {

    /** Queue fake whose tick can fail the way the live defect did, per round. */
    static final class Queue implements IntakeBatchDriver.Queue {
        final Map<String, SourceOpenerQueue.Row> rows = new LinkedHashMap<>();
        final List<String> ticks = new ArrayList<>();
        /** Rounds whose reconciliation fails deterministically, as a malformed trailing Optional. */
        final Set<String> malformed = new LinkedHashSet<>();
        /** When true, a malformed round is terminated as blocked instead of aborting the tick. */
        boolean blockDeterministicFailures;
        int submissions;

        public List<SourceOpenerQueue.Row> snapshot() { return List.copyOf(rows.values()); }
        public List<SourceOpenerQueue.Row> identityMismatches() {
            return rows.values().stream()
                    .filter(row -> row.state() == SourceOpenerQueue.State.blocked
                            && "identity_mismatch".equals(row.reason())).toList();
        }
        public String tick(Set<String> roundScope) throws IOException {
            ticks.add("tick");
            for (var entry : List.copyOf(rows.entrySet())) {
                if (entry.getValue().state() != SourceOpenerQueue.State.queued) continue;
                if (!roundScope.contains(entry.getKey())) continue;
                if (malformed.contains(entry.getKey())) {
                    if (!blockDeterministicFailures)
                        // Pre-fix: the whole tick aborts, so this row is retried forever and every
                        // later row in the chunk never gets its turn.
                        throw new IOException("BLOCKED: malformed field previousDigest");
                    // Post-fix: the row is terminated as blocked and the drain continues.
                    rows.put(entry.getKey(), new SourceOpenerQueue.Row(entry.getValue().binding(),
                            SourceOpenerQueue.State.blocked, "malformed ledger evidence"));
                    continue;
                }
                submissions++;
                rows.put(entry.getKey(), new SourceOpenerQueue.Row(entry.getValue().binding(),
                        SourceOpenerQueue.State.proven_open, ""));
                return "opened";
            }
            return "idle";
        }
        Queue row(long number, SourceOpenerQueue.State state, String reason) {
            var binding = binding(number);
            rows.put(binding.roundId(), new SourceOpenerQueue.Row(binding, state, reason));
            return this;
        }
    }

    static SourceOpenerQueue.Binding binding(long number) {
        return new SourceOpenerQueue.Binding("org/repo", number, "proposal", "cid" + number, 1,
                "finger" + number, "evidence" + number, "round-" + number,
                Instant.parse("2026-01-01T00:00:00Z"), 10 + number, "[]", "", "");
    }

    static final class Catalogue implements IntakeBatchDriver.Catalogue {
        final Map<Long, Instant> updates = new LinkedHashMap<>();
        final List<Long> proposals = new ArrayList<>();
        public List<Long> inventory(String kind) { return kind.equals("proposal") ? proposals : List.of(); }
        public Map<Long, Instant> sourceUpdates() { return Map.copyOf(updates); }
        public Map<Long, Long> milestoneParents() { return Map.of(); }
        public Map<Long, SourceOpenerLedger.ParentState> parentStates(Set<Long> requested) { return Map.of(); }
        Catalogue proposal(long number, int second) {
            proposals.add(number); updates.put(number, Instant.EPOCH.plusSeconds(second)); return this;
        }
    }

    static final class Chunk implements IntakeBatchDriver.ChunkCycle {
        final Queue queue;
        Chunk(Queue queue) { this.queue = queue; }
        public Map<Long, IntakeBatchOutcome.SkipReason> collect(List<Long> chunk) {
            for (long number : chunk) {
                if (queue.rows.containsKey(binding(number).roundId())) continue;
                queue.row(number, SourceOpenerQueue.State.queued, "");
            }
            return Map.of();
        }
    }

    static IntakeBatchDriver.Votes noVotes() {
        return chunk -> new DelegatedVoteScanner.Result(List.of());
    }

    private static IntakeBatchDriver driver(Queue queue, Catalogue catalogue, List<String> log, int size) {
        return new IntakeBatchDriver(new IntakeBatchConfig("proposals", 1, size), catalogue,
                new Chunk(queue), queue, noVotes(), log::add);
    }

    @Test void freshLedgerVersionOneCredentialsOpenEveryRoundAndExitZero() throws Exception {
        var catalogue = new Catalogue();
        for (int i = 1; i <= 8; i++) catalogue.proposal(100L * i, i);
        var queue = new Queue();
        var log = new ArrayList<String>();
        var summary = driver(queue, catalogue, log, 50).run();
        assertEquals(8, summary.count(IntakeBatchOutcome.OPENED));
        assertEquals(0, summary.count(IntakeBatchOutcome.SUBMISSION_UNCERTAIN));
        assertEquals(0, summary.exitCode(), "a fresh ledger must open its rounds and exit 0");
        assertEquals(8, queue.submissions);
        assertTrue(log.stream().noneMatch(l -> l.contains("budget exhausted")), log.toString());
        assertTrue(log.stream().noneMatch(l -> l.contains("malformed field previousDigest")), log.toString());
    }

    /** The pre-fix behaviour, kept as a regression witness for the live symptom. */
    @Test void aDeterministicFailureThatAbortsTheTickExhaustsTheBudgetAndOpensNothing() throws Exception {
        var catalogue = new Catalogue();
        for (int i = 1; i <= 8; i++) catalogue.proposal(100L * i, i);
        var queue = new Queue();
        // The first round in the chunk fails deterministically and aborts the whole tick.
        queue.malformed.add("round-100");
        var log = new ArrayList<String>();
        var summary = driver(queue, catalogue, log, 50).run();
        assertEquals(0, summary.count(IntakeBatchOutcome.OPENED), "the live symptom: nothing opened");
        assertEquals(8, summary.count(IntakeBatchOutcome.SUBMISSION_UNCERTAIN));
        assertEquals(2, summary.exitCode());
        assertEquals(0, queue.submissions, "no row was ever submitted");
        // Budget is chunk size plus the fixed slack: exactly the 58 repeats seen live for size 50.
        assertEquals(8 + IntakeBatchDriver.TICK_SLACK, queue.ticks.size());
        assertEquals(58, 50 + IntakeBatchDriver.TICK_SLACK, "the live log's 58 repeats");
        assertTrue(log.stream().anyMatch(l -> l.contains("budget exhausted")), log.toString());
    }

    @Test void terminatingTheDeterministicFailureLetsEveryOtherRoundOpen() throws Exception {
        var catalogue = new Catalogue();
        for (int i = 1; i <= 8; i++) catalogue.proposal(100L * i, i);
        var queue = new Queue();
        queue.malformed.add("round-100");
        queue.blockDeterministicFailures = true;
        var log = new ArrayList<String>();
        var summary = driver(queue, catalogue, log, 50).run();
        // The one bad row is blocked; the other seven open instead of starving.
        assertEquals(7, summary.count(IntakeBatchOutcome.OPENED));
        assertEquals(1, summary.count(IntakeBatchOutcome.BLOCKED));
        assertEquals(0, summary.count(IntakeBatchOutcome.SUBMISSION_UNCERTAIN));
        // BLOCKED is a failed outcome, so the documented exit code for a partial failure is 3.
        assertEquals(3, summary.exitCode());
        assertEquals(7, queue.submissions);
        assertTrue(log.stream().noneMatch(l -> l.contains("budget exhausted")), log.toString());
    }
}
