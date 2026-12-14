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
    public DelegatedVoteScanner.Topics knownCohort(CatalogueCohortManifest.Manifest manifest) {
        return knownSources(manifest.cohort().page(manifest.context().batchIndex(), manifest.context().batchSize()));
    }

    public DelegatedVoteScanner.Topics knownSources(List<CatalogueGenerationView.Source> members) {
        members = List.copyOf(members);
        if (members.size() > 50) throw new IllegalArgumentException("cohort source lookup exceeds 50");
        final var selectedMembers = members;
        return () -> {
            var authorization = authorization();
            if (authorization.isEmpty()) return List.of();
            var wanted = new java.util.HashMap<Long, CatalogueGenerationView.Source>();
            for (var member : selectedMembers) wanted.put(member.number(), member);
            var rounds = new java.util.HashSet<String>();
            int receiptCount = 0;
            long receiptBytes = 0;
            for (var event : rpc.active(DelegatedVoteLedger.RULE, "AgendaRoundReceipt", delegate, authorizedReadAs)) {
                receiptBytes += event.getSerializedSize();
                if (++receiptCount > 10000 || receiptBytes > 20000000)
                    throw new IOException("bounded cohort receipt index exceeded");
                var receipt = event.getCreateArguments();
                var optional = ServiceLedgerValues.optionalValue(receipt, "sourceSnapshot");
                if (!optional.getOptional().hasValue()) continue;
                var snapshot = optional.getOptional().getValue().getRecord();
                long number = IntakeLedger.number(ServiceLedgerValues.record(snapshot, "observation"), "number");
                var member = wanted.get(number);
                if (member == null) continue;
                if (!IntakeLedger.field(snapshot, "sourceCid").getContractId().equals(member.contractId())
                        || !IntakeLedger.text(snapshot, "fingerprint").equals(member.fingerprint())) continue;
                ServiceSourceSnapshot.validate(opener, ServiceLedgerValues.value(receipt, "agenda"),
                        optional, IntakeLedger.text(receipt, "roundId"));
                if (!rounds.add(IntakeLedger.text(receipt, "roundId")))
                    throw new IOException("duplicate cohort round receipt");
            }
            var decoder = new DelegatedVoteLedger(opener, delegate, authorizedReadAs, "unused", "unused", rpc);
            var result = new ArrayList<DelegatedVoteScanner.Topic>();
            for (var event : rpc.knownProposals(rounds, delegate, authorizedReadAs)) {
                var args = event.getCreateArguments();
                String round = IntakeLedger.text(args, "roundId");
                if (!rounds.contains(round)) throw new IOException("out-of-cohort proposal lookup");
                var closes = IntakeLedger.field(args, "closesAt");
                long micros = closes.getTimestamp();
                var deadline = java.time.Instant.ofEpochSecond(Math.floorDiv(micros, 1000000L), Math.floorMod(micros, 1000000L) * 1000L);
                if (rpc.now().isBefore(deadline)) result.add(new DelegatedVoteScanner.Topic(event.getContractId(), round,
                        authorization.get(), decoder.subjectOf(args)));
            }
            return List.copyOf(result);
        };
    }

    public DelegatedVoteScanner.Topics committedRounds() {
        return () -> {
            var authorization = authorization();
            if (authorization.isEmpty()) return List.of();
            var receipts = OpenRoundReceipts.linked(OpenRoundReceipts.validated(rpc.active(DelegatedVoteLedger.RULE,
                    "AgendaRoundReceipt", delegate, authorizedReadAs), opener, "BallotQuorumV1"),
                    rpc.active(DelegatedVoteLedger.RULE, "AgendaAction", delegate, authorizedReadAs));
            var decoder = new DelegatedVoteLedger(opener, delegate, authorizedReadAs, "unused", "unused", rpc);
            var result = new ArrayList<DelegatedVoteScanner.Topic>();
            var ambiguous = new java.util.HashSet<String>();
            var seen = new java.util.HashSet<String>();
            for (var event : rpc.active(DelegatedVoteLedger.RULE, "AgendaProposal", delegate, authorizedReadAs)) {
                String round = null;
                try {
                    var proposal = event.getCreateArguments();
                    round = IntakeLedger.text(proposal, "roundId");
                    if (!seen.add(round)) { ambiguous.add(round); continue; }
                    var receipt = receipts.get(round);
                    if (receipt == null || !IntakeLedger.field(proposal, "opener").getParty().equals(opener)
                            || !IntakeLedger.field(proposal, "actionCid").equals(IntakeLedger.field(receipt, "actionCid"))) continue;
                    var deadline = ServiceLedgerValues.time(proposal, "closesAt");
                    if (!rpc.now().isBefore(deadline)) continue;
                    var pinned = com.daml.ledger.api.v2.ValueOuterClass.Record.newBuilder(proposal)
                            .clearFields();
                    for (var field : proposal.getFieldsList())
                        if (!field.getLabel().equals("sourceSnapshot")) pinned.addFields(field);
                    pinned.addFields(IntakeLedger.f("sourceSnapshot", IntakeLedger.field(receipt, "sourceSnapshot")));
                    result.add(new DelegatedVoteScanner.Topic(event.getContractId(), round,
                            authorization.get(), decoder.subjectOf(pinned.build())));
                } catch (IOException | RuntimeException invalid) {
                    if (round != null) ambiguous.add(round);
                }
            }
            return result.stream().filter(topic -> !ambiguous.contains(topic.roundId())).toList();
        };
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
