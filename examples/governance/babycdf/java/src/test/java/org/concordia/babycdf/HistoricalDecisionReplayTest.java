// SPDX-License-Identifier: Apache-2.0
package org.concordia.babycdf;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** Explicit configuration and eligibility of the production replay entrypoint. Mocked unit tests. */
final class HistoricalDecisionReplayTest {
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-05-01T00:00:00Z"), ZoneOffset.UTC);

    private static Map<String, String> env(String... pairs) {
        var map = new java.util.HashMap<String, String>();
        for (int i = 0; i < pairs.length; i += 2) map.put(pairs[i], pairs[i + 1]);
        return map;
    }

    @Test void replayIsOffUnlessExplicitlyEnabled() throws Exception {
        assertNull(HistoricalDecisionReplay.configured(Map.of(), null, "cdf", "b".repeat(64),
                java.util.Set.of("m1"), null, CLOCK, line -> { }, n -> null),
                "an unconfigured deployment gets no replay at all");
        assertNull(HistoricalDecisionReplay.configured(
                env(HistoricalDecisionReplay.ENABLED, "false"), null, "cdf", "b".repeat(64),
                java.util.Set.of("m1"), null, CLOCK, line -> { }, n -> null));
    }

    @Test void enabledWithoutAuthorizationFailsClosed() {
        var failure = assertThrows(IOException.class, () -> HistoricalDecisionReplay.configured(
                env(HistoricalDecisionReplay.ENABLED, "true"), null, "cdf", "b".repeat(64),
                java.util.Set.of("m1"), null, CLOCK, line -> { }, n -> null));
        assertEquals("BLOCKED: historical replay requires an explicit authorization contract and delegate",
                failure.getMessage());
    }

    @Test void theProposalListMustBeExplicitAndWellFormed() throws Exception {
        assertEquals("BLOCKED: historical replay requires an explicit proposal list",
                assertThrows(IOException.class, () -> HistoricalDecisionReplay.proposals(null)).getMessage());
        assertEquals("BLOCKED: historical replay requires an explicit proposal list",
                assertThrows(IOException.class, () -> HistoricalDecisionReplay.proposals("  ")).getMessage());
        assertEquals("BLOCKED: invalid historical proposal number",
                assertThrows(IOException.class, () -> HistoricalDecisionReplay.proposals("184,abc")).getMessage());
        assertEquals("BLOCKED: invalid historical proposal number",
                assertThrows(IOException.class, () -> HistoricalDecisionReplay.proposals("0")).getMessage());
        assertEquals("BLOCKED: duplicate historical proposal number",
                assertThrows(IOException.class, () -> HistoricalDecisionReplay.proposals("184,184")).getMessage());
        assertEquals(List.of(184L, 190L), HistoricalDecisionReplay.proposals(" 184 , 190 "));
    }

    @Test void theApprovedCutoffIsACeilingNotADefaultToRaise() {
        assertEquals(Instant.parse("2026-04-28T00:00:00Z"), HistoricalDecisionReplay.APPROVED_CUTOFF,
                "the approved strict cutoff is unchanged");
    }

    @Test void selectedMembershipOverFiftyReachesLaterCandidates() throws Exception {
        var ledger=new HistoricalDecisionLedgerTest.Ledger();
        var adapter=new HistoricalDecisionLedger(ledger,HistoricalDecisionLedgerTest.OPENER,
                HistoricalDecisionLedgerTest.PKG,"authorization-1",HistoricalDecisionLedgerTest.OPENER,
                HistoricalDecisionLedgerTest.MEMBERS);
        var reached=new ArrayList<Long>();
        var replay=new HistoricalDecisionReplay(number->{reached.add(number);throw new IOException("unavailable");},
                adapter,number->null,List.of(),HistoricalDecisionReplay.APPROVED_CUTOFF,CLOCK,ignored->{});
        var selected=java.util.stream.LongStream.rangeClosed(1,101).boxed().toList();
        assertEquals(0,Intake.historicalReplaySelected(replay,selected));
        assertEquals(selected,reached);
        assertTrue(ledger.sent.isEmpty());
    }

    @Test void selectedChunksResumeAndReuseLedgerAttestations() throws Exception {
        var ledger = new HistoricalDecisionLedgerTest.Ledger();
        var adapter = new HistoricalDecisionLedger(ledger, HistoricalDecisionLedgerTest.OPENER,
                HistoricalDecisionLedgerTest.PKG, "authorization-1",
                HistoricalDecisionLedgerTest.OPENER, HistoricalDecisionLedgerTest.MEMBERS);
        var replay = new HistoricalDecisionReplay(number -> {
            if (number != 184) throw new IOException("offline");
            return HistoricalDecisionLedgerTest.mergedCapture(number);
        }, adapter, pins(Lineage.INITIAL), List.of(), HistoricalDecisionReplay.APPROVED_CUTOFF,
                CLOCK, ignored -> { });
        assertEquals(0, replay.step(List.of(183L)));
        assertEquals(1, replay.step(List.of(184L)));
        assertEquals(1, ledger.sent.size());
        var restarted = new HistoricalDecisionReplay(HistoricalDecisionLedgerTest::mergedCapture,
                adapter, pins(Lineage.INITIAL), List.of(), HistoricalDecisionReplay.APPROVED_CUTOFF,
                CLOCK, ignored -> { });
        assertEquals(1, restarted.step(List.of(184L)));
        assertEquals(1, ledger.sent.size());
    }

    @Test void theEntrypointDrivesCaptureClassifyAndRecordAndNarratesBothOutcomes() throws Exception {
        var ledger = new HistoricalDecisionLedgerTest.Ledger();
        var adapter = new HistoricalDecisionLedger(ledger, HistoricalDecisionLedgerTest.OPENER,
                HistoricalDecisionLedgerTest.PKG, "authorization-1",
                HistoricalDecisionLedgerTest.OPENER, HistoricalDecisionLedgerTest.MEMBERS);
        // 184 classifies; 185 has no capture at all and must be a reasoned skip, not a batch failure.
        HistoricalDecisionInputs.Source source = number -> {
            if (number != 184) throw new IOException("offline");
            return HistoricalDecisionLedgerTest.mergedCapture(number);
        };
        var lines = new ArrayList<String>();
        var replay = new HistoricalDecisionReplay(source, adapter, pins(Lineage.INITIAL), List.of(184L, 185L),
                HistoricalDecisionReplay.APPROVED_CUTOFF, CLOCK, lines::add);

        assertEquals(1, replay.step(), "exactly the one classifiable decision is recorded");
        assertEquals(1, ledger.sent.size(), "one RecordHistoricalDecision submission");
        assertTrue(lines.contains("[Historical] proposal=185 skipped=capture_unavailable"),
                () -> "expected the skip narration, got " + lines);
        assertTrue(lines.stream().anyMatch(l -> l.startsWith("[Historical] proposal=184 attestation=")
                        && l.endsWith("recorded=new")), () -> "expected a new attestation, got " + lines);

        // A second cycle is idempotent: the existing attestation is reused, never resubmitted.
        lines.clear();
        assertEquals(1, replay.step());
        assertEquals(1, ledger.sent.size(), "replay must not blindly resubmit");
        assertTrue(lines.stream().anyMatch(l -> l.endsWith("recorded=existing")),
                () -> "expected the existing-attestation narration, got " + lines);
    }

    /** The pinned lineage a round can carry: the initial version, or a validated successor. */
    enum Lineage { INITIAL, SUCCESSOR }

    private static SourceObservation pinnedObservation() throws Exception {
        // Exactly the observation the capture in mergedCapture(184) parses to, so the canonical
        // fields agree by construction rather than by coincidence.
        return SourceObservation.parse(HistoricalDecisionLedgerTest.mergedCapture(184).proposal(),
                true, CLOCK.instant());
    }

    /** A pin supplier over a real, production-shaped validated pin. */
    private static HistoricalDecisionReplay.Pins pins(Lineage lineage) throws Exception {
        var observation = pinnedObservation();
        long version = lineage == Lineage.SUCCESSOR ? 4 : 1;
        String previous = lineage == Lineage.SUCCESSOR ? "b".repeat(64) : null;
        var pin = new HistoricalDecisionReplay.Pin(version, previous,
                observation.fingerprint(version, previous), observation);
        return number -> number == 184 ? pin : null;
    }

    @Test void aSuccessorPinIsSelectedAndRecordedWithTheRecomputedDigest() throws Exception {
        var ledger = new HistoricalDecisionLedgerTest.Ledger();
        var adapter = new HistoricalDecisionLedger(ledger, HistoricalDecisionLedgerTest.OPENER,
                HistoricalDecisionLedgerTest.PKG, "authorization-1",
                HistoricalDecisionLedgerTest.OPENER, HistoricalDecisionLedgerTest.MEMBERS);
        HistoricalDecisionInputs.Source source = n -> HistoricalDecisionLedgerTest.mergedCapture(n);
        var lines = new ArrayList<String>();
        var replay = new HistoricalDecisionReplay(source, adapter, pins(Lineage.SUCCESSOR),
                List.of(184L), HistoricalDecisionReplay.APPROVED_CUTOFF, CLOCK, lines::add);

        assertEquals(1, replay.step(), "a successor-pinned round is replayed, not withheld");
        var wire = IntakeLedger.field(ledger.sent.getFirst().getCommands().getCommands(0)
                .getExercise().getChoiceArgument().getRecord(), "evidence").getRecord();

        var observation = pinnedObservation();
        String expected = observation.fingerprint(4, "b".repeat(64));
        assertEquals(expected, IntakeLedger.text(wire, "sourceFingerprint"),
                "the attested fingerprint is the round's validated version-4 pin");
        assertNotEquals(observation.fingerprint(), IntakeLedger.text(wire, "sourceFingerprint"),
                "and it is NOT the classifier's version-1 value");

        // The digest must be recomputed over the rebound fingerprint, never carried over.
        var decoded = HistoricalDecisionLedger.decode(wire);
        assertEquals(HistoricalDecisionCanonical.decisionDigestOf(decoded),
                IntakeLedger.text(wire, "decisionDigest"), "decisionDigest is recomputed and binds");
    }

    /** Self-consistency of successor-bound evidence ONLY. It asserts no resolver behaviour. */
    @Test void successorBoundEvidenceIsSelfConsistent() throws Exception {
        var observation = pinnedObservation();
        String pinned = observation.fingerprint(4, "b".repeat(64));
        var evidence = HistoricalDecisionEvidence.of(SourceEvidenceCollector.REPO, 184,
                HistoricalDecisionEvidence.Outcome.DECIDED_MERGED,
                Instant.parse("2026-04-01T00:00:00Z"), HistoricalDecisionInputs.DECIDER_GITHUB_ID,
                9001L, "a".repeat(40), pinned);
        assertEquals(pinned, evidence.sourceFingerprint());
        assertEquals(HistoricalDecisionCanonical.decisionDigestOf(evidence), evidence.decisionDigest(),
                "the recorded evidence is self-consistent, which is what the resolver re-checks");
    }

    @Test void aCaptureThatDiffersFromThePinIsWithheldWithAReason() throws Exception {
        var ledger = new HistoricalDecisionLedgerTest.Ledger();
        var adapter = new HistoricalDecisionLedger(ledger, HistoricalDecisionLedgerTest.OPENER,
                HistoricalDecisionLedgerTest.PKG, "authorization-1",
                HistoricalDecisionLedgerTest.OPENER, HistoricalDecisionLedgerTest.MEMBERS);
        HistoricalDecisionInputs.Source source = n -> HistoricalDecisionLedgerTest.mergedCapture(n);
        // The pin describes a DIFFERENT title, so the canonical fields disagree with the capture.
        var pinnedDifferent = new SourceObservation(184, SourceObservation.Kind.PROPOSAL,
                "https://github.com/canton-foundation/canton-dev-fund/pull/184", "A different title",
                SourceObservation.hash("raw\nbody"), "closed",
                Instant.parse("2026-04-01T00:00:00Z"), CLOCK.instant(), null, "", false,
                SourceObservation.hash("raw\nbody"), false);
        var pin = new HistoricalDecisionReplay.Pin(1, null, pinnedDifferent.fingerprint(), pinnedDifferent);
        var lines = new ArrayList<String>();
        var replay = new HistoricalDecisionReplay(source, adapter, n -> pin, List.of(184L),
                HistoricalDecisionReplay.APPROVED_CUTOFF, CLOCK, lines::add);

        assertEquals(0, replay.step(), "nothing is recorded when the capture does not match the pin");
        assertTrue(ledger.sent.isEmpty(), "and no attestation is submitted");
        assertTrue(lines.contains("[Historical] proposal=184 withheld=source_snapshot_mismatch"),
                () -> "expected the mismatch reason, got " + lines);
    }

    /**
     * Isolates the OBSERVATION comparison. The pin declares a different canonical observation but
     * carries the CAPTURE's own fingerprint, so the fingerprint recomputation agrees and only the
     * observation comparison can reject it. Without that comparison the replay would attest a
     * decision against a snapshot the capture does not describe.
     */
    @Test void aPinWhoseObservationDiffersIsWithheldEvenWhenTheFingerprintAgrees() throws Exception {
        var ledger = new HistoricalDecisionLedgerTest.Ledger();
        var adapter = new HistoricalDecisionLedger(ledger, HistoricalDecisionLedgerTest.OPENER,
                HistoricalDecisionLedgerTest.PKG, "authorization-1",
                HistoricalDecisionLedgerTest.OPENER, HistoricalDecisionLedgerTest.MEMBERS);
        HistoricalDecisionInputs.Source source = n -> HistoricalDecisionLedgerTest.mergedCapture(n);
        var captured = pinnedObservation();
        var differentObservation = new SourceObservation(184, SourceObservation.Kind.PROPOSAL,
                captured.url(), "A different title", captured.bodySha256(), captured.state(),
                captured.updatedAt(), captured.observedAt(), captured.parentPR(),
                captured.linkEvidence(), false, captured.bodySha256(), false);
        // Fingerprint of the CAPTURE, observation of something else.
        var pin = new HistoricalDecisionReplay.Pin(1, null, captured.fingerprint(), differentObservation);
        var lines = new ArrayList<String>();
        var replay = new HistoricalDecisionReplay(source, adapter, n -> pin, List.of(184L),
                HistoricalDecisionReplay.APPROVED_CUTOFF, CLOCK, lines::add);

        assertEquals(0, replay.step(),
                "the observation comparison alone must reject this, since the fingerprint agrees");
        assertTrue(ledger.sent.isEmpty());
        assertTrue(lines.contains("[Historical] proposal=184 withheld=source_snapshot_mismatch"),
                () -> "expected the mismatch reason, got " + lines);
    }

    /**
     * Isolates the FINGERPRINT recomputation. The pin's canonical observation equals the capture, so
     * the observation comparison passes, but the pin declares a fingerprint that the capture does
     * not digest to at the pinned lineage. Only the recomputation check can reject it; a blind
     * replacement would attest an unsupported fingerprint.
     */
    @Test void aPinFingerprintTheCaptureDoesNotDigestToIsWithheld() throws Exception {
        var ledger = new HistoricalDecisionLedgerTest.Ledger();
        var adapter = new HistoricalDecisionLedger(ledger, HistoricalDecisionLedgerTest.OPENER,
                HistoricalDecisionLedgerTest.PKG, "authorization-1",
                HistoricalDecisionLedgerTest.OPENER, HistoricalDecisionLedgerTest.MEMBERS);
        HistoricalDecisionInputs.Source source = n -> HistoricalDecisionLedgerTest.mergedCapture(n);
        var captured = pinnedObservation();
        // Same canonical observation, but a fingerprint from a DIFFERENT lineage than the one the
        // pin declares, so recomputation at (1, null) cannot reproduce it.
        var pin = new HistoricalDecisionReplay.Pin(1, null,
                captured.fingerprint(4, "b".repeat(64)), captured);
        var lines = new ArrayList<String>();
        var replay = new HistoricalDecisionReplay(source, adapter, n -> pin, List.of(184L),
                HistoricalDecisionReplay.APPROVED_CUTOFF, CLOCK, lines::add);

        assertEquals(0, replay.step(),
                "the recomputation alone must reject a fingerprint the capture does not support");
        assertTrue(ledger.sent.isEmpty(), "and nothing is attested on an unsupported fingerprint");
        assertTrue(lines.contains("[Historical] proposal=184 withheld=source_snapshot_mismatch"),
                () -> "expected the mismatch reason, got " + lines);
    }

    @Test void aProposalWithNoPinningRoundIsWithheld() throws Exception {
        var ledger = new HistoricalDecisionLedgerTest.Ledger();
        var adapter = new HistoricalDecisionLedger(ledger, HistoricalDecisionLedgerTest.OPENER,
                HistoricalDecisionLedgerTest.PKG, "authorization-1",
                HistoricalDecisionLedgerTest.OPENER, HistoricalDecisionLedgerTest.MEMBERS);
        HistoricalDecisionInputs.Source source = n -> HistoricalDecisionLedgerTest.mergedCapture(n);
        var lines = new ArrayList<String>();
        var replay = new HistoricalDecisionReplay(source, adapter, n -> null, List.of(184L),
                HistoricalDecisionReplay.APPROVED_CUTOFF, CLOCK, lines::add);
        assertEquals(0, replay.step());
        assertTrue(lines.contains("[Historical] proposal=184 withheld=no_pinned_round"));
        assertTrue(ledger.sent.isEmpty());
    }

    @Test void anInitialPinStillRecordsTheClassifierFingerprintUnchanged() throws Exception {
        var ledger = new HistoricalDecisionLedgerTest.Ledger();
        var adapter = new HistoricalDecisionLedger(ledger, HistoricalDecisionLedgerTest.OPENER,
                HistoricalDecisionLedgerTest.PKG, "authorization-1",
                HistoricalDecisionLedgerTest.OPENER, HistoricalDecisionLedgerTest.MEMBERS);
        HistoricalDecisionInputs.Source source = n -> HistoricalDecisionLedgerTest.mergedCapture(n);
        var replay = new HistoricalDecisionReplay(source, adapter, pins(Lineage.INITIAL),
                List.of(184L), HistoricalDecisionReplay.APPROVED_CUTOFF, CLOCK, line -> { });
        assertEquals(1, replay.step(), "the version-1 regression case still records");
        var wire = IntakeLedger.field(ledger.sent.getFirst().getCommands().getCommands(0)
                .getExercise().getChoiceArgument().getRecord(), "evidence").getRecord();
        assertEquals(pinnedObservation().fingerprint(), IntakeLedger.text(wire, "sourceFingerprint"),
                "an initial pin is exactly the classifier's own fingerprint, unchanged");
        var decoded = HistoricalDecisionLedger.decode(wire);
        assertEquals(HistoricalDecisionCanonical.decisionDigestOf(decoded),
                IntakeLedger.text(wire, "decisionDigest"));
    }

    @Test void canonicalEqualityIgnoresOnlyNonPreimageMetadata() throws Exception {
        var captured = pinnedObservation();
        // observedAt, merged, observedDigest and truncated are outside the canonical preimage and
        // are not reconstructed by the ledger decode, so they must not break the comparison.
        var asDecoded = new SourceObservation(captured.number(), captured.kind(), captured.url(),
                captured.title(), captured.bodySha256(), captured.state(), captured.updatedAt(),
                captured.observedAt().plusSeconds(86_400), captured.parentPR(),
                captured.linkEvidence(), false, captured.bodySha256(), false);
        assertTrue(HistoricalDecisionReplay.canonicallyEqual(captured, asDecoded),
                "non-preimage metadata differences must not count as a snapshot mismatch");
        assertEquals(captured.fingerprint(4, "b".repeat(64)), asDecoded.fingerprint(4, "b".repeat(64)),
                "and the canonical digests agree, which is why the comparison is sound");

        var differentBody = new SourceObservation(captured.number(), captured.kind(), captured.url(),
                captured.title(), SourceObservation.hash("other"), captured.state(),
                captured.updatedAt(), captured.observedAt(), captured.parentPR(),
                captured.linkEvidence(), false, SourceObservation.hash("other"), false);
        assertFalse(HistoricalDecisionReplay.canonicallyEqual(captured, differentBody),
                "a preimage field difference IS a mismatch");
    }

    /** Counts captures per proposal and can return a DIFFERENT capture on each successive call. */
    private static final class CountingSource implements HistoricalDecisionInputs.Source {
        final Map<Long, Integer> calls = new java.util.HashMap<>();
        private final List<HistoricalDecisionInputs.Capture> sequence;
        CountingSource(List<HistoricalDecisionInputs.Capture> sequence) { this.sequence = sequence; }
        @Override public HistoricalDecisionInputs.Capture capture(long number) {
            int seen = calls.merge(number, 1, Integer::sum);
            return sequence.get(Math.min(seen - 1, sequence.size() - 1));
        }
    }

    @Test void eachProposalIsCapturedExactlyOncePerCycle() throws Exception {
        var ledger = new HistoricalDecisionLedgerTest.Ledger();
        var adapter = adapter(ledger);
        var source = new CountingSource(List.of(HistoricalDecisionLedgerTest.mergedCapture(184)));
        var replay = new HistoricalDecisionReplay(source, adapter, pins(Lineage.INITIAL),
                List.of(184L), HistoricalDecisionReplay.APPROVED_CUTOFF, CLOCK, line -> { });
        assertEquals(1, replay.step());
        assertEquals(1, source.calls.get(184L),
                "the classifier and the pin comparison must share ONE capture, not take two");
    }

    /**
     * A second, pin-matching capture must NOT be usable to legitimize a decision whose FIRST
     * capture does not match the pin. With a single capture per cycle, the first read decides.
     */
    @Test void aLaterMatchingCaptureCannotLegitimiseAMismatchedFirstCapture() throws Exception {
        var ledger = new HistoricalDecisionLedgerTest.Ledger();
        var adapter = adapter(ledger);
        var matching = HistoricalDecisionLedgerTest.mergedCapture(184);
        // First read: same decision, but a canonically DIFFERENT observation (other title).
        var firstProposal = new ObjectMapper().readTree(
                matching.proposal().toString().replace("\"Proposal 184\"", "\"Tampered title\""));
        var first = new HistoricalDecisionInputs.Capture(firstProposal, matching.events(),
                matching.comments(), true);
        var source = new CountingSource(List.of(first, matching));
        var lines = new ArrayList<String>();
        var replay = new HistoricalDecisionReplay(source, adapter, pins(Lineage.INITIAL),
                List.of(184L), HistoricalDecisionReplay.APPROVED_CUTOFF, CLOCK, lines::add);

        assertEquals(0, replay.step(), "the first capture does not match the pin, so nothing records");
        assertEquals(1, source.calls.get(184L), "and the second capture is never taken");
        assertTrue(ledger.sent.isEmpty(), "no attestation is submitted on a mismatched first read");
        assertTrue(lines.contains("[Historical] proposal=184 withheld=source_snapshot_mismatch"),
                () -> "expected the mismatch reason, got " + lines);
    }

    /**
     * Reverse direction: an INELIGIBLE first capture must stay a skip even though a later capture
     * would classify. A single capture per cycle means eligibility is decided by the first read.
     */
    @Test void aLaterEligibleCaptureCannotLegitimiseAnIneligibleFirstCapture() throws Exception {
        var ledger = new HistoricalDecisionLedgerTest.Ledger();
        var adapter = adapter(ledger);
        var eligible = HistoricalDecisionLedgerTest.mergedCapture(184);
        // First read: a GitVote closure comment, which the approved classifier excludes.
        var closed = new ObjectMapper().readTree("[{\"body\":\"## Vote closed\\nresult\","
                + "\"user\":{\"login\":\"git-vote[bot]\",\"type\":\"Bot\",\"id\":106591916}}]");
        var first = new HistoricalDecisionInputs.Capture(eligible.proposal(), eligible.events(),
                closed, true);
        var source = new CountingSource(List.of(first, eligible));
        var lines = new ArrayList<String>();
        var replay = new HistoricalDecisionReplay(source, adapter, pins(Lineage.INITIAL),
                List.of(184L), HistoricalDecisionReplay.APPROVED_CUTOFF, CLOCK, lines::add);

        assertEquals(0, replay.step(), "the ineligible first capture decides the cycle");
        assertEquals(1, source.calls.get(184L), "and no second capture is taken");
        assertTrue(lines.contains("[Historical] proposal=184 skipped=gitvote_closure"),
                () -> "expected the approved classifier's own reason, got " + lines);
        assertTrue(ledger.sent.isEmpty());
    }

    @Test void aCaptureFailureRemainsAReasonedBatchSkip() throws Exception {
        var ledger = new HistoricalDecisionLedgerTest.Ledger();
        var adapter = adapter(ledger);
        HistoricalDecisionInputs.Source source = n -> {
            if (n == 185) throw new IOException("offline");
            return HistoricalDecisionLedgerTest.mergedCapture(n);
        };
        var lines = new ArrayList<String>();
        var replay = new HistoricalDecisionReplay(source, adapter, pins(Lineage.INITIAL),
                List.of(184L, 185L), HistoricalDecisionReplay.APPROVED_CUTOFF, CLOCK, lines::add);
        assertEquals(1, replay.step(), "the healthy proposal still records");
        assertTrue(lines.contains("[Historical] proposal=185 skipped=capture_unavailable"),
                () -> "the capture failure reason is unchanged, got " + lines);
    }

    private static HistoricalDecisionLedger adapter(HistoricalDecisionLedgerTest.Ledger ledger) {
        return new HistoricalDecisionLedger(ledger, HistoricalDecisionLedgerTest.OPENER,
                HistoricalDecisionLedgerTest.PKG, "authorization-1",
                HistoricalDecisionLedgerTest.OPENER, HistoricalDecisionLedgerTest.MEMBERS);
    }

    @Test void anIncompleteBindingIsRefusedAtConstruction() {
        HistoricalDecisionInputs.Source offline = number -> { throw new IOException("offline"); };
        assertThrows(IllegalArgumentException.class, () -> new HistoricalDecisionReplay(offline, null, n -> null,
                List.of(184L), HistoricalDecisionReplay.APPROVED_CUTOFF, CLOCK, line -> { }),
                "the ledger binding is mandatory, never defaulted");
        assertThrows(IllegalArgumentException.class, () -> new HistoricalDecisionReplay(offline, null, n -> null,
                List.of(), HistoricalDecisionReplay.APPROVED_CUTOFF, CLOCK, line -> { }),
                "an empty proposal list is not a valid configuration");
    }
}
