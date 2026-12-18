// SPDX-License-Identifier: Apache-2.0
package org.concordia.babycdf;

import static org.junit.jupiter.api.Assertions.*;

import com.daml.ledger.api.v2.*;
import java.io.IOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * Authorized historical replay over the REAL {@link ServiceLedgerRpc} authority guard, with an
 * in-process ledger double standing in for the gRPC channel. Mocked unit tests: no ledger process,
 * no socket, no component or end-to-end claim.
 */
final class HistoricalDecisionLedgerTest {
    static final String OPENER = "cdf";
    static final String PKG = "b".repeat(64);
    private static final String AUTH = "authorization-1";
    static final Set<String> MEMBERS = Set.of("m1", "m2");
    private static final Instant DECIDED = Instant.parse("2026-04-01T00:00:00Z");

    private static HistoricalDecisionEvidence evidence(long number) {
        return HistoricalDecisionEvidence.of(SourceEvidenceCollector.REPO, number,
                HistoricalDecisionEvidence.Outcome.DECIDED_MERGED, DECIDED,
                HistoricalDecisionInputs.DECIDER_GITHUB_ID, 9001L, "a".repeat(40), "c".repeat(64));
    }

    /** In-process stand-in: keeps an ACS and records every submitted command verbatim. */
    static final class Ledger extends ServiceLedgerRpc {
        final List<EventOuterClass.CreatedEvent> attestations = new ArrayList<>();
        final List<CommandServiceOuterClass.SubmitAndWaitRequest> sent = new ArrayList<>();
        boolean createOnSubmit = true;
        Ledger() { super(OPENER, PKG); }

        @Override List<EventOuterClass.CreatedEvent> active(String module, String entity) {
            assertEquals(HistoricalDecisionLedger.HISTORICAL_MODULE, module);
            assertEquals(HistoricalDecisionLedger.ATTESTATION, entity);
            return List.copyOf(attestations);
        }

        @Override void submit(byte[] command) throws IOException {
            var request = CommandServiceOuterClass.SubmitAndWaitRequest.parseFrom(command);
            // The real opener-only guard, verbatim and not bypassed.
            if (!request.getCommands().getActAsList().equals(List.of(OPENER))
                    || request.getCommands().getReadAsCount() != 0)
                throw new IOException("BLOCKED: service authority differs from opener");
            sent.add(request);
            if (!createOnSubmit) return;
            var argument = request.getCommands().getCommands(0).getExercise().getChoiceArgument().getRecord();
            attestations.add(created(IntakeLedger.field(argument, "evidence").getRecord(), MEMBERS));
        }

        static EventOuterClass.CreatedEvent created(ValueOuterClass.Record evidence, Set<String> members) {
            var map = ValueOuterClass.GenMap.newBuilder();
            members.stream().sorted().forEach(p -> map.addEntries(ValueOuterClass.GenMap.Entry.newBuilder()
                    .setKey(ValueOuterClass.Value.newBuilder().setParty(p))
                    .setValue(ValueOuterClass.Value.newBuilder()
                            .setUnit(com.google.protobuf.Empty.getDefaultInstance()))));
            var arguments = ValueOuterClass.Record.newBuilder()
                    .addFields(IntakeLedger.f("opener", ValueOuterClass.Value.newBuilder().setParty(OPENER).build()))
                    .addFields(IntakeLedger.f("members", ServiceLedgerValues.recordValue(
                            ValueOuterClass.Record.newBuilder().addFields(IntakeLedger.f("map",
                                    ValueOuterClass.Value.newBuilder().setGenMap(map).build())))))
                    .addFields(IntakeLedger.f("evidence", ServiceLedgerValues.recordValue(evidence.toBuilder())));
            return EventOuterClass.CreatedEvent.newBuilder()
                    .setContractId("attestation-" + IntakeLedgerNumber(evidence))
                    .setCreateArguments(arguments).build();
        }

        private static long IntakeLedgerNumber(ValueOuterClass.Record evidence) {
            return evidence.getFieldsList().stream().filter(f -> f.getLabel().equals("number"))
                    .findFirst().orElseThrow().getValue().getInt64();
        }
    }

    /** A complete, merged-by-the-approved-decider capture for the replay entrypoint test. */
    static HistoricalDecisionInputs.Capture mergedCapture(long number) throws IOException {
        var json = new com.fasterxml.jackson.databind.ObjectMapper();
        var proposal = json.readTree("{\"number\":" + number + ",\"state\":\"closed\","
                + "\"merged_at\":\"2026-04-01T00:00:00Z\",\"merged_by\":{\"id\":"
                + HistoricalDecisionInputs.DECIDER_GITHUB_ID + "},\"merge_commit_sha\":\"" + "a".repeat(40)
                + "\",\"title\":\"Proposal " + number + "\",\"body\":\"text\","
                + "\"html_url\":\"https://github.com/canton-foundation/canton-dev-fund/pull/" + number + "\","
                + "\"updated_at\":\"2026-04-01T00:00:00Z\"}");
        var events = json.readTree("[{\"event\":\"merged\",\"id\":9001,\"actor\":{\"id\":"
                + HistoricalDecisionInputs.DECIDER_GITHUB_ID + "},\"created_at\":\"2026-04-01T00:00:00Z\"}]");
        return new HistoricalDecisionInputs.Capture(proposal, events, json.readTree("[]"), true, null);
    }

    private static HistoricalDecisionLedger adapter(Ledger ledger, String delegate) {
        return new HistoricalDecisionLedger(ledger, "user", OPENER, PKG, AUTH, delegate, MEMBERS);
    }

    @Test void recordsTheChoiceOnTheWireWithOpenerAuthorityAndCanonicalEvidence() throws Exception {
        var ledger = new Ledger();
        var outcome = adapter(ledger, OPENER).record(List.of(evidence(184)));
        assertEquals(1, outcome.recorded().size());
        assertTrue(outcome.recorded().getFirst().created(), "a fresh key is actually created");
        assertTrue(outcome.skipped().isEmpty());

        var commands = ledger.sent.getFirst().getCommands();
        assertEquals(List.of(OPENER), commands.getActAsList(), "actAs is exactly the opener");
        assertEquals(0, commands.getReadAsCount(), "readAs stays empty");
        var exercise = commands.getCommands(0).getExercise();
        assertEquals("RecordHistoricalDecision", exercise.getChoice());
        assertEquals(AUTH, exercise.getContractId(), "the existing authorization contract is exercised");
        assertEquals(HistoricalDecisionLedger.HISTORICAL_MODULE, exercise.getTemplateId().getModuleName());
        assertEquals(HistoricalDecisionLedger.AUTHORIZATION, exercise.getTemplateId().getEntityName());
        assertEquals(PKG, exercise.getTemplateId().getPackageId());

        var argument = exercise.getChoiceArgument().getRecord();
        assertEquals(List.of("members", "evidence"), argument.getFieldsList().stream()
                .map(ValueOuterClass.RecordField::getLabel).toList(), "declared choice field order");
        assertEquals(MEMBERS, ServiceLedgerValues.parties(argument, "members"),
                "members are mapped to the canonical DA.Set party-set shape");
        var wire = IntakeLedger.field(argument, "evidence").getRecord();
        assertEquals(List.of("repo", "number", "outcome", "decidedAt", "deciderGithubId", "githubEventId",
                        "mergeCommitSha", "sourceFingerprint", "decisionDigest"),
                wire.getFieldsList().stream().map(ValueOuterClass.RecordField::getLabel).toList(),
                "declared Daml evidence field order");
        assertEquals("DecidedMerged", IntakeLedger.field(wire, "outcome").getEnum().getConstructor());
        assertEquals("c".repeat(64), IntakeLedger.text(wire, "sourceFingerprint"),
                "the source fingerprint is carried through unchanged");
        assertEquals(evidence(184).decisionDigest(), IntakeLedger.text(wire, "decisionDigest"));
        assertEquals(evidence(184), HistoricalDecisionLedger.decode(wire), "wire form round-trips");
    }

    @Test void theRecordedDigestIsTheCanonicalDigestOfTheOtherFields() throws Exception {
        var ledger = new Ledger();
        adapter(ledger, OPENER).record(List.of(evidence(184)));
        var wire = IntakeLedger.field(ledger.sent.getFirst().getCommands().getCommands(0)
                .getExercise().getChoiceArgument().getRecord(), "evidence").getRecord();
        assertEquals(HistoricalDecisionCanonical.decisionDigestOf(SourceEvidenceCollector.REPO, 184,
                        HistoricalDecisionEvidence.Outcome.DECIDED_MERGED, DECIDED,
                        HistoricalDecisionInputs.DECIDER_GITHUB_ID, 9001L, "a".repeat(40), "c".repeat(64)),
                IntakeLedger.text(wire, "decisionDigest"));
    }

    @Test void aTamperedDigestIsRefusedBeforeAnySubmission() {
        var ledger = new Ledger();
        var tampered = new HistoricalDecisionEvidence(SourceEvidenceCollector.REPO, 184,
                HistoricalDecisionEvidence.Outcome.DECIDED_MERGED, DECIDED,
                HistoricalDecisionInputs.DECIDER_GITHUB_ID, 9001L, "a".repeat(40), "c".repeat(64),
                "d".repeat(64));
        var failure = assertThrows(IOException.class, () -> adapter(ledger, OPENER).record(List.of(tampered)));
        assertEquals("BLOCKED: historical evidence digest mismatch", failure.getMessage());
        assertTrue(ledger.sent.isEmpty(), "nothing is submitted when the digest does not bind");
    }

    @Test void anUnauthorizedPartyIsRejectedByTheExistingOpenerGuard() throws Exception {
        var ledger = new Ledger();
        var foreign = CommandServiceOuterClass.SubmitAndWaitRequest.parseFrom(
                adapter(ledger, OPENER).command(evidence(184)));
        var swapped = foreign.toBuilder().setCommands(
                foreign.getCommands().toBuilder().clearActAs().addActAs("intruder")).build();
        var rejected = assertThrows(IOException.class, () -> ledger.submit(swapped.toByteArray()));
        assertEquals("BLOCKED: service authority differs from opener", rejected.getMessage());

        var withReadAs = foreign.toBuilder().setCommands(
                foreign.getCommands().toBuilder().addReadAs("observer")).build();
        assertEquals("BLOCKED: service authority differs from opener",
                assertThrows(IOException.class, () -> ledger.submit(withReadAs.toByteArray())).getMessage(),
                "a non-empty readAs is refused too");
    }

    @Test void aDistinctDelegateBindingIsAReasonedSkipNotAnEmulatedAuthority() throws Exception {
        var ledger = new Ledger();
        var outcome = adapter(ledger, "delegate").record(List.of(evidence(184)));
        assertTrue(outcome.recorded().isEmpty(), "nothing is attested for an unsupported binding");
        assertEquals(1, outcome.skipped().size());
        assertEquals("distinct_delegate_unsupported", outcome.skipped().getFirst().reason());
        assertTrue(ledger.sent.isEmpty(), "and no command is submitted under borrowed authority");
    }

    @Test void replayReturnsTheExistingContractWithoutResubmitting() throws Exception {
        var ledger = new Ledger();
        var adapter = adapter(ledger, OPENER);
        var first = adapter.record(List.of(evidence(184)));
        assertTrue(first.recorded().getFirst().created());
        int afterFirst = ledger.sent.size();

        var replay = adapter.record(List.of(evidence(184)));
        assertEquals(1, replay.recorded().size());
        assertFalse(replay.recorded().getFirst().created(), "the replay reuses the existing attestation");
        assertEquals(first.recorded().getFirst().contractId(), replay.recorded().getFirst().contractId());
        assertEquals(afterFirst, ledger.sent.size(), "a matching attestation is never blindly resubmitted");
    }

    @Test void aKeyCollisionCarryingDifferentEvidenceIsAnExplicitConflict() throws Exception {
        var ledger = new Ledger();
        adapter(ledger, OPENER).record(List.of(evidence(184)));
        int afterFirst = ledger.sent.size();

        // Same (repo, number) key, different source fingerprint: a conflict, never an overwrite.
        var different = HistoricalDecisionEvidence.of(SourceEvidenceCollector.REPO, 184,
                HistoricalDecisionEvidence.Outcome.DECIDED_MERGED, DECIDED,
                HistoricalDecisionInputs.DECIDER_GITHUB_ID, 9001L, "a".repeat(40), "e".repeat(64));
        var outcome = adapter(ledger, OPENER).record(List.of(different));
        assertTrue(outcome.recorded().isEmpty());
        assertEquals("existing_attestation_evidence_mismatch", outcome.skipped().getFirst().reason());
        assertEquals(afterFirst, ledger.sent.size(), "a mismatching key is not resubmitted either");
    }

    @Test void aSubmissionWithoutCreatedProofFailsClosedRatherThanClaimingSuccess() {
        var ledger = new Ledger();
        ledger.createOnSubmit = false;
        var failure = assertThrows(IOException.class, () -> adapter(ledger, OPENER).record(List.of(evidence(184))));
        assertEquals("BLOCKED: historical attestation lacks created-contract proof; no replay",
                failure.getMessage());
    }

    @Test void oneConflictDoesNotStopTheRemainingDecisions() throws Exception {
        var ledger = new Ledger();
        adapter(ledger, OPENER).record(List.of(evidence(184)));
        var conflicting = HistoricalDecisionEvidence.of(SourceEvidenceCollector.REPO, 184,
                HistoricalDecisionEvidence.Outcome.DECIDED_MERGED, DECIDED,
                HistoricalDecisionInputs.DECIDER_GITHUB_ID, 9002L, "a".repeat(40), "c".repeat(64));
        var outcome = adapter(ledger, OPENER).record(List.of(conflicting, evidence(190)));
        assertEquals(1, outcome.skipped().size(), "the conflicting item is skipped");
        assertEquals(184L, outcome.skipped().getFirst().number());
        assertEquals(1, outcome.recorded().size(), "and the independent one still records");
        assertEquals(190L, outcome.recorded().getFirst().number());
    }
}
