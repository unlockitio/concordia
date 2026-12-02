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
    }
    public record TopicOutcome(String roundId, DelegatedVoteService.Status status, String reason,
                               List<String> recordedVoters) {
        public TopicOutcome { recordedVoters = List.copyOf(recordedVoters); }
    }
    public record Result(List<TopicOutcome> outcomes) {
        public Result { outcomes = List.copyOf(outcomes); }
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
        if (open.size() > maxTopics) throw new IOException("bounded open topic scan exceeded");
        var outcomes = new ArrayList<TopicOutcome>();
        var seen = new java.util.HashSet<String>();
        for (var topic : open) {
            if (!seen.add(topic.roundId())) throw new IOException("duplicate open round in scan");
            try {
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
                // NONE means no GitHub votes exist: absence stays absence, never an abstention.
                if (round.inputs().routing() == AttributedVoteInputs.Routing.NONE) {
                    outcomes.add(new TopicOutcome(topic.roundId(), DelegatedVoteService.Status.NO_PARTICIPANTS,
                            "", List.of()));
                    continue;
                }
                var outcome = service.record(delegate, topic.authorizationCid(), topic.proposalCid(), config, round);
                outcomes.add(new TopicOutcome(topic.roundId(), outcome.status(), outcome.reason(),
                        outcome.recordedVoters()));
            } catch (IOException | RuntimeException failure) {
                // Per-topic isolation: one unavailable or malformed subject cannot starve the rest.
                outcomes.add(new TopicOutcome(topic.roundId(), DelegatedVoteService.Status.BLOCKED,
                        String.valueOf(failure.getMessage()), List.of()));
            }
        }
        return new Result(List.copyOf(outcomes));
    }

    /** Per-round outcome index, for callers that report or correlate by round. */
    public static Map<String, TopicOutcome> byRound(Result result) {
        var index = new LinkedHashMap<String, TopicOutcome>();
        for (var outcome : result.outcomes()) index.put(outcome.roundId(), outcome);
        return Map.copyOf(index);
    }
}
