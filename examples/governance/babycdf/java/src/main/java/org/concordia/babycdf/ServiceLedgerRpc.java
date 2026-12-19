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

    private static final class Scan {
        final long begin;
        long cursor, target;
        final List<TransactionOuterClass.Transaction> matches = new ArrayList<>();
        Scan(long begin) { this.begin = begin; cursor = begin; target = begin; }
    }
    int scanCapacity = 20_000;
    private final java.util.Map<String, Scan> scans = new java.util.LinkedHashMap<>(16, 0.75f, true) {
        @Override protected boolean removeEldestEntry(java.util.Map.Entry<String, Scan> eldest) { return size() > scanCapacity; }
    };

    List<TransactionOuterClass.Transaction> history(String queryKey, long beginExclusive,
            java.util.function.Predicate<TransactionOuterClass.Transaction> keep) throws IOException {
        if (queryKey == null || queryKey.isBlank() || beginExclusive < 0 || keep == null)
            throw new IOException("BLOCKED: invalid history query");
        var scan = scans.get(queryKey);
        if (scan == null || scan.begin != beginExclusive) {
            scan = new Scan(beginExclusive);
            scans.put(queryKey, scan);
        }
        try {
            if (scan.cursor >= scan.target) {
                var state = StateServiceGrpc.newBlockingStub(channel).withDeadlineAfter(15, TimeUnit.SECONDS);
                long observedEnd = state.getLedgerEnd(StateServiceOuterClass.GetLedgerEndRequest.getDefaultInstance()).getOffset();
                if (observedEnd < scan.cursor) throw new IOException("BLOCKED: ledger end regressed below history cursor");
                scan.target = observedEnd;
            }
            if (scan.cursor >= scan.target) return List.copyOf(scan.matches);
            long pageEnd = Math.addExact(scan.cursor, Math.min(1000L, scan.target - scan.cursor));
            var filters = TransactionFilterOuterClass.Filters.newBuilder().addCumulative(
                    TransactionFilterOuterClass.CumulativeFilter.newBuilder().setWildcardFilter(
                            TransactionFilterOuterClass.WildcardFilter.getDefaultInstance()));
            var format = TransactionFilterOuterClass.EventFormat.newBuilder().setVerbose(true).putFiltersByParty(opener, filters.build());
            var stream = UpdateServiceGrpc.newBlockingStub(channel).withDeadlineAfter(15, TimeUnit.SECONDS).getUpdates(
                    UpdateServiceOuterClass.GetUpdatesRequest.newBuilder().setBeginExclusive(scan.cursor).setEndInclusive(pageEnd)
                            .setUpdateFormat(TransactionFilterOuterClass.UpdateFormat.newBuilder().setIncludeTransactions(
                                    TransactionFilterOuterClass.TransactionFormat.newBuilder().setEventFormat(format)
                                            .setTransactionShape(TransactionFilterOuterClass.TransactionShape.TRANSACTION_SHAPE_LEDGER_EFFECTS))).build());
            var page = new ArrayList<TransactionOuterClass.Transaction>();
            int count = 0; long bytes = 0; long last = scan.cursor;
            while (stream.hasNext()) {
                var update = stream.next(); bytes += update.getSerializedSize();
                if (++count > 10000 || bytes > 20_000_000) throw new IOException("BLOCKED: history page bound exceeded; no incomplete proof");
                if (!update.hasTransaction()) continue;
                var transaction = update.getTransaction();
                if (transaction.getOffset() <= last || transaction.getOffset() > pageEnd)
                    throw new IOException("BLOCKED: inconsistent history page; no incomplete proof");
                last = transaction.getOffset();
                if (keep.test(transaction)) page.add(transaction);
            }
            if (scan.matches.size() + page.size() > 16)
                throw new IOException("BLOCKED: ambiguous history matches exceed retained bound");
            scan.matches.addAll(page);
            scan.cursor = pageEnd;
            if (scan.cursor < scan.target) throw new IOException("PENDING: bounded history scan continues at offset " + scan.cursor);
            return List.copyOf(scan.matches);
        } catch (io.grpc.StatusRuntimeException unavailable) {
            throw new IOException("BLOCKED: resolution/execution history missing or pruned", unavailable);
        }
    }

    @Override public void close() {
        if (inventory != null) inventory.close();
        if (channel != null) channel.shutdownNow();
    }
}
