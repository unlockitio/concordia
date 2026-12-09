// SPDX-License-Identifier: Apache-2.0
package org.concordia.babycdf;

import com.daml.ledger.api.v2.*;
import io.grpc.ManagedChannel;
import io.grpc.netty.shaded.io.grpc.netty.NettyChannelBuilder;
import java.io.IOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/**
 * Production Ledger API transport for delegated vote recording. Reads the ACS as the configured
 * delegate with its already-authorized read scope, and submits through the command service.
 *
 * <p>{@link #now()} observes the ledger's own time service, not the host clock. Daml independently
 * enforces validity and closure with {@code getTime} inside each cast transaction, so this
 * observation is a conservative client-side preflight, never the authority.
 */
public final class DelegatedVoteRpc implements DelegatedVoteLedger.Rpc, AutoCloseable {
    private final ManagedChannel channel;
    private final String impl;
    private final boolean ledgerClock;

    public DelegatedVoteRpc(int port, String impl) { this(port, impl, true); }

    /**
     * @param ledgerClock when the deployment exposes the Ledger API time service, {@link #now()}
     *        returns its observation. Otherwise the host clock is used strictly as a conservative
     *        preflight and is explicitly not claimed to be ledger time.
     */
    public DelegatedVoteRpc(int port, String impl, boolean ledgerClock) {
        if (port < 1 || port > 65535 || impl == null || !impl.matches("[0-9a-f]{64}"))
            throw new IllegalArgumentException("explicit delegated vote port and deployed package ID required");
        this.impl = impl;
        this.ledgerClock = ledgerClock;
        this.channel = NettyChannelBuilder.forAddress("127.0.0.1", port).usePlaintext()
                .maxInboundMessageSize(20_000_000).build();
    }

    DelegatedVoteRpc(ManagedChannel channel, String impl, boolean ledgerClock) {
        this.channel = Objects.requireNonNull(channel);
        this.impl = impl;
        this.ledgerClock = ledgerClock;
    }

    /**
     * Bounded ACS read at the current ledger end, with verbose labels so the adapter can decode
     * records by field label. Query parties are the delegate plus its authorized read scope only.
     */
    @Override public List<EventOuterClass.CreatedEvent> active(String module, String entity,
            String delegate, Set<String> authorizedReadAs) throws IOException {
        try {
            var state = StateServiceGrpc.newBlockingStub(channel).withDeadlineAfter(15, TimeUnit.SECONDS);
            long offset = state.getLedgerEnd(StateServiceOuterClass.GetLedgerEndRequest.getDefaultInstance()).getOffset();
            var filters = TransactionFilterOuterClass.Filters.newBuilder()
                    .addCumulative(TransactionFilterOuterClass.CumulativeFilter.newBuilder()
                            .setTemplateFilter(TransactionFilterOuterClass.TemplateFilter.newBuilder()
                                    .setTemplateId(IntakeLedger.id(IntakeLedger.IMPL_PACKAGE_NAME, module, entity))))
                    .build();
            // Verbose labels are required: the adapter decodes every field by label.
            var format = TransactionFilterOuterClass.EventFormat.newBuilder().setVerbose(true);
            format.putFiltersByParty(delegate, filters);
            for (String readAs : authorizedReadAs) format.putFiltersByParty(readAs, filters);
            var stream = state.getActiveContracts(StateServiceOuterClass.GetActiveContractsRequest.newBuilder()
                    .setActiveAtOffset(offset).setEventFormat(format).build());
            var out = new ArrayList<EventOuterClass.CreatedEvent>();
            int count = 0; long bytes = 0;
            while (stream.hasNext()) {
                var row = stream.next();
                bytes += row.getSerializedSize();
                if (++count > 10000 || bytes > 20_000_000 || row.hasIncompleteAssigned() || row.hasIncompleteUnassigned())
                    throw new IOException("bounded delegated vote ACS unavailable");
                if (row.hasActiveContract()) out.add(row.getActiveContract().getCreatedEvent());
            }
            return out;
        } catch (io.grpc.StatusRuntimeException failure) {
            throw new IOException("delegated vote ACS unavailable: " + failure.getStatus().getCode().name());
        }
    }

    @Override public void submit(CommandServiceOuterClass.SubmitAndWaitRequest request) throws IOException {
        try {
            CommandServiceGrpc.newBlockingStub(channel).withDeadlineAfter(15, TimeUnit.SECONDS).submitAndWait(request);
        } catch (io.grpc.StatusRuntimeException failure) {
            String code = failure.getStatus().getCode().name();
            // Definite rejections did not record a vote; everything else stays uncertain and the
            // caller must reconcile against durable ledger state rather than resubmit.
            throw new IOException("delegated vote submission status=" + code);
        }
    }

    /** Where an observation came from. Only LEDGER_RECORD_TIME and STATIC_TIME_SERVICE are ledger time. */
    public enum Clock { LEDGER_RECORD_TIME, STATIC_TIME_SERVICE, HOST_PREFLIGHT }
    private volatile Clock lastClock;
    /** Source of the most recent {@link #now()}; HOST_PREFLIGHT is explicitly not ledger time. */
    public Clock lastClock() { return lastClock; }

    /**
     * Ledger-time observation used only as a conservative client-side preflight. Daml
     * {@code getTime} independently enforces delegation validity and topic closure inside every
     * cast transaction and is the ultimate authority.
     *
     * <p>Order of preference: the synchronizer record time carried by an offset checkpoint, then
     * the static time service where a deployment exposes it. If neither can be observed, the host
     * clock is used strictly as a preflight and reported as {@link Clock#HOST_PREFLIGHT}; it is
     * never claimed to be ledger time, and the ledger still rejects an expired cast.
     */
    @Override public Instant now() {
        if (ledgerClock) {
            var recordTime = recordTime();
            if (recordTime != null) { lastClock = Clock.LEDGER_RECORD_TIME; return recordTime; }
            var staticTime = staticTime();
            if (staticTime != null) { lastClock = Clock.STATIC_TIME_SERVICE; return staticTime; }
        }
        lastClock = Clock.HOST_PREFLIGHT;
        return Instant.now();
    }

    /**
     * Observes synchronizer record time from an offset checkpoint. An idle stream may yield no
     * checkpoint within the deadline; that returns null rather than inventing a ledger time.
     */
    private Instant recordTime() {
        try {
            var state = StateServiceGrpc.newBlockingStub(channel).withDeadlineAfter(15, TimeUnit.SECONDS);
            long end = state.getLedgerEnd(StateServiceOuterClass.GetLedgerEndRequest.getDefaultInstance()).getOffset();
            if (end <= 0) return null;
            var updates = UpdateServiceGrpc.newBlockingStub(channel).withDeadlineAfter(15, TimeUnit.SECONDS)
                    .getUpdates(UpdateServiceOuterClass.GetUpdatesRequest.newBuilder()
                            .setBeginExclusive(Math.max(0, end - 1)).setEndInclusive(end)
                            .setUpdateFormat(TransactionFilterOuterClass.UpdateFormat.newBuilder()
                                    .setIncludeTransactions(TransactionFilterOuterClass.TransactionFormat.newBuilder()
                                            .setTransactionShape(TransactionFilterOuterClass.TransactionShape.TRANSACTION_SHAPE_ACS_DELTA)
                                            .setEventFormat(TransactionFilterOuterClass.EventFormat.newBuilder().setVerbose(true))))
                            .build());
            Instant latest = null;
            int seen = 0;
            while (updates.hasNext() && ++seen <= 100) {
                var update = updates.next();
                if (!update.hasOffsetCheckpoint()) continue;
                for (var synchronizer : update.getOffsetCheckpoint().getSynchronizerTimesList()) {
                    if (!synchronizer.hasRecordTime()) continue;
                    var stamp = synchronizer.getRecordTime();
                    var observed = Instant.ofEpochSecond(stamp.getSeconds(), stamp.getNanos());
                    // Conservative: the latest observed record time across synchronizers.
                    if (latest == null || observed.isAfter(latest)) latest = observed;
                }
            }
            return latest;
        } catch (RuntimeException unavailable) {
            return null;
        }
    }

    /** Static-time deployments expose the testing time service; absent elsewhere. */
    private Instant staticTime() {
        try {
            var clock = com.daml.ledger.api.v2.testing.TimeServiceGrpc.newBlockingStub(channel)
                    .withDeadlineAfter(15, TimeUnit.SECONDS)
                    .getTime(com.daml.ledger.api.v2.testing.TimeServiceOuterClass.GetTimeRequest.getDefaultInstance());
            if (!clock.hasCurrentTime()) return null;
            var time = clock.getCurrentTime();
            return Instant.ofEpochSecond(time.getSeconds(), time.getNanos());
        } catch (RuntimeException unavailable) {
            return null;
        }
    }

    String deployedPackage() { return impl; }

    @Override public void close() { channel.shutdownNow(); }
}
