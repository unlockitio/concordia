// SPDX-License-Identifier: Apache-2.0
package org.concordia.babycdf;

import java.time.Instant;

/** Java mirror of the Daml HistoricalDecisionEvidence record. Never an authorization. */
public record HistoricalDecisionEvidence(String repo, long number, Outcome outcome, Instant decidedAt,
        long deciderGithubId, long githubEventId, String mergeCommitSha, String sourceFingerprint,
        String decisionDigest) {
    public enum Outcome {
        DECIDED_MERGED("merged"), DECIDED_CLOSED_UNMERGED("closed-unmerged");
        private final String encoded;
        Outcome(String encoded) { this.encoded = encoded; }
        /** Exact Daml canonical encoding token. */
        public String encoded() { return encoded; }
    }
    public HistoricalDecisionEvidence {
        if (repo == null || repo.isEmpty() || number < 1 || outcome == null || decidedAt == null
                || deciderGithubId < 1 || githubEventId < 1 || mergeCommitSha == null
                || !sourceFingerprint.matches("[0-9a-f]{64}") || !decisionDigest.matches("[0-9a-f]{64}")
                || (outcome == Outcome.DECIDED_MERGED && !mergeCommitSha.matches("[0-9a-f]{40}")))
            throw new IllegalArgumentException("invalid historical decision evidence");
    }
    /** Builds evidence whose digest is the canonical encoding of the other fields. */
    public static HistoricalDecisionEvidence of(String repo, long number, Outcome outcome, Instant decidedAt,
            long deciderGithubId, long githubEventId, String mergeCommitSha, String sourceFingerprint) {
        return new HistoricalDecisionEvidence(repo, number, outcome, decidedAt, deciderGithubId, githubEventId,
                mergeCommitSha, sourceFingerprint,
                HistoricalDecisionCanonical.decisionDigestOf(repo, number, outcome, decidedAt, deciderGithubId,
                        githubEventId, mergeCommitSha, sourceFingerprint));
    }
    /** Byte-identical preimage of the Daml canonicalDecisionEvidence. */
    public String canonical() {
        return HistoricalDecisionCanonical.serialize(repo, number, outcome, decidedAt, deciderGithubId,
                githubEventId, mergeCommitSha, sourceFingerprint);
    }
}
