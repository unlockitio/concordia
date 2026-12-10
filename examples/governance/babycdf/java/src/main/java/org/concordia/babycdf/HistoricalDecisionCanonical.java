// SPDX-License-Identifier: Apache-2.0
package org.concordia.babycdf;

import java.time.Instant;

/**
 * Byte-for-byte reproduction of the Daml canonicalDecisionEvidence preimage.
 *
 * <p>Field order, version tag, outcome tokens, six-digit UTC fraction, JSON escaping and UTF-8
 * encoding follow the encoding specification in HistoricalDecider.daml. The quote and timestamp
 * helpers are the existing source-observation ones, which already mirror Daml jsonText and
 * canonicalTime; the decisionDigest, credential contract id and attestation time are not encoded.
 */
final class HistoricalDecisionCanonical {
    static final String SCHEME = "babycdf-historical-decision-v1";
    private HistoricalDecisionCanonical() { }
    static String serialize(String repo, long number, HistoricalDecisionEvidence.Outcome outcome,
            Instant decidedAt, long deciderGithubId, long githubEventId, String mergeCommitSha,
            String sourceFingerprint) {
        if (repo == null || outcome == null || mergeCommitSha == null
                || !sourceFingerprint.matches("[0-9a-f]{64}"))
            throw new IllegalArgumentException("invalid historical decision preimage");
        return "[" + SourceObservationCanonical.quote(SCHEME)
                + "," + SourceObservationCanonical.quote(repo)
                + "," + number
                + "," + SourceObservationCanonical.quote(outcome.encoded())
                + "," + SourceObservationCanonical.quote(SourceObservationCanonical.timestamp(decidedAt))
                + "," + deciderGithubId
                + "," + githubEventId
                + "," + SourceObservationCanonical.quote(mergeCommitSha)
                + "," + SourceObservationCanonical.quote(sourceFingerprint) + "]";
    }
    static String decisionDigestOf(String repo, long number, HistoricalDecisionEvidence.Outcome outcome,
            Instant decidedAt, long deciderGithubId, long githubEventId, String mergeCommitSha,
            String sourceFingerprint) {
        return SourceObservation.hash(serialize(repo, number, outcome, decidedAt, deciderGithubId,
                githubEventId, mergeCommitSha, sourceFingerprint));
    }
    static String decisionDigestOf(HistoricalDecisionEvidence evidence) {
        return decisionDigestOf(evidence.repo(), evidence.number(), evidence.outcome(), evidence.decidedAt(),
                evidence.deciderGithubId(), evidence.githubEventId(), evidence.mergeCommitSha(),
                evidence.sourceFingerprint());
    }
}
