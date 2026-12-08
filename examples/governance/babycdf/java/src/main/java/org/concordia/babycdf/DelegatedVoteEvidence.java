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
    @FunctionalInterface interface Updates {java.util.Map<Long,java.time.Instant> get()throws IOException;}
    private Updates updates;private SourceCollectionJournal watermarks;
    private java.util.Map<Long,java.time.Instant> cycleUpdates;
    private long intervalMillis=1000,sourceIntervalMillis=30_000,refreshAfter;private int refreshed,deferred;
    DelegatedVoteEvidence sourceInterval(long millis){VerdictRefreshPolicy.refreshAfter(intervalMillis,0,millis);sourceIntervalMillis=millis;return this;}
    private final java.util.Set<String> complete=new java.util.HashSet<>();
    DelegatedVoteEvidence interval(long millis){VerdictRefreshPolicy.maxAge(millis,0);intervalMillis=millis;return this;}
    @Override public java.util.List<DelegatedVoteScanner.Topic> ordered(java.util.List<DelegatedVoteScanner.Topic> topics)throws IOException {
        if(watermarks==null)return topics;
        int fresh=0;for(var topic:topics)if(verdictJournal!=null&&DelegatedNoVoteVerdict.read(verdictJournal,topic.roundId(),clock.instant(),java.time.Duration.ofMillis(VerdictRefreshPolicy.maxAge(intervalMillis,topics.size()))).isPresent())fresh++;
        refreshAfter=VerdictRefreshPolicy.refreshAfter(intervalMillis,fresh,sourceIntervalMillis);
        return topics.stream().sorted(java.util.Comparator.comparing(topic->{var at=watermarks.observed(topic.roundId());return at==null?java.time.Instant.MIN:at;})).toList();
    }
    @Override public void endCycle(){if(deferred>0)System.out.println("[Intake] verdict_refresh_deferred="+deferred);}
    int refreshDeferred(){return deferred;}
    DelegatedVoteEvidence gating(java.nio.file.Path journal,Updates updates)throws IOException {
        this.watermarks=new SourceCollectionJournal(journal,"vote-collection-v1.json");this.updates=updates;return this;
    }
    @Override public void beginCycle()throws IOException {refreshed=0;deferred=0;complete.clear();if(updates!=null)cycleUpdates=updates.get();}
    @Override public boolean shouldCollect(DelegatedVoteScanner.Topic topic)throws IOException {
        if(updates==null)return true;
        if(cycleUpdates==null)beginCycle();
        long number=topic.subject().number();
        if(!watermarks.unchanged(topic.roundId(),cycleUpdates.get(number)))return true;
        if(verdictJournal==null||DelegatedNoVoteVerdict.read(verdictJournal,topic.roundId(),clock.instant(),java.time.Duration.ofMillis(VerdictRefreshPolicy.MAX_AGE_MILLIS)).isEmpty())return true;
        var observed=watermarks.observed(topic.roundId());
        if(observed!=null&&java.time.Duration.between(observed,clock.instant()).toMillis()<refreshAfter)return false;
        if(refreshed>=VerdictRefreshPolicy.MAX_REFRESHES_PER_CYCLE||!collector.requestsAvailable()){deferred++;return false;}
        refreshed++;return true;
    }
    @Override public void collected(DelegatedVoteScanner.Topic topic)throws IOException {
        if(updates!=null&&complete.contains(topic.roundId())&&cycleUpdates.containsKey(topic.subject().number()))watermarks.collected(topic.roundId(),cycleUpdates.get(topic.subject().number()),clock.instant());
    }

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
        if(capture.complete()&&capture.batch().gaps().isEmpty())complete.add(topic.roundId());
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
