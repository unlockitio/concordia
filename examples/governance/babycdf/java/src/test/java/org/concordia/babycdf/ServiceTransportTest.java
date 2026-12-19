// SPDX-License-Identifier: Apache-2.0
package org.concordia.babycdf;

import com.daml.ledger.api.v2.*;
import io.grpc.stub.StreamObserver;
import org.junit.jupiter.api.Test;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.jupiter.api.Assertions.*;

class ServiceTransportTest {

    /**
     * The service authority guard, asserted on the REAL transport rather than on a double.
     *
     * <p>{@code ServiceLedgerRpc.submit} accepts {@code actAs=[opener]} with an EMPTY {@code readAs}
     * and nothing else. Both halves matter and are asserted separately: the historical attestation
     * path relies on this being the whole of the service's authority, which is why its authorized
     * delegate can only ever be the opener. Existing adapter tests re-state the same rule against
     * their own doubles, so without this test a weakened real guard goes unnoticed.
     */
    @Test void theServiceGuardAcceptsOpenerActAsWithAnEmptyReadAsAndNothingElse() {
        var rpc = new ServiceLedgerRpc("opener", "a".repeat(64));
        var exercise = CommandsOuterClass.ExerciseCommand.newBuilder()
                .setContractId("cid-1").setChoice("Noop");
        java.util.function.Function<CommandsOuterClass.Commands.Builder, byte[]> request =
                commands -> CommandServiceOuterClass.SubmitAndWaitRequest.newBuilder()
                        .setCommands(commands.addCommands(
                                CommandsOuterClass.Command.newBuilder().setExercise(exercise)))
                        .build().toByteArray();

        // A non-empty readAs is refused even when actAs is exactly the opener.
        var withReadAs = request.apply(CommandsOuterClass.Commands.newBuilder()
                .addActAs("opener").addReadAs("observer"));
        assertEquals("BLOCKED: service authority differs from opener",
                assertThrows(java.io.IOException.class, () -> rpc.submit(withReadAs)).getMessage(),
                "the service must refuse any readAs: it holds none");

        // A foreign actAs is refused.
        var foreignActAs = request.apply(CommandsOuterClass.Commands.newBuilder().addActAs("someone-else"));
        assertEquals("BLOCKED: service authority differs from opener",
                assertThrows(java.io.IOException.class, () -> rpc.submit(foreignActAs)).getMessage());

        // So is an additional actAs beside the opener, and an empty actAs.
        var widened = request.apply(CommandsOuterClass.Commands.newBuilder()
                .addActAs("opener").addActAs("decider"));
        assertEquals("BLOCKED: service authority differs from opener",
                assertThrows(java.io.IOException.class, () -> rpc.submit(widened)).getMessage());
        var noActAs = request.apply(CommandsOuterClass.Commands.newBuilder());
        assertEquals("BLOCKED: service authority differs from opener",
                assertThrows(java.io.IOException.class, () -> rpc.submit(noActAs)).getMessage());

        // The accepted shape passes the guard and fails later, at the absent channel, which proves
        // the guard itself did not reject it.
        var accepted = request.apply(CommandsOuterClass.Commands.newBuilder().addActAs("opener"));
        var passed = assertThrows(Exception.class, () -> rpc.submit(accepted));
        assertFalse("BLOCKED: service authority differs from opener".equals(passed.getMessage()),
                "opener actAs with an empty readAs must pass the authority guard");
    }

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
            java.util.function.Predicate<TransactionOuterClass.Transaction> all = tx -> true;
            assertThrows(java.io.IOException.class,()->rpc.history("query",0,all));
            ledgerEnd.set(9000);
            assertThrows(java.io.IOException.class,()->rpc.history("query",0,all));
            assertEquals(3,rpc.history("query",0,all).size());
            assertEquals(3,pages.get());
            ledgerEnd.set(2001);
            assertEquals(3,rpc.history("query",0,all).size());
            assertEquals(3,pages.get());
        } finally { server.shutdownNow(); server.awaitTermination(5,java.util.concurrent.TimeUnit.SECONDS); }
    }
}
