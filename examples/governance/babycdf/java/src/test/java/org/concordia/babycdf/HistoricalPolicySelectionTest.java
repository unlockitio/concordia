// SPDX-License-Identifier: Apache-2.0
package org.concordia.babycdf;

import org.junit.jupiter.api.Test;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.time.Instant;
import java.util.Set;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Historical eligibility is selected from the UNCHANGED approved classifier, before the champion
 * gate and before any opening.
 *
 * <p>Every ordinary outcome here is asserted to be ordinary for its OWN stated reason, so a test
 * can never pass by accidentally classifying a live proposal as historical, or vice versa.
 */
class HistoricalPolicySelectionTest {

    static final Instant CUTOFF = Instant.parse("2026-04-28T00:00:00Z");
    static final Instant OBSERVED = Instant.parse("2026-11-23T00:00:00Z");
    static final ObjectMapper JSON = new ObjectMapper();

    /**
     * A merged proposal decided by the approved decider. The field shape mirrors the existing
     * approved fixture in {@code HistoricalDecisionInputsTest} exactly, including {@code merged_by},
     * so this test exercises the real classifier rather than a shape of its own.
     */
    static HistoricalDecisionInputs.Capture merged(String mergedAt, long deciderId) throws IOException {
        String sha = "a".repeat(40);
        var proposal = JSON.readTree("{\"number\":197,\"title\":\"Proposal 197\""
                + ",\"html_url\":\"https://github.com/canton-foundation/canton-dev-fund/pull/197\""
                + ",\"state\":\"closed\",\"body\":\"proposal body 197\""
                + ",\"updated_at\":\"2026-04-20T10:00:00Z\",\"merged_at\":\"" + mergedAt + "\""
                + ",\"merge_commit_sha\":\"" + sha + "\""
                + ",\"merged_by\":{\"id\":" + deciderId + ",\"login\":\"hythloda\"}}");
        var events = JSON.readTree("[{\"id\":900100,\"event\":\"merged\",\"created_at\":\"" + mergedAt + "\""
                + ",\"actor\":{\"id\":" + deciderId + ",\"login\":\"hythloda\"}}"
                + ",{\"id\":900101,\"event\":\"closed\",\"created_at\":\"" + mergedAt + "\""
                + ",\"actor\":{\"id\":" + deciderId + ",\"login\":\"hythloda\"}}]");
        return new HistoricalDecisionInputs.Capture(proposal, events, JSON.createArrayNode(), true);
    }

    /**
     * The fixture's approved allowlist. Classifier eligibility is necessary but NOT sufficient:
     * opening is additionally gated on an externally approved proposal list, so these tests state
     * the number they exercise as approved. A test that omitted it would assert the gate, not the
     * classifier.
     */
    static final Set<Long> APPROVED = Set.of(197L);

    HistoricalPolicySelection selection(HistoricalDecisionInputs.Source source) {
        return new HistoricalPolicySelection(source, CUTOFF, APPROVED);
    }

    @Test void anEligibleProposalThatIsNotApprovedStaysOrdinary() throws Exception {
        var capture = merged("2026-04-27T23:59:59Z", HistoricalDecisionInputs.DECIDER_GITHUB_ID);
        // The SAME capture that is historical under an approving allowlist.
        assertTrue(selection(number -> capture).select(197, "proposal", OBSERVED).historical());
        // With no approved list, nothing is historical: this is the state until a list is reviewed.
        var none = new HistoricalPolicySelection(number -> capture, CUTOFF, Set.of());
        var chosen = none.select(197, "proposal", OBSERVED);
        assertFalse(chosen.historical(), "an empty approved list must make every proposal ordinary");
        assertEquals(HistoricalPolicySelection.BALLOT, chosen.policy());
        assertEquals("historical_selection_not_approved", chosen.reason());
        assertNull(chosen.proof(), "an unapproved selection carries no proof");
        // The default constructor is the safe one.
        assertTrue(new HistoricalPolicySelection(number -> capture, CUTOFF)
                .select(197, "proposal", OBSERVED).historical(),
                "the absent filter discovers eligible candidates without manual approval");
        // A different approved number does not approve this one.
        var other = new HistoricalPolicySelection(number -> capture, CUTOFF, Set.of(198L));
        assertFalse(other.select(197, "proposal", OBSERVED).historical(),
                "only the listed numbers are approved");
        assertTrue(other.allowlist().contains(198L));
    }

    @Test void reclassifyCannotRestoreAnUnapprovedHistoricalVerdict() throws Exception {
        var capture = merged("2026-04-27T23:59:59Z", HistoricalDecisionInputs.DECIDER_GITHUB_ID);
        var approved = selection(number -> capture);
        var genuine = approved.select(197, "proposal", OBSERVED);
        assertTrue(genuine.historical());
        // The TOCTOU re-check is gated too, so a proof taken while approved cannot be honoured by a
        // selector whose allowlist no longer approves the number.
        var withdrawn = new HistoricalPolicySelection(number -> capture, CUTOFF, Set.of());
        var rechecked = withdrawn.reclassify(197, capture, OBSERVED, genuine.proof());
        assertFalse(rechecked.historical(), "reclassify must not bypass the approved allowlist");
        assertEquals("historical_selection_not_approved", rechecked.reason());
    }

    @Test void anApprovedPreCutoffMergeIsSelectedHistorical() throws Exception {
        var capture = merged("2026-04-27T23:59:59Z", HistoricalDecisionInputs.DECIDER_GITHUB_ID);
        var chosen = selection(number -> capture).select(197, "proposal", OBSERVED);
        assertTrue(chosen.historical(), "an approved pre-cutoff merge must select the historical policy");
        assertEquals(HistoricalPolicySelection.HISTORICAL, chosen.policy());
    }

    @Test void theCutoffIsStrictSoAnEqualTimestampIsOrdinary() throws Exception {
        var capture = merged("2026-04-28T00:00:00Z", HistoricalDecisionInputs.DECIDER_GITHUB_ID);
        var chosen = selection(number -> capture).select(197, "proposal", OBSERVED);
        assertFalse(chosen.historical(), "the cutoff is strict: an equal timestamp is not historical");
        assertEquals(HistoricalPolicySelection.BALLOT, chosen.policy());
        assertFalse(chosen.reason().isBlank(), "an ordinary selection must state its own reason");
    }

    @Test void anotherActorsMergeIsOrdinaryNotHistorical() throws Exception {
        var capture = merged("2026-04-27T00:00:00Z", 12345L);
        var chosen = selection(number -> capture).select(197, "proposal", OBSERVED);
        assertFalse(chosen.historical(), "a merge by another actor must never be replayed");
        assertEquals(HistoricalPolicySelection.BALLOT, chosen.policy());
    }

    @Test void anIncompleteCaptureIsOrdinaryAndNeverHistorical() throws Exception {
        var full = merged("2026-04-27T00:00:00Z", HistoricalDecisionInputs.DECIDER_GITHUB_ID);
        var partial = new HistoricalDecisionInputs.Capture(full.proposal(), full.events(), full.comments(), false);
        var chosen = selection(number -> partial).select(197, "proposal", OBSERVED);
        assertFalse(chosen.historical(), "an incomplete capture must never attest a historical decision");
        assertEquals(HistoricalPolicySelection.BALLOT, chosen.policy());
    }

    @Test void anUnreachableCaptureIsOrdinaryWithItsOwnReason() {
        var chosen = selection(number -> { throw new IOException("github unavailable"); })
                .select(197, "proposal", OBSERVED);
        assertFalse(chosen.historical(), "a transport failure must never select the historical policy");
        assertEquals("historical_capture_unavailable", chosen.reason());
    }

    @Test void aStillOpenProposalIsOrdinary() throws Exception {
        var proposal = JSON.readTree("{\"number\":197,\"state\":\"open\",\"title\":\"t\",\"body\":\"b\""
                + ",\"updated_at\":\"2026-01-02T00:00:00Z\",\"created_at\":\"2026-01-01T00:00:00Z\"}");
        var capture = new HistoricalDecisionInputs.Capture(proposal, JSON.readTree("[]"), JSON.readTree("[]"), true);
        var chosen = selection(number -> capture).select(197, "proposal", OBSERVED);
        assertFalse(chosen.historical(), "an open proposal is a live ballot, never a replay");
    }

    @Test void aMilestoneIsNeverHistorical() throws Exception {
        var capture = merged("2026-04-27T00:00:00Z", HistoricalDecisionInputs.DECIDER_GITHUB_ID);
        var chosen = selection(number -> capture).select(197, "milestone", OBSERVED);
        assertFalse(chosen.historical(), "only a grant proposal may replay a historical decision");
        assertEquals("not_a_grant", chosen.reason());
    }

    /**
     * The proof-match guard itself, isolated.
     *
     * <p>Content that still classifies historical but came from a DIFFERENT capture must be
     * refused. This is the TOCTOU guard: without the equality check the old verdict would be
     * carried onto a snapshot it was never derived from, so the guard is asserted directly rather
     * than only through content the classifier would reject anyway.
     */
    @Test void reclassifyRefusesAProofFromADifferentCapture() throws Exception {
        var capture = merged("2026-04-27T23:59:59Z", HistoricalDecisionInputs.DECIDER_GITHUB_ID);
        var selection = selection(number -> capture);
        var genuine = selection.select(197, "proposal", OBSERVED);
        assertTrue(genuine.historical(), "baseline: this capture is historical");
        // Same capture, same verdict: the proof matches and the policy stands.
        var same = selection.reclassify(197, capture, OBSERVED, genuine.proof());
        assertTrue(same.historical(), "an unchanged capture keeps the historical policy");
        // A proof belonging to a different capture must be refused even though THIS capture is
        // itself perfectly historical.
        String other = "f".repeat(64);
        var foreign = new HistoricalPolicySelection.Proof(197, other, other, other, other, other, other);
        var mismatched = selection.reclassify(197, capture, OBSERVED, foreign);
        assertFalse(mismatched.historical(),
                "a proof from another capture must never authorise this one");
        assertEquals("historical_evidence_changed", mismatched.reason());
    }

    @Test void reclassifyWithoutAProofIsOrdinary() throws Exception {
        var capture = merged("2026-04-27T23:59:59Z", HistoricalDecisionInputs.DECIDER_GITHUB_ID);
        var absent = selection(number -> capture).reclassify(197, capture, OBSERVED, null);
        assertFalse(absent.historical(), "no proof means no historical authority");
        assertEquals("historical_selection_proof_absent", absent.reason());
    }

    @Test void aHistoricalSelectionCarriesABoundProofOverTheWholeCapture() throws Exception {
        var capture = merged("2026-04-27T23:59:59Z", HistoricalDecisionInputs.DECIDER_GITHUB_ID);
        var chosen = selection(number -> capture).select(197, "proposal", OBSERVED);
        var proof = chosen.proof();
        assertNotNull(proof, "a historical selection must be evidence-bound");
        assertEquals(197, proof.number());
        // Every surface is digested, so a change in events or comments alone is detectable.
        assertTrue(proof.proposalDigest().matches("[0-9a-f]{64}"));
        assertTrue(proof.eventsDigest().matches("[0-9a-f]{64}"));
        assertTrue(proof.commentsDigest().matches("[0-9a-f]{64}"));
        assertTrue(proof.observationDigest().matches("[0-9a-f]{64}"));
        assertNotEquals(proof.eventsDigest(), proof.commentsDigest(),
                "the surfaces are digested independently, not collapsed into one value");
        // An ordinary selection carries no proof at all.
        var ordinary = selection(number -> { throw new IOException("offline"); })
                .select(197, "proposal", OBSERVED);
        assertNull(ordinary.proof(), "an ordinary selection must carry no historical proof");
    }

    /**
     * A classifier SKIP must be reported with the classifier's own reason, not collapsed into the
     * generic ordinary verdict. Suppressing the skip branch would still return a ballot policy, so
     * the reason itself is the observable that distinguishes the two paths.
     */
    @Test void aSkippedProposalReportsTheClassifiersOwnReason() throws Exception {
        // Decided by someone other than the approved decider: the classifier skips it explicitly.
        var other = merged("2026-04-27T00:00:00Z", 12345L);
        var chosen = selection(number -> other).select(197, "proposal", OBSERVED);
        assertFalse(chosen.historical());
        assertEquals("decided_by_other", chosen.reason(),
                "the classifier's specific skip reason must survive, not be replaced by a default");
        // After the cutoff: again a specific, named skip reason.
        var late = merged("2026-04-29T00:00:00Z", HistoricalDecisionInputs.DECIDER_GITHUB_ID);
        var afterCutoff = selection(number -> late).select(197, "proposal", OBSERVED);
        assertFalse(afterCutoff.historical());
        assertEquals("after_cutoff", afterCutoff.reason());
        assertNotEquals("not_historical", afterCutoff.reason(),
                "a real skip must never be reported as the generic ordinary verdict");
        // A skipped proposal carries no proof, so it can never authorise an exemption.
        assertNull(chosen.proof());
        assertNull(afterCutoff.proof());
    }

    @Test void anIncompleteProofCannotBeConstructed() {
        String d = "a".repeat(64);
        assertThrows(IllegalArgumentException.class,
                () -> new HistoricalPolicySelection.Proof(0, d, d, d, d, d, d));
        assertThrows(IllegalArgumentException.class,
                () -> new HistoricalPolicySelection.Proof(1, "", d, d, d, d, d));
        assertThrows(IllegalArgumentException.class,
                () -> new HistoricalPolicySelection.Proof(1, d, d, d, "  ", d, d));
    }

    @Test void selectionRequiresExplicitInputs() {
        assertThrows(IllegalArgumentException.class,
                () -> new HistoricalPolicySelection(null, CUTOFF));
        assertThrows(IllegalArgumentException.class,
                () -> new HistoricalPolicySelection(number -> null, null));
    }
}
