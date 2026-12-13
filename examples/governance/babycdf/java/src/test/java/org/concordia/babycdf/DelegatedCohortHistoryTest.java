// SPDX-License-Identifier: Apache-2.0
package org.concordia.babycdf;

import com.daml.ledger.api.v2.*;
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder;
import io.grpc.netty.shaded.io.grpc.netty.NettyChannelBuilder;
import io.grpc.stub.StreamObserver;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class DelegatedCohortHistoryTest {
    static final String PKG = "a".repeat(64);
    @Test void productionHistoryPagesKnownRoundsWithoutGlobalAgendaAcsAndGuardsScope() throws Exception {
        runHistory(0);
    }
    @Test void malformedPageCannotAdvanceCursorOrPublishPartialProposal() throws Exception {
        runHistory(1);
    }
    @Test void unsetResponseAfterCreateRejectsWholePage() throws Exception { runHistory(2); }
    @Test void unsetTransactionEventAfterCreateRejectsWholePage() throws Exception { runHistory(3); }
    @Test void exercisedTransactionEventAfterCreateRejectsWholePage() throws Exception { runHistory(4); }
    @Test void legitimateCheckpointsAreAccepted() throws Exception { runHistory(5); }
    @Test void archiveInvalidatesHistoryProposal() throws Exception { runHistory(6); }
    private void runHistory(int malformedMode) throws Exception {
        boolean malformedFirst = malformedMode > 0 && malformedMode < 5;
        var pages = new AtomicInteger();
        var activeReads = new AtomicInteger();
        var state = new StateServiceGrpc.StateServiceImplBase() {
            public void getLedgerEnd(StateServiceOuterClass.GetLedgerEndRequest request,
                    StreamObserver<StateServiceOuterClass.GetLedgerEndResponse> observer) {
                observer.onNext(StateServiceOuterClass.GetLedgerEndResponse.newBuilder().setOffset(2001).build());
                observer.onCompleted();
            }
            public void getActiveContracts(StateServiceOuterClass.GetActiveContractsRequest request,
                    StreamObserver<StateServiceOuterClass.GetActiveContractsResponse> observer) {
                activeReads.incrementAndGet();
                observer.onError(io.grpc.Status.FAILED_PRECONDITION.asRuntimeException());
            }
        };
        var updates = new UpdateServiceGrpc.UpdateServiceImplBase() {
            public void getUpdates(UpdateServiceOuterClass.GetUpdatesRequest request,
                    StreamObserver<UpdateServiceOuterClass.GetUpdatesResponse> observer) {
                int call = pages.getAndIncrement();
                int page = malformedFirst ? Math.max(0, call - 1) : call;
                assertEquals(page * 1000L, request.getBeginExclusive());
                assertEquals(Math.min(2001L, (page + 1L) * 1000), request.getEndInclusive());
                var format = request.getUpdateFormat().getIncludeTransactions().getEventFormat();
                assertEquals(Set.of("delegate", "opener"), format.getFiltersByPartyMap().keySet());
                assertTrue(format.getVerbose());
                assertEquals(TransactionFilterOuterClass.TransactionShape.TRANSACTION_SHAPE_LEDGER_EFFECTS,
                        request.getUpdateFormat().getIncludeTransactions().getTransactionShape());
                for (var filters : format.getFiltersByPartyMap().values()) {
                    var id = filters.getCumulative(0).getTemplateFilter().getTemplateId();
                    assertEquals(DelegatedVoteLedger.RULE, id.getModuleName());
                    assertEquals("AgendaProposal", id.getEntityName());
                }
                if (page == 0) {
                    var arguments = ValueOuterClass.Record.newBuilder().addFields(IntakeLedger.f("roundId", IntakeLedger.txt("round")));
                    var created = EventOuterClass.CreatedEvent.newBuilder().setContractId("actual-proposal")
                            .setTemplateId(IntakeLedger.id(PKG, DelegatedVoteLedger.RULE, "AgendaProposal"))
                            .addSignatories("opener").addObservers("delegate").addWitnessParties("delegate").setCreateArguments(arguments);
                    observer.onNext(UpdateServiceOuterClass.GetUpdatesResponse.newBuilder().setTransaction(
                            TransactionOuterClass.Transaction.newBuilder().setOffset(1).addEvents(
                                    EventOuterClass.Event.newBuilder().setCreated(created))).build());
                    if (malformedMode == 1 && call == 0) {
                        observer.onNext(UpdateServiceOuterClass.GetUpdatesResponse.newBuilder().setTransaction(
                                TransactionOuterClass.Transaction.newBuilder().setOffset(2).addEvents(
                                        EventOuterClass.Event.newBuilder().setCreated(created.clone().setContractId("malformed")
                                                .clearWitnessParties()))).build());
                    }
                }
                if (malformedMode == 5) observer.onNext(UpdateServiceOuterClass.GetUpdatesResponse.newBuilder()
                        .setOffsetCheckpoint(OffsetCheckpointOuterClass.OffsetCheckpoint.newBuilder().setOffset(request.getEndInclusive())).build());
                if (malformedMode == 6 && page == 2) observer.onNext(UpdateServiceOuterClass.GetUpdatesResponse.newBuilder().setTransaction(
                        TransactionOuterClass.Transaction.newBuilder().setOffset(2001).addEvents(EventOuterClass.Event.newBuilder().setArchived(
                                EventOuterClass.ArchivedEvent.newBuilder().setContractId("actual-proposal")
                                        .setTemplateId(IntakeLedger.id(PKG,DelegatedVoteLedger.RULE,"AgendaProposal")).addWitnessParties("delegate")))).build());
                if (call == 0 && malformedMode == 2) observer.onNext(UpdateServiceOuterClass.GetUpdatesResponse.getDefaultInstance());
                if (call == 0 && (malformedMode == 3 || malformedMode == 4)) {
                    var event = EventOuterClass.Event.newBuilder();
                    if (malformedMode == 4) event.setExercised(EventOuterClass.ExercisedEvent.getDefaultInstance());
                    observer.onNext(UpdateServiceOuterClass.GetUpdatesResponse.newBuilder().setTransaction(
                            TransactionOuterClass.Transaction.newBuilder().setOffset(2).addEvents(event)).build());
                }
                observer.onCompleted();
            }
        };
        var server = NettyServerBuilder.forAddress(new InetSocketAddress("127.0.0.1", 0))
                .addService(state).addService(updates).build().start();
        var channel = NettyChannelBuilder.forAddress("127.0.0.1", server.getPort()).usePlaintext().build();
        var factory = new WorkerRoleFactory(WorkerRole.VOTE_IMPORTER, "delegate", Set.of("opener"), Set.of(PKG));
        try (var rpc = factory.delegated(channel, PKG, false)) {
            assertThrows(IOException.class, () -> rpc.knownProposals(Set.of("round"), "opener", Set.of("delegate")));
            assertEquals(0, pages.get());
            if (malformedFirst) {
                var failure = assertThrows(IOException.class, () -> rpc.knownProposals(Set.of("round"), "delegate", Set.of("opener")));
                assertTrue(failure.getMessage().contains(malformedMode == 1 ? "unexpected ACS event" : "malformed or unsupported"));
                assertEquals(1, pages.get());
            }
            assertTrue(assertThrows(IOException.class, () -> rpc.knownProposals(Set.of("round"), "delegate", Set.of("opener")))
                    .getMessage().startsWith("PENDING:"));
            assertTrue(assertThrows(IOException.class, () -> rpc.knownProposals(Set.of("round"), "delegate", Set.of("opener")))
                    .getMessage().startsWith("PENDING:"));
            var known = rpc.knownProposals(Set.of("round"), "delegate", Set.of("opener"));
            assertEquals(malformedMode == 6 ? 0 : 1, known.size());
            if (malformedMode != 6) assertEquals("actual-proposal", known.getFirst().getContractId());
            assertEquals(malformedFirst ? 4 : 3, pages.get());
            assertEquals(0, activeReads.get());
        } finally { channel.shutdownNow(); server.shutdownNow(); }
    }
}
