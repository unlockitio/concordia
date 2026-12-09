// SPDX-License-Identifier: Apache-2.0
package org.concordia.babycdf;

import com.daml.ledger.api.v2.*;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * Discovers actual open topics from the ledger by template, with no fixed subject list and no
 * hardcoded contract IDs. Authorization is discovered the same way: an active collective that
 * matches the configured mapping, digest and governor pin.
 */
public final class DelegatedVoteTopics implements DelegatedVoteScanner.Topics {
    private final DelegatedVoteLedger.Rpc rpc;
    private final String opener, delegate;
    private final Set<String> authorizedReadAs;
    private final DelegatedIdentityConfig config;

    public DelegatedVoteTopics(DelegatedVoteLedger.Rpc rpc, String opener, DelegatedIdentityConfig config) {
        this(rpc, opener, opener, Set.of(), config);
    }
    public DelegatedVoteTopics(DelegatedVoteLedger.Rpc rpc, String opener, String delegate,
                               Set<String> authorizedReadAs, DelegatedIdentityConfig config) {
        this.rpc = Objects.requireNonNull(rpc);
        this.opener = Objects.requireNonNull(opener);
        this.delegate = Objects.requireNonNull(delegate);
        this.authorizedReadAs = Set.copyOf(authorizedReadAs);
        this.config = Objects.requireNonNull(config);
    }

    /**
     * Active authorization discovered by template and bound to the configured governor pin,
     * mapping digest and delegate. Returns empty when no valid collective is active: Action 2 then
     * records nothing, while Action 1 continues unaffected.
     */
    public java.util.Optional<String> authorization() throws IOException {
        var matches = new ArrayList<String>();
        for (var event : rpc.active(DelegatedVoteLedger.MODULE, "ActiveIntakeAuthorization", delegate, authorizedReadAs)) {
            var args = event.getCreateArguments();
            try {
                var configured = IntakeLedger.field(args, "config").getRecord();
                var governor = IntakeLedger.field(configured, "governorCid");
                if (!governor.hasContractId() || !governor.getContractId().equals(config.expectedGovernorCid())) continue;
                if (!IntakeLedger.field(args, "opener").getParty().equals(opener)) continue;
                if (!IntakeLedger.field(args, "authorizedDelegate").getParty().equals(delegate)) continue;
                if (!IntakeLedger.text(args, "configDigest").equals(config.digest())) continue;
                matches.add(event.getContractId());
            } catch (IOException malformed) {
                // A malformed candidate fails closed for itself, never for the whole scan.
            }
        }
        if (matches.size() > 1) throw new IOException("ambiguous active intake authorization; reconciliation required");
        return matches.isEmpty() ? java.util.Optional.empty() : java.util.Optional.of(matches.getFirst());
    }

    public java.util.Map<Long,java.time.Instant> sourceUpdates()throws IOException {
        var result=new java.util.HashMap<Long,java.time.Instant>();long bytes=0;int count=0;
        for(var event:rpc.active(SourceOpenerLedger.CREDENTIAL,"SourceObservationCredential",delegate,authorizedReadAs)){
            bytes+=event.getSerializedSize();if(++count>10000||bytes>20_000_000)throw new IOException("bounded vote catalogue unavailable");
            var observation=CanonicalSourceCredential.decode(event,opener).observation();
            if(result.put(observation.number(),observation.updatedAt())!=null)throw new IOException("duplicate vote catalogue source");
        }return java.util.Map.copyOf(result);
    }
    @Override public List<DelegatedVoteScanner.Topic> open() throws IOException {
        var authorization = authorization();
        if (authorization.isEmpty()) return List.of();
        var ledger = new DelegatedVoteLedger(opener, delegate, authorizedReadAs, "unused", "unused", rpc);
        var topics = new ArrayList<DelegatedVoteScanner.Topic>();
        var observedNow = rpc.now();
        for (var event : rpc.active(DelegatedVoteLedger.RULE, "AgendaProposal", delegate, authorizedReadAs)) {
            var args = event.getCreateArguments();
            try {
                if (!IntakeLedger.field(args, "opener").getParty().equals(opener)) continue;
                var closesAt = IntakeLedger.field(args, "closesAt");
                if (!closesAt.hasTimestamp()) continue;
                long micros = closesAt.getTimestamp();
                var deadline = java.time.Instant.ofEpochSecond(Math.floorDiv(micros, 1_000_000L),
                        Math.floorMod(micros, 1_000_000L) * 1000L);
                // Closed topics receive no casts. Daml re-checks closure inside the transaction.
                if (!observedNow.isBefore(deadline)) continue;
                topics.add(new DelegatedVoteScanner.Topic(event.getContractId(),
                        IntakeLedger.text(args, "roundId"), authorization.get(), ledger.subjectOf(args)));
            } catch (IOException malformed) {
                // One unreadable proposal must not starve the remaining open topics.
            }
        }
        return List.copyOf(topics);
    }
}
