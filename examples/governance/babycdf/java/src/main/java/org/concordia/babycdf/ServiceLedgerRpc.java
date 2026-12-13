// SPDX-License-Identifier: Apache-2.0
package org.concordia.babycdf;

import com.daml.ledger.api.v2.*;
import io.grpc.ManagedChannel;
import io.grpc.netty.shaded.io.grpc.netty.NettyChannelBuilder;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;

class ServiceLedgerRpc implements AutoCloseable {
    static final String RULE = "Cap.Examples.BabyCdf.RuleVote";
    private final ManagedChannel channel;
    private final DelegatedVoteRpc inventory;
    private final String opener, impl;
    private WorkerCapabilityPolicy capabilities;

    ServiceLedgerRpc(int port, String opener, String impl, WorkerCapabilityPolicy capabilities) {
        this(port, opener, impl);
        this.capabilities = java.util.Objects.requireNonNull(capabilities, "worker capabilities required");
        capabilities.requireActor(opener);
    }

    ServiceLedgerRpc(int port, String opener, String impl) {
        if (port < 1 || port > 65535 || opener == null || opener.isBlank() || !impl.matches("[0-9a-f]{64}"))
            throw new IllegalArgumentException("BLOCKED: explicit loopback service configuration required");
        this.opener = opener; this.impl = impl;
        channel = NettyChannelBuilder.forAddress("127.0.0.1", port).usePlaintext().maxInboundMessageSize(20_000_000).build();
        inventory = new DelegatedVoteRpc(port, impl);
    }

    ServiceLedgerRpc(String opener, String impl) {
        this.opener = opener; this.impl = impl; channel = null; inventory = null;
    }

    List<EventOuterClass.CreatedEvent> active(String entity) throws IOException {
        return active(RULE, entity);
    }

    /**
     * Same opener-only inventory read for a template declared in another module of the SAME
     * deployed implementation package. Only the module varies: the deployed package ID, the acting
     * party and every verification below are unchanged, so this widens which templates can be READ
     * and grants no additional authority.
     */
    List<EventOuterClass.CreatedEvent> active(String module, String entity) throws IOException {
        if (capabilities != null) capabilities.authorizeRead(opener, Set.of());
        var rows = inventory.active(module, entity, opener, Set.of());
        for (var row : rows) {
            IntakeLedger.verifyActiveEvent(row, IntakeLedger.id(impl, module, entity), opener);
            if (!row.getSignatoriesList().equals(List.of(opener))
                    || !ServiceLedgerValues.party(row.getCreateArguments(), "opener").equals(opener))
                throw new IOException("BLOCKED: foreign service inventory");
        }
        return rows;
    }

    java.time.Instant now() { return inventory.now(); }

    void submit(byte[] command) throws IOException {
        var request = CommandServiceOuterClass.SubmitAndWaitRequest.parseFrom(command);
        if (!request.getCommands().getActAsList().equals(List.of(opener)) || request.getCommands().getReadAsCount() != 0)
            throw new IOException("BLOCKED: service authority differs from opener");
        if (capabilities != null) capabilities.authorize(request.getCommands());
        inventory.submit(request);
    }

    private final java.util.Map<Long, TransactionOuterClass.Transaction> history = new java.util.TreeMap<>();
    private long historyOffset;
    private long historyBytes;
    private long historyTarget;

    List<TransactionOuterClass.Transaction> history() throws IOException {
        try {
            var state = StateServiceGrpc.newBlockingStub(channel).withDeadlineAfter(15, TimeUnit.SECONDS);
            long observedEnd = state.getLedgerEnd(StateServiceOuterClass.GetLedgerEndRequest.getDefaultInstance()).getOffset();
            if (historyTarget <= historyOffset) historyTarget = observedEnd;
            long end = historyTarget;
            if (end <= 0) return List.of();
            if (historyOffset >= end) return List.copyOf(history.values());
            long pageEnd = Math.min(end, Math.addExact(historyOffset, Math.min(1000L, end - historyOffset)));
            var filters = TransactionFilterOuterClass.Filters.newBuilder().addCumulative(
                    TransactionFilterOuterClass.CumulativeFilter.newBuilder().setWildcardFilter(
                            TransactionFilterOuterClass.WildcardFilter.getDefaultInstance()));
            var format = TransactionFilterOuterClass.EventFormat.newBuilder().setVerbose(true).putFiltersByParty(opener, filters.build());
            var stream = UpdateServiceGrpc.newBlockingStub(channel).withDeadlineAfter(15, TimeUnit.SECONDS).getUpdates(
                    UpdateServiceOuterClass.GetUpdatesRequest.newBuilder().setBeginExclusive(historyOffset).setEndInclusive(pageEnd)
                            .setUpdateFormat(TransactionFilterOuterClass.UpdateFormat.newBuilder().setIncludeTransactions(
                                    TransactionFilterOuterClass.TransactionFormat.newBuilder().setEventFormat(format)
                                            .setTransactionShape(TransactionFilterOuterClass.TransactionShape.TRANSACTION_SHAPE_LEDGER_EFFECTS))).build());
            var result = new ArrayList<TransactionOuterClass.Transaction>();
            int count = 0; long bytes = 0;
            while (stream.hasNext()) {
                var update = stream.next(); bytes += update.getSerializedSize();
                if (++count > 10000 || bytes > 20_000_000) throw new IOException("BLOCKED: history bound exceeded; no incomplete proof");
                if (update.hasTransaction()) result.add(update.getTransaction());
            }
            for (var transaction : result) {
                if (!history.containsKey(transaction.getOffset())) {
                    historyBytes += transaction.getSerializedSize();
                    if (history.size() >= 10000 || historyBytes > 20_000_000)
                        throw new IOException("BLOCKED: retained history bound exceeded");
                    history.put(transaction.getOffset(), transaction);
                }
            }
            historyOffset = pageEnd;
            if (pageEnd < end) throw new IOException("PENDING: bounded history page retained; next cycle continues at offset " + historyOffset);
            return List.copyOf(history.values());
        } catch (io.grpc.StatusRuntimeException unavailable) {
            throw new IOException("BLOCKED: resolution/execution history missing or pruned", unavailable);
        }
    }

    @Override public void close() {
        if (inventory != null) inventory.close();
        if (channel != null) channel.shutdownNow();
    }
}
