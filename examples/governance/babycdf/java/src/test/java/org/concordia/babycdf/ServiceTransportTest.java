// SPDX-License-Identifier: Apache-2.0
package org.concordia.babycdf;

import com.daml.ledger.api.v2.*;
import io.grpc.stub.StreamObserver;
import org.junit.jupiter.api.Test;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.jupiter.api.Assertions.*;

class ServiceTransportTest {
    @Test void actualLoopbackHistoryUsesVerboseLedgerEffectsAndContinues() throws Exception {
        var pages = new AtomicInteger();
        var ledgerEnd = new AtomicInteger(2001);
        var server = io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder.forPort(0)
                .addService(new StateServiceGrpc.StateServiceImplBase() {
                    @Override public void getLedgerEnd(StateServiceOuterClass.GetLedgerEndRequest request,
                            StreamObserver<StateServiceOuterClass.GetLedgerEndResponse> response) {
                        response.onNext(StateServiceOuterClass.GetLedgerEndResponse.newBuilder().setOffset(ledgerEnd.get()).build());
                        response.onCompleted();
                    }
                }).addService(new UpdateServiceGrpc.UpdateServiceImplBase() {
                    @Override public void getUpdates(UpdateServiceOuterClass.GetUpdatesRequest request,
                            StreamObserver<UpdateServiceOuterClass.GetUpdatesResponse> response) {
                        int page = pages.getAndIncrement();
                        assertEquals(page * 1000L, request.getBeginExclusive());
                        assertEquals(Math.min(2001L, (page + 1) * 1000L), request.getEndInclusive());
                        var format = request.getUpdateFormat().getIncludeTransactions();
                        assertEquals(TransactionFilterOuterClass.TransactionShape.TRANSACTION_SHAPE_LEDGER_EFFECTS, format.getTransactionShape());
                        assertTrue(format.getEventFormat().getVerbose());
                        assertEquals(java.util.Set.of("opener"), format.getEventFormat().getFiltersByPartyMap().keySet());
                        response.onNext(UpdateServiceOuterClass.GetUpdatesResponse.newBuilder().setTransaction(
                                TransactionOuterClass.Transaction.newBuilder().setOffset(request.getEndInclusive()).setUpdateId("page-"+page)).build());
                        response.onCompleted();
                    }
                }).build().start();
        try (var rpc = new ServiceLedgerRpc(server.getPort(),"opener","a".repeat(64))) {
            assertThrows(java.io.IOException.class,rpc::history);
            ledgerEnd.set(9000);
            assertThrows(java.io.IOException.class,rpc::history);
            assertEquals(3,rpc.history().size());
            assertEquals(3,pages.get());
            ledgerEnd.set(2001);
            assertEquals(3,rpc.history().size());
            assertEquals(3,pages.get());
        } finally { server.shutdownNow(); server.awaitTermination(5,java.util.concurrent.TimeUnit.SECONDS); }
    }
}
