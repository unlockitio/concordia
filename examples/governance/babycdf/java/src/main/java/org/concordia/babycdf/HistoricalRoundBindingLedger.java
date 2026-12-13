// SPDX-License-Identifier: Apache-2.0
package org.concordia.babycdf;

import com.daml.ledger.api.v2.*;
import java.io.IOException;
import java.util.List;
import java.util.Set;

/**
 * Creates or reuses the per-round {@code HistoricalRoundBinding} that the Daml opening gate reads.
 *
 * <p>The binding is keyed by {@code (opener, roundId)}, exactly as the template declares, and is
 * NEVER keyed by an evidence manifest: the round identity is the key, so one round has at most one
 * binding. The template is opener-signed, so this adapter submits as the opener and creates nothing
 * else.
 *
 * <p>Reuse is decided against durable ledger state, never a local assumption. An existing binding
 * carrying the SAME identity is reused as-is and no second create is submitted; an existing binding
 * carrying a DIFFERENT identity is an explicit conflict that blocks, because silently adopting it
 * would open a round under an identity nobody supplied. A lost acknowledgement is reconciled by
 * re-querying the committed binding for this exact round and verifying its identity, so no blind
 * resubmission ever happens.
 *
 * <p>Uniqueness per key is the Daml key's guarantee and the only concurrency property claimed here.
 * Two concurrent writers for DIFFERENT rounds are not serialized by anything in this class.
 */
final class HistoricalRoundBindingLedger {

    static final String RULE = "Cap.Examples.BabyCdf.RuleVote";
    static final String BINDING = "HistoricalRoundBinding";

    /** Whether this call created the binding, or found an identical one already committed. */
    record Bound(String contractId, boolean created) { }

    /** An existing binding for this round pins a different decider identity. */
    static final class BindingConflict extends IOException {
        private static final long serialVersionUID = 1L;
        BindingConflict(String reason) { super("BLOCKED: " + reason); }
    }

    private final SourceOpenerLedger.Rpc rpc;
    private final String party, impl, user;
    private final HistoricalOpeningConfig identity;

    HistoricalRoundBindingLedger(SourceOpenerLedger.Rpc rpc, String party, String impl, String user,
            HistoricalOpeningConfig identity) {
        if (rpc == null || party == null || party.isBlank() || impl == null || !impl.matches("[0-9a-f]{64}")
                || identity == null)
            throw new IllegalArgumentException("BLOCKED: explicit historical binding configuration required");
        this.rpc = rpc; this.party = party; this.impl = impl; this.user = user; this.identity = identity;
    }

    /**
     * Ensures a binding exists for this round and returns it. Submits at most one create: an exact
     * existing binding short-circuits before any submission.
     */
    Bound ensure(String roundId, Set<String> members) throws IOException {
        if (roundId == null || roundId.isBlank()) throw new IOException("BLOCKED: historical round id required");
        identity.requireDisjoint(party, members);
        var existing = existing(roundId);
        if (existing != null) return new Bound(existing, false);
        var request = command(roundId);
        rpc.submit(request);
        // Reconciled against committed state, not against the submission result.
        var created = existing(roundId);
        if (created == null)
            throw new IOException("BLOCKED: historical binding lacks created-contract proof; no resubmission");
        return new Bound(created, true);
    }

    /**
     * The committed binding for this round, or null when absent. An identity mismatch raises a
     * terminal conflict rather than returning a contract this round must not be opened under.
     */
    String existing(String roundId) throws IOException {
        String found = null;
        for (var event : rpc.active(RULE, BINDING)) {
            var arguments = event.getCreateArguments();
            if (!IntakeLedger.text(arguments, "roundId").equals(roundId)) continue;
            if (!IntakeLedger.field(arguments, "opener").getParty().equals(party))
                throw new BindingConflict("foreign historical binding opener");
            if (found != null) throw new BindingConflict("ambiguous_existing_historical_binding");
            var recorded = ServiceLedgerValues.record(arguments, "deciderIdentity");
            if (!IntakeLedger.field(recorded, "deciderParty").getParty().equals(identity.deciderParty())
                    || IntakeLedger.number(recorded, "deciderGithubId") != identity.deciderGithubId()
                    || !IntakeLedger.field(recorded, "credentialCid").getContractId()
                            .equals(identity.credentialCid()))
                throw new BindingConflict("existing_historical_binding_identity_mismatch");
            found = event.getContractId();
        }
        return found;
    }

    /** Canonical create command for the opener-signed binding; field order follows the template. */
    CommandServiceOuterClass.SubmitAndWaitRequest command(String roundId) {
        var recorded = ValueOuterClass.Record.newBuilder()
                .addFields(IntakeLedger.f("deciderParty",
                        ValueOuterClass.Value.newBuilder().setParty(identity.deciderParty()).build()))
                .addFields(IntakeLedger.f("deciderGithubId",
                        ValueOuterClass.Value.newBuilder().setInt64(identity.deciderGithubId()).build()))
                .addFields(IntakeLedger.f("credentialCid",
                        ValueOuterClass.Value.newBuilder().setContractId(identity.credentialCid()).build()));
        var arguments = ValueOuterClass.Record.newBuilder()
                .addFields(IntakeLedger.f("opener", ValueOuterClass.Value.newBuilder().setParty(party).build()))
                .addFields(IntakeLedger.f("roundId", IntakeLedger.txt(roundId)))
                .addFields(IntakeLedger.f("deciderIdentity", ServiceLedgerValues.recordValue(recorded)));
        var create = CommandsOuterClass.CreateCommand.newBuilder()
                .setTemplateId(IntakeLedger.id(impl, RULE, BINDING))
                .setCreateArguments(arguments);
        var commands = CommandsOuterClass.Commands.newBuilder().addActAs(party)
                .setCommandId("babycdf-historical-binding-v1-"
                        + SourceObservation.hash("historical-round-binding/v1:" + party + ":" + roundId))
                .addCommands(CommandsOuterClass.Command.newBuilder().setCreate(create));
        if (user != null && !user.isBlank()) commands.setUserId(user);
        return CommandServiceOuterClass.SubmitAndWaitRequest.newBuilder().setCommands(commands).build();
    }

    /** The identity this adapter binds, for callers that log or verify it. */
    HistoricalOpeningConfig identity() { return identity; }

    static List<String> fields() { return List.of("deciderParty", "deciderGithubId", "credentialCid"); }
}
