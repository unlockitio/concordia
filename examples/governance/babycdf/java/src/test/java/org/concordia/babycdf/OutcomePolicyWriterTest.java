// SPDX-License-Identifier: Apache-2.0
package org.concordia.babycdf;

import com.daml.ledger.api.v2.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Instant;
import java.util.*;

import static org.concordia.babycdf.SourceCatalogueCodec.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Every Java writer that opens an agenda round must pin the round's outcome policy, and it must
 * pin the ballot count: the historical decider rule is declared in Daml but not accepted, so a
 * writer submitting it would have its command rejected on the ledger.
 *
 * <p>These assertions read the SUBMITTED choice argument, not the writer's own constants, so they
 * fail if a writer stops sending the field, sends it under another label, or sends another
 * constructor. A test that only re-read the writer's source would prove nothing about the wire.
 *
 * <p>The reader case is separate: the Ledger API does NOT elide a non-trailing enum field, so
 * `policy` is always present on the wire for these templates. What matters for readers is that an
 * existing lineage read keeps working when the record carries the new field, which is what
 * {@code verifyResolutionLineage}-style field lookups rely on.
 */
class OutcomePolicyWriterTest {

    @TempDir Path path;

    /** The Daml enum constructor every writer must send while the decider path is unaccepted. */
    private static final String EXPECTED = "BallotQuorumV1";

    /** The only grant command the sandbox opener accepts, as AdvisoryTest constructs it. */
    private static Advisory.BallotCommand ballotCommand() {
        String sha = "f591787a772848e4537aba5d8ba02be1764647da";
        return new Advisory.BallotCommand("grant",
                "https://github.com/canton-foundation/canton-dev-fund/pull/184", sha,
                "babycdf:grant:184:" + sha, "member-a", "governor");
    }

    private static String policyOf(ValueOuterClass.Record args) throws Exception {
        var value = IntakeLedger.field(args, "policy");
        assertTrue(value.hasEnum(),
                "policy must be sent as a Daml enum, not as " + value.getSumCase() + "; a text or"
                + " variant encoding would be rejected by the ledger");
        return value.getEnum().getConstructor();
    }

    @Test void sourceOpenerLedgerSubmitsTheBallotQuorumPolicy() throws Exception {
        var exercise = openThroughSourceOpenerLedger();
        assertEquals("ProposeAgenda", exercise.getChoice());
        assertEquals(EXPECTED, policyOf(exercise.getChoiceArgument().getRecord()),
                "SourceOpenerLedger must open rounds under the ballot count");
    }

    /**
     * Drives the real {@link SourceOpenerLedger#open} over a fake Rpc and returns the submitted
     * exercise command, so both this writer's own test and the cross-writer comparison below read
     * the SAME submitted wire value rather than re-deriving it.
     */
    private CommandsOuterClass.ExerciseCommand openThroughSourceOpenerLedger() throws Exception {
        String party = "opener", pkg = "a".repeat(64);
        var sample = SourceCatalogueCodecTest.sample();
        var proposal = new SourceObservation(184, SourceObservation.Kind.PROPOSAL,
                "https://github.com/canton-foundation/canton-dev-fund/pull/184", sample.title(),
                sample.bodySha256(), sample.state(), sample.updatedAt(), sample.observedAt(), null, "",
                false, sample.bodySha256(), false);
        var observation = observation(proposal);
        String fingerprint = SourceCatalogueDigest.digest(observation.getRecord());
        var credential = EventOuterClass.CreatedEvent.newBuilder().setContractId("credential")
                .addSignatories(party).setCreateArguments(record("opener",
                        ValueOuterClass.Value.newBuilder().setParty(party).build(), "repo", text(REPOSITORY),
                        "observation", observation, "version", integer(1), "fingerprint", text(fingerprint),
                        "previousDigest", SourceOpenerLedger.none()).getRecord()).build();
        var primaries = List.of("primary-a", "primary-b", "primary-c", "primary-d", "primary-e");
        var governor = PrimaryRightsFixtures.governor(EventOuterClass.CreatedEvent.newBuilder()
                .setContractId("gov").addSignatories(party).setCreateArguments(record("opener",
                        ValueOuterClass.Value.newBuilder().setParty(party).build()).getRecord()).build(),
                "test-cdf", primaries);
        var rows = new HashMap<String, List<EventOuterClass.CreatedEvent>>();
        rows.put("SourceObservationCredential", List.of(credential));
        rows.put("AgendaGovernor", List.of(governor));
        Instant now = Instant.parse("2026-11-23T00:00:00Z");
        rows.put("RegisteredVotingRight",
                PrimaryRightsFixtures.rights(party, "test-cdf", primaries, now));
        var sent = new ArrayList<CommandServiceOuterClass.SubmitAndWaitRequest>();
        var rpc = new SourceOpenerLedger.Rpc() {
            public Instant now() { return now; }
            public List<EventOuterClass.CreatedEvent> active(String m, String e) {
                return rows.getOrDefault(e, List.of());
            }
            public void submit(CommandServiceOuterClass.SubmitAndWaitRequest r) { sent.add(r); }
        };
        var proof = new IntakeLedger(party, pkg, pkg, "gov", "user", path.toRealPath(), r -> {},
                (p, m, e) -> List.of(), false);
        try (var ledger = new SourceOpenerLedger(party, pkg, "gov", "user", rpc, proof)) {
            String pin = "[\"" + "b".repeat(40) + "\",[[\"proposals/x\",\"added\",\"" + "c".repeat(40)
                    + "\",\"\"]]]";
            var binding = new SourceOpenerQueue.Binding(REPOSITORY, 184, "proposal", "credential", 1,
                    fingerprint, proposal.bodySha256(), "round", now, 184, pin, "", "");
            ledger.open(binding, 120);
            assertEquals(1, sent.size(), "the opener must submit exactly one command");
            return sent.getFirst().getCommands().getCommands(0).getExercise();
        }
    }

    @Test void sandboxBallotsSubmitsTheBallotQuorumPolicy() throws Exception {
        var command = ballotCommand();
        var request = SandboxBallots.request(command, "e".repeat(64), "user", 1_700_000_000L);
        var exercise = request.getCommands().getCommands(0).getExercise();
        assertEquals("ProposeAgenda", exercise.getChoice());
        assertEquals(EXPECTED, policyOf(exercise.getChoiceArgument().getRecord()),
                "SandboxBallots must open rounds under the ballot count");
    }

    /**
     * Compares the two writers against each other on the actual submitted records: both must send
     * the policy under the SAME single label and with the SAME enum constructor.
     *
     * <p>Each writer alone could be self-consistently wrong, so pinning them to each other is what
     * catches one of them drifting to its own spelling of the field or to another constructor while
     * its own test keeps passing.
     */
    @Test void bothWritersSendThePolicyUnderTheSameLabelAndConstructor() throws Exception {
        var opener = openThroughSourceOpenerLedger().getChoiceArgument().getRecord();
        var sandbox = SandboxBallots.request(ballotCommand(), "e".repeat(64), "user", 1_700_000_000L)
                .getCommands().getCommands(0).getExercise().getChoiceArgument().getRecord();

        assertEquals(policyLabels(sandbox), policyLabels(opener),
                "both writers must send the policy under exactly the same single label");
        assertEquals(List.of("policy"), policyLabels(opener),
                "the agreed label must be `policy`, matching the Daml field name");
        assertEquals(policyOf(sandbox), policyOf(opener),
                "both writers must send the same outcome policy constructor");
        assertEquals(EXPECTED, policyOf(opener),
                "and that shared constructor must be the ballot count");
    }

    /** Every label in the submitted record that names a policy field, in order. */
    private static List<String> policyLabels(ValueOuterClass.Record args) {
        return args.getFieldsList().stream().map(ValueOuterClass.RecordField::getLabel)
                .filter(l -> l.equals("policy")).toList();
    }

    /**
     * Drives the REAL production reader of an {@code AgendaRoundReceipt} over a record that carries
     * the new {@code policy} field. {@link SourceReceiptClassifier#classify} is what the opener uses
     * to decide whether an existing round matches the binding it is about to open, so if adding a
     * field broke that read, this reports identity_mismatch or throws instead of {@code exact}.
     *
     * <p>Built the same way as {@code SourceReceiptClassifierTest}, with `policy` added in the
     * declared position. The assertion is on the production verdict, not on a helper.
     */
    @Test void theProductionReceiptReaderAcceptsARecordCarryingThePolicyField() throws Exception {
        var binding = new SourceOpenerQueue.Binding(SourceCatalogueCodec.REPOSITORY, 184, "proposal",
                "credential", 1, "f".repeat(64), "e".repeat(64), "policy-round", NOW, 184,
                "[\"" + "b".repeat(40) + "\",[[\"proposals/x\",\"added\",\"" + "c".repeat(40) + "\",\"\"]]]",
                "", "");
        var verdict = classifyReceipt(binding, true);
        assertEquals(SourceOpenerQueue.ReceiptKind.exact, verdict.kind(),
                "the production reader must still classify the round as exact when the receipt "
                + "carries the new policy field; got " + verdict.kind() + " reason=" + verdict.reason());
    }

    /**
     * Runs the same production read twice, once with `policy` present and once with it absent, and
     * checks only that the classification is the SAME either way: adding the field does not move
     * the verdict.
     *
     * <p>This is a no-regression check on the field's presence. It does not establish that the
     * reader is sensitive to the record in general, and it is not a control for the test above:
     * both runs could in principle be wrong together. Sensitivity is evidenced separately, by the
     * recorded probe that corrupts a field the reader checks and observes this suite fail.
     */
    @Test void theProductionReceiptReaderGivesTheSameVerdictWithAndWithoutThePolicyField() throws Exception {
        var binding = new SourceOpenerQueue.Binding(SourceCatalogueCodec.REPOSITORY, 184, "proposal",
                "credential", 1, "f".repeat(64), "e".repeat(64), "policy-round", NOW, 184,
                "[\"" + "b".repeat(40) + "\",[[\"proposals/x\",\"added\",\"" + "c".repeat(40) + "\",\"\"]]]",
                "", "");
        assertEquals(classifyReceipt(binding, false).kind(), classifyReceipt(binding, true).kind(),
                "adding the policy field must not change the production classification");
    }

    /** Ledger time shared by the receipt fixtures. */
    private static final java.time.Instant NOW = java.time.Instant.parse("2026-11-23T00:00:00Z");

    /**
     * Builds an AgendaRoundReceipt create-arguments record for this binding and runs the real
     * classifier over it. When {@code withPolicy} is set, `policy` is included in its declared
     * position (after actionCid, before sourceSnapshot), exactly as the Daml template declares it.
     */
    private static SourceOpenerQueue.Reconciliation classifyReceipt(
            SourceOpenerQueue.Binding b, boolean withPolicy) throws Exception {
        var observation = record(
                "kind", ValueOuterClass.Value.newBuilder().setEnum(ValueOuterClass.Enum.newBuilder()
                        .setConstructor("SourceProposal")).build(),
                "number", integer(b.number()),
                "sourceUrl", text("https://github.com/" + b.repo() + "/pull/" + b.number()),
                "bodySha256", text(b.evidenceDigest()));
        var snapshot = record(
                "opener", ValueOuterClass.Value.newBuilder().setParty("opener").build(),
                "observation", observation,
                "roundId", text(b.roundId()),
                "originalProposal", integer(184),
                "previousRound", SourceOpenerLedger.none(),
                "pin", SourceOpenerLedger.pin(b),
                "fingerprint", text(b.fingerprint()),
                "version", integer(b.version()),
                "sourceCid", ValueOuterClass.Value.newBuilder().setContractId(b.credentialCid()).build(),
                "evidenceDigest", text(b.evidenceDigest()),
                "previousDigest", SourceOpenerLedger.none());
        var fields = new java.util.ArrayList<Object>(java.util.List.of(
                "opener", ValueOuterClass.Value.newBuilder().setParty("opener").build(),
                "proposer", ValueOuterClass.Value.newBuilder().setParty("opener").build(),
                "roundId", text(b.roundId()),
                "baseVersion", integer(0),
                "agenda", SourceOpenerLedger.agenda(b),
                "actionCid", ValueOuterClass.Value.newBuilder().setContractId("action").build()));
        if (withPolicy) {
            fields.add("policy");
            fields.add(ValueOuterClass.Value.newBuilder().setEnum(ValueOuterClass.Enum.newBuilder()
                    .setConstructor(EXPECTED)).build());
        }
        fields.add("sourceSnapshot");
        fields.add(ValueOuterClass.Value.newBuilder().setOptional(
                ValueOuterClass.Optional.newBuilder().setValue(snapshot)).build());
        var receipt = EventOuterClass.CreatedEvent.newBuilder().addSignatories("opener")
                .setCreateArguments(record(fields.toArray()).getRecord()).build();
        var proposal = EventOuterClass.CreatedEvent.newBuilder().setContractId("proposal")
                .setCreateArguments(record("closesAt", timestamp(NOW)).getRecord()).build();
        return SourceReceiptClassifier.classify("opener", b, java.util.Optional.of(NOW), receipt,
                java.util.List.of(proposal), java.util.Optional.of(SourceOpenerLedger.none()));
    }
}
