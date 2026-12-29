package org.concordia.babycdf;

import java.io.IOException;
import java.nio.file.Path;
import java.time.*;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class SourceOpenerRevoteQueueTest {
    @TempDir Path root;
    final Instant now = Instant.parse("2026-01-01T00:00:00Z");
    static final String REVOTE = SourceEvidenceCollector.REPO + "/pull/1/vote/7322010821";

    SourceEvidenceCollector.Ready ready() throws Exception {
        String sha = "a".repeat(40), blob = "b".repeat(40);
        var fetch = new SourceEvidenceFetch((u, e) -> {
            String body = u.getPath().endsWith("files") ? "[{\"filename\":\"proposals/p.md\",\"status\":\"added\",\"sha\":\"" + blob + "\"}]"
                    : u.getPath().contains("trees") ? "{\"truncated\":false,\"tree\":[{\"type\":\"blob\",\"path\":\"proposals/p.md\",\"sha\":\"" + blob + "\"}]}"
                    : "{\"created_at\":\"2026-01-01T00:00:00Z\",\"assignees\":[{\"login\":\"champion\"}],\"head\":{\"sha\":\"" + sha + "\"}}";
            return new SourceEvidenceFetch.Response(200, body.getBytes(), "", "", Map.of());
        }, Clock.fixed(now, ZoneOffset.UTC));
        return new SourceEvidenceCollector(fetch).readyProposal(1, now).orElseThrow();
    }
    SourceOpenerQueue.Binding binding(SourceEvidenceCollector.Ready r) {
        return new SourceOpenerQueue.Binding(SourceEvidenceCollector.REPO, r.number(), "proposal", "credential", 1, "a".repeat(64),
                SourceObservation.hash(r.external() ? "proposal body" : ""), r.roundId(), r.eventAt(), r.number(), r.pinJson(), "", "");
    }
    SourceOpenerQueue.Row row(SourceOpenerQueue queue, String round) {
        return queue.snapshot().stream().filter(r -> r.binding().roundId().equals(round)).findFirst().orElseThrow();
    }

    /** The three real #453 GitVote intervals, as the collector hands them to the queue. */
    java.util.List<SourceEvidenceCollector.Ready> votes() throws Exception {
        var source = new OpeningReopenRevoteTest();
        source.number = 1;
        source.issue453Intervals();
        return source.ready().rounds();
    }

    @Test void queuedLegacyRowIsBlockedAsSupersededAndTheRevoteOpensOnce() throws Exception {
        var legacy = ready();
        var ledger = new SourceOpenerQueueTest.Ledger();
        ledger.landed = true;
        try (var before = new SourceOpenerQueue(root.toRealPath(), ledger)) { before.enqueue(legacy, binding(legacy)); }
        try (var queue = new SourceOpenerQueue(root.toRealPath(), ledger)) {
            var revote = votes().getLast();
            queue.enqueue(revote, binding(revote));
            assertEquals("opened", queue.tick());
            var old = row(queue, legacy.roundId());
            assertEquals(SourceOpenerQueue.State.blocked, old.state());
            assertTrue(old.reason().startsWith("superseded_round_identity: later round " + REVOTE), old.reason());
            assertEquals(SourceOpenerQueue.State.proven_open, row(queue, REVOTE).state());
            assertEquals("proven-open", queue.tick());
            assertEquals(1, ledger.opens);
        }
    }

    @Test void siblingVotesOpenInOneTickAndReplayOpensNothing() throws Exception {
        var ledger = new SourceOpenerQueueTest.Ledger();
        ledger.landed = true;
        try (var queue = new SourceOpenerQueue(root.toRealPath(), ledger)) {
            for (int run = 0; run < 2; run++) {
                for (var vote : votes()) queue.enqueue(vote, binding(vote));
                assertEquals(run == 0 ? "opened" : "proven-open", queue.tick());
                assertEquals(3, ledger.opens);
            }
            assertTrue(queue.snapshot().stream().allMatch(r -> r.state() == SourceOpenerQueue.State.proven_open));
        }
    }

    @Test void provenOpenVoteNeverHoldsALaterOne() throws Exception {
        var votes = votes();
        var ledger = new SourceOpenerQueueTest.Ledger();
        ledger.landed = true;
        try (var queue = new SourceOpenerQueue(root.toRealPath(), ledger)) {
            queue.enqueue(votes.getFirst(), binding(votes.getFirst()));
            assertEquals("opened", queue.tick());
            queue.enqueue(votes.getLast(), binding(votes.getLast()));
            assertEquals("opened", queue.tick());
            assertEquals(SourceOpenerQueue.State.proven_open, row(queue, REVOTE).state());
            assertEquals(2, ledger.opens);
        }
    }

    @Test void uncertainVoteIsNeverResentAndNeverHoldsItsSibling() throws Exception {
        var votes = votes();
        var ledger = new SourceOpenerQueueTest.Ledger();
        ledger.lose = true;
        try (var queue = new SourceOpenerQueue(root.toRealPath(), ledger)) {
            queue.enqueue(votes.getFirst(), binding(votes.getFirst()));
            assertEquals("proof-pending", queue.tick());
            ledger.lose = false;
            ledger.landed = true;
            queue.enqueue(votes.getFirst(), binding(votes.getFirst()));
            queue.enqueue(votes.getLast(), binding(votes.getLast()));
            assertEquals("opened", queue.tick());
            assertEquals("proof-pending", queue.tick());
            assertEquals(SourceOpenerQueue.State.submission_uncertain, row(queue, votes.getFirst().roundId()).state());
            assertEquals(SourceOpenerQueue.State.proven_open, row(queue, REVOTE).state());
            assertEquals(2, ledger.opens);
        }
    }

    /** The same three votes on another proposal. */
    java.util.List<SourceEvidenceCollector.Ready> otherVotes() throws Exception {
        var source = new OpeningReopenRevoteTest();
        source.number = 2;
        source.issue453Intervals();
        return source.ready().rounds();
    }

    /** A ledger whose failures are scripted per round; it records every dispatch. */
    static final class Scripted implements SourceOpenerQueue.Ledger {
        final java.util.List<String> submitted = new java.util.ArrayList<>();
        final java.util.Set<String> rejected = new java.util.HashSet<>(), malformed = new java.util.HashSet<>(),
                lostAnswer = new java.util.HashSet<>(), unreadable = new java.util.HashSet<>(),
                noAnswer = new java.util.HashSet<>(), badCredential = new java.util.HashSet<>(),
                invalid = new java.util.HashSet<>();
        boolean down;
        final Map<String, SourceOpenerQueue.Proof> proofs = new java.util.HashMap<>();
        public java.util.Optional<SourceOpenerQueue.Proof> proof(SourceOpenerQueue.Binding b) throws IOException {
            if (down) throw new IOException("ledger unavailable");
            if (badCredential.contains(b.roundId())) throw new MalformedLedgerEvidence("malformed credential");
            if (unreadable.contains(b.roundId())) throw new IOException("receipt lacks linked action proof");
            return java.util.Optional.ofNullable(proofs.get(b.roundId()));
        }
        public boolean anyActiveRound() { return false; }
        public void validate(SourceOpenerQueue.Binding b) throws IOException {
            if (invalid.contains(b.roundId())) throw new IOException("credential unavailable");
            if (malformed.contains(b.roundId())) throw new IllegalStateException("malformed ledger value");
        }
        public void open(SourceOpenerQueue.Binding b, int window) { fail("unexpected native opening"); }
        public void openExternal(SourceOpenerQueue.Binding b, java.util.Optional<Instant> close) throws IOException {
            submitted.add(b.roundId());
            if (noAnswer.contains(b.roundId())) throw new IOException("no answer");
            if (rejected.contains(b.roundId())) throw new SourceOpenerQueue.DefiniteExternalRejection();
            proofs.put(b.roundId(), new SourceOpenerQueue.Proof(b.roundId(), SourceOpenerQueue.digest(b), false));
            if (lostAnswer.contains(b.roundId())) throw new IOException("answer lost");
        }
        int dispatches(String round) { return java.util.Collections.frequency(submitted, round); }
    }

    void enqueue(SourceOpenerQueue queue, SourceEvidenceCollector.Ready... votes) throws Exception {
        for (var vote : votes) queue.enqueue(vote, binding(vote));
    }
    void assertOpen(SourceOpenerQueue queue, SourceEvidenceCollector.Ready vote) {
        assertEquals(SourceOpenerQueue.State.proven_open, row(queue, vote.roundId()).state(), vote.roundId());
    }

    @Test void aRepeatedlyRejectedRoundStarvesNobodyAndOpensOnceWhenAccepted() throws Exception {
        var votes = votes();
        var others = otherVotes();
        String round = votes.getFirst().roundId();
        var ledger = new Scripted();
        ledger.rejected.add(round);
        try (var queue = new SourceOpenerQueue(root.toRealPath(), ledger)) {
            for (int run = 1; run <= 3; run++) {
                enqueue(queue, votes.getFirst(), votes.get(run % 3), others.get(run - 1));
                assertEquals("blocked", queue.tick(), "the failure is reported on run " + run);
                assertOpen(queue, others.get(run - 1));
                if (run < 3) assertOpen(queue, votes.get(run));
                assertEquals(SourceOpenerQueue.State.queued, row(queue, round).state());
                queue.tick();
                assertEquals(run, ledger.dispatches(round), "at most one dispatch per run");
            }
            ledger.rejected.clear();
            enqueue(queue, votes.getFirst());
            assertEquals("opened", queue.tick());
            assertOpen(queue, votes.getFirst());
            enqueue(queue, votes.getFirst());
            assertEquals("proven-open", queue.tick());
            assertEquals(4, ledger.dispatches(round), "three rejections and one opening");
        }
    }

    @Test void aRejectionIsRetriedAfterARestart() throws Exception {
        var vote = votes().getFirst();
        var ledger = new Scripted();
        ledger.rejected.add(vote.roundId());
        try (var queue = new SourceOpenerQueue(root.toRealPath(), ledger)) {
            enqueue(queue, vote);
            queue.tick();
        }
        ledger.rejected.clear();
        try (var queue = new SourceOpenerQueue(root.toRealPath(), ledger)) {
            enqueue(queue, vote);
            assertEquals("opened", queue.tick());
            assertEquals(2, ledger.submitted.size());
        }
    }

    @Test void aRuntimeErrorInPreparationDoesNotStopTheSibling() throws Exception {
        var votes = votes();
        var ledger = new Scripted();
        ledger.malformed.add(votes.getFirst().roundId());
        try (var queue = new SourceOpenerQueue(root.toRealPath(), ledger)) {
            enqueue(queue, votes.getFirst(), votes.getLast());
            assertEquals("blocked", queue.tick());
            assertOpen(queue, votes.getLast());
            assertEquals(SourceOpenerQueue.State.queued, row(queue, votes.getFirst().roundId()).state());
            assertEquals(0, ledger.dispatches(votes.getFirst().roundId()));
        }
    }

    @Test void aLostAnswerForAnOpenedRoundIsAnOpening() throws Exception {
        var vote = votes().getFirst();
        var ledger = new Scripted();
        ledger.lostAnswer.add(vote.roundId());
        try (var queue = new SourceOpenerQueue(root.toRealPath(), ledger)) {
            enqueue(queue, vote);
            assertEquals("opened", queue.tick());
            assertEquals("proven-open", queue.tick());
            assertOpen(queue, vote);
            assertEquals(1, ledger.submitted.size());
        }
    }

    @Test void aFailureReturnsToTheVotesPassedOverInThatTick() throws Exception {
        var votes = votes();
        var other = otherVotes().getFirst();
        var ledger = new Scripted();
        ledger.rejected.add(votes.get(1).roundId());
        try (var queue = new SourceOpenerQueue(root.toRealPath(), ledger)) {
            enqueue(queue, votes.getFirst(), other, votes.get(1));
            assertEquals("blocked", queue.tick());
            assertEquals(java.util.List.of(votes.getFirst().roundId(), votes.get(1).roundId(), other.roundId()), ledger.submitted,
                    "each round is dispatched once and the pass ends");
            assertOpen(queue, other);
        }
    }

    @Test void aFailingNativeRoundNeverStopsTheVotesAndStillFailsTheTick() throws Exception {
        var nativeRound = ready();
        var others = otherVotes();
        var ledger = new Scripted();
        ledger.unreadable.add(nativeRound.roundId());
        try (var queue = new SourceOpenerQueue(root.toRealPath(), ledger)) {
            enqueue(queue, nativeRound, others.getFirst(), others.getLast());
            assertThrows(IOException.class, queue::tick);
            assertOpen(queue, others.getFirst());
            assertOpen(queue, others.getLast());
            assertEquals(SourceOpenerQueue.State.queued, row(queue, nativeRound.roundId()).state());
        }
        ledger.unreadable.clear();
        try (var queue = new SourceOpenerQueue(root.toRealPath(), ledger)) {
            enqueue(queue, others.get(1));
            assertThrows(IOException.class, queue::tick, "the unconfirmed native round fails the tick");
            assertOpen(queue, others.get(1));
            assertThrows(IOException.class, queue::tick);
            assertEquals(3, ledger.submitted.size());
        }
    }

    @Test void aBlockedNativeRoundDoesNotDelayTheVotes() throws Exception {
        var nativeRound = ready();
        var others = otherVotes();
        var ledger = new Scripted();
        ledger.invalid.add(nativeRound.roundId());
        try (var queue = new SourceOpenerQueue(root.toRealPath(), ledger)) {
            enqueue(queue, nativeRound);
            for (var vote : others) enqueue(queue, vote);
            assertEquals("blocked", queue.tick());
            for (var vote : others) assertOpen(queue, vote);
            assertEquals(SourceOpenerQueue.State.blocked, row(queue, nativeRound.roundId()).state());
        }
    }

    @Test void aVoteWithAMalformedCredentialOpensOnceItIsCorrected() throws Exception {
        var votes = votes();
        var ledger = new Scripted();
        ledger.badCredential.add(votes.getFirst().roundId());
        try (var queue = new SourceOpenerQueue(root.toRealPath(), ledger)) {
            enqueue(queue, votes.getFirst(), votes.getLast());
            assertEquals("blocked", queue.tick());
            assertOpen(queue, votes.getLast());
            assertEquals(0, ledger.dispatches(votes.getFirst().roundId()));
            ledger.badCredential.clear();
            enqueue(queue, votes.getFirst());
            assertEquals("opened", queue.tick());
            assertOpen(queue, votes.getFirst());
        }
    }

    @Test void anUncertainRoundStaysUncertainWhileItsEvidenceIsUnreadable() throws Exception {
        var votes = votes();
        String round = votes.getFirst().roundId();
        var ledger = new Scripted();
        ledger.noAnswer.add(round);
        try (var queue = new SourceOpenerQueue(root.toRealPath(), ledger)) {
            enqueue(queue, votes.getFirst());
            assertEquals("proof-pending", queue.tick());
        }
        ledger.unreadable.add(round);
        for (int run = 0; run < 2; run++) try (var queue = new SourceOpenerQueue(root.toRealPath(), ledger)) {
            enqueue(queue, votes.getFirst(), votes.get(run + 1));
            assertEquals("blocked", queue.tick(), "run " + run);
            assertEquals(SourceOpenerQueue.State.submission_uncertain, row(queue, round).state());
            assertOpen(queue, votes.get(run + 1));
            assertEquals(1, ledger.dispatches(round));
        }
    }

    @Test void anUnavailableLedgerFailsTheRunAndEveryRowRecovers() throws Exception {
        var votes = votes();
        var ledger = new Scripted();
        ledger.noAnswer.add(votes.getFirst().roundId());
        try (var queue = new SourceOpenerQueue(root.toRealPath(), ledger)) {
            enqueue(queue, votes.getFirst());
            assertEquals("proof-pending", queue.tick());
            enqueue(queue, votes.get(1));
            assertEquals("opened", queue.tick());
            enqueue(queue, votes.getLast());
        }
        ledger.down = true;
        for (int run = 0; run < 2; run++) try (var queue = new SourceOpenerQueue(root.toRealPath(), ledger)) {
            enqueue(queue, votes.toArray(SourceEvidenceCollector.Ready[]::new));
            assertEquals("blocked", queue.tick(), "run " + run);
            assertEquals(SourceOpenerQueue.State.submission_uncertain, row(queue, votes.getFirst().roundId()).state());
            assertOpen(queue, votes.get(1));
            assertEquals(SourceOpenerQueue.State.queued, row(queue, votes.getLast().roundId()).state());
            assertEquals(2, ledger.submitted.size(), "nothing is sent during the outage");
        }
        ledger.down = false;
        var landed = binding(votes.getFirst());
        ledger.proofs.put(landed.roundId(), new SourceOpenerQueue.Proof(landed.roundId(), SourceOpenerQueue.digest(landed), false));
        try (var queue = new SourceOpenerQueue(root.toRealPath(), ledger)) {
            enqueue(queue, votes.toArray(SourceEvidenceCollector.Ready[]::new));
            assertEquals("opened", queue.tick());
            for (var vote : votes) assertOpen(queue, vote);
            for (var vote : votes) assertEquals(1, ledger.dispatches(vote.roundId()));
        }
    }

    @Test void anUnreadableRoundStopsNoOtherVoteAndIsNeverDispatched() throws Exception {
        var votes = votes();
        var other = otherVotes().getFirst();
        var ledger = new Scripted();
        try (var queue = new SourceOpenerQueue(root.toRealPath(), ledger)) {
            enqueue(queue, votes.get(1));
            assertEquals("opened", queue.tick());
            ledger.unreadable.add(votes.getFirst().roundId());
            ledger.unreadable.add(votes.get(1).roundId());
            enqueue(queue, votes.getFirst(), votes.getLast(), other);
            assertEquals("blocked", queue.tick());
            assertOpen(queue, votes.getLast());
            assertOpen(queue, other);
            assertEquals(SourceOpenerQueue.State.queued, row(queue, votes.getFirst().roundId()).state());
            assertEquals(0, ledger.dispatches(votes.getFirst().roundId()), "its receipt may already exist");
            ledger.unreadable.clear();
            enqueue(queue, votes.getFirst());
            assertEquals("opened", queue.tick());
        }
    }

    @Test void completedVoteNeverBlocksALaterOne() throws Exception {
        var votes = votes();
        var ledger = new SourceOpenerQueueTest.Ledger();
        ledger.landed = true;
        ledger.complete = true;
        try (var queue = new SourceOpenerQueue(root.toRealPath(), ledger)) {
            queue.enqueue(votes.getFirst(), binding(votes.getFirst()));
            queue.tick();
            assertEquals(SourceOpenerQueue.State.completed, row(queue, votes.getFirst().roundId()).state());
            ledger.complete = false;
            queue.enqueue(votes.getLast(), binding(votes.getLast()));
            assertEquals("opened", queue.tick());
            assertEquals(SourceOpenerQueue.State.proven_open, row(queue, REVOTE).state());
            assertEquals(2, ledger.opens);
        }
    }
}
