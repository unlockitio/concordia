// SPDX-License-Identifier: Apache-2.0
package org.concordia.babycdf;

import java.io.IOException;
import java.util.Map;
import java.util.Set;

/**
 * Explicitly configured historical opening identity. Absent configuration means the ordinary ballot
 * policy, so an unconfigured deployment opens exactly the rounds it opened before.
 *
 * <p>The identity is SUPPLIED, never derived or defaulted: the decider party and its credential
 * contract id come from configuration, and the GitHub id must equal the approved
 * {@link HistoricalDecisionInputs#DECIDER_GITHUB_ID} that the Daml opening gate also pins
 * ({@code RuleVote.daml} {@code historicalDeciderGithubId}). No party id, authority or credential is
 * fabricated here: a missing or conflicting value is a reason-carrying refusal, and the Daml choice
 * re-checks the credential window and issuer independently.
 *
 * <p>The synthetic decider party must be DISJOINT from the electorate. A decider that is also a
 * voter would be a new voting right, which this slice must never create, so the overlap is refused
 * at configuration time as well as being excluded by the template's own
 * {@code deciderParty /= opener} ensure clause.
 */
record HistoricalOpeningConfig(String deciderParty, String credentialCid, long deciderGithubId,
        Set<Long> allowlist) {

    static final String ENABLED = "BABYCDF_HISTORICAL_OPENING_ENABLED";
    static final String DECIDER_PARTY = "BABYCDF_HISTORICAL_DECIDER_PARTY";
    static final String CREDENTIAL_CID = "BABYCDF_HISTORICAL_DECIDER_CREDENTIAL_CID";

    HistoricalOpeningConfig {
        if (deciderParty == null || deciderParty.isBlank() || credentialCid == null || credentialCid.isBlank()
                || deciderGithubId != HistoricalDecisionInputs.DECIDER_GITHUB_ID)
            throw new IllegalArgumentException("BLOCKED: explicit approved historical decider identity required");
        allowlist = allowlist == null ? Set.of() : Set.copyOf(allowlist);
    }

    /** Provisioned identity with no approved selection: nothing is historical. */
    HistoricalOpeningConfig(String deciderParty, String credentialCid, long deciderGithubId) {
        this(deciderParty, credentialCid, deciderGithubId, Set.of());
    }

    /**
     * Parsed configuration, or null when historical opening is not enabled. Null is the ordinary
     * ballot path; it is never an error, so every existing deployment is unaffected.
     *
     * <p>Enabling the feature provisions the IDENTITY only. Which proposals may be opened
     * historically is a SEPARATE, externally approved decision carried by
     * {@value HistoricalDecisionReplay#PROPOSALS}, read here through the existing unchanged parser
     * so one list governs opening and replay alike. An absent or empty list yields an EMPTY
     * allowlist, which means no proposal is historical: no champion exemption, no historical round,
     * and the ordinary catalogue and ballot path entirely unchanged. Nothing here approves a list,
     * widens one, or infers one from a range.
     */
    static HistoricalOpeningConfig configured(Map<String, String> environment) throws IOException {
        if (environment == null || !"true".equals(environment.get(ENABLED))) return null;
        String party = environment.get(DECIDER_PARTY);
        String credential = environment.get(CREDENTIAL_CID);
        if (party == null || party.isBlank() || credential == null || credential.isBlank())
            throw new IOException("BLOCKED: historical opening requires an explicit decider party and credential");
        try {
            return new HistoricalOpeningConfig(party.strip(), credential.strip(),
                    HistoricalDecisionInputs.DECIDER_GITHUB_ID, configuredAllowlist(environment));
        } catch (IllegalArgumentException invalid) {
            throw new IOException("BLOCKED: historical opening identity rejected");
        }
    }

    /**
     * The approved opening allowlist: empty when unset or blank, otherwise the existing bounded
     * parser's result. A malformed list is a reason-carrying refusal, never a silent empty set,
     * because an operator who supplied a list must not have it quietly ignored.
     */
    static Set<Long> configuredAllowlist(Map<String, String> environment) throws IOException {
        String configured = environment == null ? null : environment.get(HistoricalDecisionReplay.PROPOSALS);
        if (configured == null || configured.isBlank()) return Set.of();
        return Set.copyOf(HistoricalDecisionReplay.proposals(configured));
    }

    /**
     * Refuses an identity that overlaps the opener or the electorate, so opening a historical round
     * can never introduce a voting right. Checked against the SUPPLIED members, not a guess.
     */
    void requireDisjoint(String opener, Set<String> members) throws IOException {
        if (opener == null || opener.isBlank()) throw new IOException("BLOCKED: opener required");
        if (deciderParty.equals(opener))
            throw new IOException("BLOCKED: historical decider must not be the opener");
        if (members != null && members.contains(deciderParty))
            throw new IOException("BLOCKED: historical decider must be disjoint from the electorate");
    }
}
