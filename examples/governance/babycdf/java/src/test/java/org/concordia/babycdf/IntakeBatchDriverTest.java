// SPDX-License-Identifier: Apache-2.0
package org.concordia.babycdf;

import org.junit.jupiter.api.Test;
import java.io.IOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import static org.junit.jupiter.api.Assertions.*;

/**
 * BATCH lifecycle behaviour over fakes: ledger-only partitioning, chunk-only collection, the
 * tick-robustness contract, outcome accounting and exit codes.
 */
class IntakeBatchDriverTest {

    /** Ledger catalogue fake. Records every call so "no GitHub cost" stays checkable. */
    static final class Catalogue implements IntakeBatchDriver.Catalogue {
        final Map<Long, Instant> updates = new LinkedHashMap<>();
        final List<Long> proposals = new ArrayList<>();
        final List<Long> milestones = new ArrayList<>();
        final Map<Long, Long> parents = new LinkedHashMap<>();
        final Map<Long, SourceOpenerLedger.ParentState> states = new LinkedHashMap<>();
        final List<String> calls = new ArrayList<>();

        public List<Long> inventory(String kind) { calls.add("inventory:" + kind); return kind.equals("proposal") ? proposals : milestones; }
        public Map<Long, Instant> sourceUpdates() { calls.add("sourceUpdates"); return Map.copyOf(updates); }
        public Map<Long, Long> milestoneParents() { calls.add("milestoneParents"); return Map.copyOf(parents); }
        public Map<Long, SourceOpenerLedger.ParentState> parentStates(Set<Long> requested) {
            calls.add("parentStates:" + new java.util.TreeSet<>(requested));
            var result = new LinkedHashMap<Long, SourceOpenerLedger.ParentState>();
            for (long parent : requested)
                result.put(parent, states.getOrDefault(parent, SourceOpenerLedger.ParentState.ABSENT));
            return result;
        }
        Catalogue proposal(long number, int second) {
            proposals.add(number); updates.put(number, Instant.EPOCH.plusSeconds(second)); return this;
        }
        Catalogue milestone(long number, int second, long parent, SourceOpenerLedger.ParentState state) {
            milestones.add(number); updates.put(number, Instant.EPOCH.plusSeconds(second));
            parents.put(number, parent); states.put(parent, state); return this;
        }
    }

    /** Queue fake with scripted tick behaviour, including throwing after a durable success. */
    static final class Queue implements IntakeBatchDriver.Queue {
        final Map<String, SourceOpenerQueue.Row> rows = new LinkedHashMap<>();
        final List<String> ticks = new ArrayList<>();
        /** Round -> number of ticks that throw AFTER durably persisting the row as open. */
        final Map<String, Integer> throwAfterSuccess = new LinkedHashMap<>();
        /** Every scope the driver passed, so chunk scoping of the drain stays checkable. */
        final List<Set<String>> scopes = new ArrayList<>();
        boolean blockedEarly;
        int submissions;

        public List<SourceOpenerQueue.Row> snapshot() { return List.copyOf(rows.values()); }
        public List<SourceOpenerQueue.Row> identityMismatches() {
            return rows.values().stream()
                    .filter(row -> row.state() == SourceOpenerQueue.State.blocked
                            && "identity_mismatch".equals(row.reason())).toList();
        }
        public String tick(Set<String> roundScope) throws IOException {
            ticks.add("tick");
            scopes.add(Set.copyOf(roundScope));
            if (blockedEarly) return "blocked";
            for (var entry : List.copyOf(rows.entrySet())) {
                if (entry.getValue().state() != SourceOpenerQueue.State.queued) continue;
                // Honour the scope exactly as the real queue does: an out-of-scope row is skipped.
                if (!roundScope.contains(entry.getKey())) continue;
                submissions++;
                // Durable success happens BEFORE the acknowledgement is lost.
                rows.put(entry.getKey(), new SourceOpenerQueue.Row(entry.getValue().binding(),
                        SourceOpenerQueue.State.proven_open, ""));
                int remaining = throwAfterSuccess.getOrDefault(entry.getKey(), 0);
                if (remaining > 0) {
                    throwAfterSuccess.put(entry.getKey(), remaining - 1);
                    throw new IOException("lost acknowledgement for " + entry.getKey());
                }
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

    /** Collector fake: records exactly which numbers were asked for. */
    static class Chunk implements IntakeBatchDriver.ChunkCycle {
        final List<Long> collected = new ArrayList<>();
        final Map<Long, IntakeBatchOutcome.SkipReason> skips = new LinkedHashMap<>();
        final Queue queue;
        Chunk(Queue queue) { this.queue = queue; }
        final Set<Long> unusable = new java.util.HashSet<>();
        public Set<Long> unusable() { return unusable; }
        public Map<Long, IntakeBatchOutcome.SkipReason> collect(List<Long> chunk) {
            collected.addAll(chunk);
            for (long number : chunk) {
                // A source the collector skipped enqueues nothing, and a row the test pre-seeded
                // (already open, blocked, diverged) is existing journal state: never overwrite it.
                if (skips.containsKey(number)) continue;
                if (queue.rows.containsKey(binding(number).roundId())) continue;
                queue.row(number, SourceOpenerQueue.State.queued, "");
            }
            return Map.copyOf(skips);
        }
    }

    static IntakeBatchDriver.Votes noVotes() {
        return chunk -> new DelegatedVoteScanner.Result(List.of());
    }

    private static IntakeBatchDriver driver(IntakeBatchConfig config, Catalogue catalogue, Queue queue,
            IntakeBatchDriver.ChunkCycle chunk, IntakeBatchDriver.Votes votes, List<String> log) {
        return new IntakeBatchDriver(config, catalogue, chunk, queue, votes, log::add);
    }

    private static IntakeBatchConfig config(String kind, int index, int size) {
        return new IntakeBatchConfig(kind, index, size);
    }

    @Test void administrativeClosedChunkCreatesNoQueueSubmissionAndDoesNotStarveNextChunk() throws Exception {
        var catalogue = new Catalogue().proposal(100, 10).proposal(200, 20);
        var queue = new Queue();
        var chunk = new Chunk(queue);
        chunk.skips.put(100L,IntakeBatchOutcome.SkipReason.CLOSED_WITHOUT_VOTE);
        var log = new ArrayList<String>();
        var first=driver(config("proposals",1,1),catalogue,queue,chunk,noVotes(),log).run();
        assertEquals(1,first.size());
        assertEquals(1,first.count(IntakeBatchOutcome.CLOSED_WITHOUT_VOTE));
        assertEquals(0,first.count(IntakeBatchOutcome.OPENED));
        assertEquals(0,first.exitCode());
        assertTrue(queue.rows.isEmpty());
        assertEquals(0,queue.submissions);
        driver(config("proposals",2,1),catalogue,queue,chunk,noVotes(),log).run();
        assertEquals(List.of(100L,200L),chunk.collected);
        assertEquals(1,queue.submissions);
    }

    @Test void partitionUsesLedgerDataOnlyAndOrdersOldestFirst() throws Exception {
        var catalogue = new Catalogue().proposal(300, 30).proposal(100, 10).proposal(200, 20);
        var queue = new Queue();
        var log = new ArrayList<String>();
        var driver = driver(config("proposals", 1, 2), catalogue, queue, new Chunk(queue), noVotes(), log);
        var partition = driver.partition();
        // Oldest first by (updated_at, number): 100, 200, 300.
        assertEquals(List.of(100L, 200L), partition.batch(1));
        assertEquals(List.of(300L), partition.batch(2));
        assertEquals(2, partition.batchCount());
        // Only ledger reads were used to build the partition.
        assertTrue(catalogue.calls.stream().allMatch(call ->
                call.equals("sourceUpdates") || call.startsWith("inventory:")), catalogue.calls.toString());
    }

    @Test void onlyChunkNumbersAreCollectedAndTheStartLineListsThemExactly() throws Exception {
        var catalogue = new Catalogue().proposal(100, 10).proposal(200, 20).proposal(300, 30).proposal(400, 40);
        var queue = new Queue();
        var chunk = new Chunk(queue);
        var log = new ArrayList<String>();
        var summary = driver(config("proposals", 2, 2), catalogue, queue, chunk, noVotes(), log).run();
        // Batch 2 of size 2 is {300,400}: nothing else may be collected.
        assertEquals(List.of(300L, 400L), chunk.collected);
        assertEquals(2, summary.size());
        String start = log.stream().filter(line -> line.startsWith("[Intake] batch kind=")).findFirst().orElseThrow();
        assertTrue(start.contains("index=2/2"), start);
        assertTrue(start.contains("size=2"), start);
        assertTrue(start.contains("sources=[300,400]"), start);
        assertTrue(start.contains("digest="), start);
    }

    @Test void milestoneBatchSelectsOnlyApprovedParents() throws Exception {
        var catalogue = new Catalogue()
                .milestone(540, 10, 184, SourceOpenerLedger.ParentState.APPROVED)
                .milestone(541, 20, 185, SourceOpenerLedger.ParentState.PENDING)
                .milestone(542, 30, 186, SourceOpenerLedger.ParentState.REJECTED)
                .milestone(543, 40, 187, SourceOpenerLedger.ParentState.ABSENT)
                .milestone(544, 50, 188, SourceOpenerLedger.ParentState.APPROVED);
        var queue = new Queue();
        var chunk = new Chunk(queue);
        var driver = driver(config("milestones", 1, 50), catalogue, queue, chunk, noVotes(), new ArrayList<>());
        // Only the approved-parent milestones are partitioned, so a milestone batch opens rounds.
        assertEquals(List.of(540L, 544L), driver.partition().batch(1));
        driver.run();
        assertEquals(List.of(540L, 544L), chunk.collected);
    }

    @Test void milestoneWithNoRecordedParentIsNotSelected() throws Exception {
        var catalogue = new Catalogue().milestone(540, 10, 184, SourceOpenerLedger.ParentState.APPROVED);
        catalogue.milestones.add(999L);
        catalogue.updates.put(999L, Instant.EPOCH.plusSeconds(99));
        var queue = new Queue();
        var driver = driver(config("milestones", 1, 50), catalogue, queue, new Chunk(queue), noVotes(), new ArrayList<>());
        assertEquals(List.of(540L), driver.partition().batch(1));
    }

    @Test void outOfRangeIndexReportsTheValidRangeAndBatchCount() {
        var catalogue = new Catalogue().proposal(100, 10).proposal(200, 20).proposal(300, 30);
        var queue = new Queue();
        var failure = assertThrows(IllegalArgumentException.class,
                () -> driver(config("proposals", 4, 2), catalogue, queue, new Chunk(queue), noVotes(), new ArrayList<>()).run());
        assertTrue(failure.getMessage().contains("valid range 1..2"), failure.getMessage());
        assertTrue(failure.getMessage().contains("batchCount=2"), failure.getMessage());
    }

    /** A second round of the same source, as two GitVotes on one pull request produce. */
    static SourceOpenerQueue.Row sibling(long number, SourceOpenerQueue.State state, String reason) {
        var b = binding(number);
        return new SourceOpenerQueue.Row(new SourceOpenerQueue.Binding(b.repo(), number, b.kind(), b.credentialCid(),
                b.version(), b.fingerprint(), b.evidenceDigest(), b.roundId() + "-sibling", b.eventAt(), b.sourceId(),
                b.pinJson(), "", ""), state, reason);
    }

    @Test void anOpenedVoteNeverHidesItsFailedOrUncertainSibling() throws IOException {
        for (var state : List.of(SourceOpenerQueue.State.blocked, SourceOpenerQueue.State.submission_uncertain)) {
            var queue = new Queue();
            var failed = sibling(100, state, "failed");
            queue.rows.put(failed.binding().roundId(), failed);
            var logs = new ArrayList<String>();
            var summary = driver(config("proposals", 1, 50), new Catalogue().proposal(100, 10), queue, new Chunk(queue), noVotes(), logs).run();
            boolean blocked = state == SourceOpenerQueue.State.blocked;
            assertEquals(1, summary.count(blocked ? IntakeBatchOutcome.BLOCKED : IntakeBatchOutcome.SUBMISSION_UNCERTAIN));
            assertEquals(0, summary.count(IntakeBatchOutcome.OPENED));
            assertEquals(blocked ? 3 : 2, summary.exitCode());
            assertTrue(summary.summaryLine().contains(" partially_opened=1"), summary.summaryLine());
            assertTrue(logs.stream().anyMatch(line -> line.contains("round=round-100 outcome=opened")), logs.toString());
            assertTrue(logs.stream().anyMatch(line -> line.contains("round=round-100-sibling outcome=" + state)), logs.toString());
        }
    }

    @Test void aNewlyOpenedVoteIsNotMistakenForItsOlderOpenSibling() throws IOException {
        var queue = new Queue();
        var older = sibling(100, SourceOpenerQueue.State.proven_open, "");
        queue.rows.put(older.binding().roundId(), older);
        var catalogue = new Catalogue().proposal(100, 10);
        var first = driver(config("proposals", 1, 50), catalogue, queue, new Chunk(queue), noVotes(), new ArrayList<>()).run();
        assertEquals(1, first.count(IntakeBatchOutcome.OPENED));
        var replay = driver(config("proposals", 1, 50), catalogue, queue, new Chunk(queue), noVotes(), new ArrayList<>()).run();
        assertEquals(1, replay.count(IntakeBatchOutcome.ALREADY_OPEN));
        assertEquals(0, replay.exitCode());
    }

    @Test void theDrainBudgetCoversEveryRoundOfASource() throws IOException {
        var queue = new Queue();
        for (int vote = 0; vote < 20; vote++) {
            var b = sibling(100, SourceOpenerQueue.State.queued, "").binding();
            var round = new SourceOpenerQueue.Binding(b.repo(), b.number(), b.kind(), b.credentialCid(), b.version(), b.fingerprint(),
                    b.evidenceDigest(), b.roundId() + vote, b.eventAt(), b.sourceId(), b.pinJson(), "", "");
            queue.rows.put(round.roundId(), new SourceOpenerQueue.Row(round, SourceOpenerQueue.State.queued, ""));
        }
        var summary = driver(config("proposals", 1, 50), new Catalogue().proposal(100, 10), queue, new Chunk(queue), noVotes(), new ArrayList<>()).run();
        assertEquals(1, summary.count(IntakeBatchOutcome.OPENED));
        assertTrue(queue.snapshot().stream().allMatch(row -> row.state() == SourceOpenerQueue.State.proven_open));
    }

    @Test void aSupersededRoundIsNotAFailedSibling() throws IOException {
        var queue = new Queue();
        var old = sibling(100, SourceOpenerQueue.State.blocked, SourceOpenerQueue.SUPERSEDED_ROUND_IDENTITY + ": later round");
        queue.rows.put(old.binding().roundId(), old);
        var summary = driver(config("proposals", 1, 50), new Catalogue().proposal(100, 10), queue, new Chunk(queue), noVotes(), new ArrayList<>()).run();
        assertEquals(1, summary.count(IntakeBatchOutcome.OPENED));
        assertEquals(0, summary.exitCode());
    }

    /** Runs one batch over source 100 with exactly these persisted rows; the collector adds none. */
    private static IntakeBatchOutcome.Summary persisted(SourceOpenerQueue.Row... rows) throws IOException {
        var queue = new Queue();
        queue.blockedEarly = true;
        for (var row : rows) queue.rows.put(row.binding().roundId(), row);
        var chunk = new Chunk(queue);
        chunk.skips.put(100L, IntakeBatchOutcome.SkipReason.NO_COMPLETE_READY_PIN);
        return driver(config("proposals", 1, 50), new Catalogue().proposal(100, 10), queue, chunk, noVotes(), new ArrayList<>()).run();
    }

    private static SourceOpenerQueue.Row first(SourceOpenerQueue.State state, String reason) {
        return new SourceOpenerQueue.Row(binding(100), state, reason);
    }

    @Test void aCancelledVoteIsNotAFailedRound() throws IOException {
        var cancelled = sibling(100, SourceOpenerQueue.State.blocked, SourceOpenerQueue.SOURCE_VOTE_CANCELLED);
        var opened = persisted(cancelled, first(SourceOpenerQueue.State.proven_open, ""));
        assertEquals(1, opened.count(IntakeBatchOutcome.ALREADY_OPEN), opened.summaryLine());
        assertEquals(0, opened.exitCode());
        assertFalse(opened.summaryLine().contains("partially_opened"), opened.summaryLine());
        var alone = persisted(cancelled);
        assertEquals(1, alone.count(IntakeBatchOutcome.SKIPPED), alone.summaryLine());
        assertEquals(0, alone.exitCode());
    }

    @Test void aCancelledVoteNeverHidesAnotherBlockedRound() throws IOException {
        var summary = persisted(sibling(100, SourceOpenerQueue.State.blocked, SourceOpenerQueue.SOURCE_VOTE_CANCELLED),
                first(SourceOpenerQueue.State.blocked, "exact credential/pin/head validation failed"));
        assertEquals(1, summary.count(IntakeBatchOutcome.BLOCKED), summary.summaryLine());
        assertEquals(3, summary.exitCode());
    }

    @Test void anEligibleRoundThatCannotBeQueuedFailsTheBatchEvenBesideAnOpenOne() throws IOException {
        for (boolean open : new boolean[] {false, true}) {
            var queue = new Queue();
            if (open) queue.row(100, SourceOpenerQueue.State.proven_open, "");
            var chunk = new Chunk(queue);
            chunk.skips.put(100L, IntakeBatchOutcome.SkipReason.ROUND_EVIDENCE_CONFLICT);
            chunk.unusable.add(100L);
            var summary = driver(config("proposals", 1, 50), new Catalogue().proposal(100, 10), queue, chunk, noVotes(), new ArrayList<>()).run();
            assertEquals(1, summary.count(IntakeBatchOutcome.BLOCKED), "open " + open);
            assertEquals(3, summary.exitCode(), "open " + open);
        }
    }

    @Test void aNeverSentRoundIsReportedAsNotSentAndFailsTheRun() throws IOException {
        var summary = persisted(first(SourceOpenerQueue.State.queued, ""));
        assertTrue(summary.summaryLine().contains(" not_sent=1"), summary.summaryLine());
        assertEquals(0, summary.count(IntakeBatchOutcome.SUBMISSION_UNCERTAIN));
        assertEquals(2, summary.exitCode());
        var mixed = persisted(first(SourceOpenerQueue.State.queued, ""), sibling(100, SourceOpenerQueue.State.proven_open, ""));
        assertTrue(mixed.summaryLine().contains(" not_sent=1"), mixed.summaryLine());
        assertTrue(mixed.summaryLine().contains(" partially_opened=1"), mixed.summaryLine());
        assertEquals(2, mixed.exitCode());
    }

    @Test void anOpenedVoteNeverHidesADivergedSibling() throws IOException {
        var summary = persisted(first(SourceOpenerQueue.State.proven_open, ""),
                sibling(100, SourceOpenerQueue.State.opened_elsewhere_diverged, ""));
        assertEquals(1, summary.count(IntakeBatchOutcome.OPENED_ELSEWHERE_DIVERGED), summary.summaryLine());
        assertEquals(0, summary.exitCode());
        assertFalse(summary.summaryLine().contains("partially_opened"), summary.summaryLine());
    }

    @Test void emptyCatalogueReportsZeroBatchesRatherThanAnEmptyRun() {
        var queue = new Queue();
        var failure = assertThrows(IllegalArgumentException.class,
                () -> driver(config("proposals", 1, 50), new Catalogue(), queue, new Chunk(queue), noVotes(), new ArrayList<>()).run());
        assertTrue(failure.getMessage().contains("0 batches"), failure.getMessage());
    }

    @Test void tickThatThrowsAfterDurableSuccessStillYieldsOpenedWithoutResubmission() throws Exception {
        var catalogue = new Catalogue().proposal(100, 10).proposal(200, 20);
        var queue = new Queue();
        // Both rounds durably open, then lose their acknowledgement and rethrow.
        queue.throwAfterSuccess.put("round-100", 1);
        queue.throwAfterSuccess.put("round-200", 1);
        var chunk = new Chunk(queue);
        var log = new ArrayList<String>();
        var summary = driver(config("proposals", 1, 50), catalogue, queue, chunk, noVotes(), log).run();
        assertEquals(2, summary.count(IntakeBatchOutcome.OPENED));
        assertEquals(0, summary.exitCode());
        // Exactly one submission per source: the driver re-read instead of resubmitting.
        assertEquals(2, queue.submissions);
        assertTrue(log.stream().anyMatch(line -> line.contains("re-reading snapshot")), log.toString());
    }

    @Test void tickReturningBlockedEarlyDoesNotSpinAndReportsPersistedState() throws Exception {
        var catalogue = new Catalogue().proposal(100, 10);
        var queue = new Queue();
        queue.blockedEarly = true;
        var chunk = new Chunk(queue);
        var summary = driver(config("proposals", 1, 50), catalogue, queue, chunk, noVotes(), new ArrayList<>()).run();
        // The row never left queued, so it is reported as not sent rather than silently retried forever.
        assertEquals(1, summary.count(IntakeBatchOutcome.NOT_SENT));
        assertEquals(2, summary.exitCode());
        // Bounded: one tick per chunk entry plus the fixed slack, never unbounded.
        assertTrue(queue.ticks.size() <= 1 + IntakeBatchDriver.TICK_SLACK, "ticks=" + queue.ticks.size());
    }

    @Test void tickBudgetIsBoundedByChunkSizePlusSlack() throws Exception {
        var catalogue = new Catalogue();
        for (int i = 1; i <= 5; i++) catalogue.proposal(100L * i, i);
        var queue = new Queue();
        queue.blockedEarly = true;
        var summary = driver(config("proposals", 1, 50), catalogue, queue, new Chunk(queue), noVotes(), new ArrayList<>()).run();
        assertEquals(5, summary.count(IntakeBatchOutcome.NOT_SENT));
        assertEquals(5 + IntakeBatchDriver.TICK_SLACK, queue.ticks.size());
    }

    @Test void neverResubmitsATerminalRow() throws Exception {
        var catalogue = new Catalogue().proposal(100, 10);
        var queue = new Queue();
        var chunk = new Chunk(queue);
        // Already proven open before this run: no submission may occur.
        queue.row(100, SourceOpenerQueue.State.proven_open, "");
        var summary = driver(config("proposals", 1, 50), catalogue, queue, chunk, noVotes(), new ArrayList<>()).run();
        assertEquals(1, summary.count(IntakeBatchOutcome.ALREADY_OPEN));
        assertEquals(0, queue.submissions);
        assertEquals(0, summary.exitCode());
    }

    @Test void rerunOfTheSameBatchIsIdempotentAndOpensNothingNew() throws Exception {
        var catalogue = new Catalogue().proposal(100, 10).proposal(200, 20);
        var queue = new Queue();
        var first = driver(config("proposals", 1, 50), catalogue, queue, new Chunk(queue), noVotes(), new ArrayList<>()).run();
        assertEquals(2, first.count(IntakeBatchOutcome.OPENED));
        int submissionsAfterFirst = queue.submissions;
        // Same journal, same chunk: the second run reports already-open and submits nothing.
        var second = driver(config("proposals", 1, 50), catalogue, queue, new Chunk(queue), noVotes(), new ArrayList<>()).run();
        assertEquals(2, second.count(IntakeBatchOutcome.ALREADY_OPEN));
        assertEquals(0, second.count(IntakeBatchOutcome.OPENED));
        assertEquals(submissionsAfterFirst, queue.submissions);
        assertEquals(0, second.exitCode());
    }

    @Test void queueStatesMapToTheDocumentedOutcomes() throws Exception {
        var cases = new LinkedHashMap<SourceOpenerQueue.State, IntakeBatchOutcome>();
        cases.put(SourceOpenerQueue.State.proven_open, IntakeBatchOutcome.ALREADY_OPEN);
        cases.put(SourceOpenerQueue.State.completed, IntakeBatchOutcome.ALREADY_OPEN);
        cases.put(SourceOpenerQueue.State.opened_elsewhere, IntakeBatchOutcome.OPENED_ELSEWHERE);
        cases.put(SourceOpenerQueue.State.opened_elsewhere_diverged, IntakeBatchOutcome.OPENED_ELSEWHERE_DIVERGED);
        cases.put(SourceOpenerQueue.State.submission_uncertain, IntakeBatchOutcome.SUBMISSION_UNCERTAIN);
        for (var entry : cases.entrySet()) {
            var catalogue = new Catalogue().proposal(100, 10);
            var queue = new Queue().row(100, entry.getKey(), "");
            var chunk = new Chunk(queue);
            var summary = driver(config("proposals", 1, 50), catalogue, queue, chunk, noVotes(), new ArrayList<>()).run();
            assertEquals(1, summary.count(entry.getValue()), entry.getKey().name());
        }
    }

    @Test void adoptedExistingReceiptIsAlreadyOpenNotOpened() throws Exception {
        var catalogue = new Catalogue().proposal(100, 10);
        var queue = new Queue();
        var chunk = new Chunk(queue) {
            public Map<Long, IntakeBatchOutcome.SkipReason> collect(List<Long> numbers) {
                collected.addAll(numbers);
                queue.row(100, SourceOpenerQueue.State.proven_open, "adopted_existing_receipt");
                return Map.of();
            }
        };
        var summary = driver(config("proposals", 1, 50), catalogue, queue, chunk, noVotes(), new ArrayList<>()).run();
        assertEquals(1, summary.count(IntakeBatchOutcome.ALREADY_OPEN));
        assertEquals(0, summary.count(IntakeBatchOutcome.OPENED));
    }

    @Test void identityMismatchInTheChunkGivesExitFive() throws Exception {
        var catalogue = new Catalogue().proposal(100, 10).proposal(200, 20);
        var queue = new Queue();
        var chunk = new Chunk(queue) {
            public Map<Long, IntakeBatchOutcome.SkipReason> collect(List<Long> numbers) {
                collected.addAll(numbers);
                queue.row(100, SourceOpenerQueue.State.blocked, "identity_mismatch");
                queue.row(200, SourceOpenerQueue.State.queued, "");
                return Map.of();
            }
        };
        var summary = driver(config("proposals", 1, 50), catalogue, queue, chunk, noVotes(), new ArrayList<>()).run();
        assertEquals(1, summary.count(IntakeBatchOutcome.IDENTITY_MISMATCH));
        assertEquals(5, summary.exitCode());
    }

    @Test void divergenceIsReportedAndExitsZero() throws Exception {
        var catalogue = new Catalogue().proposal(100, 10);
        var queue = new Queue().row(100, SourceOpenerQueue.State.opened_elsewhere_diverged, "receipt pin differs");
        var chunk = new Chunk(queue);
        var summary = driver(config("proposals", 1, 50), catalogue, queue, chunk, noVotes(), new ArrayList<>()).run();
        assertEquals(1, summary.count(IntakeBatchOutcome.OPENED_ELSEWHERE_DIVERGED));
        assertEquals(0, summary.exitCode(), "divergence is reported, not an execution failure");
        assertTrue(summary.summaryLine().contains("opened_elsewhere_diverged=1"));
    }

    @Test void allSkippedBatchExitsZero() throws Exception {
        var catalogue = new Catalogue().proposal(100, 10).proposal(200, 20);
        var queue = new Queue();
        var chunk = new Chunk(queue);
        chunk.skips.put(100L, IntakeBatchOutcome.SkipReason.NO_COMPLETE_READY_PIN);
        chunk.skips.put(200L, IntakeBatchOutcome.SkipReason.UNREADABLE_PIN);
        var summary = driver(config("proposals", 1, 50), catalogue, queue, chunk, noVotes(), new ArrayList<>()).run();
        assertEquals(2, summary.count(IntakeBatchOutcome.SKIPPED));
        assertEquals(0, summary.exitCode());
        assertTrue(summary.summaryLine().contains("skipped_no_complete_ready_pin=1"));
        assertTrue(summary.summaryLine().contains("skipped_unreadable_pin=1"));
    }

    /**
     * C5: the parent gate creates NO queue row. It reports through the collector's per-source skip
     * map, which is the real production path, so the driver must map those skip reasons to the
     * dedicated PARENT_* outcomes. Driving a fabricated blocked row would test nothing real.
     */
    @Test void parentGateSkipReasonsMapToParentOutcomes() throws Exception {
        var expected = new LinkedHashMap<IntakeBatchOutcome.SkipReason, IntakeBatchOutcome>();
        expected.put(IntakeBatchOutcome.SkipReason.PARENT_PENDING, IntakeBatchOutcome.PARENT_PENDING);
        expected.put(IntakeBatchOutcome.SkipReason.PARENT_ABSENT, IntakeBatchOutcome.PARENT_ABSENT);
        expected.put(IntakeBatchOutcome.SkipReason.PARENT_REJECTED, IntakeBatchOutcome.PARENT_REJECTED);
        for (var entry : expected.entrySet()) {
            var catalogue = new Catalogue().proposal(100, 10);
            var queue = new Queue();
            var chunk = new Chunk(queue);
            // Gated: a skip reason and no row at all, exactly as the scheduler reports it.
            chunk.skips.put(100L, entry.getKey());
            var summary = driver(config("proposals", 1, 50), catalogue, queue, chunk, noVotes(), new ArrayList<>()).run();
            assertEquals(1, summary.count(entry.getValue()), entry.getKey().name());
            assertEquals(0, summary.count(IntakeBatchOutcome.SKIPPED),
                    "a parent verdict is its own outcome, not a generic skip");
            // Parent verdicts are gate results, not execution failures.
            assertEquals(0, summary.exitCode(), entry.getKey().name());
            assertEquals(0, queue.submissions, "a gated source is never submitted");
        }
    }

    /** The reserved-amending skip reason reaches the summary as SKIPPED, counted exactly once. */
    @Test void theAmendmentOutsideChunkReasonMapsToSkippedExactlyOnce() throws Exception {
        var catalogue = new Catalogue().proposal(100, 10).proposal(200, 20);
        var queue = new Queue();
        var chunk = new Chunk(queue);
        chunk.skips.put(200L, IntakeBatchOutcome.SkipReason.AMENDMENT_OUTSIDE_CHUNK);
        var summary = driver(config("proposals", 1, 50), catalogue, queue, chunk, noVotes(), new ArrayList<>()).run();
        assertEquals(1, summary.count(IntakeBatchOutcome.SKIPPED));
        assertEquals(1, summary.count(IntakeBatchOutcome.OPENED));
        // Exactly one outcome per chunk source, and the reason is reported under its own key.
        assertTrue(summary.complete());
        assertTrue(summary.summaryLine().contains(" skipped_amendment_outside_chunk=1"), summary.summaryLine());
        assertTrue(summary.summaryLine().contains(" skipped_no_complete_ready_pin=0"), summary.summaryLine());
        assertEquals(0, summary.exitCode(), "a deferred amendment is not a failure");
    }

    @Test void aBlockedRowIsAlwaysARealOpeningFailure() throws Exception {
        var catalogue = new Catalogue().proposal(100, 10);
        var queue = new Queue().row(100, SourceOpenerQueue.State.blocked, "parent_pending");
        var chunk = new Chunk(queue);
        // Even a row whose reason text mentions a parent is BLOCKED: a gated milestone creates no
        // row, so a blocked row reaching the driver is a genuine opening failure.
        var summary = driver(config("proposals", 1, 50), catalogue, queue, chunk, noVotes(), new ArrayList<>()).run();
        assertEquals(1, summary.count(IntakeBatchOutcome.BLOCKED));
        assertEquals(3, summary.exitCode());
    }

    @Test void otherBlockedReasonsAreBlockedAndFail() throws Exception {
        var catalogue = new Catalogue().proposal(100, 10);
        var queue = new Queue().row(100, SourceOpenerQueue.State.blocked, "exact credential/pin/head validation failed");
        var chunk = new Chunk(queue);
        var summary = driver(config("proposals", 1, 50), catalogue, queue, chunk, noVotes(), new ArrayList<>()).run();
        assertEquals(1, summary.count(IntakeBatchOutcome.BLOCKED));
        assertEquals(3, summary.exitCode());
    }

    @Test void everyChunkSourceGetsExactlyOneOutcome() throws Exception {
        var catalogue = new Catalogue();
        for (int i = 1; i <= 7; i++) catalogue.proposal(100L * i, i);
        var queue = new Queue();
        var chunk = new Chunk(queue);
        chunk.skips.put(300L, IntakeBatchOutcome.SkipReason.PIN_TOO_LARGE);
        var summary = driver(config("proposals", 1, 50), catalogue, queue, chunk, noVotes(), new ArrayList<>()).run();
        assertTrue(summary.complete());
        assertEquals(7, summary.size());
        long total = 0;
        for (var outcome : IntakeBatchOutcome.values()) total += summary.count(outcome);
        assertEquals(7, total);
    }

    @Test void voteTalliesFeedTheSummary() throws Exception {
        var catalogue = new Catalogue().proposal(100, 10);
        var queue = new Queue();
        IntakeBatchDriver.Votes votes = chunk -> new DelegatedVoteScanner.Result(List.of(
                new DelegatedVoteScanner.TopicOutcome("round-100", DelegatedVoteService.Status.RECORDED, "",
                        List.of("partyA", "partyB"), 3, List.of("ghost"), List.of("partyA"), List.of("partyB"))));
        var summary = driver(config("proposals", 1, 50), catalogue, queue, new Chunk(queue), votes, new ArrayList<>()).run();
        String line = summary.summaryLine();
        assertTrue(line.contains("votes_found_on_github=3"), line);
        assertTrue(line.contains("votes_registered_now=1"), line);
        assertTrue(line.contains("votes_already_recorded=1"), line);
        assertTrue(line.contains("votes_skipped_unmapped=1"), line);
    }

    @Test void aVoteFailureNeverBreaksTheOpeningAccounting() throws Exception {
        var catalogue = new Catalogue().proposal(100, 10);
        var queue = new Queue();
        IntakeBatchDriver.Votes votes = chunk -> { throw new IOException("delegation unavailable"); };
        var log = new ArrayList<String>();
        var summary = driver(config("proposals", 1, 50), catalogue, queue, new Chunk(queue), votes, log).run();
        assertEquals(1, summary.count(IntakeBatchOutcome.OPENED));
        assertEquals(0, summary.exitCode());
        assertTrue(log.stream().anyMatch(line -> line.contains("delegated votes paused")), log.toString());
    }

    @Test void votesAreScopedToTheChunkMembers() throws Exception {
        var catalogue = new Catalogue().proposal(100, 10).proposal(200, 20).proposal(300, 30).proposal(400, 40);
        var queue = new Queue();
        var seen = new ArrayList<Set<Long>>();
        IntakeBatchDriver.Votes votes = chunk -> { seen.add(chunk); return new DelegatedVoteScanner.Result(List.of()); };
        driver(config("proposals", 2, 2), catalogue, queue, new Chunk(queue), votes, new ArrayList<>()).run();
        assertEquals(List.of(Set.of(300L, 400L)), seen);
    }

    @Test void aStaleOutOfChunkQueuedRowIsNeverTouchedOrSubmitted() throws Exception {
        var catalogue = new Catalogue().proposal(100, 10).proposal(200, 20);
        var queue = new Queue();
        // A stale queued row for 900, left by an earlier unrelated run and not in this chunk.
        queue.row(900, SourceOpenerQueue.State.queued, "");
        var chunk = new Chunk(queue);
        var summary = driver(config("proposals", 1, 50), catalogue, queue, chunk, noVotes(), new ArrayList<>()).run();
        // The batch completes over its own chunk only.
        assertEquals(2, summary.size());
        assertEquals(2, summary.count(IntakeBatchOutcome.OPENED));
        assertEquals(0, summary.exitCode());
        // The stale row is still queued: never submitted, never opened, never blocked.
        var stale = queue.rows.get(binding(900).roundId());
        assertEquals(SourceOpenerQueue.State.queued, stale.state());
        // Every scope the driver passed excluded the stale round.
        assertFalse(queue.scopes.isEmpty(), "the driver must have ticked");
        for (var scope : queue.scopes)
            assertFalse(scope.contains(binding(900).roundId()), "out-of-chunk round in scope: " + scope);
        assertEquals(2, queue.submissions, "only the chunk's two rows were submitted");
    }

    @Test void aCollectionFailureStillYieldsASummaryAndANonZeroExit() throws Exception {
        var catalogue = new Catalogue().proposal(100, 10).proposal(200, 20);
        var queue = new Queue();
        IntakeBatchDriver.ChunkCycle throwing = numbers -> { throw new IOException("catalogue unavailable"); };
        var log = new ArrayList<String>();
        var summary = driver(config("proposals", 1, 50), catalogue, queue, throwing, noVotes(), log).run();
        // The batch did not die silently: every chunk source is accounted for.
        assertTrue(summary.complete());
        assertEquals(2, summary.size());
        assertEquals(2, summary.count(IntakeBatchOutcome.BLOCKED));
        assertEquals(3, summary.exitCode(), "a collection failure must not exit zero");
        assertTrue(log.stream().anyMatch(line -> line.contains("batch collection failed")), log.toString());
        assertDoesNotThrow(summary::summaryLine);
    }

    @Test void anOpenRoundNeverHidesAFailedCollection() throws Exception {
        for (boolean thrown : new boolean[]{true, false}) {
            var queue = new Queue().row(100, SourceOpenerQueue.State.proven_open, "");
            IntakeBatchDriver.ChunkCycle cycle = numbers -> {
                if (thrown) throw new IOException("catalogue unavailable");
                return Map.of(100L, IntakeBatchOutcome.SkipReason.EVIDENCE_FETCH_FAILED);
            };
            var summary = driver(config("proposals", 1, 50), new Catalogue().proposal(100, 10), queue, cycle, noVotes(),
                    new ArrayList<>()).run();
            assertEquals(1, summary.count(IntakeBatchOutcome.BLOCKED), "a later vote may be unread");
            assertEquals(3, summary.exitCode());
        }
    }

    @Test void aCollectionFailureCastsNoVotes() throws Exception {
        var catalogue = new Catalogue().proposal(100, 10);
        var queue = new Queue();
        IntakeBatchDriver.ChunkCycle throwing = numbers -> { throw new IOException("catalogue unavailable"); };
        var voteCalls = new ArrayList<Set<Long>>();
        IntakeBatchDriver.Votes votes = members -> { voteCalls.add(members); return new DelegatedVoteScanner.Result(List.of()); };
        var summary = driver(config("proposals", 1, 50), catalogue, queue, throwing, votes, new ArrayList<>()).run();
        assertTrue(voteCalls.isEmpty(), "an unknown chunk state must not register votes");
        assertEquals(3, summary.exitCode());
    }

    @Test void theDrainNeverTicksMoreThanChunkPlusSlack() throws Exception {
        var catalogue = new Catalogue();
        for (int i = 1; i <= 4; i++) catalogue.proposal(100L * i, i);
        var queue = new Queue();
        // Never leaves queued, so the drain exhausts its budget rather than finishing early.
        queue.blockedEarly = true;
        var summary = driver(config("proposals", 1, 50), catalogue, queue, new Chunk(queue), noVotes(), new ArrayList<>()).run();
        assertEquals(4 + IntakeBatchDriver.TICK_SLACK, queue.ticks.size());
        assertEquals(4, summary.count(IntakeBatchOutcome.NOT_SENT));
        assertEquals(2, summary.exitCode());
    }

    @Test void summaryLineIsPrintedOnceAndStaysOneLine() throws Exception {
        var catalogue = new Catalogue().proposal(100, 10);
        var queue = new Queue();
        var summary = driver(config("proposals", 1, 50), catalogue, queue, new Chunk(queue), noVotes(), new ArrayList<>()).run();
        assertEquals(1, summary.summaryLine().lines().count());
        assertEquals(summary.summaryLine(), summary.summaryLine());
    }
}
