// SPDX-License-Identifier: Apache-2.0
package org.concordia.babycdf;

import com.daml.ledger.api.v2.*;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * Records already-classified historical decisions through the existing opener-only service
 * transport. It adds no authority: every submission goes through {@link ServiceLedgerRpc#submit},
 * which accepts {@code actAs=[opener]} and an empty {@code readAs} and nothing else.
 *
 * <p>{@code RecordHistoricalDecision} is controlled by {@code authorizedDelegate}. This adapter is
 * therefore usable only where the authorization's delegate IS the opener, which the Daml template
 * permits (its ensure clause constrains only the validity window) and which the existing
 * production-shaped test already exercises. A distinct delegate party is refused with a reason
 * instead of being emulated: submitting as someone else would need authority this service does not
 * have, and claiming it would be a false capability.
 *
 * <p>Replay is reconciled against durable ledger state, never against a local assumption. An
 * attestation already recorded for the same (opener, repo, number) key is returned as-is when its
 * evidence matches; a key collision carrying different evidence is an explicit conflict. The Daml
 * key gives per-key uniqueness, which is the only concurrency guarantee claimed here: two
 * concurrent writers for DIFFERENT keys are not serialized by anything in this class.
 */
final class HistoricalDecisionLedger {
    static final String ATTESTATION = "HistoricalDecisionAttestation";
    static final String AUTHORIZATION = "ActiveHistoricalDeciderAuthorization";
    static final String HISTORICAL_MODULE = "Cap.Examples.BabyCdf.HistoricalDecider";

    /** Why one proposal produced no new attestation. Never an exception that ends the batch. */
    record Skip(long number, String reason) { }
    /** Attestation contract id plus whether this run created it. */
    record Recorded(long number, String contractId, boolean created) { }
    record Outcome(List<Recorded> recorded, List<Skip> skipped) {
        Outcome { recorded = List.copyOf(recorded); skipped = List.copyOf(skipped); }
    }

    private final ServiceLedgerRpc rpc;
    private final String user, opener, impl, authorizationCid, authorizedDelegate;
    private final Set<String> members;

    HistoricalDecisionLedger(ServiceLedgerRpc rpc, String user, String opener, String impl, String authorizationCid,
            String authorizedDelegate, Set<String> members) {
        if (rpc == null || user == null || user.isBlank()
                || opener == null || opener.isBlank() || impl == null || !impl.matches("[0-9a-f]{64}")
                || authorizationCid == null || authorizationCid.isBlank()
                || authorizedDelegate == null || authorizedDelegate.isBlank() || members == null || members.isEmpty())
            throw new IllegalArgumentException("BLOCKED: explicit historical decision binding required");
        this.rpc = rpc; this.user = user; this.opener = opener; this.impl = impl;
        this.authorizationCid = authorizationCid; this.authorizedDelegate = authorizedDelegate;
        this.members = Set.copyOf(members);
    }

    /**
     * Records every supplied evidence item, one independent decision per proposal. A reasoned skip
     * never aborts the remaining items; only a transport or authority failure propagates.
     */
    Outcome record(List<HistoricalDecisionEvidence> evidence) throws IOException {
        if (evidence == null) throw new IOException("BLOCKED: historical evidence batch required");
        if (evidence.size() > 10000) throw new IOException("BLOCKED: historical evidence bound exceeded");
        var recorded = new ArrayList<Recorded>();
        var skipped = new ArrayList<Skip>();
        for (var item : evidence) {
            try {
                var existing = existing(item);
                if (existing != null) { recorded.add(new Recorded(item.number(), existing, false)); continue; }
                // Authority is checked before any submission so an unsupported binding is a
                // reasoned refusal, not a rejected command.
                if (!authorizedDelegate.equals(opener)) {
                    skipped.add(new Skip(item.number(), "distinct_delegate_unsupported"));
                    continue;
                }
                rpc.submit(command(item));
                var created = existing(item);
                if (created == null)
                    throw new IOException("BLOCKED: historical attestation lacks created-contract proof; no replay");
                recorded.add(new Recorded(item.number(), created, true));
            } catch (HistoricalConflict conflict) {
                skipped.add(new Skip(item.number(), conflict.reason));
            }
        }
        return new Outcome(recorded, skipped);
    }

    /** Explicit key conflict: the same attestation key already carries different evidence. */
    static final class HistoricalConflict extends IOException {
        private static final long serialVersionUID = 1L;
        final String reason;
        HistoricalConflict(String reason) { super("BLOCKED: " + reason); this.reason = reason; }
    }

    /**
     * Durable lookup of the attestation for this evidence's key. Returns its contract id when the
     * recorded evidence matches field for field, null when the key is absent, and raises an
     * explicit conflict when the key exists with different content. A matching key alone is never
     * treated as sufficient.
     */
    private String existing(HistoricalDecisionEvidence expected) throws IOException {
        String found = null;
        for (var event : rpc.active(HISTORICAL_MODULE, ATTESTATION)) {
            var arguments = event.getCreateArguments();
            var record = ServiceLedgerValues.record(arguments, "evidence");
            if (!IntakeLedger.text(record, "repo").equals(expected.repo())
                    || IntakeLedger.number(record, "number") != expected.number()) continue;
            if (found != null) throw new HistoricalConflict("ambiguous_existing_attestation");
            var observed = decode(record);
            if (!observed.equals(expected)) throw new HistoricalConflict("existing_attestation_evidence_mismatch");
            if (!ServiceLedgerValues.party(arguments, "opener").equals(opener)
                    || !ServiceLedgerValues.parties(arguments, "members").equals(members))
                throw new HistoricalConflict("existing_attestation_authority_mismatch");
            found = event.getContractId();
        }
        return found;
    }

    /** Reads a ledger evidence record back into its Java mirror, digest included. */
    static HistoricalDecisionEvidence decode(ValueOuterClass.Record record) throws IOException {
        var outcome = ServiceLedgerValues.value(record, "outcome");
        if (!outcome.hasEnum()) throw new IOException("BLOCKED: malformed historical outcome");
        HistoricalDecisionEvidence.Outcome decoded = switch (outcome.getEnum().getConstructor()) {
            case "DecidedMerged" -> HistoricalDecisionEvidence.Outcome.DECIDED_MERGED;
            case "DecidedClosedUnmerged" -> HistoricalDecisionEvidence.Outcome.DECIDED_CLOSED_UNMERGED;
            default -> throw new IOException("BLOCKED: unknown historical outcome");
        };
        try {
            return new HistoricalDecisionEvidence(IntakeLedger.text(record, "repo"),
                    IntakeLedger.number(record, "number"), decoded,
                    ServiceLedgerValues.time(record, "decidedAt"),
                    IntakeLedger.number(record, "deciderGithubId"),
                    IntakeLedger.number(record, "githubEventId"),
                    IntakeLedger.text(record, "mergeCommitSha"),
                    IntakeLedger.text(record, "sourceFingerprint"),
                    IntakeLedger.text(record, "decisionDigest"));
        } catch (IllegalArgumentException invalid) {
            throw new IOException("BLOCKED: invalid recorded historical evidence");
        }
    }

    /** Canonical choice wire form; the digest is recomputed from the other fields, never trusted. */
    byte[] command(HistoricalDecisionEvidence evidence) throws IOException {
        if (!evidence.decisionDigest().equals(HistoricalDecisionCanonical.decisionDigestOf(evidence.repo(),
                evidence.number(), evidence.outcome(), evidence.decidedAt(), evidence.deciderGithubId(),
                evidence.githubEventId(), evidence.mergeCommitSha(), evidence.sourceFingerprint())))
            throw new IOException("BLOCKED: historical evidence digest mismatch");
        var argument = ValueOuterClass.Record.newBuilder()
                .addFields(IntakeLedger.f("members", partySet(members)))
                .addFields(IntakeLedger.f("evidence", ServiceLedgerValues.recordValue(encode(evidence))));
        var exercise = CommandsOuterClass.ExerciseCommand.newBuilder()
                .setTemplateId(IntakeLedger.id(impl, HISTORICAL_MODULE, AUTHORIZATION))
                .setContractId(authorizationCid).setChoice("RecordHistoricalDecision")
                .setChoiceArgument(ServiceLedgerValues.recordValue(argument));
        return CommandServiceOuterClass.SubmitAndWaitRequest.newBuilder()
                .setCommands(CommandsOuterClass.Commands.newBuilder().setUserId(user).addActAs(opener)
                        .setCommandId(identity(evidence))
                        .addCommands(CommandsOuterClass.Command.newBuilder().setExercise(exercise)))
                .build().toByteArray();
    }

    /** Declared field order of the Daml record, so the wire form is byte-stable. */
    private static ValueOuterClass.Record.Builder encode(HistoricalDecisionEvidence evidence) {
        return ValueOuterClass.Record.newBuilder()
                .addFields(IntakeLedger.f("repo", IntakeLedger.txt(evidence.repo())))
                .addFields(IntakeLedger.f("number", int64(evidence.number())))
                .addFields(IntakeLedger.f("outcome", ValueOuterClass.Value.newBuilder().setEnum(
                        ValueOuterClass.Enum.newBuilder().setConstructor(
                                evidence.outcome() == HistoricalDecisionEvidence.Outcome.DECIDED_MERGED
                                        ? "DecidedMerged" : "DecidedClosedUnmerged")).build()))
                .addFields(IntakeLedger.f("decidedAt", timestamp(evidence.decidedAt())))
                .addFields(IntakeLedger.f("deciderGithubId", int64(evidence.deciderGithubId())))
                .addFields(IntakeLedger.f("githubEventId", int64(evidence.githubEventId())))
                .addFields(IntakeLedger.f("mergeCommitSha", IntakeLedger.txt(evidence.mergeCommitSha())))
                .addFields(IntakeLedger.f("sourceFingerprint", IntakeLedger.txt(evidence.sourceFingerprint())))
                .addFields(IntakeLedger.f("decisionDigest", IntakeLedger.txt(evidence.decisionDigest())));
    }

    /** {@code DA.Set.Set Party}: a record whose {@code map} is a GenMap from party to unit. */
    private static ValueOuterClass.Value partySet(Set<String> parties) {
        var map = ValueOuterClass.GenMap.newBuilder();
        parties.stream().sorted().forEach(party -> map.addEntries(ValueOuterClass.GenMap.Entry.newBuilder()
                .setKey(ValueOuterClass.Value.newBuilder().setParty(party))
                .setValue(ValueOuterClass.Value.newBuilder()
                        .setUnit(com.google.protobuf.Empty.getDefaultInstance()))));
        return ServiceLedgerValues.recordValue(ValueOuterClass.Record.newBuilder()
                .addFields(IntakeLedger.f("map", ValueOuterClass.Value.newBuilder().setGenMap(map).build())));
    }

    private static ValueOuterClass.Value int64(long value) {
        return ValueOuterClass.Value.newBuilder().setInt64(value).build();
    }

    private static ValueOuterClass.Value timestamp(java.time.Instant instant) {
        return ValueOuterClass.Value.newBuilder().setTimestamp(Math.addExact(
                Math.multiplyExact(instant.getEpochSecond(), 1_000_000L), instant.getNano() / 1000)).build();
    }

    /** Deterministic per-key command identity; uniqueness itself is the Daml attestation key. */
    static String identity(HistoricalDecisionEvidence evidence) {
        return "babycdf-historical-decision-v1-" + SourceObservation.hash(
                "historical-decision/v1:" + evidence.repo() + ":" + evidence.number() + ":"
                        + evidence.decisionDigest());
    }
}
