// SPDX-License-Identifier: Apache-2.0
package org.concordia.babycdf;

import java.io.IOException;
import java.util.List;
import java.util.Objects;
import java.util.function.Predicate;

/**
 * Restricts discovered open topics to the rounds belonging to one batch chunk.
 *
 * <p>The filter is applied to topics the ledger actually reports, so the delegated vote path keeps
 * binding to the live {@code AgendaProposal} it discovered ({@link DelegatedVoteTopics#open()}),
 * never to a stored pin. This class only decides WHICH open rounds are in scope; it never changes
 * what a vote binds to, and it never creates a topic.
 *
 * <p>Scope is CHUNK MEMBERSHIP, not "rounds this process opened". That distinction matters for
 * restart safety: if a batch crashes between opening a round and casting its votes, the next run of
 * the same batch still finds that round in scope and finishes the voting.
 */
public final class ChunkScopedTopics implements DelegatedVoteScanner.Topics {
    private final DelegatedVoteScanner.Topics delegate;
    private final Predicate<String> inChunk;

    public ChunkScopedTopics(DelegatedVoteScanner.Topics delegate, Predicate<String> inChunk) {
        this.delegate = Objects.requireNonNull(delegate, "topics");
        this.inChunk = Objects.requireNonNull(inChunk, "chunk membership");
    }

    @Override public List<DelegatedVoteScanner.Topic> open() throws IOException {
        var scoped = new java.util.ArrayList<DelegatedVoteScanner.Topic>();
        for (var topic : delegate.open()) if (inChunk.test(topic.roundId())) scoped.add(topic);
        return List.copyOf(scoped);
    }
}
