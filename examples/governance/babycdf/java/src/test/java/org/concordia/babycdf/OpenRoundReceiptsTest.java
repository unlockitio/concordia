// SPDX-License-Identifier: Apache-2.0
package org.concordia.babycdf;

import com.daml.ledger.api.v2.EventOuterClass;
import com.daml.ledger.api.v2.ValueOuterClass;
import org.junit.jupiter.api.Test;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;

class OpenRoundReceiptsTest {
    private static EventOuterClass.CreatedEvent receipt(String round, String policy) {
        return EventOuterClass.CreatedEvent.newBuilder().setContractId("receipt-" + round)
                .setCreateArguments(ValueOuterClass.Record.newBuilder()
                        .addFields(IntakeLedger.f("opener", ValueOuterClass.Value.newBuilder().setParty("owner").build()))
                        .addFields(IntakeLedger.f("roundId", IntakeLedger.txt(round)))
                        .addFields(IntakeLedger.f(RoundAuthorityCodec.FIELD, ValueOuterClass.Value.newBuilder().setVariant(
                                ValueOuterClass.Variant.newBuilder().setConstructor(policy).setValue(ValueOuterClass.Value.newBuilder()
                                        .setRecord(ValueOuterClass.Record.getDefaultInstance()))).build())))
                .build();
    }
    private static EventOuterClass.CreatedEvent validReceipt(String round) throws Exception {
        var now = java.time.Instant.parse("2026-04-20T12:00:00Z");
        var observation = new SourceObservation(184, SourceObservation.Kind.PROPOSAL,
                "https://github.com/" + SourceEvidenceCollector.REPO + "/pull/184", "Proposal 184",
                SourceObservation.hash("body"), "open", now, now, null, "", false, SourceObservation.hash(""), false);
        var wire = SourceCatalogueCodec.observation(observation);
        var fingerprint = SourceCatalogueDigest.digest(wire.getRecord());
        var pin = ValueOuterClass.Value.newBuilder().setVariant(ValueOuterClass.Variant.newBuilder()
                .setConstructor("ProposalPin").setValue(SourceCatalogueCodec.record("headCommit", IntakeLedger.txt("a".repeat(40)),
                        "files", ValueOuterClass.Value.newBuilder().setList(ValueOuterClass.List.newBuilder().addElements(
                                SourceCatalogueCodec.record("path", IntakeLedger.txt("proposal.md"), "blob", IntakeLedger.txt("b".repeat(40))))).build()))).build();
        var snapshot = SourceCatalogueCodec.record("sourceCid", ValueOuterClass.Value.newBuilder().setContractId("source").build(),
                "opener", ValueOuterClass.Value.newBuilder().setParty("owner").build(), "roundId", IntakeLedger.txt(round),
                "originalProposal", ValueOuterClass.Value.newBuilder().setInt64(184).build(), "observation", wire,
                "version", ValueOuterClass.Value.newBuilder().setInt64(1).build(), "previousDigest", SourceOpenerLedger.none(),
                "fingerprint", IntakeLedger.txt(fingerprint), "evidenceDigest", IntakeLedger.txt(observation.bodySha256()), "pin", pin);
        var agenda = ValueOuterClass.Value.newBuilder().setVariant(ValueOuterClass.Variant.newBuilder().setConstructor("Grant")
                .setValue(SourceCatalogueCodec.record("kind", IntakeLedger.txt("proposal"), "url", IntakeLedger.txt(observation.url()),
                        "contentVersion", IntakeLedger.txt(fingerprint)))).build();
        return receipt(round, RoundAuthorityCodec.LEDGER).toBuilder().setCreateArguments(
                receipt(round, RoundAuthorityCodec.LEDGER).getCreateArguments().toBuilder()
                        .addFields(IntakeLedger.f("agenda", agenda))
                        .addFields(IntakeLedger.f("sourceSnapshot", ValueOuterClass.Value.newBuilder().setOptional(
                                ValueOuterClass.Optional.newBuilder().setValue(snapshot)).build()))).build();
    }
    @Test void newRoundAppearsAfterIdleAndDuplicateIsHeldWithoutStarvingAnotherRound() throws Exception {
        assertTrue(OpenRoundReceipts.validated(List.of(), "owner", RoundAuthorityCodec.LEDGER).isEmpty());
        var first = validReceipt("first");
        var second = validReceipt("second");
        assertEquals(java.util.Set.of("first"), OpenRoundReceipts.validated(List.of(first), "owner", RoundAuthorityCodec.LEDGER).keySet());
        assertEquals(java.util.Set.of("second"), OpenRoundReceipts.validated(List.of(first, first, second), "owner", RoundAuthorityCodec.LEDGER).keySet());
    }
    @Test void tamperedSnapshotIsHeldWithoutBlockingValidReceipt() throws Exception {
        var valid = validReceipt("valid");
        var tampered = valid.toBuilder().setContractId("tampered").setCreateArguments(valid.getCreateArguments().toBuilder()
                .clearFields().addAllFields(valid.getCreateArguments().getFieldsList().stream()
                        .filter(field -> !field.getLabel().equals("roundId")).toList())
                .addFields(IntakeLedger.f("roundId", IntakeLedger.txt("changed")))).build();
        assertEquals(java.util.Set.of("valid"), OpenRoundReceipts.validated(List.of(tampered, valid), "owner", RoundAuthorityCodec.LEDGER).keySet());
    }
    @Test void missingLinkedActionIsHeld() throws Exception {
        var receipt = validReceipt("linked").getCreateArguments();
        assertTrue(OpenRoundReceipts.linked(java.util.Map.of("linked", receipt), List.of()).isEmpty());
    }
    @Test void emptyLedgerIsIdle() throws Exception {
        assertTrue(OpenRoundReceipts.validated(List.of(), "owner", RoundAuthorityCodec.LEDGER).isEmpty());
    }
    @Test void missingSnapshotAndUnknownPolicyAreHeld() throws Exception {
        assertTrue(OpenRoundReceipts.validated(List.of(receipt("missing", RoundAuthorityCodec.LEDGER),
                receipt("unknown", "Unknown")), "owner", RoundAuthorityCodec.LEDGER).isEmpty());
    }
    @Test void foreignOwnerIsExcluded() throws Exception {
        assertTrue(OpenRoundReceipts.validated(List.of(receipt("foreign", RoundAuthorityCodec.LEDGER)),
                "another-owner", RoundAuthorityCodec.LEDGER).isEmpty());
    }
}
