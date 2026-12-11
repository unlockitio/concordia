// SPDX-License-Identifier: Apache-2.0
package org.concordia.babycdf;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.time.Instant;
import java.util.Objects;
import java.util.Set;

/**
 * Which outcome policy a round must be opened under, decided BEFORE the champion gate and before
 * any opening, and bound to the exact evidence the decision was made from.
 *
 * <p>The decision is grounded in the UNCHANGED approved classifier
 * ({@link HistoricalDecisionInputs#classify}): a proposal is historical exactly when that classifier
 * returns decided evidence from a complete capture inside the approved cutoff. Nothing here
 * re-implements eligibility, loosens the cutoff, or reinterprets a GitVote closure: a skip of any
 * kind, including {@code gitvote_closure}, {@code incomplete_capture}, {@code after_cutoff} and
 * {@code decided_by_other}, means the proposal is ORDINARY and keeps the ballot policy with its
 * champion requirement intact.
 *
 * <p>Selection order matters and is the point of this class. The champion gate lives inside
 * {@link SourceEvidenceCollector#readyProposal}, which refuses an unassigned proposal before a pin
 * exists. A historical Foundation-era proposal has no assignee and never will, so eligibility must
 * be settled first; otherwise the exemption could never be observed. The exemption is therefore
 * HISTORICAL-ONLY and grant-only, and it exempts nothing else: primary-rights checks, the milestone
 * parent gate and every ordinary ballot rule are untouched.
 *
 * <p><b>The selection is EVIDENCE-BOUND, not a per-number flag.</b> Selection classifies one capture
 * (A) while the pin the round actually binds is built from a later uncached re-read (B). A proposal
 * can change in between: an assignee can appear, a merge can be reverted, a reopen event can land,
 * or a trusted GitVote closure comment can be posted. A number-keyed boolean would carry the old
 * verdict onto the new snapshot, so the {@link Proof} carries the classified source identity and
 * digests over the WHOLE capture, proposal plus events plus comments. {@link Proof#matches} must be
 * satisfied against the final capture before the exemption or the opening is honoured. The
 * observation fingerprint alone is NOT sufficient: events and comments can change while every
 * observation field stays identical, so their digests are part of the proof.
 *
 * <p>No attestation is required to select or to open. The Daml opening gate reads only the round's
 * {@code HistoricalRoundBinding} identity, and an opened historical round with no attestation
 * closes as {@code Undecided}
 * ({@code OutcomePolicyTest.historicalDeciderWithoutEvidenceIsUndecided}), so replay is a
 * consequence of opening, never a prerequisite for it.
 */
final class HistoricalPolicySelection {

    /** The pinned Daml policy constructor names; never spelled ad hoc at a call site. */
    static final String BALLOT = "BallotQuorumV1";
    static final String HISTORICAL = "HistoricalDeciderV1";

    /**
     * The evidence a historical selection is bound to: the classified source identity plus digests
     * over the exact capture content that produced the verdict.
     *
     * <p>Every field is an immutable value or a hex digest. No {@code JsonNode} is retained, because
     * a parsed tree is mutable and keeping one would let the proof drift with the document it is
     * supposed to pin.
     */
    record Proof(long number, String sourceFingerprint, String observationDigest,
            String proposalDigest, String eventsDigest, String commentsDigest, String decisionDigest) {

        Proof {
            if (number < 1 || sourceFingerprint == null || sourceFingerprint.isBlank()
                    || observationDigest == null || observationDigest.isBlank()
                    || proposalDigest == null || proposalDigest.isBlank()
                    || eventsDigest == null || eventsDigest.isBlank()
                    || commentsDigest == null || commentsDigest.isBlank()
                    || decisionDigest == null || decisionDigest.isBlank())
                throw new IllegalArgumentException("BLOCKED: incomplete historical selection proof");
        }

        /**
         * True when {@code capture} is byte-equivalent, over every classified surface, to the
         * capture this proof was derived from. An incomplete capture never matches.
         */
        boolean matches(Proof other) { return other != null && equals(other); }
    }

    /** Why this proposal is ordinary, for the log. Empty for a historical selection. */
    record Selection(String policy, String reason, Proof proof) {
        Selection(String policy, String reason) { this(policy, reason, null); }
        boolean historical() { return policy.equals(HISTORICAL); }
    }

    private static final Selection ORDINARY = new Selection(BALLOT, "not_historical");

    private final HistoricalDecisionInputs.Source source;
    private final Instant cutoff;
    private final Set<Long> allowlist;

    /**
     * Selection with NO approved allowlist: nothing is historical.
     *
     * <p>Retained so existing callers keep compiling, and deliberately the safe default: an empty
     * allowlist means every proposal is ordinary.
     */
    HistoricalPolicySelection(HistoricalDecisionInputs.Source source, Instant cutoff) {
        this(source, cutoff, Set.of());
    }

    HistoricalPolicySelection(HistoricalDecisionInputs.Source source, Instant cutoff,
            Set<Long> allowlist) {
        if (source == null || cutoff == null)
            throw new IllegalArgumentException("BLOCKED: explicit historical selection inputs required");
        this.source = source; this.cutoff = cutoff;
        this.allowlist = allowlist == null ? Set.of() : Set.copyOf(allowlist);
    }

    /**
     * True when this proposal is on the externally approved opening allowlist.
     *
     * <p>Classifier eligibility is NECESSARY but not SUFFICIENT. Which public outcomes the demo may
     * replay is a human decision taken outside this repository, so an eligible proposal that nobody
     * approved stays ordinary. An EMPTY allowlist therefore means no proposal is historical, which
     * is the state until a list is configured. This gate never grows the list, never infers one from
     * a range, and never special-cases a number.
     */
    boolean allowlisted(long number) { return allowlist.contains(number); }

    /** The approved allowlist, for logging and for the wiring assertions. */
    Set<Long> allowlist() { return allowlist; }

    /**
     * Selects the policy for one proposal, returning a proof bound to the capture that decided it.
     *
     * <p>A milestone is never historical, so callers may skip it entirely; it is refused here as
     * well rather than silently treated as a grant.
     *
     * <p>A capture failure is NOT a historical selection: it returns the ordinary ballot policy with
     * a stated reason, so an unreachable GitHub can never turn a live proposal into a replay. The
     * caller keeps its own evidence-failure accounting.
     */
    Selection select(long number, String kind, Instant observedAt) {
        if (!"proposal".equals(kind)) return new Selection(BALLOT, "not_a_grant");
        var capture = captured(number);
        if (capture == null) return new Selection(BALLOT, "historical_capture_unavailable");
        return classify(number, capture, observedAt);
    }

    /**
     * Re-decides the policy from an ALREADY-TAKEN capture, with no further request, and requires the
     * verdict to agree with {@code expected}.
     *
     * <p>This is the TOCTOU close. The caller holds the capture the round will actually bind, so the
     * same classifier runs again over that content and the resulting proof must equal the one the
     * earlier selection produced. A changed proposal, a new reopen event or a newly posted trusted
     * closure comment therefore yields a different proof and the historical policy is withdrawn,
     * rather than an old verdict being carried onto new evidence.
     */
    Selection reclassify(long number, HistoricalDecisionInputs.Capture capture, Instant observedAt,
            Proof expected) {
        if (expected == null) return new Selection(BALLOT, "historical_selection_proof_absent");
        if (capture == null) return new Selection(BALLOT, "historical_capture_unavailable");
        var current = classify(number, capture, observedAt);
        if (!current.historical()) return current;
        if (!expected.matches(current.proof()))
            return new Selection(BALLOT, "historical_evidence_changed");
        return current;
    }

    /** The capture seam, with every failure reported as an absent capture rather than thrown. */
    HistoricalDecisionInputs.Capture captured(long number) {
        try { return source.capture(number); }
        catch (IOException | RuntimeException unavailable) { return null; }
    }

    /**
     * One classification plus its bound proof; the classifier itself is untouched.
     *
     * <p>The approved allowlist is checked FIRST, before the classifier, so an unapproved proposal
     * is ordinary for a stated reason and no capture is even interpreted as a replay. Gating here
     * rather than in {@link #select} covers {@link #reclassify} by construction, so the TOCTUO
     * re-check cannot restore a historical verdict the allowlist withholds.
     */
    private Selection classify(long number, HistoricalDecisionInputs.Capture capture, Instant observedAt) {
        if (!allowlisted(number)) return new Selection(BALLOT, "historical_selection_not_approved");
        var result = HistoricalDecisionInputs.classify(capture, cutoff, observedAt);
        if (result.skipped().isPresent())
            return new Selection(BALLOT, result.skipped().get().reason());
        var evidence = result.evidence().orElse(null);
        if (evidence == null) return ORDINARY;
        var proof = proofOf(number, capture, evidence, observedAt);
        if (proof == null) return new Selection(BALLOT, "historical_capture_not_canonical");
        return new Selection(HISTORICAL, "", proof);
    }

    /**
     * Derives the bound proof from the capture the classifier just used.
     *
     * <p>The observation is re-derived through the unchanged approved parse path, so the identity in
     * the proof is the canonical one rather than a field read out of a mutable tree. The three
     * capture surfaces are digested separately because they fail independently: a proposal can be
     * unchanged while its events gain a reopen, or its comments gain a trusted closure.
     */
    private static Proof proofOf(long number, HistoricalDecisionInputs.Capture capture,
            HistoricalDecisionEvidence evidence, Instant observedAt) {
        if (capture == null || !capture.complete()) return null;
        SourceObservation observation;
        try { observation = SourceObservation.parse(capture.proposal(), true, observedAt); }
        catch (IOException | RuntimeException invalid) { return null; }
        if (observation == null || observation.number() != number) return null;
        try {
            return new Proof(number, evidence.sourceFingerprint(), observation.fingerprint(),
                    digest(capture.proposal()), digest(capture.events()), digest(capture.comments()),
                    evidence.decisionDigest());
        } catch (IllegalArgumentException incomplete) {
            return null;
        }
    }

    /**
     * Stable digest of one capture surface. Jackson's {@code toString} on a parsed tree is its
     * canonical JSON rendering with sorted-insertion field order preserved, which is exactly the
     * content the classifier read; it is hashed rather than retained so nothing mutable is kept.
     */
    private static String digest(JsonNode node) {
        return SourceObservation.hash(node == null ? "\u0000absent" : node.toString());
    }

    /** Equality helper for callers holding a stored proof. */
    static boolean sameProof(Proof left, Proof right) { return Objects.equals(left, right); }
}
