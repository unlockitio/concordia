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
 * Drives the REAL ledger adapters with an ACS shaped the way the Ledger API actually returns it:
 * a trailing Optional that is None is ELIDED, so the field is absent from the record.
 *
 * <p>The existing fixtures always build {@code previousDigest} and {@code sha} explicitly, so they
 * never exercised the wire shape that broke the live run. These tests do.
 */
class ElidedOptionalLedgerAdapterTest {
    @TempDir Path root;
    static final String PARTY = "opener";
    static final String PKG = "a".repeat(64);
    static final Instant NOW = Instant.parse("2026-11-23T00:00:00Z");

    /** A version-1 credential EXACTLY as the Ledger API returns it: no previousDigest field. */
    private static EventOuterClass.CreatedEvent elidedCredential(long number) throws Exception {
        var sample = SourceCatalogueCodecTest.sample();
        var proposal = new SourceObservation(number, SourceObservation.Kind.PROPOSAL,
                "https://github.com/" + REPOSITORY + "/pull/" + number, sample.title(), sample.bodySha256(),
                sample.state(), sample.updatedAt(), sample.observedAt(), null, "", false, sample.bodySha256(), false);
        var observation = observation(proposal);
        // Five fields only; the declared trailing previousDigest is absent, as on the wire.
        return EventOuterClass.CreatedEvent.newBuilder().setContractId("credential").addSignatories(PARTY)
                .setCreateArguments(record("opener", ValueOuterClass.Value.newBuilder().setParty(PARTY).build(),
                        "repo", text(REPOSITORY), "observation", observation,
                        "fingerprint", text(SourceCatalogueDigest.digest(observation.getRecord())),
                        "version", integer(1)).getRecord())
                .build();
    }

    @Test void classifyAcceptsAnElidedVersionOneCredentialAndReportsTheReceipt() throws Exception {
        var sample = SourceCatalogueCodecTest.sample();
        var credential = elidedCredential(184);
        var args = credential.getCreateArguments();
        String fingerprint = IntakeLedger.text(args, "fingerprint");
        String pin = "[\"" + "b".repeat(40) + "\",[[\"proposals/x\",\"added\",\"" + "c".repeat(40) + "\",\"\"]]]";
        var binding = new SourceOpenerQueue.Binding(REPOSITORY, 184, "proposal", "credential", 1, fingerprint,
                sample.bodySha256(), "round", NOW, 184, pin, "", "");

        // An AgendaRoundReceipt exists, so classify() reaches the previousDigest read.
        var snapshot = record("sourceCid", ValueOuterClass.Value.newBuilder().setContractId("credential").build(),
                "opener", ValueOuterClass.Value.newBuilder().setParty(PARTY).build(),
                "observation", IntakeLedger.field(args, "observation"),
                "fingerprint", text(fingerprint), "version", integer(1),
                "previousDigest", SourceOpenerLedger.none(),
                "evidenceDigest", text(sample.bodySha256()),
                "pin", SourceOpenerLedger.pin(binding), "roundId", text("round"),
                "originalProposal", integer(184), "previousRound", SourceOpenerLedger.none());
        var receipt = EventOuterClass.CreatedEvent.newBuilder().setContractId("receipt").addSignatories(PARTY)
                .setCreateArguments(record("opener", ValueOuterClass.Value.newBuilder().setParty(PARTY).build(),
                        "proposer", ValueOuterClass.Value.newBuilder().setParty(PARTY).build(),
                        "roundId", text("round"), "baseVersion", integer(0),
                        "agenda", SourceOpenerLedger.agenda(binding),
                        "sourceSnapshot", ValueOuterClass.Value.newBuilder().setOptional(
                                ValueOuterClass.Optional.newBuilder().setValue(snapshot)).build()).getRecord())
                .build();

        var rows = new HashMap<String, List<EventOuterClass.CreatedEvent>>();
        rows.put("SourceObservationCredential", List.of(credential));
        rows.put("AgendaRoundReceipt", List.of(receipt));
        var rpc = new SourceOpenerLedger.Rpc() {
            public Instant now() { return NOW; }
            public List<EventOuterClass.CreatedEvent> active(String m, String e) { return rows.getOrDefault(e, List.of()); }
            public void submit(CommandServiceOuterClass.SubmitAndWaitRequest r) { fail("classify must not submit"); }
        };
        var proof = new IntakeLedger(PARTY, PKG, PKG, "gov", "user", root.toRealPath(), r -> {}, (p, m, e) -> List.of(), false);
        try (var ledger = new SourceOpenerLedger(PARTY, PKG, "gov", "user", rpc, proof)) {
            // Pre-fix this threw "BLOCKED: malformed field previousDigest" and stranded the round.
            var classified = ledger.classify(binding, Optional.empty());
            assertTrue(classified.isPresent(), "an existing receipt must classify, not throw");
            assertEquals(SourceOpenerQueue.ReceiptKind.exact, classified.get().kind(),
                    "an elided None must classify as the exact matching receipt");
        }
    }

    @Test void validateAcceptsAnElidedVersionOneCredential() throws Exception {
        var sample = SourceCatalogueCodecTest.sample();
        var credential = elidedCredential(184);
        var args = credential.getCreateArguments();
        String fingerprint = IntakeLedger.text(args, "fingerprint");
        String pin = "[\"" + "b".repeat(40) + "\",[[\"proposals/x\",\"added\",\"" + "c".repeat(40) + "\",\"\"]]]";
        var binding = new SourceOpenerQueue.Binding(REPOSITORY, 184, "proposal", "credential", 1, fingerprint,
                sample.bodySha256(), "round", NOW, 184, pin, "", "");
        var governor = PrimaryRightsFixtures.governor(EventOuterClass.CreatedEvent.newBuilder().setContractId("gov")
                .addSignatories(PARTY).setCreateArguments(record("opener",
                        ValueOuterClass.Value.newBuilder().setParty(PARTY).build()).getRecord()).build(),
                "test-cdf", List.of("primary-a", "primary-b", "primary-c", "primary-d", "primary-e"));
        var rows = new HashMap<String, List<EventOuterClass.CreatedEvent>>();
        rows.put("SourceObservationCredential", List.of(credential));
        rows.put("AgendaGovernor", List.of(governor));
        var rpc = new SourceOpenerLedger.Rpc() {
            public Instant now() { return NOW; }
            public List<EventOuterClass.CreatedEvent> active(String m, String e) { return rows.getOrDefault(e, List.of()); }
            public void submit(CommandServiceOuterClass.SubmitAndWaitRequest r) { fail("validate must not submit"); }
        };
        var proof = new IntakeLedger(PARTY, PKG, PKG, "gov", "user", root.toRealPath(), r -> {}, (p, m, e) -> List.of(), false);
        try (var ledger = new SourceOpenerLedger(PARTY, PKG, "gov", "user", rpc, proof)) {
            assertDoesNotThrow(() -> ledger.validate(binding));
        }
    }

    /** A credential whose version contradicts its lineage must still be refused. */
    @Test void validateStillRejectsAVersionTwoCredentialWithoutAPredecessor() throws Exception {
        var sample = SourceCatalogueCodecTest.sample();
        var proposal = new SourceObservation(184, SourceObservation.Kind.PROPOSAL,
                "https://github.com/" + REPOSITORY + "/pull/184", sample.title(), sample.bodySha256(),
                sample.state(), sample.updatedAt(), sample.observedAt(), null, "", false, sample.bodySha256(), false);
        var observation = observation(proposal);
        // version 2 with the trailing Optional elided: the Daml ensure clause forbids this.
        var credential = EventOuterClass.CreatedEvent.newBuilder().setContractId("credential").addSignatories(PARTY)
                .setCreateArguments(record("opener", ValueOuterClass.Value.newBuilder().setParty(PARTY).build(),
                        "repo", text(REPOSITORY), "observation", observation,
                        // The canonical serializer cannot even produce a digest for this
                        // contradictory lineage, so a fixed well-formed digest stands in.
                        "fingerprint", text("e".repeat(64)),
                        "version", integer(2)).getRecord()).build();
        String pin = "[\"" + "b".repeat(40) + "\",[[\"proposals/x\",\"added\",\"" + "c".repeat(40) + "\",\"\"]]]";
        var binding = new SourceOpenerQueue.Binding(REPOSITORY, 184, "proposal", "credential", 2,
                IntakeLedger.text(credential.getCreateArguments(), "fingerprint"),
                sample.bodySha256(), "round", NOW, 184, pin, "", "");
        var rows = new HashMap<String, List<EventOuterClass.CreatedEvent>>();
        rows.put("SourceObservationCredential", List.of(credential));
        var rpc = new SourceOpenerLedger.Rpc() {
            public Instant now() { return NOW; }
            public List<EventOuterClass.CreatedEvent> active(String m, String e) { return rows.getOrDefault(e, List.of()); }
            public void submit(CommandServiceOuterClass.SubmitAndWaitRequest r) { fail("must not submit"); }
        };
        var proof = new IntakeLedger(PARTY, PKG, PKG, "gov", "user", root.toRealPath(), r -> {}, (p, m, e) -> List.of(), false);
        try (var ledger = new SourceOpenerLedger(PARTY, PKG, "gov", "user", rpc, proof)) {
            assertThrows(java.io.IOException.class, () -> ledger.validate(binding),
                    "version 2 without a predecessor digest contradicts the template invariant");
        }
    }

    /**
     * SourceCatalogueLedger.attest reads previousDigest only in its {@code old != null} branch, so
     * the credential is a REVISION whose version is at least 2. The Daml ensure clause requires
     * Some there, so elision cannot apply and the read stays STRICT and fail-closed. This test
     * pins that an absent label is a malformed-evidence rejection, not a tolerated None.
     */
    @Test void catalogueRevisionReadStaysStrictBecauseARevisionAlwaysHasAPredecessor() throws Exception {
        var elided = elidedCredential(184).getCreateArguments();
        assertThrows(java.io.IOException.class, () -> IntakeLedger.field(elided, "previousDigest"),
                "a revision with no previousDigest label is malformed, never a valid None");
    }

    /**
     * Pins the semantics of the {@code SourceCatalogueLedger.attest} revision branch, which reads
     * {@code previousDigest} only when {@code old != null}, i.e. for a credential whose version is
     * at least 2. The Daml ensure clause requires {@code Some} there, so elision cannot apply and
     * the read must stay STRICT and fail closed.
     *
     * <p>Driving {@code attest} end to end is not possible with the existing offline fixture: its
     * {@code Server} double hardcodes {@code version=1} and an empty {@code previousDigest} for
     * every credential it creates, so it can never produce the version-2 revision that branch
     * needs. This test therefore pins the decisive property directly: for a revision the tolerant
     * reader WOULD accept an absent label as None, which is precisely why this one site must not
     * use it, while the strict reader rejects it.
     */
    @Test void catalogueRevisionReadMustStayStrictBecauseTolerationWouldAcceptAMissingPredecessor() throws Exception {
        var sample = SourceCatalogueCodecTest.sample();
        var observed = new SourceObservation(184, SourceObservation.Kind.PROPOSAL,
                "https://github.com/" + REPOSITORY + "/pull/184", sample.title(), sample.bodySha256(),
                sample.state(), sample.updatedAt(), sample.observedAt(), null, "", false, sample.bodySha256(), false);
        var wire = observation(observed);
        String predecessor = "b".repeat(64);
        // A well-formed version-2 revision: previousDigest is PRESENT, as the ensure clause demands.
        var revision = record("opener", ValueOuterClass.Value.newBuilder().setParty(PARTY).build(),
                "repo", text(REPOSITORY), "observation", wire,
                "fingerprint", text(SourceCatalogueDigest.digest(wire.getRecord(), 2, predecessor)),
                "version", integer(2), "previousDigest",
                ValueOuterClass.Value.newBuilder().setOptional(
                        ValueOuterClass.Optional.newBuilder().setValue(text(predecessor))).build()).getRecord();
        assertEquals(predecessor, IntakeLedger.credentialPreviousDigest(revision, 2),
                "a version-2 revision pins its predecessor digest");

        // Now strip the label, as an elision would. For a REVISION this shape is malformed.
        var stripped = revision.toBuilder();
        for (int i = stripped.getFieldsCount() - 1; i >= 0; i--)
            if (stripped.getFields(i).getLabel().equals("previousDigest")) stripped.removeFields(i);
        var strippedRecord = stripped.build();

        // The STRICT reader, which attest uses, fails closed. This is the required behaviour.
        assertThrows(java.io.IOException.class, () -> IntakeLedger.field(strippedRecord, "previousDigest"),
                "attest must reject a revision whose predecessor label is absent");
        // The TOLERANT reader would hand back None, silently losing the predecessor requirement.
        assertFalse(IntakeLedger.optionalField(strippedRecord, "previousDigest").getOptional().hasValue(),
                "toleration would see None here, which is why attest must not tolerate");
        // And the lineage rule independently refuses version 2 with no predecessor.
        assertThrows(MalformedLedgerEvidence.class,
                () -> IntakeLedger.credentialPreviousDigest(strippedRecord, 2),
                "version 2 without a predecessor contradicts the template invariant");
    }

    /** The vote Evidence record's trailing `sha` Optional is elided when the subject has no SHA. */
    @Test void voteEvidenceWithElidedShaDecodesAsAbsent() throws Exception {
        var evidence = record("reference", text("https://github.com/org/repo/issues/1#issuecomment-9"),
                "voteId", text("9")).getRecord();
        var sha = IntakeLedger.optionalField(evidence, "sha");
        assertTrue(sha.hasOptional());
        assertFalse(sha.getOptional().hasValue());
        assertEquals("", sha.getOptional().hasValue() ? sha.getOptional().getValue().getText() : "");
    }

    @Test void voteEvidenceWithAPresentShaStillDecodes() throws Exception {
        String sha40 = "d".repeat(40);
        var evidence = record("reference", text("https://github.com/org/repo/issues/1#issuecomment-9"),
                "voteId", text("9"), "sha", ValueOuterClass.Value.newBuilder().setOptional(
                        ValueOuterClass.Optional.newBuilder().setValue(text(sha40))).build()).getRecord();
        var decoded = IntakeLedger.optionalField(evidence, "sha");
        assertTrue(decoded.getOptional().hasValue());
        assertEquals(sha40, decoded.getOptional().getValue().getText());
    }

    /**
     * Drives the REAL {@link DelegatedVoteLedger#read} over an ACS whose DelegatedVoteEvidence
     * row has its trailing {@code sha} Optional elided, which is what the Ledger API returns for a
     * subject with no SHA. Pre-fix this threw "BLOCKED: malformed field sha" and blocked the round.
     */
    @Test void voteReaderAcceptsAnEvidenceRowWithAnElidedSha() throws Exception {
        var wire = new DelegatedVoteServiceTest.Wire();
        var adapter = new DelegatedVoteLedger("opener", "package", "user", wire);
        var service = new DelegatedVoteService(adapter);
        // Cast a vote so a real DelegatedVoteEvidence row exists.
        assertEquals(DelegatedVoteService.Status.RECORDED,
                service.record("opener", "auth", "proposal", wire.f.config,
                        wire.f.input("p1", AttributedVoteInputs.Choice.YES)).status());

        var key = DelegatedVoteLedger.MODULE + ":DelegatedVoteEvidence";
        var rows = wire.rows.get(key);
        assertEquals(1, rows.size());
        var receipt = rows.getFirst();
        // Rebuild the evidence sub-record WITHOUT its trailing `sha`, exactly as the wire elides it.
        var outer = receipt.getCreateArguments().toBuilder();
        for (int i = 0; i < outer.getFieldsCount(); i++) {
            if (!outer.getFields(i).getLabel().equals("evidence")) continue;
            var inner = outer.getFields(i).getValue().getRecord().toBuilder();
            for (int j = inner.getFieldsCount() - 1; j >= 0; j--)
                if (inner.getFields(j).getLabel().equals("sha")) inner.removeFields(j);
            outer.setFields(i, outer.getFields(i).toBuilder()
                    .setValue(ValueOuterClass.Value.newBuilder().setRecord(inner)));
        }
        rows.set(0, receipt.toBuilder().setCreateArguments(outer).build());

        var snapshot = adapter.read("auth", "proposal");
        assertEquals(1, snapshot.receipts().size(), "the elided sha must not make the receipt unreadable");
        assertEquals("", snapshot.receipts().getFirst().evidence().sha(), "an elided sha decodes as absent");
    }

    @Test void voteEvidenceShaOfTheWrongTypeIsStillRejected() {
        var evidence = record("reference", text("r"), "voteId", text("9"), "sha", text("not-optional")).getRecord();
        assertThrows(MalformedLedgerEvidence.class, () -> IntakeLedger.optionalField(evidence, "sha"));
    }
}
