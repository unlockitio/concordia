// SPDX-License-Identifier: Apache-2.0
package org.concordia.babycdf;

import com.daml.ledger.api.v2.*;
import io.grpc.stub.StreamObserver;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.ConcurrentSkipListMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import static org.junit.jupiter.api.Assertions.*;
import static org.concordia.babycdf.ServiceLifecycleTest.*;
import static org.concordia.babycdf.SourceCatalogueCodec.record;

class HistoryScanTest {
    static final String R_OPENER = ResolverVerboseReconcileTest.OPENER, R_PKG = ResolverVerboseReconcileTest.PKG;
    static final String GOVERNOR = ResolverVerboseReconcileTest.GOVERNOR, USER = ResolverVerboseReconcileTest.USER;
    @TempDir Path root;

    static final class Wire implements AutoCloseable {
        final ConcurrentSkipListMap<Long, TransactionOuterClass.Transaction> transactions = new ConcurrentSkipListMap<>();
        final AtomicLong end = new AtomicLong();
        final List<UpdateServiceOuterClass.GetUpdatesRequest> requests = new CopyOnWriteArrayList<>();
        volatile io.grpc.Status failure;
        volatile boolean reversed;
        volatile List<UpdateServiceOuterClass.GetUpdatesResponse> override;
        final io.grpc.Server server;

        Wire() throws IOException {
            server = io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder.forPort(0)
                    .addService(new StateServiceGrpc.StateServiceImplBase() {
                        @Override public void getLedgerEnd(StateServiceOuterClass.GetLedgerEndRequest request,
                                StreamObserver<StateServiceOuterClass.GetLedgerEndResponse> response) {
                            response.onNext(StateServiceOuterClass.GetLedgerEndResponse.newBuilder().setOffset(end.get()).build());
                            response.onCompleted();
                        }
                    }).addService(new UpdateServiceGrpc.UpdateServiceImplBase() {
                        @Override public void getUpdates(UpdateServiceOuterClass.GetUpdatesRequest request,
                                StreamObserver<UpdateServiceOuterClass.GetUpdatesResponse> response) {
                            requests.add(request);
                            if (failure != null) { response.onError(failure.asRuntimeException()); return; }
                            if (override != null) { override.forEach(response::onNext); response.onCompleted(); return; }
                            var page = new ArrayList<>(transactions.subMap(request.getBeginExclusive(), false,
                                    request.getEndInclusive(), true).values());
                            if (reversed) Collections.reverse(page);
                            for (var tx : page)
                                response.onNext(UpdateServiceOuterClass.GetUpdatesResponse.newBuilder().setTransaction(tx).build());
                            response.onCompleted();
                        }
                    }).build().start();
        }

        int port() { return server.getPort(); }

        void put(TransactionOuterClass.Transaction tx, long offset) {
            transactions.put(offset, tx.toBuilder().setOffset(offset).build());
        }

        void noise(long from, long to) {
            for (long offset = from; offset <= to; offset++)
                put(TransactionOuterClass.Transaction.newBuilder().setUpdateId("noise-" + offset).addEvents(
                        EventOuterClass.Event.newBuilder().setCreated(EventOuterClass.CreatedEvent.newBuilder()
                                .setContractId("noise-" + offset))).build(), offset);
        }

        void assertRequestShape(String party) {
            assertFalse(requests.isEmpty());
            for (var request : requests) {
                var format = request.getUpdateFormat().getIncludeTransactions();
                assertEquals(TransactionFilterOuterClass.TransactionShape.TRANSACTION_SHAPE_LEDGER_EFFECTS, format.getTransactionShape());
                assertTrue(format.getEventFormat().getVerbose());
                assertEquals(Set.of(party), format.getEventFormat().getFiltersByPartyMap().keySet());
                var filters = format.getEventFormat().getFiltersByPartyOrThrow(party);
                assertEquals(1, filters.getCumulativeCount());
                assertTrue(filters.getCumulative(0).hasWildcardFilter());
                assertTrue(request.getEndInclusive() - request.getBeginExclusive() <= 1000);
            }
        }

        @Override public void close() throws InterruptedException {
            server.shutdownNow();
            server.awaitTermination(5, TimeUnit.SECONDS);
        }
    }

    static final class Rpc extends ServiceLedgerRpc {
        final List<EventOuterClass.CreatedEvent> governors;
        int submits;
        Rpc(int port, String opener, String impl, List<EventOuterClass.CreatedEvent> governors) {
            super(port, opener, impl);
            this.governors = governors;
        }
        @Override List<EventOuterClass.CreatedEvent> active(String entity) {
            return entity.equals("AgendaGovernor") ? governors : List.of();
        }
        @Override void submit(byte[] command) { submits++; }
        @Override java.time.Instant now() { return java.time.Instant.parse("2026-12-18T10:49:20Z"); }
    }

    interface Step { int run() throws IOException; }

    static int pendingCycles(Step step) throws IOException {
        for (int cycle = 0; cycle < 100; cycle++) {
            try { step.run(); return cycle; }
            catch (IOException pending) {
                if (!String.valueOf(pending.getMessage()).startsWith("PENDING:")) throw pending;
            }
        }
        throw new AssertionError("history scan did not reach its target");
    }

    static String resolveId() {
        return ServiceOperationJournal.resolveIdentity(ResolverVerboseReconcileTest.PROPOSAL, GOVERNOR, R_OPENER);
    }

    Path resolverJournal(String name) throws Exception {
        var journal = Files.createDirectories(root.resolve(name));
        assertTrue(new ServiceOperationJournal(journal).recordIntent(resolveId(), ResolverVerboseReconcileTest.command()));
        return journal;
    }

    static Path receipt(Path journal, String id) { return journal.resolve(id + ".receipt"); }

    static TransactionOuterClass.Transaction proof(String updateId) {
        return ResolverVerboseReconcileTest.verboseResolution(ResolverVerboseReconcileTest.argument(
                ResolverVerboseReconcileTest.ATTESTATION, true)).toBuilder().setUpdateId(updateId).build();
    }

    static TransactionOuterClass.Transaction otherProposal(int n) {
        var argument = ResolverVerboseReconcileTest.argument(ResolverVerboseReconcileTest.ATTESTATION, true).toBuilder();
        argument.getRecordBuilder().setFields(0, IntakeLedger.f("proposalCid", ResolverVerboseReconcileTest.cid("other-proposal-" + n)));
        return ResolverVerboseReconcileTest.verboseResolution(argument.build()).toBuilder().setUpdateId("other-" + n).build();
    }

    static Rpc resolverRpc(Wire wire) {
        return new Rpc(wire.port(), R_OPENER, R_PKG, new ResolverVerboseReconcileTest.Ledger().active("AgendaGovernor"));
    }

    static Resolver resolver(Rpc rpc, Path journal) {
        return new Resolver(new ResolverLedger(rpc, R_OPENER, R_PKG, GOVERNOR, USER), journal, line -> { });
    }

    @Test void resolverReconcilesAProofBeyondTenThousandUnrelatedUpdates() throws Exception {
        try (var wire = new Wire()) {
            wire.noise(1, 10_500);
            for (int n = 0; n < 40; n++) wire.put(otherProposal(n), 10_501 + n);
            wire.put(proof("proof"), 10_600);
            wire.noise(10_601, 10_787);
            wire.end.set(10_787);
            var journal = resolverJournal("resolver");
            try (var rpc = resolverRpc(wire)) {
                assertEquals(10, pendingCycles(resolver(rpc, journal)::step));
                assertTrue(Files.exists(receipt(journal, resolveId())));
                assertTrue(Files.readString(receipt(journal, resolveId())).startsWith("proof:10600:"));
                assertEquals(0, rpc.submits);
            }
            assertEquals(11, wire.requests.size());
            wire.assertRequestShape(R_OPENER);
        }
    }

    @Test void matchesInDifferentPagesOrBeyondTheRetainedBoundBlock() throws Exception {
        try (var wire = new Wire()) {
            wire.put(proof("first"), 500);
            wire.put(proof("second"), 1_500);
            wire.end.set(2_000);
            var journal = resolverJournal("ambiguous");
            try (var rpc = resolverRpc(wire)) {
                var resolver = resolver(rpc, journal);
                var blocked = assertThrows(IOException.class, () -> pendingCycles(resolver::step));
                assertEquals("BLOCKED: ambiguous or incomplete resolution proof", blocked.getMessage());
                assertFalse(Files.exists(receipt(journal, resolveId())));
                assertEquals(0, rpc.submits);
            }
        }
        try (var wire = new Wire()) {
            for (int n = 1; n <= 17; n++) wire.put(proof("copy-" + n), n);
            wire.end.set(17);
            var journal = resolverJournal("overflow");
            try (var rpc = resolverRpc(wire)) {
                var resolver = resolver(rpc, journal);
                var blocked = assertThrows(IOException.class, () -> pendingCycles(resolver::step));
                assertEquals("BLOCKED: ambiguous history matches exceed retained bound", blocked.getMessage());
                assertFalse(Files.exists(receipt(journal, resolveId())));
                assertEquals(0, rpc.submits);
            }
        }
    }

    @Test void aRestartedProcessRescansFromTheBeginWithoutReceiptOrSubmission() throws Exception {
        try (var wire = new Wire()) {
            wire.noise(1, 4_000);
            wire.put(proof("proof"), 3_500);
            wire.end.set(4_000);
            var journal = resolverJournal("crash");
            try (var rpc = resolverRpc(wire)) {
                var resolver = resolver(rpc, journal);
                for (int cycle = 0; cycle < 2; cycle++)
                    assertTrue(assertThrows(IOException.class, resolver::step).getMessage().startsWith("PENDING:"));
                assertFalse(Files.exists(receipt(journal, resolveId())));
                assertEquals(0, rpc.submits);
            }
            wire.requests.clear();
            try (var rpc = resolverRpc(wire)) {
                assertEquals(3, pendingCycles(resolver(rpc, journal)::step));
                assertTrue(Files.exists(receipt(journal, resolveId())));
                assertEquals(0, rpc.submits);
            }
            assertEquals(0L, wire.requests.getFirst().getBeginExclusive());
        }
    }

    @Test void anUnresolvedIntentStaysUnresolvedUntilItsProofAppearsIncrementally() throws Exception {
        try (var wire = new Wire()) {
            wire.noise(1, 1_500);
            wire.end.set(1_500);
            var journal = resolverJournal("late");
            try (var rpc = resolverRpc(wire)) {
                var resolver = resolver(rpc, journal);
                assertTrue(assertThrows(IOException.class, resolver::step).getMessage().startsWith("PENDING:"));
                assertEquals("BLOCKED: persisted resolve intent unresolved; no replay",
                        assertThrows(IOException.class, resolver::step).getMessage());
                assertFalse(Files.exists(receipt(journal, resolveId())));
                wire.put(proof("late"), 1_700);
                wire.end.set(1_800);
                wire.requests.clear();
                assertEquals(0, resolver.step());
                assertTrue(Files.exists(receipt(journal, resolveId())));
                assertEquals(1, wire.requests.size());
                assertEquals(1_500L, wire.requests.getFirst().getBeginExclusive());
                assertEquals(0, rpc.submits);
            }
        }
    }

    @Test void prunedHistoryBlocksWithoutSubmission() throws Exception {
        try (var wire = new Wire()) {
            wire.noise(1, 10);
            wire.end.set(10);
            wire.failure = io.grpc.Status.FAILED_PRECONDITION.withDescription("pruned");
            var journal = resolverJournal("pruned");
            try (var rpc = resolverRpc(wire)) {
                assertEquals("BLOCKED: resolution/execution history missing or pruned",
                        assertThrows(IOException.class, resolver(rpc, journal)::step).getMessage());
                assertFalse(Files.exists(receipt(journal, resolveId())));
                assertEquals(0, rpc.submits);
            }
        }
    }

    @Test void anInconsistentPageFailsClosedWithoutAdvancingTheCursor() throws Exception {
        try (var wire = new Wire()) {
            wire.noise(1, 5);
            wire.put(proof("proof"), 6);
            wire.end.set(6);
            wire.reversed = true;
            var journal = resolverJournal("inconsistent");
            try (var rpc = resolverRpc(wire)) {
                var resolver = resolver(rpc, journal);
                assertEquals("BLOCKED: inconsistent history page; no incomplete proof",
                        assertThrows(IOException.class, resolver::step).getMessage());
                assertFalse(Files.exists(receipt(journal, resolveId())));
                wire.reversed = false;
                wire.requests.clear();
                assertEquals(0, resolver.step());
                assertEquals(0L, wire.requests.getFirst().getBeginExclusive());
                assertTrue(Files.exists(receipt(journal, resolveId())));
                assertEquals(0, rpc.submits);
            }
        }
    }

    static byte[] command(String proposal, ValueOuterClass.Value argument) {
        var exercise = CommandsOuterClass.ExerciseCommand.newBuilder().setTemplateId(ResolverVerboseReconcileTest.rule("AgendaGovernor"))
                .setContractId(GOVERNOR).setChoice("ResolveAgenda").setChoiceArgument(argument);
        return CommandServiceOuterClass.SubmitAndWaitRequest.newBuilder().setCommands(CommandsOuterClass.Commands.newBuilder()
                .setUserId(USER).addActAs(R_OPENER).setCommandId(ServiceOperationJournal.resolveIdentity(proposal, GOVERNOR, R_OPENER))
                .addCommands(CommandsOuterClass.Command.newBuilder().setExercise(exercise))).build().toByteArray();
    }

    static ValueOuterClass.Value withBallots(String... ballots) {
        var argument = ResolverVerboseReconcileTest.argument(ResolverVerboseReconcileTest.ATTESTATION, false).toBuilder();
        var list = ValueOuterClass.List.newBuilder();
        for (String ballot : ballots) list.addElements(ResolverVerboseReconcileTest.cid(ballot));
        argument.getRecordBuilder().setFields(1, IntakeLedger.f("ballotCids", ValueOuterClass.Value.newBuilder().setList(list).build()));
        return argument.build();
    }

    static Resolver.Candidate candidate(String proposal, byte[] command) {
        return new Resolver.Candidate(proposal, GOVERNOR, R_OPENER, 0, java.time.Instant.MAX, command);
    }

    @Test void aChangingExpectedArgumentKeepsOneScanAndTheLoopStillMatchesExactly() throws Exception {
        try (var wire = new Wire()) {
            wire.noise(1, 2_500);
            wire.put(proof("proof"), 2_400);
            wire.end.set(2_500);
            try (var rpc = resolverRpc(wire)) {
                var ledger = new ResolverLedger(rpc, R_OPENER, R_PKG, GOVERNOR, USER);
                String proposal = ResolverVerboseReconcileTest.PROPOSAL;
                assertTrue(assertThrows(IOException.class, () -> ledger.reconcile(candidate(proposal,
                        command(proposal, withBallots("ballot-1"))))).getMessage().startsWith("PENDING:"));
                assertTrue(assertThrows(IOException.class, () -> ledger.reconcile(candidate(proposal,
                        command(proposal, withBallots("ballot-2"))))).getMessage().startsWith("PENDING:"));
                assertNull(ledger.reconcile(candidate(proposal, command(proposal, withBallots("ballot-3")))));
                assertEquals(List.of(0L, 1_000L, 2_000L), wire.requests.stream().map(UpdateServiceOuterClass.GetUpdatesRequest::getBeginExclusive).toList());
                var proof = ledger.reconcile(candidate(proposal, ResolverVerboseReconcileTest.command()));
                assertEquals("DecidedYes", proof.verdict());
                assertEquals(3, wire.requests.size());
                assertEquals(0, rpc.submits);
            }
        }
    }

    @Test void anEvictedScanRestartsFromItsBegin() throws Exception {
        try (var wire = new Wire()) {
            wire.noise(1, 3_000);
            wire.end.set(3_000);
            java.util.function.Predicate<TransactionOuterClass.Transaction> none = tx -> false;
            try (var rpc = resolverRpc(wire)) {
                rpc.scanCapacity = 1;
                assertTrue(assertThrows(IOException.class, () -> rpc.history("a", 0, none)).getMessage().startsWith("PENDING:"));
                assertTrue(assertThrows(IOException.class, () -> rpc.history("b", 0, none)).getMessage().startsWith("PENDING:"));
                assertTrue(assertThrows(IOException.class, () -> rpc.history("a", 0, none)).getMessage().startsWith("PENDING:"));
                assertEquals(List.of(0L, 0L, 0L), wire.requests.stream().map(UpdateServiceOuterClass.GetUpdatesRequest::getBeginExclusive).toList());
                assertTrue(assertThrows(IOException.class, () -> rpc.history("a", 0, none)).getMessage().startsWith("PENDING:"));
                assertEquals(1_000L, wire.requests.getLast().getBeginExclusive());
                assertTrue(assertThrows(IOException.class, () -> rpc.history("b", 0, none)).getMessage().startsWith("PENDING:"));
                assertEquals(0L, wire.requests.getLast().getBeginExclusive());
            }
        }
    }

    @Test void aLedgerEndBelowTheCursorBlocks() throws Exception {
        try (var wire = new Wire()) {
            wire.noise(1, 1_500);
            wire.end.set(1_500);
            java.util.function.Predicate<TransactionOuterClass.Transaction> none = tx -> false;
            try (var rpc = resolverRpc(wire)) {
                assertTrue(assertThrows(IOException.class, () -> rpc.history("q", 0, none)).getMessage().startsWith("PENDING:"));
                assertEquals(List.of(), rpc.history("q", 0, none));
                wire.end.set(1_200);
                assertEquals("BLOCKED: ledger end regressed below history cursor",
                        assertThrows(IOException.class, () -> rpc.history("q", 0, none)).getMessage());
            }
        }
    }

    @Test void aPageBeyondTenThousandUpdatesOrTwentyMegabytesBlocks() throws Exception {
        try (var wire = new Wire()) {
            wire.end.set(10);
            var checkpoints = new ArrayList<UpdateServiceOuterClass.GetUpdatesResponse>();
            for (int n = 0; n < 10_001; n++)
                checkpoints.add(UpdateServiceOuterClass.GetUpdatesResponse.newBuilder().setOffsetCheckpoint(
                        OffsetCheckpointOuterClass.OffsetCheckpoint.newBuilder().setOffset(1)).build());
            wire.override = checkpoints;
            try (var rpc = resolverRpc(wire)) {
                assertEquals("BLOCKED: history page bound exceeded; no incomplete proof",
                        assertThrows(IOException.class, () -> rpc.history("count", 0, tx -> true)).getMessage());
            }
            var large = new ArrayList<UpdateServiceOuterClass.GetUpdatesResponse>();
            for (int n = 1; n <= 3; n++)
                large.add(UpdateServiceOuterClass.GetUpdatesResponse.newBuilder().setTransaction(
                        TransactionOuterClass.Transaction.newBuilder().setOffset(n).setUpdateId("large-" + n).addEvents(
                                EventOuterClass.Event.newBuilder().setCreated(EventOuterClass.CreatedEvent.newBuilder()
                                        .setContractId("large-" + n).setCreateArguments(ValueOuterClass.Record.newBuilder()
                                                .addFields(IntakeLedger.f("blob", text("x".repeat(7_000_000)))))))).build());
            wire.override = large;
            try (var rpc = resolverRpc(wire)) {
                assertEquals("BLOCKED: history page bound exceeded; no incomplete proof",
                        assertThrows(IOException.class, () -> rpc.history("bytes", 0, tx -> true)).getMessage());
            }
        }
    }

    @Test void severalPendingIntentsAllCompleteWithoutSubmission() throws Exception {
        try (var wire = new Wire()) {
            wire.noise(1, 3_000);
            wire.put(proof("proof"), 2_100);
            wire.put(otherProposal(7), 2_900);
            wire.end.set(3_000);
            var journal = resolverJournal("several");
            String second = "other-proposal-7";
            var secondArgument = ResolverVerboseReconcileTest.argument(ResolverVerboseReconcileTest.ATTESTATION, false).toBuilder();
            secondArgument.getRecordBuilder().setFields(0, IntakeLedger.f("proposalCid", ResolverVerboseReconcileTest.cid(second)));
            String secondId = ServiceOperationJournal.resolveIdentity(second, GOVERNOR, R_OPENER);
            assertTrue(new ServiceOperationJournal(journal).recordIntent(secondId, command(second, secondArgument.build())));
            try (var rpc = resolverRpc(wire)) {
                var resolver = resolver(rpc, journal);
                assertTrue(pendingCycles(resolver::step) >= 3);
                assertTrue(Files.readString(receipt(journal, resolveId())).startsWith("proof:2100:"));
                assertTrue(Files.readString(receipt(journal, secondId)).startsWith("other-7:2900:"));
                assertEquals(0, rpc.submits);
            }
        }
    }

    record Rules(TransactionOuterClass.Transaction resolution, TransactionOuterClass.Transaction execution, byte[] command) { }

    static Rules rules() throws Exception {
        var ledger = new RulesServiceTest.RulesLedger(3);
        var resolver = new ResolverLedger(ledger, OPENER, PKG, "governor", "resolver");
        resolver.submit(resolver.discover().getFirst());
        var executor = new ExecutorLedger(ledger, OPENER, PKG, "governor", "executor", EXEC);
        var candidate = executor.discover().getFirst();
        executor.submit(candidate);
        return new Rules(ledger.transactions.get(0), ledger.transactions.get(1), candidate.command());
    }

    static String executeId() { return ServiceOperationJournal.executeIdentity("execution", OPENER); }

    Path executorJournal(String name, byte[] command) throws Exception {
        var journal = Files.createDirectories(root.resolve(name));
        assertTrue(new ServiceOperationJournal(journal).recordIntent(executeId(), command));
        return journal;
    }

    static TransactionOuterClass.Transaction governorResolution(String updateId, ValueOuterClass.Value result) {
        var exercised = EventOuterClass.ExercisedEvent.newBuilder().setContractId("governor")
                .setTemplateId(IntakeLedger.id(PKG, ServiceLedgerRpc.RULE, "AgendaGovernor"))
                .setChoice("ResolveAgenda").addActingParties(OPENER);
        if (result != null) exercised.setExerciseResult(result);
        return TransactionOuterClass.Transaction.newBuilder().setUpdateId(updateId)
                .addEvents(EventOuterClass.Event.newBuilder().setExercised(exercised)).build();
    }

    static Executor executor(Rpc rpc, Path journal) {
        return new Executor(new ExecutorLedger(rpc, OPENER, PKG, "governor", "executor", EXEC), journal, line -> { });
    }

    @Test void executorProvesSnapshotLineageAndNestedRuleEffectsOfAnArchivedExecutableFromOldHistory() throws Exception {
        var rules = rules();
        try (var wire = new Wire()) {
            wire.put(rules.resolution(), 3);
            for (int n = 0; n < 40; n++)
                wire.put(governorResolution("other-" + n, record("verdict", variant("Decided", enumeration("Yes")),
                        "executions", list(ServiceLedgerValues.cid("other-execution-" + n)))), 10 + n);
            wire.noise(100, 10_500);
            wire.put(rules.execution(), 10_600);
            wire.noise(10_601, 10_787);
            wire.end.set(10_787);
            var journal = executorJournal("executor", rules.command());
            try (var rpc = new Rpc(wire.port(), OPENER, PKG, List.of())) {
                assertEquals(10, pendingCycles(executor(rpc, journal)::step));
                assertTrue(Files.readString(receipt(journal, executeId())).startsWith("rules-1:10600:"));
                assertEquals(0, rpc.submits);
            }
            assertEquals(11, wire.requests.size());
            wire.assertRequestShape(OPENER);
        }
    }

    @Test void aMalformedGovernorResolutionStillBlocksLineage() throws Exception {
        var rules = rules();
        try (var wire = new Wire()) {
            wire.put(rules.resolution(), 3);
            wire.noise(4, 1_100);
            wire.put(governorResolution("malformed", null), 1_200);
            wire.put(rules.execution(), 1_300);
            wire.end.set(1_500);
            var journal = executorJournal("malformed", rules.command());
            try (var rpc = new Rpc(wire.port(), OPENER, PKG, List.of())) {
                var executor = executor(rpc, journal);
                assertEquals("BLOCKED: resolution result unavailable",
                        assertThrows(IOException.class, () -> pendingCycles(executor::step)).getMessage());
                assertFalse(Files.exists(receipt(journal, executeId())));
                assertEquals(0, rpc.submits);
            }
        }
    }
}
