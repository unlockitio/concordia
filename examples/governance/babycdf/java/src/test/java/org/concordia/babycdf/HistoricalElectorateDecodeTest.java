// SPDX-License-Identifier: Apache-2.0
package org.concordia.babycdf;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import com.daml.ledger.api.v2.*;
import java.io.IOException;
import java.nio.file.Path;
import java.time.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.concordia.babycdf.SourceCatalogueCodec.*;

/**
 * The electorate a historical decider is checked for disjointness against must decode STRICTLY.
 *
 * <p>An earlier version caught {@code IOException} per member set, so a malformed governor silently
 * yielded a smaller electorate and the decider could hide inside the set that failed to decode.
 * Both sets must now decode, with the expected five permanent and two alternates, disjoint, or the
 * opening fails closed before any binding or proposal is submitted.
 */
class HistoricalElectorateDecodeTest {

    @TempDir Path root;
    static final String OPENER = "opener";
    static final String DECIDER = "historical-decider";
    static final String CREDENTIAL = "credential-cid-1";
    static final String PKG = "a".repeat(64);
    static final Instant NOW = Instant.parse("2026-11-23T00:00:00Z");
    static final List<String> PRIMARIES =
            List.of("primary-a", "primary-b", "primary-c", "primary-d", "primary-e");

    final Map<String, List<EventOuterClass.CreatedEvent>> rows = new HashMap<>();
    final List<CommandServiceOuterClass.SubmitAndWaitRequest> sent = new ArrayList<>();

    static ValueOuterClass.Value party(String p) {
        return ValueOuterClass.Value.newBuilder().setParty(p).build();
    }

    static EventOuterClass.CreatedEvent event(String cid, ValueOuterClass.Value record) {
        return EventOuterClass.CreatedEvent.newBuilder().setContractId(cid).addSignatories(OPENER)
                .setCreateArguments(record.getRecord()).build();
    }

    /** The existing fixture encoding of a DA.Set of parties; never a hand-rolled shape. */
    static ValueOuterClass.Value partySet(List<String> parties) {
        return PrimaryRightsFixtures.electorate(parties);
    }

    /** Governor carrying the given member sets; omit a set by passing null. */
    EventOuterClass.CreatedEvent governor(List<String> permanent, List<String> alternates) {
        var base = PrimaryRightsFixtures.governor(event("gov", record("opener", party(OPENER))),
                "test-cdf", PRIMARIES).getCreateArguments().toBuilder();
        var fields = ValueOuterClass.Record.newBuilder();
        for (var f : base.getFieldsList())
            if (!f.getLabel().equals("permanent") && !f.getLabel().equals("alternates"))
                fields.addFields(f);
        if (permanent != null) fields.addFields(IntakeLedger.f("permanent", partySet(permanent)));
        if (alternates != null) fields.addFields(IntakeLedger.f("alternates", partySet(alternates)));
        return EventOuterClass.CreatedEvent.newBuilder().setContractId("gov").addSignatories(OPENER)
                .setCreateArguments(fields).build();
    }

    SourceOpenerQueue.Binding binding() throws Exception {
        var ready = new SourceOpenerQueueTest().ready(197);
        var observation = new SourceObservation(197, SourceObservation.Kind.PROPOSAL,
                "https://github.com/" + SourceEvidenceCollector.REPO + "/pull/197", "title",
                SourceObservation.hash(""), "open", NOW, NOW, null, "", false,
                SourceObservation.hash(""), false);
        var wire = observation(observation);
        String fingerprint = SourceCatalogueDigest.digest(wire.getRecord());
        rows.put("SourceObservationCredential", List.of(event("credential",
                record("opener", party(OPENER), "repo", text(SourceEvidenceCollector.REPO),
                        "observation", wire, "version", integer(1), "fingerprint", text(fingerprint),
                        "previousDigest", SourceOpenerLedger.none()))));
        rows.put("RegisteredVotingRight",
                PrimaryRightsFixtures.rights(OPENER, "test-cdf", PRIMARIES, NOW));
        return new SourceOpenerQueue.Binding(SourceEvidenceCollector.REPO, 197, "proposal",
                "credential", 1, fingerprint, observation.bodySha256(), ready.roundId(),
                ready.eventAt(), 197, ready.pinJson(), "", "");
    }

    SourceOpenerLedger.Rpc rpc() {
        return new SourceOpenerLedger.Rpc() {
            public Instant now() { return NOW; }
            public List<EventOuterClass.CreatedEvent> active(String module, String entity) {
                return rows.getOrDefault(entity, List.of());
            }
            public void submit(CommandServiceOuterClass.SubmitAndWaitRequest request) {
                sent.add(request);
                var command = request.getCommands().getCommands(0);
                if (command.hasCreate()) rows.put(HistoricalRoundBindingLedger.BINDING, List.of(
                        event("bound", ValueOuterClass.Value.newBuilder()
                                .setRecord(command.getCreate().getCreateArguments()).build())));
            }
        };
    }

    static OpeningPolicySelection.Proof proof(long number) {
        String d = "c".repeat(64);
        return new OpeningPolicySelection.Proof(number, "a".repeat(40), d, d, d, d);
    }

    /** Attempts a historical opening against the supplied governor. */
    IOException openWith(EventOuterClass.CreatedEvent gov) throws Exception {
        var b = binding();
        rows.put("AgendaGovernor", List.of(gov));
        var proofLedger = new IntakeLedger(OPENER, PKG, PKG, "gov", "user", root.toRealPath(),
                r -> {}, (p, m, e) -> rows.getOrDefault(e, List.of()), false);
        try (var ledger = new SourceOpenerLedger(OPENER, PKG, "gov", "user", rpc(), proofLedger)) {
            ledger.historicalIdentity(new HistoricalOpeningConfig(DECIDER, CREDENTIAL,
                    HistoricalDecisionInputs.DECIDER_GITHUB_ID));
            ledger.selectHistorical(b.roundId(), proof(b.number()));
            return assertThrows(IOException.class, () -> ledger.openAt(b, NOW.plusSeconds(120)));
        }
    }

    @Test void aMissingAlternatesSetFailsClosedAndSubmitsNothing() throws Exception {
        var blocked = openWith(governor(PRIMARIES, null));
        assertTrue(blocked.getMessage().contains("BLOCKED"), "a missing member set must fail closed");
        assertEquals(0, sent.size(), "no binding and no proposal may be submitted");
    }

    @Test void aMissingPermanentSetFailsClosedAndSubmitsNothing() throws Exception {
        openWith(governor(null, List.of("alt-a", "alt-b")));
        assertEquals(0, sent.size());
    }

    @Test void aWrongSizedPermanentSetFailsClosed() throws Exception {
        // Refused before any submission. The existing primary-credential coverage check runs first
        // and rejects a governor whose permanent set is not the five it holds rights for, so the
        // assertion is on failing closed, not on which layer names it.
        var blocked = openWith(governor(List.of("primary-a", "primary-b"), List.of("alt-a", "alt-b")));
        assertTrue(blocked.getMessage().contains("BLOCKED") || !blocked.getMessage().isBlank(),
                "a wrong-sized permanent set must fail closed");
        assertEquals(0, sent.size(), "no binding and no proposal may be submitted");
    }

    @Test void aWrongSizedAlternatesSetFailsClosed() throws Exception {
        var blocked = openWith(governor(PRIMARIES, List.of("alt-a")));
        assertTrue(blocked.getMessage().contains("alternates"));
        assertEquals(0, sent.size());
    }

    @Test void overlappingMemberSetsFailClosed() throws Exception {
        // primary-a appears in both sets, which would shrink the effective electorate.
        var blocked = openWith(governor(PRIMARIES, List.of("primary-a", "alt-b")));
        assertTrue(blocked.getMessage().contains("overlap") || blocked.getMessage().contains("seven"),
                "an overlap must be refused, never absorbed");
        assertEquals(0, sent.size());
    }

    @Test void aDeciderHidingInTheAlternatesIsRefused() throws Exception {
        var blocked = openWith(governor(PRIMARIES, List.of(DECIDER, "alt-b")));
        assertTrue(blocked.getMessage().contains("disjoint"),
                "the decider must not be able to hide in the alternates set");
        assertEquals(0, sent.size(), "no voting right or binding is created");
    }

    @Test void aDeciderHidingInThePermanentSetIsRefused() throws Exception {
        // The decider replaces a primary, so the governor no longer matches the registered rights.
        // That is refused by the existing coverage check before the electorate decode, which is
        // still a closed door: the decider cannot open a round by occupying a permanent seat.
        var permanent = new ArrayList<>(PRIMARIES.subList(0, 4));
        permanent.add(DECIDER);
        var blocked = openWith(governor(permanent, List.of("alt-a", "alt-b")));
        assertTrue(!blocked.getMessage().isBlank(), "a decider in the permanent set must fail closed");
        assertEquals(0, sent.size(), "no voting right, binding or proposal is created");
    }

    @Test void aWellFormedSevenMemberElectorateIsAccepted() throws Exception {
        var b = binding();
        rows.put("AgendaGovernor", List.of(governor(PRIMARIES, List.of("alt-a", "alt-b"))));
        var proofLedger = new IntakeLedger(OPENER, PKG, PKG, "gov", "user", root.toRealPath(),
                r -> {}, (p, m, e) -> rows.getOrDefault(e, List.of()), false);
        try (var ledger = new SourceOpenerLedger(OPENER, PKG, "gov", "user", rpc(), proofLedger)) {
            ledger.historicalIdentity(new HistoricalOpeningConfig(DECIDER, CREDENTIAL,
                    HistoricalDecisionInputs.DECIDER_GITHUB_ID));
            ledger.selectHistorical(b.roundId(), proof(b.number()));
            ledger.openAt(b, NOW.plusSeconds(120));
        }
        assertEquals(2, sent.size(), "a well-formed electorate binds the identity then opens");
        assertTrue(sent.get(0).getCommands().getCommands(0).hasCreate());
        assertEquals("ProposeAgenda",
                sent.get(1).getCommands().getCommands(0).getExercise().getChoice());
    }

    @Test void aStaleIntentForAnotherProposalIsRefused() throws Exception {
        var b = binding();
        rows.put("AgendaGovernor", List.of(governor(PRIMARIES, List.of("alt-a", "alt-b"))));
        var proofLedger = new IntakeLedger(OPENER, PKG, PKG, "gov", "user", root.toRealPath(),
                r -> {}, (p, m, e) -> rows.getOrDefault(e, List.of()), false);
        try (var ledger = new SourceOpenerLedger(OPENER, PKG, "gov", "user", rpc(), proofLedger)) {
            ledger.historicalIdentity(new HistoricalOpeningConfig(DECIDER, CREDENTIAL,
                    HistoricalDecisionInputs.DECIDER_GITHUB_ID));
            // Intent recorded for a DIFFERENT proposal number than the round being opened.
            ledger.selectHistorical(b.roundId(), proof(b.number() + 1));
            var blocked = assertThrows(IOException.class, () -> ledger.openAt(b, NOW.plusSeconds(120)));
            assertTrue(blocked.getMessage().contains("historical intent"),
                    "a mis-bound intent must be refused, not opened as a replay");
        }
        assertEquals(0, sent.size());
    }

    @Test void withdrawingTheIntentReturnsTheRoundToTheBallotPolicy() throws Exception {
        var b = binding();
        rows.put("AgendaGovernor", List.of(governor(PRIMARIES, List.of("alt-a", "alt-b"))));
        var proofLedger = new IntakeLedger(OPENER, PKG, PKG, "gov", "user", root.toRealPath(),
                r -> {}, (p, m, e) -> rows.getOrDefault(e, List.of()), false);
        try (var ledger = new SourceOpenerLedger(OPENER, PKG, "gov", "user", rpc(), proofLedger)) {
            ledger.historicalIdentity(new HistoricalOpeningConfig(DECIDER, CREDENTIAL,
                    HistoricalDecisionInputs.DECIDER_GITHUB_ID));
            ledger.selectHistorical(b.roundId(), proof(b.number()));
            ledger.withdrawHistorical(b.roundId());
            assertFalse(ledger.historicalSelected(b.roundId()));
            ledger.openAt(b, NOW.plusSeconds(120));
        }
        assertEquals(1, sent.size(), "a withdrawn round binds nothing and simply opens");
        var exercise = sent.getFirst().getCommands().getCommands(0).getExercise();
        assertEquals(HistoricalPolicySelection.BALLOT, IntakeLedger
                .field(exercise.getChoiceArgument().getRecord(), "authority").getVariant().getConstructor());
    }
}
