// SPDX-License-Identifier: Apache-2.0
package org.concordia.babycdf;

import java.util.Objects;

/**
 * Stable delegated-vote command identity. Scoped to the authorization, round, ballot owner and
 * source evidence, never to an Intake run: the same valid persistent grant must produce the same
 * command ID on a later pass or after a restart, without new consents.
 */
public final class DelegatedVoteCommand {
    static final String PREFIX = "babycdf-vote-v1-";
    private DelegatedVoteCommand() {}

    /**
     * Identity is the authorization, the round, the ballot owner and the actual source evidence.
     * A different choice or different evidence is a different command, so a conflicting cast can
     * never reuse the identity of a recorded one.
     */
    public static String commandId(String authorizationCid, String roundId, AttributedVoteInputs.Ballot vote) {
        Objects.requireNonNull(vote, "ballot required");
        if (authorizationCid == null || authorizationCid.isBlank() || roundId == null || roundId.isBlank())
            throw new IllegalArgumentException("authorization and round required for stable command identity");
        if (vote.party() == null || vote.party().isBlank() || vote.choice() == null)
            throw new IllegalArgumentException("participating ballot owner and choice required");
        var evidence = Objects.requireNonNull(vote.evidence(), "durable source evidence required");
        var canonical = new StringBuilder("babycdf-delegated-vote/v1");
        for (String part : new String[] { authorizationCid, roundId, vote.party(), vote.choice().name(),
                evidence.url(), evidence.commentOrVoteId(), evidence.sha() })
            canonical.append('|').append(part.codePointCount(0, part.length())).append(':').append(part);
        return PREFIX + SourceObservation.hash(canonical.toString());
    }

    static String intentMarker(String commandId) { return checked(commandId) + ".intent"; }

    static String receiptMarker(String commandId) { return checked(commandId) + ".receipt"; }

    private static String checked(String commandId) {
        if (commandId == null || !commandId.matches(PREFIX + "[0-9a-f]{64}"))
            throw new IllegalArgumentException("invalid delegated vote command identity");
        return commandId;
    }
}
