// SPDX-License-Identifier: Apache-2.0
package org.concordia.babycdf;

import com.daml.ledger.api.v2.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class ResolverVerboseReconcileTest {
    static final String PKG = "1379469d20e9f1c67294a08e8a432ea1846cc6cc67be36ca66841d372bcf6bba";
    static final String OPENER = "demo-opener", GOVERNOR = "governor", USER = "user-resolver";
    static final String PROPOSAL = "proposal-cid", ATTESTATION = "attestation-cid", EXECUTION = "execution-cid";
    @TempDir Path root;

    static final class Ledger extends ServiceLedgerRpc {
        final List<TransactionOuterClass.Transaction> transactions = new ArrayList<>();
        int submits;
        Ledger() { super(OPENER, PKG); }
        @Override List<EventOuterClass.CreatedEvent> active(String entity) {
            if (!entity.equals("AgendaGovernor")) return List.of();
            var record = ValueOuterClass.Record.newBuilder()
                    .addFields(IntakeLedger.f("opener", party(OPENER)))
                    .addFields(IntakeLedger.f("consortiumId", ValueOuterClass.Value.newBuilder().setText("cdf").build()))
                    .addFields(IntakeLedger.f("permanent", PrimaryRightsFixtures.electorate(List.of("a", "b", "c", "d", "e"))));
            return List.of(EventOuterClass.CreatedEvent.newBuilder().setContractId(GOVERNOR).addSignatories(OPENER)
                    .setCreateArguments(record).build());
        }
        @Override Instant now() { return Instant.parse("2026-12-18T10:49:20Z"); }
        @Override List<TransactionOuterClass.Transaction> history(String queryKey, long beginExclusive,
                java.util.function.Predicate<TransactionOuterClass.Transaction> keep) { return transactions.stream().filter(keep).toList(); }
        @Override void submit(byte[] command) { submits++; }
    }

    static ValueOuterClass.Value party(String p) { return ValueOuterClass.Value.newBuilder().setParty(p).build(); }
    static ValueOuterClass.Value cid(String c) { return ValueOuterClass.Value.newBuilder().setContractId(c).build(); }
    static ValueOuterClass.Identifier rule(String entity) { return IntakeLedger.id(PKG, ServiceLedgerRpc.RULE, entity); }

    static ValueOuterClass.Value argument(String attestation, boolean verbose) {
        var optional = ValueOuterClass.Optional.newBuilder();
        if (attestation != null) optional.setValue(cid(attestation));
        var closureRecord = ValueOuterClass.Record.newBuilder();
        if (attestation != null || !verbose)
            closureRecord.addFields(IntakeLedger.f("attestationCid", ValueOuterClass.Value.newBuilder().setOptional(optional).build()));
        var variant = ValueOuterClass.Variant.newBuilder().setConstructor("HistoricalClosure");
        var record = ValueOuterClass.Record.newBuilder();
        if (verbose) {
            closureRecord.setRecordId(rule("AgendaClosure.HistoricalClosure"));
            variant.setVariantId(rule("AgendaClosure"));
            record.setRecordId(rule("ResolveAgenda"));
        }
        variant.setValue(ValueOuterClass.Value.newBuilder().setRecord(closureRecord));
        record.addFields(IntakeLedger.f("proposalCid", cid(PROPOSAL)))
                .addFields(IntakeLedger.f("ballotCids", ValueOuterClass.Value.newBuilder().setList(ValueOuterClass.List.getDefaultInstance()).build()))
                .addFields(IntakeLedger.f("closure", ValueOuterClass.Value.newBuilder().setVariant(variant).build()));
        return ValueOuterClass.Value.newBuilder().setRecord(record).build();
    }

    static byte[] command() { return command(argument(ATTESTATION, false)); }

    static byte[] command(ValueOuterClass.Value argument) {
        var exercise = CommandsOuterClass.ExerciseCommand.newBuilder().setTemplateId(rule("AgendaGovernor"))
                .setContractId(GOVERNOR).setChoice("ResolveAgenda").setChoiceArgument(argument);
        return CommandServiceOuterClass.SubmitAndWaitRequest.newBuilder().setCommands(CommandsOuterClass.Commands.newBuilder()
                .setUserId(USER).addActAs(OPENER).setCommandId(ServiceOperationJournal.resolveIdentity(PROPOSAL, GOVERNOR, OPENER))
                .addCommands(CommandsOuterClass.Command.newBuilder().setExercise(exercise))).build().toByteArray();
    }

    static TransactionOuterClass.Transaction verboseResolution(ValueOuterClass.Value argument) {
        var decided = ValueOuterClass.Value.newBuilder().setVariant(ValueOuterClass.Variant.newBuilder()
                .setVariantId(IntakeLedger.id("0794bd03b37e8f5c1dd56039c654000c2ab136db765e2e9dbad2fbd0fad77582", "Cap.Governance.Utils.Count", "Verdict"))
                .setConstructor("Decided").setValue(ValueOuterClass.Value.newBuilder().setEnum(
                        ValueOuterClass.Enum.newBuilder().setEnumId(rule("RuleVote")).setConstructor("Yes")))).build();
        var result = ValueOuterClass.Value.newBuilder().setRecord(ValueOuterClass.Record.newBuilder().setRecordId(rule("Resolution"))
                .addFields(IntakeLedger.f("verdict", decided))
                .addFields(IntakeLedger.f("executions", ValueOuterClass.Value.newBuilder().setList(
                        ValueOuterClass.List.newBuilder().addElements(cid(EXECUTION))).build()))).build();
        return resolution(argument, result, true);
    }

    static TransactionOuterClass.Transaction verboseUndecided(ValueOuterClass.Value argument) {
        var undecided = ValueOuterClass.Value.newBuilder().setVariant(ValueOuterClass.Variant.newBuilder()
                .setVariantId(IntakeLedger.id("0794bd03b37e8f5c1dd56039c654000c2ab136db765e2e9dbad2fbd0fad77582", "Cap.Governance.Utils.Count", "Verdict"))
                .setConstructor("Undecided").setValue(ValueOuterClass.Value.newBuilder().setUnit(com.google.protobuf.Empty.getDefaultInstance()))).build();
        var result = ValueOuterClass.Value.newBuilder().setRecord(ValueOuterClass.Record.newBuilder().setRecordId(rule("Resolution"))
                .addFields(IntakeLedger.f("verdict", undecided))
                .addFields(IntakeLedger.f("executions", ValueOuterClass.Value.newBuilder().setList(ValueOuterClass.List.getDefaultInstance()).build()))).build();
        return resolution(argument, result, false);
    }

    static TransactionOuterClass.Transaction resolution(ValueOuterClass.Value argument, ValueOuterClass.Value result, boolean executed) {
        var exercised = EventOuterClass.ExercisedEvent.newBuilder().setOffset(657).setContractId(GOVERNOR)
                .setTemplateId(rule("AgendaGovernor")).setChoice("ResolveAgenda").setChoiceArgument(argument)
                .addActingParties(OPENER).addWitnessParties(OPENER).setLastDescendantNodeId(11)
                .setExerciseResult(result).setPackageName("cap-example-babycdf");
        var created = EventOuterClass.CreatedEvent.newBuilder().setOffset(657).setNodeId(6).setContractId(EXECUTION)
                .setTemplateId(rule("AgendaExecution")).addSignatories(OPENER).setPackageName("cap-example-babycdf");
        var tx = TransactionOuterClass.Transaction.newBuilder().setUpdateId("12205713e390").setOffset(657)
                .setCommandId(ServiceOperationJournal.resolveIdentity(PROPOSAL, GOVERNOR, OPENER))
                .addEvents(EventOuterClass.Event.newBuilder().setExercised(exercised));
        if (executed) tx.addEvents(EventOuterClass.Event.newBuilder().setCreated(created));
        return tx.build();
    }

    Path journalWithIntent() throws Exception { return journalWithIntent(command()); }

    Path journalWithIntent(byte[] command) throws Exception {
        var journal = Files.createDirectory(root.resolve("resolver"));
        assertTrue(new ServiceOperationJournal(journal).recordIntent(ServiceOperationJournal.resolveIdentity(PROPOSAL, GOVERNOR, OPENER), command));
        return journal;
    }

    Path receipt(Path journal) { return journal.resolve(ServiceOperationJournal.resolveIdentity(PROPOSAL, GOVERNOR, OPENER) + ".receipt"); }

    @Test void persistedIntentReconcilesAgainstVerboseHistoryAndWritesReceipt() throws Exception {
        var ledger = new Ledger();
        ledger.transactions.add(verboseResolution(argument(ATTESTATION, true)));
        var journal = journalWithIntent();
        assertEquals(0, new Resolver(new ResolverLedger(ledger, OPENER, PKG, GOVERNOR, USER), journal, s -> { }).step());
        assertTrue(Files.exists(receipt(journal)));
        assertTrue(Files.exists(journal.resolve(ServiceOperationJournal.resolveIdentity(PROPOSAL, GOVERNOR, OPENER) + ".intent")));
        assertEquals(0, ledger.submits);
        var proof = new ResolverLedger(ledger, OPENER, PKG, GOVERNOR, USER).reconcile(
                new Resolver.Candidate(PROPOSAL, GOVERNOR, OPENER, 0, Instant.MAX, command()));
        assertEquals("DecidedYes", proof.verdict());
        assertEquals(List.of(EXECUTION), proof.executions());
    }

    @Test void verboseHistoryWithDifferentArgumentValueStaysUnresolvedWithoutReplay() throws Exception {
        var ledger = new Ledger();
        ledger.transactions.add(verboseResolution(argument("other-attestation", true)));
        var journal = journalWithIntent();
        var blocked = assertThrows(java.io.IOException.class,
                () -> new Resolver(new ResolverLedger(ledger, OPENER, PKG, GOVERNOR, USER), journal, s -> { }).step());
        assertEquals("BLOCKED: persisted resolve intent unresolved; no replay", blocked.getMessage());
        assertFalse(Files.exists(receipt(journal)));
        assertTrue(Files.exists(journal.resolve(ServiceOperationJournal.resolveIdentity(PROPOSAL, GOVERNOR, OPENER) + ".intent")));
        assertEquals(0, ledger.submits);
    }

    @Test void elidedTrailingNoneAttestationReconcilesAndWritesReceipt() throws Exception {
        var ledger = new Ledger();
        var elided = argument(null, true);
        assertEquals(0, elided.getRecord().getFields(2).getValue().getVariant().getValue().getRecord().getFieldsCount());
        ledger.transactions.add(verboseUndecided(elided));
        var journal = journalWithIntent(command(argument(null, false)));
        assertEquals(0, new Resolver(new ResolverLedger(ledger, OPENER, PKG, GOVERNOR, USER), journal, s -> { }).step());
        assertTrue(Files.exists(receipt(journal)));
        assertEquals(0, ledger.submits);
        var proof = new ResolverLedger(ledger, OPENER, PKG, GOVERNOR, USER).reconcile(
                new Resolver.Candidate(PROPOSAL, GOVERNOR, OPENER, 0, Instant.MAX, command(argument(null, false))));
        assertEquals("Undecided", proof.verdict());
        assertEquals(List.of(), proof.executions());
    }

    @Test void elidedTrailingNoneDoesNotMatchPersistedSomeAttestation() throws Exception {
        var ledger = new Ledger();
        ledger.transactions.add(verboseUndecided(argument(null, true)));
        var journal = journalWithIntent();
        var blocked = assertThrows(java.io.IOException.class,
                () -> new Resolver(new ResolverLedger(ledger, OPENER, PKG, GOVERNOR, USER), journal, s -> { }).step());
        assertEquals("BLOCKED: persisted resolve intent unresolved; no replay", blocked.getMessage());
        assertFalse(Files.exists(receipt(journal)));
        assertEquals(0, ledger.submits);
    }

    @Test void onlyTrailingNoneOptionalsMayBeElided() {
        var none = ValueOuterClass.Value.newBuilder().setOptional(ValueOuterClass.Optional.getDefaultInstance()).build();
        var text = ValueOuterClass.Value.newBuilder().setText("x").build();
        var full = ValueOuterClass.Value.newBuilder().setRecord(ValueOuterClass.Record.newBuilder()
                .addFields(IntakeLedger.f("a", text)).addFields(IntakeLedger.f("b", none)).addFields(IntakeLedger.f("c", text))).build();
        var middleMissing = ValueOuterClass.Value.newBuilder().setRecord(ValueOuterClass.Record.newBuilder()
                .addFields(IntakeLedger.f("a", text)).addFields(IntakeLedger.f("c", text))).build();
        assertFalse(ServiceLedgerValues.sameValue(full, middleMissing));
        assertFalse(ServiceLedgerValues.sameValue(middleMissing, full));
        var nonOptionalTrailing = ValueOuterClass.Value.newBuilder().setRecord(ValueOuterClass.Record.newBuilder()
                .addFields(IntakeLedger.f("a", text)).addFields(IntakeLedger.f("b", none))).build();
        assertFalse(ServiceLedgerValues.sameValue(full, nonOptionalTrailing));
        var someTrailing = ValueOuterClass.Value.newBuilder().setRecord(ValueOuterClass.Record.newBuilder()
                .addFields(IntakeLedger.f("a", text)).addFields(IntakeLedger.f("b",
                        ValueOuterClass.Value.newBuilder().setOptional(ValueOuterClass.Optional.newBuilder().setValue(text)).build()))).build();
        var prefix = ValueOuterClass.Value.newBuilder().setRecord(ValueOuterClass.Record.newBuilder().addFields(IntakeLedger.f("a", text))).build();
        assertFalse(ServiceLedgerValues.sameValue(someTrailing, prefix));
        assertTrue(ServiceLedgerValues.sameValue(nonOptionalTrailing, prefix));
        assertTrue(ServiceLedgerValues.sameValue(prefix, nonOptionalTrailing));
    }

    @Test void activeAndHistoryReadsShareVerboseFormat() throws Exception {
        var acsVerbose = new java.util.concurrent.atomic.AtomicReference<Boolean>();
        var historyVerbose = new java.util.concurrent.atomic.AtomicReference<Boolean>();
        var server = io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder.forPort(0)
                .addService(new StateServiceGrpc.StateServiceImplBase() {
                    @Override public void getLedgerEnd(StateServiceOuterClass.GetLedgerEndRequest request,
                            io.grpc.stub.StreamObserver<StateServiceOuterClass.GetLedgerEndResponse> response) {
                        response.onNext(StateServiceOuterClass.GetLedgerEndResponse.newBuilder().setOffset(1).build());
                        response.onCompleted();
                    }
                    @Override public void getActiveContracts(StateServiceOuterClass.GetActiveContractsRequest request,
                            io.grpc.stub.StreamObserver<StateServiceOuterClass.GetActiveContractsResponse> response) {
                        acsVerbose.set(request.getEventFormat().getVerbose());
                        response.onCompleted();
                    }
                }).addService(new UpdateServiceGrpc.UpdateServiceImplBase() {
                    @Override public void getUpdates(UpdateServiceOuterClass.GetUpdatesRequest request,
                            io.grpc.stub.StreamObserver<UpdateServiceOuterClass.GetUpdatesResponse> response) {
                        historyVerbose.set(request.getUpdateFormat().getIncludeTransactions().getEventFormat().getVerbose());
                        response.onCompleted();
                    }
                }).build().start();
        try (var rpc = new ServiceLedgerRpc(server.getPort(), OPENER, PKG)) {
            rpc.active("AgendaExecution");
            rpc.history("query", 0, tx -> true);
            assertEquals(Boolean.TRUE, acsVerbose.get());
            assertEquals(acsVerbose.get(), historyVerbose.get());
        } finally { server.shutdownNow(); server.awaitTermination(5, java.util.concurrent.TimeUnit.SECONDS); }
    }

    @Test void semanticComparisonIgnoresOnlyVerboseIdentifiers() {
        assertTrue(ServiceLedgerValues.sameValue(argument(ATTESTATION, true), argument(ATTESTATION, false)));
        assertFalse(ServiceLedgerValues.sameValue(argument("other", true), argument(ATTESTATION, false)));
        var plain = argument(ATTESTATION, false).getRecord();
        var reordered = ValueOuterClass.Value.newBuilder().setRecord(ValueOuterClass.Record.newBuilder()
                .addFields(plain.getFields(1)).addFields(plain.getFields(0)).addFields(plain.getFields(2))).build();
        assertFalse(ServiceLedgerValues.sameValue(reordered, argument(ATTESTATION, true)));
        var unlabeled = ValueOuterClass.Record.newBuilder();
        for (var field : plain.getFieldsList()) unlabeled.addFields(field.toBuilder().clearLabel());
        assertTrue(ServiceLedgerValues.sameValue(ValueOuterClass.Value.newBuilder().setRecord(unlabeled).build(), argument(ATTESTATION, true)));
        var relabeled = plain.toBuilder().setFields(0, plain.getFields(0).toBuilder().setLabel("otherCid"));
        assertFalse(ServiceLedgerValues.sameValue(ValueOuterClass.Value.newBuilder().setRecord(relabeled).build(), argument(ATTESTATION, true)));
        var otherConstructor = argument(ATTESTATION, true).toBuilder();
        otherConstructor.getRecordBuilder().getFieldsBuilder(2).getValueBuilder().getVariantBuilder().setConstructor("BallotClosure");
        assertFalse(ServiceLedgerValues.sameValue(otherConstructor.build(), argument(ATTESTATION, false)));
        var yes = ValueOuterClass.Value.newBuilder().setEnum(ValueOuterClass.Enum.newBuilder().setEnumId(rule("RuleVote")).setConstructor("Yes")).build();
        var no = ValueOuterClass.Value.newBuilder().setEnum(ValueOuterClass.Enum.newBuilder().setConstructor("No")).build();
        assertTrue(ServiceLedgerValues.sameValue(yes, yes.toBuilder().setEnum(yes.getEnum().toBuilder().clearEnumId()).build()));
        assertFalse(ServiceLedgerValues.sameValue(yes, no));
        var map = ValueOuterClass.Value.newBuilder().setGenMap(ValueOuterClass.GenMap.newBuilder().addEntries(
                ValueOuterClass.GenMap.Entry.newBuilder().setKey(yes).setValue(argument(ATTESTATION, true)))).build();
        var plainMap = ValueOuterClass.Value.newBuilder().setGenMap(ValueOuterClass.GenMap.newBuilder().addEntries(
                ValueOuterClass.GenMap.Entry.newBuilder().setKey(yes.toBuilder().setEnum(yes.getEnum().toBuilder().clearEnumId())).setValue(argument(ATTESTATION, false)))).build();
        assertTrue(ServiceLedgerValues.sameValue(map, plainMap));
        assertFalse(ServiceLedgerValues.sameValue(map, ValueOuterClass.Value.newBuilder().setGenMap(ValueOuterClass.GenMap.newBuilder().addEntries(
                ValueOuterClass.GenMap.Entry.newBuilder().setKey(no).setValue(argument(ATTESTATION, false)))).build()));
    }
}
