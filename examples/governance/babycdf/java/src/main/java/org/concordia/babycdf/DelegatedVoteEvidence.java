// SPDX-License-Identifier: Apache-2.0
package org.concordia.babycdf;

import java.io.IOException;
import java.time.Clock;
import java.util.Objects;

/**
 * Real per-round GitHub vote evidence for an open topic, reusing the existing
 * {@link SourceEvidenceCollector} capture path and the existing GitVote closure-table parser.
 *
 * <p>No fixture, allowlist or synthetic result is used. The subject comes from the ledger-pinned
 * snapshot carried by the topic, and only the collector's actual captured evidence for that exact
 * round can produce participating ballots.
 */
public final class DelegatedVoteEvidence implements DelegatedVoteScanner.Evidence {
    private final SourceEvidenceCollector collector;
    private final Clock clock;
    private final DelegatedIdentityConfig config;
    private java.nio.file.Path verdictJournal;

    public DelegatedVoteEvidence journal(java.nio.file.Path journal) {
        this.verdictJournal = IntakeLedger.validateJournal(journal);
        return this;
    }

    /** The configuration must already be validated against the actual governor electorate. */
    public DelegatedVoteEvidence(SourceEvidenceCollector collector, Clock clock, DelegatedIdentityConfig config) {
        this.collector = Objects.requireNonNull(collector);
        this.clock = Objects.requireNonNull(clock);
        this.config = Objects.requireNonNull(config);
        if (config.electorateCheck() != DelegatedIdentityConfig.ElectorateCheck.MATCHED)
            throw new IllegalArgumentException("evidence attribution requires a ledger-matched electorate");
    }

    /**
     * Captures the subject's actual evidence and extracts exactly the requested round. A capture
     * that is incomplete, foreign, edited or not closed yields INVALID, which registers nothing;
     * it never degrades into an invented or partial tally.
     */
    @Override public GitVoteTableInputs.RoundInputs round(DelegatedVoteScanner.Topic topic) throws IOException {
        var subject = topic.subject();
        var now = clock.instant();
        if (verdictJournal != null) DelegatedNoVoteVerdict.invalidate(verdictJournal, topic.roundId());
        var capture = collector.voteCapture(subject, topic.roundId(), now);
        if (verdictJournal != null) {
            var verdict = DelegatedNoVoteVerdict.captured(topic, capture, clock.instant());
            if (verdict.isPresent()) {
                try { DelegatedNoVoteVerdict.record(verdictJournal, verdict.orElseThrow()); }
                catch (IOException unavailable) { System.err.println("Demo no-vote verdict unavailable: " + unavailable.getMessage()); }
            }
        }
        return GitVoteTableInputs.extractRound(subject, topic.roundId(), config, topic.roundId(),
                capture.batch(), capture.comments(), capture.complete());
    }
}
