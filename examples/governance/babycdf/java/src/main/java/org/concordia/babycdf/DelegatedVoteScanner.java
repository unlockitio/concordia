// SPDX-License-Identifier: Apache-2.0
package org.concordia.babycdf;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Action 2 of the opener microservice: scan EXISTING OPEN topics and register missing delegated
 * votes from actual GitHub evidence.
 *
 * <p>This action is independent of Action 1 (catalogue and open). A missing, expired or malformed
 * delegation blocks delegated registration only: it never prevents cataloguing or topic opening,
 * and a failure on one topic never starves the remaining topics.
 *
 * <p>The opener acts only as itself. Stakeholders self-accept their own credentials; nothing here
 * creates or accepts a credential on their behalf, and absence of a GitHub vote is never turned
 * into an abstention.
 */
public final class DelegatedVoteScanner {
    /** Open topics discovered on the ledger, not a fixed or curated subject list. */
    public interface Topics {
        /** Every actual open round the opener can see, with its subject snapshot and authorization. */
        List<Topic> open() throws IOException;
    }
    public record Topic(String proposalCid, String roundId, String authorizationCid,
                        AttributedVoteInputs.Subject subject) {
        public Topic {
            if (proposalCid == null || proposalCid.isBlank() || roundId == null || roundId.isBlank()
                    || authorizationCid == null || authorizationCid.isBlank())
                throw new IllegalArgumentException("open topic identity required");
            Objects.requireNonNull(subject, "subject snapshot required");
        }
    }
    /** Actual captured GitHub vote evidence for one round; no synthetic fallback is permitted. */
    @FunctionalInterface public interface Evidence {
        GitVoteTableInputs.RoundInputs round(Topic topic) throws IOException;
        default void beginCycle()throws IOException{}
        default List<Topic> ordered(List<Topic> topics)throws IOException{return topics;}
        default void endCycle(){}
        default boolean shouldCollect(Topic topic)throws IOException{return true;}
        default void collected(Topic topic)throws IOException{}
    }
    public record TopicOutcome(String roundId, DelegatedVoteService.Status status, String reason,
                               List<String> recordedVoters, int votesFoundOnGitHub, List<String> unmappedHandles,
                               List<String> newlyRegisteredVoters, List<String> previouslyRecordedVoters) {
        public TopicOutcome {
            recordedVoters = List.copyOf(recordedVoters);
            unmappedHandles = List.copyOf(unmappedHandles);
            newlyRegisteredVoters = List.copyOf(newlyRegisteredVoters);
            previouslyRecordedVoters = List.copyOf(previouslyRecordedVoters);
        }
        public TopicOutcome(String roundId, DelegatedVoteService.Status status, String reason,
                            List<String> recordedVoters) {
            this(roundId, status, reason, recordedVoters, 0, List.of(), List.of(), List.copyOf(recordedVoters));
        }
        public TopicOutcome(String roundId, DelegatedVoteService.Status status, String reason,
                            List<String> recordedVoters, int votesFoundOnGitHub, List<String> unmappedHandles) {
            this(roundId, status, reason, recordedVoters, votesFoundOnGitHub, unmappedHandles,
                    List.of(), List.copyOf(recordedVoters));
        }
    }
    public record Result(List<TopicOutcome> outcomes) {
        public Result { outcomes = List.copyOf(outcomes); }
        /** Existing terse status tally. The token format is relied upon by callers and tests. */
        public String summary() {
            if (outcomes.isEmpty()) return "votes idle";
            var counts = new LinkedHashMap<DelegatedVoteService.Status, Integer>();
            for (var outcome : outcomes) counts.merge(outcome.status(), 1, Integer::sum);
            var text = new StringBuilder("votes");
            for (var entry : counts.entrySet())
                text.append(' ').append(entry.getKey().name().toLowerCase(java.util.Locale.ROOT))
                        .append('=').append(entry.getValue());
            return text.toString();
        }
        /**
         * Additive per-cycle visibility, separate from {@link #summary()} so the terse status
         * tokens stay unchanged. Reports what was actually checked, what GitHub evidence was
         * found, what was registered, and why rounds did not register, including unmapped voters.
         */
        public String visibility() {
            int found = 0, registeredNow = 0, alreadyRecorded = 0;
            var skips = new LinkedHashMap<String, Integer>();
            for (var outcome : outcomes) {
                found += outcome.votesFoundOnGitHub();
                // Per-voter observation from the service, never inferred from the round status: a
                // RECORDED round can contain reconciled votes, and an UNCERTAIN round can contain
                // a vote that actually landed.
                registeredNow += outcome.newlyRegisteredVoters().size();
                alreadyRecorded += outcome.previouslyRecordedVoters().size();
                if (!outcome.unmappedHandles().isEmpty())
                    skips.merge("unmapped", outcome.unmappedHandles().size(), Integer::sum);
                switch (outcome.status()) {
                    case NO_PARTICIPANTS -> skips.merge("no_evidence", 1, Integer::sum);
                    case ALREADY_RECORDED -> skips.merge("already_voted", 1, Integer::sum);
                    case BLOCKED -> skips.merge("blocked", 1, Integer::sum);
                    case UNCERTAIN -> skips.merge("uncertain", 1, Integer::sum);
                    case RECORDED -> { }
                }
            }
            return "[Intake] delegated votes rounds_checked=" + outcomes.size()
                    + " votes_found_on_github=" + found + " votes_registered_now=" + registeredNow
                    + " votes_already_recorded=" + alreadyRecorded
                    + " skipped=" + (skips.isEmpty() ? "none" : skips.toString());
        }
    }
    private final Topics topics;
    private final Evidence evidence;
    private final DelegatedVoteService service;
    private final DelegatedIdentityConfig config;
    private final String delegate;
    private final int maxTopics;

    public DelegatedVoteScanner(Topics topics, Evidence evidence, DelegatedVoteService service,
                                DelegatedIdentityConfig config, String delegate) {
        this(topics, evidence, service, config, delegate, 50);
    }
    public DelegatedVoteScanner(Topics topics, Evidence evidence, DelegatedVoteService service,
                                DelegatedIdentityConfig config, String delegate, int maxTopics) {
        this.topics = Objects.requireNonNull(topics);
        this.evidence = Objects.requireNonNull(evidence);
        this.service = Objects.requireNonNull(service);
        this.config = Objects.requireNonNull(config);
        this.delegate = Objects.requireNonNull(delegate);
        if (maxTopics < 1 || maxTopics > 1000) throw new IllegalArgumentException("bounded topic scan required");
        this.maxTopics = maxTopics;
    }

    /**
     * One bounded sequential cycle over the actual open topics. Each topic is isolated: a failure,
     * an invalid capture or an unresolved intent on one round never blocks the others.
     */
    public Result cycle() throws IOException {
        var open = topics.open();
        evidence.beginCycle();
        if (open.size() > maxTopics) throw new IOException("bounded open topic scan exceeded");
        var outcomes = new ArrayList<TopicOutcome>();
        var seen = new java.util.HashSet<String>();
        for (var topic : evidence.ordered(open)) {
            if (!seen.add(topic.roundId())) throw new IOException("duplicate open round in scan");
            try {
                if(!evidence.shouldCollect(topic))continue;
                var round = evidence.round(topic);
                if (round == null || !round.roundId().equals(topic.roundId())) {
                    outcomes.add(new TopicOutcome(topic.roundId(), DelegatedVoteService.Status.BLOCKED,
                            "captured evidence round mismatch", List.of()));
                    continue;
                }
                // INVALID capture registers nothing for that round; no synthetic vote is produced.
                if (round.inputs().routing() == AttributedVoteInputs.Routing.INVALID) {
                    outcomes.add(new TopicOutcome(topic.roundId(), DelegatedVoteService.Status.BLOCKED,
                            "invalid GitHub vote capture; nothing registered for this round", List.of()));
                    continue;
                }
                var unmapped = List.copyOf(round.inputs().unmappedHandles());
                // NONE means no attributable GitHub votes exist: absence stays absence, never an
                // abstention. It also covers a round where only unmapped logins voted, which is
                // reported with reason "unmapped" rather than invalidating the round.
                if (round.inputs().routing() == AttributedVoteInputs.Routing.NONE) {
                    evidence.collected(topic);
                    outcomes.add(new TopicOutcome(topic.roundId(), DelegatedVoteService.Status.NO_PARTICIPANTS,
                            round.inputs().reason(), List.of(), unmapped.size(), unmapped));
                    continue;
                }
                var outcome = service.record(delegate, topic.authorizationCid(), topic.proposalCid(), config, round);
                if(outcome.status()==DelegatedVoteService.Status.RECORDED||outcome.status()==DelegatedVoteService.Status.ALREADY_RECORDED)evidence.collected(topic);
                outcomes.add(new TopicOutcome(topic.roundId(), outcome.status(), outcome.reason(),
                        outcome.recordedVoters(), round.inputs().ballots().size() + unmapped.size(), unmapped,
                        outcome.newlyRegisteredVoters(), outcome.previouslyRecordedVoters()));
            } catch (IOException | RuntimeException failure) {
                // Per-topic isolation: one unavailable or malformed subject cannot starve the rest.
                outcomes.add(new TopicOutcome(topic.roundId(), DelegatedVoteService.Status.BLOCKED,
                        String.valueOf(failure.getMessage()), List.of()));
            }
        }
        evidence.endCycle();
        return new Result(List.copyOf(outcomes));
    }

    /** Per-round outcome index, for callers that report or correlate by round. */
    public static Map<String, TopicOutcome> byRound(Result result) {
        var index = new LinkedHashMap<String, TopicOutcome>();
        for (var outcome : result.outcomes()) index.put(outcome.roundId(), outcome);
        return Map.copyOf(index);
    }
}
