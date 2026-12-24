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
 * Sociable UNIT coverage of the opening path: real {@link SourceOpenerLedger},
 * {@link HistoricalRoundBindingLedger} and {@link SourceOpenerQueue} over an in-process ledger
 * double. No live ledger, no network and no component-test claim: the collaborator is a double, so
 * this proves the Java wiring and command shape, not a real Daml transaction.
 */
class HistoricalOpeningWiringTest {

    @TempDir Path root;
    static final String OPENER = "opener";
    static final String DECIDER = "historical-decider";
    static final String CREDENTIAL = "credential-cid-1";
    static final String PKG = "a".repeat(64);
    static final Instant NOW = Instant.parse("2026-11-23T00:00:00Z");
    static final List<String> PRIMARIES =
            List.of("primary-a", "primary-b", "primary-c", "primary-d", "primary-e");

    static ValueOuterClass.Value party(String p) {
        return ValueOuterClass.Value.newBuilder().setParty(p).build();
    }

    static EventOuterClass.CreatedEvent event(String cid, ValueOuterClass.Value record) {
        return EventOuterClass.CreatedEvent.newBuilder().setContractId(cid).addSignatories(OPENER)
                .setCreateArguments(record.getRecord()).build();
    }

    /** Ledger double recording every submission, with the governor and rights the opener needs. */
    final Map<String, List<EventOuterClass.CreatedEvent>> rows = new HashMap<>();
    final List<CommandServiceOuterClass.SubmitAndWaitRequest> sent = new ArrayList<>();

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

    SourceOpenerQueue.Binding binding(long number) throws Exception {
        var ready = new SourceOpenerQueueTest().ready(number);
        var observation = new SourceObservation(number, SourceObservation.Kind.PROPOSAL,
                "https://github.com/" + SourceEvidenceCollector.REPO + "/pull/" + number, "title",
                SourceObservation.hash(""), "open", NOW, NOW, null, "", false, SourceObservation.hash(""), false);
        var wire = observation(observation);
        String fingerprint = SourceCatalogueDigest.digest(wire.getRecord());
        rows.put("SourceObservationCredential", List.of(event("credential", record("opener", party(OPENER),
                "repo", text(SourceEvidenceCollector.REPO), "observation", wire, "version", integer(1),
                "fingerprint", text(fingerprint), "previousDigest", SourceOpenerLedger.none()))));
        // The governor must carry BOTH member sets: the strict electorate decode requires five
        // permanent plus two alternates, so a fixture with only the permanent set fails closed.
        rows.put("AgendaGovernor", List.of(withAlternates(PrimaryRightsFixtures.governor(
                event("gov", record("opener", party(OPENER))), "test-cdf", PRIMARIES))));
        rows.put("RegisteredVotingRight", PrimaryRightsFixtures.rights(OPENER, "test-cdf", PRIMARIES, NOW));
        return new SourceOpenerQueue.Binding(SourceEvidenceCollector.REPO, number, "proposal", "credential",
                1, fingerprint, observation.bodySha256(), ready.roundId(), ready.eventAt(), number,
                ready.pinJson(), "", "");
    }

    /** Adds the two alternates the production governor carries. */
    static EventOuterClass.CreatedEvent withAlternates(EventOuterClass.CreatedEvent governor) {
        var fields = governor.getCreateArguments().toBuilder();
        fields.addFields(IntakeLedger.f("alternates",
                PrimaryRightsFixtures.electorate(List.of("alt-a", "alt-b"))));
        return governor.toBuilder().setCreateArguments(fields).build();
    }

    SourceOpenerLedger ledger(SourceOpenerLedger.Rpc rpc) {
        var proof = new IntakeLedger(OPENER, PKG, PKG, "gov", "user", root.toAbsolutePath(), r -> {},
                (p, m, e) -> rows.getOrDefault(e, List.of()), false);
        return new SourceOpenerLedger(OPENER, PKG, "gov", "user", rpc, proof);
    }

    /** An opening proof bound to one proposal number and executable head. */
    static OpeningPolicySelection.Proof proof(long number) {
        String d = "a".repeat(64);
        return new OpeningPolicySelection.Proof(number, "a".repeat(40), d, d, d, d);
    }

    HistoricalOpeningConfig identity() {
        return new HistoricalOpeningConfig(DECIDER, CREDENTIAL, HistoricalDecisionInputs.DECIDER_GITHUB_ID);
    }

    @Test void anOrdinaryRoundStillOpensUnderTheBallotPolicy() throws Exception {
        var b = binding(2000);
        try (var ledger = ledger(rpc())) {
            ledger.historicalIdentity(identity());
            ledger.openAt(b, NOW.plusSeconds(120));
        }
        assertEquals(1, sent.size(), "an ordinary round submits only ProposeAgenda");
        var exercise = sent.getFirst().getCommands().getCommands(0).getExercise();
        assertEquals("ProposeAgenda", exercise.getChoice());
        assertEquals(HistoricalPolicySelection.BALLOT, IntakeLedger
                .field(exercise.getChoiceArgument().getRecord(), "authority").getVariant().getConstructor());
    }

    @Test void aSelectedHistoricalRoundBindsTheIdentityThenOpensUnderTheHistoricalPolicy()
            throws Exception {
        var b = binding(97);
        try (var ledger = ledger(rpc())) {
            ledger.historicalIdentity(identity());
            ledger.selectHistorical(b.roundId(), proof(b.number()));
            ledger.openAt(b, NOW.plusSeconds(120));
        }
        assertEquals(2, sent.size(), "the binding is created before the opening");
        var create = sent.get(0).getCommands().getCommands(0).getCreate();
        assertEquals(HistoricalRoundBindingLedger.BINDING, create.getTemplateId().getEntityName());
        assertEquals(b.roundId(), IntakeLedger.text(create.getCreateArguments(), "roundId"));
        var recorded = ServiceLedgerValues.record(create.getCreateArguments(), "deciderIdentity");
        assertEquals(DECIDER, IntakeLedger.field(recorded, "deciderParty").getParty());
        assertEquals(CREDENTIAL, IntakeLedger.field(recorded, "credentialCid").getContractId());
        assertEquals(HistoricalDecisionInputs.DECIDER_GITHUB_ID,
                IntakeLedger.number(recorded, "deciderGithubId"));
        var exercise = sent.get(1).getCommands().getCommands(0).getExercise();
        assertEquals("ProposeAgenda", exercise.getChoice());
        var args = exercise.getChoiceArgument().getRecord();
        assertEquals(HistoricalPolicySelection.HISTORICAL,
                IntakeLedger.field(args, "authority").getVariant().getConstructor());
        // The source pin and its lineage are preserved, not replaced by the historical policy.
        var source = IntakeLedger.field(args, "source").getOptional().getValue().getRecord();
        assertEquals("credential", IntakeLedger.field(source, "credentialCid").getContractId());
        assertEquals(b.fingerprint(), IntakeLedger.text(source, "expectedFingerprint"));
        assertEquals(1, IntakeLedger.number(source, "expectedVersion"));
    }

    @Test void historicalProofForAnotherHeadCannotBindIdentityOrOpen() throws Exception {
        var b = binding(197);
        try (var ledger = ledger(rpc())) {
            ledger.historicalIdentity(identity());
            String digest = "a".repeat(64);
            ledger.selectHistorical(b.roundId(), new OpeningPolicySelection.Proof(197,
                    "f".repeat(40), digest, digest, digest, digest));
            assertThrows(java.io.IOException.class, () -> ledger.openAt(b, NOW.plusSeconds(120)));
            assertTrue(sent.isEmpty(), "a wrong-head proof must submit neither binding nor opening");
        }
    }

    @Test void openingNeedsNoAttestation() throws Exception {
        var b = binding(97);
        try (var ledger = ledger(rpc())) {
            ledger.historicalIdentity(identity());
            ledger.selectHistorical(b.roundId(), proof(b.number()));
            ledger.openAt(b, NOW.plusSeconds(120));
        }
        assertTrue(rows.getOrDefault(HistoricalDecisionLedger.ATTESTATION, List.of()).isEmpty(),
                "no attestation exists, yet the round opened: replay follows opening");
        assertEquals(2, sent.size());
        assertFalse(sent.stream().anyMatch(r -> r.getCommands().getCommands(0).hasExercise()
                && r.getCommands().getCommands(0).getExercise().getChoice()
                        .equals("RecordHistoricalDecision")),
                "opening must never require or submit an attestation");
    }

    @Test void anExistingIdenticalBindingIsReusedAndTheRoundStillOpens() throws Exception {
        var b = binding(97);
        var recorded = record("deciderParty", party(DECIDER), "deciderGithubId",
                integer(HistoricalDecisionInputs.DECIDER_GITHUB_ID), "credentialCid",
                ValueOuterClass.Value.newBuilder().setContractId(CREDENTIAL).build());
        rows.put(HistoricalRoundBindingLedger.BINDING, List.of(event("existing",
                record("opener", party(OPENER), "roundId", text(b.roundId()), "deciderIdentity", recorded))));
        try (var ledger = ledger(rpc())) {
            ledger.historicalIdentity(identity());
            ledger.selectHistorical(b.roundId(), proof(b.number()));
            ledger.openAt(b, NOW.plusSeconds(120));
        }
        assertEquals(1, sent.size(), "an exact existing binding is reused: no duplicate create");
        assertEquals("ProposeAgenda", sent.getFirst().getCommands().getCommands(0).getExercise().getChoice());
    }

    @Test void aConflictingBindingBlocksTheOpeningEntirely() throws Exception {
        var b = binding(97);
        var recorded = record("deciderParty", party("someone-else"), "deciderGithubId",
                integer(HistoricalDecisionInputs.DECIDER_GITHUB_ID), "credentialCid",
                ValueOuterClass.Value.newBuilder().setContractId(CREDENTIAL).build());
        rows.put(HistoricalRoundBindingLedger.BINDING, List.of(event("existing",
                record("opener", party(OPENER), "roundId", text(b.roundId()), "deciderIdentity", recorded))));
        try (var ledger = ledger(rpc())) {
            ledger.historicalIdentity(identity());
            ledger.selectHistorical(b.roundId(), proof(b.number()));
            assertThrows(IOException.class, () -> ledger.openAt(b, NOW.plusSeconds(120)));
        }
        assertEquals(0, sent.size(), "a conflicting identity opens nothing and overwrites nothing");
    }

    @Test void aHistoricalSelectionWithoutConfiguredIdentityFailsClosed() throws Exception {
        var b = binding(97);
        try (var ledger = ledger(rpc())) {
            ledger.selectHistorical(b.roundId(), proof(b.number()));
            var blocked = assertThrows(IOException.class, () -> ledger.openAt(b, NOW.plusSeconds(120)));
            assertTrue(blocked.getMessage().contains("configured decider identity"),
                    "missing configuration must fail closed with a reason");
        }
        assertEquals(0, sent.size());
    }

    @Test void aDeciderInsideTheElectorateBlocksAndAddsNoRights() throws Exception {
        var b = binding(97);
        try (var ledger = ledger(rpc())) {
            ledger.historicalIdentity(new HistoricalOpeningConfig(PRIMARIES.getFirst(), CREDENTIAL,
                    HistoricalDecisionInputs.DECIDER_GITHUB_ID));
            ledger.selectHistorical(b.roundId(), proof(b.number()));
            assertThrows(IOException.class, () -> ledger.openAt(b, NOW.plusSeconds(120)));
        }
        assertEquals(0, sent.size(), "no binding, no round and no voting right is created");
    }

    @Test void aMilestoneIsRefusedUnderTheHistoricalPolicy() throws Exception {
        var proposal = binding(97);
        var milestone = new SourceOpenerQueue.Binding(proposal.repo(), proposal.number(), "milestone",
                proposal.credentialCid(), proposal.version(), proposal.fingerprint(),
                proposal.evidenceDigest(), proposal.roundId(), proposal.eventAt(), proposal.sourceId(),
                proposal.pinJson(), "", "3");
        try (var ledger = ledger(rpc())) {
            ledger.historicalIdentity(identity());
            ledger.selectHistorical(milestone.roundId(), proof(milestone.number()));
            assertThrows(IOException.class, () -> ledger.openAt(milestone, NOW.plusSeconds(120)));
        }
    }

    @Test void theSelectionIsPerRoundAndDoesNotLeak() throws Exception {
        var b = binding(2000);
        try (var ledger = ledger(rpc())) {
            ledger.historicalIdentity(identity());
            ledger.selectHistorical("some-other-round", proof(4242));
            assertFalse(ledger.historicalSelected(b.roundId()),
                    "a selection for another round must not mark this one");
            ledger.openAt(b, NOW.plusSeconds(120));
        }
        var exercise = sent.getFirst().getCommands().getCommands(0).getExercise();
        assertEquals(HistoricalPolicySelection.BALLOT, IntakeLedger
                .field(exercise.getChoiceArgument().getRecord(), "authority").getVariant().getConstructor());
    }
}
