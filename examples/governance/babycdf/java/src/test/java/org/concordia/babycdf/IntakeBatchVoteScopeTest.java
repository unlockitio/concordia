// SPDX-License-Identifier: Apache-2.0
package org.concordia.babycdf;

import org.junit.jupiter.api.Test;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Delegated voting inside a batch: scope, binding and duplicate suppression.
 *
 * <p>The binding question matters most here. A delegated vote targets the {@code AgendaProposal}
 * contract that {@link DelegatedVoteTopics#open()} discovered live from the ledger
 * ({@code DelegatedVoteTopics.java:73,84}), which {@link DelegatedVoteScanner#cycle()} passes
 * through as {@code topic.proposalCid()} ({@code DelegatedVoteScanner.java:168}) and
 * {@code DelegatedVoteLedger.cast} places into the choice argument
 * ({@code DelegatedVoteLedger.java:200-201}). {@code SourceOpenerQueue.Binding}
 * ({@code SourceOpenerQueue.java:15-16}) carries no proposal contract ID at all, so our own pin is
 * structurally incapable of being the cast target.
 */
class IntakeBatchVoteScopeTest {

    /** Topics fake standing in for the live ledger discovery. */
    static final class Topics implements DelegatedVoteScanner.Topics {
        final List<DelegatedVoteScanner.Topic> topics = new ArrayList<>();
        int opens;
        public List<DelegatedVoteScanner.Topic> open() { opens++; return List.copyOf(topics); }
        Topics topic(String proposalCid, String roundId) {
            topics.add(new DelegatedVoteScanner.Topic(proposalCid, roundId, "auth-1",
                    new AttributedVoteInputs.Subject("org/repo", 1, "proposal", "a".repeat(40))));
            return this;
        }
    }

    private static java.util.function.Predicate<String> chunkOf(java.util.Map<String, Long> rounds, Set<Long> members) {
        return roundId -> {
            Long number = rounds.get(roundId);
            return number != null && members.contains(number);
        };
    }

    @Test void roundsOutsideTheChunkGetNoVotes() throws Exception {
        var topics = new Topics().topic("proposal-100", "round-100").topic("proposal-300", "round-300");
        var rounds = java.util.Map.of("round-100", 100L, "round-300", 300L);
        // Chunk holds 100 only: round-300 must not be offered for voting at all.
        var scoped = new ChunkScopedTopics(topics, chunkOf(rounds, Set.of(100L)));
        var open = scoped.open();
        assertEquals(1, open.size());
        assertEquals("round-100", open.getFirst().roundId());
    }

    @Test void anUnattributableRoundIsOutOfScope() throws Exception {
        var topics = new Topics().topic("proposal-999", "round-unknown");
        // No binding maps this round to a source number, so a batch never votes on it.
        var scoped = new ChunkScopedTopics(topics, chunkOf(java.util.Map.of(), Set.of(100L)));
        assertTrue(scoped.open().isEmpty());
    }

    @Test void scopeIsChunkMembershipNotRoundsOpenedByThisProcess() throws Exception {
        // The round exists on the ledger and belongs to the chunk, but THIS process did not open it
        // (it crashed after opening in an earlier run). It must still be in scope for voting.
        var topics = new Topics().topic("proposal-100", "round-100");
        var scoped = new ChunkScopedTopics(topics, chunkOf(java.util.Map.of("round-100", 100L), Set.of(100L)));
        assertEquals(1, scoped.open().size(), "a round opened by an earlier run stays votable");
    }

    @Test void votesBindToTheLedgerProposalEvenWhenOurRoundDivergedElsewhere() throws Exception {
        // The ledger's winning proposal for this round, which is NOT what our queue pinned.
        String winner = "proposal-opened-by-another-opener";
        var topics = new Topics().topic(winner, "round-100");
        var scoped = new ChunkScopedTopics(topics, chunkOf(java.util.Map.of("round-100", 100L), Set.of(100L)));

        // Our own queue row for the same source is classified diverged and carries only a binding.
        var diverged = new SourceOpenerQueue.Row(IntakeBatchDriverTest.binding(100),
                SourceOpenerQueue.State.opened_elsewhere_diverged, "receipt pin differs");
        assertEquals(SourceOpenerQueue.State.opened_elsewhere_diverged, diverged.state());

        var casts = new ArrayList<String>();
        var fake = new DelegatedVoteServiceTest.Fake();
        var scanner = new DelegatedVoteScanner(scoped, topic -> {
            casts.add(topic.proposalCid());
            // No attributable GitHub votes: absence stays absence and nothing is synthesized.
            return new GitVoteTableInputs.RoundInputs(topic.roundId(),
                    AttributedVoteInputs.prepare(topic.subject(), "run", fake.config, false, true, List.of()));
        }, service(fake), fake.config, "opener");
        var result = scanner.cycle();

        // The cast path was offered the LEDGER proposal, never our diverged pin.
        assertEquals(List.of(winner), casts);
        assertEquals(1, result.outcomes().size());
        assertEquals(DelegatedVoteService.Status.NO_PARTICIPANTS, result.outcomes().getFirst().status());
    }

    @Test void chunkScopeNeverCreatesOrRewritesATopic() throws Exception {
        var topics = new Topics().topic("proposal-100", "round-100");
        var scoped = new ChunkScopedTopics(topics, roundId -> true);
        var open = scoped.open();
        // Identity is passed through untouched: scoping only filters.
        assertEquals(topics.topics.getFirst().proposalCid(), open.getFirst().proposalCid());
        assertEquals(topics.topics.getFirst().roundId(), open.getFirst().roundId());
        assertEquals(topics.topics.getFirst().authorizationCid(), open.getFirst().authorizationCid());
        // An empty chunk produces no topics rather than inventing one.
        assertTrue(new ChunkScopedTopics(topics, roundId -> false).open().isEmpty());
    }

    @Test void secondBatchRunOverTheSameChunkCastsNothingNew() throws Exception {
        var ledger = new DelegatedVoteServiceTest.Fake();
        var journalDir = java.nio.file.Files.createTempDirectory(
                java.nio.file.Path.of(System.getProperty("java.io.tmpdir")), "batch-vote-").toRealPath();
        // Two batch runs over the same chunk and the same journal: the deterministic command ID and
        // the reconcile-before-cast step mean the second run registers nothing new.
        for (int run = 0; run < 2; run++) {
            var service = new DelegatedVoteService(ledger, new DelegatedVoteJournal(journalDir));
            ledger.run(service);
        }
        assertEquals(1, ledger.submissions, "the second run must not cast again");
        assertEquals(1, ledger.state.receipts().size());
    }

    private static DelegatedVoteService service(DelegatedVoteServiceTest.Fake fake) {
        try {
            return new DelegatedVoteService(fake, new DelegatedVoteJournal(
                    java.nio.file.Files.createTempDirectory(
                            java.nio.file.Path.of(System.getProperty("java.io.tmpdir")), "scope-").toRealPath()));
        } catch (IOException unavailable) { throw new java.io.UncheckedIOException(unavailable); }
    }
}
