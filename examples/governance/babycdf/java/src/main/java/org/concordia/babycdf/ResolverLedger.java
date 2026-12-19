// SPDX-License-Identifier: Apache-2.0
package org.concordia.babycdf;

import com.daml.ledger.api.v2.*;
import java.io.IOException;
import java.util.*;
import static org.concordia.babycdf.ServiceLedgerValues.*;

final class ResolverLedger implements Resolver.Transport {
    private final ServiceLedgerRpc rpc;
    private final String opener, impl, governor, user;

    ResolverLedger(ServiceLedgerRpc rpc, String opener, String impl, String governor, String user) {
        this.rpc = rpc; this.opener = opener; this.impl = impl; this.governor = governor; this.user = user;
    }

    @Override public List<Resolver.Candidate> discover() throws IOException {
        var governors = rpc.active("AgendaGovernor").stream().filter(e -> e.getContractId().equals(governor)).toList();
        if (governors.size() != 1) throw new IOException("BLOCKED: pinned governor missing or ambiguous");
        var authority = governors.getFirst().getCreateArguments();
        var members = parties(authority, "permanent");
        if (members.size() != 5) throw new IOException("BLOCKED: five primary members required");
        var actions = rpc.active("AgendaAction");
        var ballots = rpc.active("AgendaBallot");
        var result = new ArrayList<Resolver.Candidate>();
        for (var event : rpc.active("AgendaProposal")) {
            var proposal = event.getCreateArguments();
            String round = IntakeLedger.text(proposal, "roundId");
            String actionCid = contract(proposal, "actionCid");
            var matching = actions.stream().filter(a -> a.getContractId().equals(actionCid)).toList();
            if (matching.size() != 1) continue;
            var action = matching.getFirst().getCreateArguments();
            var agenda = value(action, "agenda");
            if (!agenda.hasVariant() || !Set.of("Architecture", "Grant", "Milestone").contains(agenda.getVariant().getConstructor())) continue;
            // `sourceSnapshot` is the LAST declared field of AgendaAction and is None for an
            // Architecture agenda, so the Ledger API elides it there. An absent label is that
            // None; reading it strictly aborted the Resolver on a valid rules round.
            if (agenda.getVariant().getConstructor().equals("Architecture")) {
                var source = optionalValue(action, "sourceSnapshot");
                if (source.getOptional().hasValue())
                    throw new IOException("BLOCKED: unexpected rules source snapshot");
            } else ServiceSourceSnapshot.validate(opener, agenda, optionalValue(action, "sourceSnapshot"), round);
            if (!optionalValue(action, "sourceSnapshot").equals(value(proposal, "sourceSnapshot"))
                    || !parties(proposal, "members").equals(members)
                    || !parties(action, "members").equals(members)
                    || !IntakeLedger.text(proposal, "consortiumId").equals(IntakeLedger.text(authority, "consortiumId")))
                throw new IOException("BLOCKED: proposal authority or snapshot mismatch");
            var rights = value(proposal, "primaryRights");
            if (!rights.hasGenMap() || rights.getGenMap().getEntriesCount() != 5) throw new IOException("BLOCKED: primary rights shape");
            var byOwner = new HashMap<String, ValueOuterClass.Value>();
            for (var entry : rights.getGenMap().getEntriesList()) {
                if (!entry.getKey().hasParty() || byOwner.put(entry.getKey().getParty(), entry.getValue()) != null)
                    throw new IOException("BLOCKED: duplicate primary right owner");
            }
            if (!byOwner.keySet().equals(members)) throw new IOException("BLOCKED: foreign primary right owner");
            var selected = new ArrayList<String>(); var voters = new HashSet<String>(); int yes = 0;
            for (var ballotEvent : ballots) {
                var ballot = ballotEvent.getCreateArguments();
                if (!IntakeLedger.text(ballot, "roundId").equals(round)) continue;
                String voter = party(ballot, "voter");
                if (!members.contains(voter) || !voters.add(voter)
                        || !contract(ballot, "actionCid").equals(actionCid)
                        || !value(ballot, "closesAt").equals(value(proposal, "closesAt"))
                        || !IntakeLedger.text(ballot, "consortiumId").equals(IntakeLedger.text(authority, "consortiumId"))
                        || !value(ballot, "right").equals(byOwner.get(voter)))
                    throw new IOException("BLOCKED: duplicate or foreign ballot");
                selected.add(ballotEvent.getContractId());
                var vote = value(ballot, "vote");
                if (vote.hasVariant() && vote.getVariant().getConstructor().equals("Voted")) {
                    var option = vote.getVariant().getValue();
                    if (!option.hasEnum() || !Set.of("Yes", "No").contains(option.getEnum().getConstructor()))
                        throw new IOException("BLOCKED: invalid primary vote");
                    if (option.getEnum().getConstructor().equals("Yes")) yes++;
                } else if (!vote.hasVariant() || !Set.of("Absent", "Abstained").contains(vote.getVariant().getConstructor()))
                    throw new IOException("BLOCKED: malformed primary vote");
            }
            // The closure follows the policy the ROUND WAS OPENED UNDER, read from the proposal
            // itself, which is the same value RuleVote.daml:867-868 checks the closure against.
            // It is never inferred from how many ballots happen to exist: opening a historical
            // round also creates five Absent ballots, so a ballot count proves nothing here.
            // An absent label is the pre-existing BallotQuorumV1 shape, so rounds written before
            // the policy field existed keep resolving exactly as they do today.
            String policy = policy(proposal);
            ValueOuterClass.Value closure;
            var ballotValues = ValueOuterClass.List.newBuilder();
            if (policy.equals("HistoricalDeciderV1")) {
                // A historical round carries NO ballots at all and never counts members. Missing
                // evidence stays None, which RuleVote.daml:544-546 resolves to Undecided without
                // execution; there is no fallback to counting the ballots.
                closure = ValueOuterClass.Value.newBuilder().setVariant(
                        ValueOuterClass.Variant.newBuilder().setConstructor("HistoricalClosure")
                                .setValue(recordValue(ValueOuterClass.Record.newBuilder().addFields(
                                        IntakeLedger.f("attestationCid", attestation(proposal, round))))))
                        .build();
            } else {
                if (selected.size() != 5 || !voters.equals(members)) continue;
                selected.sort(String::compareTo);
                selected.forEach(cid -> ballotValues.addElements(cid(cid)));
                closure = ValueOuterClass.Value.newBuilder().setVariant(
                        ValueOuterClass.Variant.newBuilder().setConstructor("BallotClosure")
                                .setValue(ValueOuterClass.Value.newBuilder().setUnit(com.google.protobuf.Empty.getDefaultInstance()))).build();
            }
            var argument = recordValue(ValueOuterClass.Record.newBuilder().addFields(IntakeLedger.f("proposalCid", cid(event.getContractId())))
                    .addFields(IntakeLedger.f("ballotCids", ValueOuterClass.Value.newBuilder().setList(ballotValues).build()))
                    .addFields(IntakeLedger.f("closure", closure)));
            var exercise = CommandsOuterClass.ExerciseCommand.newBuilder().setTemplateId(IntakeLedger.id(impl, ServiceLedgerRpc.RULE, "AgendaGovernor"))
                    .setContractId(governor).setChoice("ResolveAgenda").setChoiceArgument(argument);
            var command = CommandServiceOuterClass.SubmitAndWaitRequest.newBuilder().setCommands(CommandsOuterClass.Commands.newBuilder()
                    .setUserId(user).addActAs(opener).setCommandId(ServiceOperationJournal.resolveIdentity(event.getContractId(), governor, opener))
                    .addCommands(CommandsOuterClass.Command.newBuilder().setExercise(exercise))).build();
            result.add(new Resolver.Candidate(event.getContractId(), governor, opener, yes, time(proposal, "closesAt"), command.toByteArray()));
        }
        return List.copyOf(result);
    }

    /**
     * The pinned outcome policy of a round, read from its proposal. Nothing infers it from ballots
     * and nothing falls back to the other rule. A record that does not carry the label at all is
     * the pre-existing ballot-count shape; a label that is present must be a recognized enum.
     */
    private static String policy(ValueOuterClass.Record proposal) throws IOException {
        var fields = proposal.getFieldsList().stream()
                .filter(f -> f.getLabel().equals("policy")).toList();
        if (fields.isEmpty()) return "BallotQuorumV1";
        var pinned = value(proposal, "policy");
        if (!pinned.hasEnum() || !Set.of("BallotQuorumV1", "HistoricalDeciderV1")
                .contains(pinned.getEnum().getConstructor()))
            throw new IOException("BLOCKED: unknown pinned outcome policy");
        return pinned.getEnum().getConstructor();
    }

    /** The three opening-bound identity fields RuleVote.daml:564-568 compares, and nothing else. */
    record HistoricalIdentity(String deciderParty, long deciderGithubId, String credentialCid) { }

    /**
     * Reads the opening-bound decider identity from the round's own receipt, which is where
     * {@code historicalIdentity} is pinned. A missing receipt, an ambiguous receipt, an absent
     * identity or a malformed identity FAILS CLOSED: none of those are "no evidence", and silently
     * treating them as such would hide a broken round, while downgrading to a ballot closure would
     * contradict the pinned policy. Only a well-formed identity that simply does not match an
     * attestation leads to a withheld attestation.
     */
    private HistoricalIdentity historicalIdentity(String round) throws IOException {
        var receipts = rpc.active("AgendaRoundReceipt").stream()
                .filter(event -> {
                    try { return IntakeLedger.text(event.getCreateArguments(), "roundId").equals(round); }
                    catch (IOException malformed) { return false; }
                }).toList();
        if (receipts.size() != 1)
            throw new IOException("BLOCKED: historical round receipt missing or ambiguous");
        var receipt = receipts.getFirst().getCreateArguments();
        if (!party(receipt, "opener").equals(opener))
            throw new IOException("BLOCKED: foreign historical round receipt");
        // Declared Optional: an elided label is None, which for a historical round is a broken
        // round rather than a resolvable one.
        var pinned = ServiceLedgerValues.optionalValue(receipt, "historicalIdentity");
        if (!pinned.getOptional().hasValue() || !pinned.getOptional().getValue().hasRecord())
            throw new IOException("BLOCKED: historical round has no pinned decider identity");
        var identity = pinned.getOptional().getValue().getRecord();
        long githubId = IntakeLedger.number(identity, "deciderGithubId");
        if (githubId < 1) throw new IOException("BLOCKED: invalid pinned decider identity");
        return new HistoricalIdentity(party(identity, "deciderParty"), githubId,
                contract(identity, "credentialCid"));
    }

    /**
     * Selects the attestation for a historical round, as {@code Some cid} or {@code None}.
     *
     * <p>Binding is on the identity the round itself pinned: the repository and proposal number of
     * the round's own source snapshot, AND that snapshot's fingerprint. The fingerprint is the one
     * currently pinned on the round; an attestation recorded against a different (for example
     * later) source revision does not match and is therefore not supplied, which leaves the round
     * Undecided rather than resolving it on mismatched evidence. A current source revision and a
     * stale attestation are two separate facts, and this never papers over the difference.
     */
    private ValueOuterClass.Value attestation(ValueOuterClass.Record proposal, String round) throws IOException {
        var optional = value(proposal, "sourceSnapshot");
        if (!optional.hasOptional() || !optional.getOptional().hasValue()
                || !optional.getOptional().getValue().hasRecord())
            throw new IOException("BLOCKED: historical round without pinned source snapshot");
        var snapshot = optional.getOptional().getValue().getRecord();
        var observation = record(snapshot, "observation");
        long number = IntakeLedger.number(observation, "number");
        String fingerprint = IntakeLedger.text(snapshot, "fingerprint");
        // The opening-bound decider identity is pinned on the ROUND RECEIPT, not on the proposal,
        // and RuleVote.daml:562-568 aborts a historical resolution that has no pinned identity and
        // refuses an attestation whose deciderParty, deciderGithubId or credentialCid differ from
        // it. Reading the authoritative receipt here means a supplied attestation is one the ledger
        // will actually accept, instead of an intent that can only abort.
        var identity = historicalIdentity(round);
        String found = null;
        for (var event : rpc.active(HistoricalDecisionLedger.HISTORICAL_MODULE,
                HistoricalDecisionLedger.ATTESTATION)) {
            var arguments = event.getCreateArguments();
            var evidence = record(arguments, "evidence");
            if (!IntakeLedger.text(evidence, "repo").equals(SourceCatalogueCodec.REPOSITORY)
                    || IntakeLedger.number(evidence, "number") != number
                    || !IntakeLedger.text(evidence, "sourceFingerprint").equals(fingerprint)) continue;
            // Exactly the three opening-bound identity fields Daml compares. A non-matching
            // attestation is WITHHELD rather than refused, so the round stays Undecided instead of
            // carrying an intent that cannot resolve.
            if (!party(arguments, "deciderParty").equals(identity.deciderParty())
                    || IntakeLedger.number(evidence, "deciderGithubId") != identity.deciderGithubId()
                    || !contract(arguments, "credentialCid").equals(identity.credentialCid())) continue;
            // Reject a second candidate rather than choosing one: ambiguity is not evidence.
            if (found != null) throw new IOException("BLOCKED: ambiguous historical attestation");
            var decoded = HistoricalDecisionLedger.decode(evidence);
            if (!decoded.decisionDigest().equals(HistoricalDecisionCanonical.decisionDigestOf(decoded)))
                throw new IOException("BLOCKED: historical attestation digest mismatch");
            found = event.getContractId();
        }
        var value = ValueOuterClass.Optional.newBuilder();
        if (found != null) value.setValue(cid(found));
        return ValueOuterClass.Value.newBuilder().setOptional(value).build();
    }

    @Override public String roundId(Resolver.Candidate candidate) throws IOException {
        var proposals = rpc.active("AgendaProposal").stream().filter(e -> e.getContractId().equals(candidate.proposalCid())).toList();
        if (proposals.size() != 1) throw new IOException("BLOCKED: resolution round unavailable");
        return IntakeLedger.text(proposals.getFirst().getCreateArguments(), "roundId");
    }
    private static boolean sameProposal(ValueOuterClass.Value actual, ValueOuterClass.Value expected) {
        if (!actual.hasRecord() || !expected.hasRecord()) return false;
        try { return sameValue(value(actual.getRecord(), "proposalCid"), value(expected.getRecord(), "proposalCid")); }
        catch (IOException malformed) { return false; }
    }
    @Override public java.time.Instant now() { return rpc.now(); }
    @Override public void submit(Resolver.Candidate candidate) throws IOException { rpc.submit(candidate.command()); }
    @Override public Resolver.Resolution reconcile(Resolver.Candidate candidate) throws IOException {
        Resolver.Resolution found = null;
        var request = CommandServiceOuterClass.SubmitAndWaitRequest.parseFrom(candidate.command());
        var commands = request.getCommands();
        if (!candidate.opener().equals(opener) || !candidate.governorCid().equals(governor)
                || !commands.getActAsList().equals(List.of(opener)) || commands.getReadAsCount() != 0
                || !commands.getUserId().equals(user) || commands.getCommandsCount() != 1
                || !commands.getCommandId().equals(ServiceOperationJournal.resolveIdentity(candidate.proposalCid(), governor, opener)))
            throw new IOException("BLOCKED: persisted resolver authority mismatch");
        var expected = commands.getCommands(0).getExercise();
        var history = rpc.history(commands.getCommandId(), 0, tx -> tx.getEventsList().stream().anyMatch(event -> event.hasExercised()
                && event.getExercised().getContractId().equals(governor) && event.getExercised().getChoice().equals("ResolveAgenda")
                && event.getExercised().getTemplateId().equals(expected.getTemplateId()) && event.getExercised().hasChoiceArgument()
                && sameProposal(event.getExercised().getChoiceArgument(), expected.getChoiceArgument())));
        for (var tx : history) for (var event : tx.getEventsList()) {
            if (!event.hasExercised()) continue;
            var exercise = event.getExercised();
            if (!exercise.getContractId().equals(governor) || !exercise.getChoice().equals("ResolveAgenda")
                    || !exercise.getTemplateId().equals(expected.getTemplateId()) || !exercise.hasChoiceArgument()
                    || !sameValue(exercise.getChoiceArgument(), expected.getChoiceArgument())) continue;
            if (found != null || !exercise.getActingPartiesList().equals(List.of(opener)) || !exercise.hasExerciseResult()
                    || !exercise.getExerciseResult().hasRecord() || tx.getUpdateId().isBlank())
                throw new IOException("BLOCKED: ambiguous or incomplete resolution proof");
            var returned = exercise.getExerciseResult().getRecord();
            var ids = value(returned, "executions");
            if (!ids.hasList()) throw new IOException("BLOCKED: missing returned executables");
            var executions = new ArrayList<String>();
            for (var id : ids.getList().getElementsList()) {
                if (!id.hasContractId()) throw new IOException("BLOCKED: invalid returned executable");
                executions.add(id.getContractId());
            }
            var verdict = value(returned, "verdict");
            if (!verdict.hasVariant()) throw new IOException("BLOCKED: malformed resolution verdict");
            String outcome;
            switch (verdict.getVariant().getConstructor()) {
                case "Decided" -> {
                    var decision = verdict.getVariant().getValue();
                    if (!decision.hasEnum() || !Set.of("Yes", "No").contains(decision.getEnum().getConstructor()))
                        throw new IOException("BLOCKED: malformed decided vote");
                    outcome = "Decided" + decision.getEnum().getConstructor();
                }
                case "Undecided", "Lapsed" -> outcome = verdict.getVariant().getConstructor();
                default -> throw new IOException("BLOCKED: unknown resolution verdict");
            }
            if (!outcome.equals("DecidedYes") && !executions.isEmpty()) throw new IOException("BLOCKED: nonaffirmative execution result");
            if (executions.size() > 1 || new HashSet<>(executions).size() != executions.size())
                throw new IOException("BLOCKED: unexpected returned executable count");
            for (String cid : executions) {
                var creates = tx.getEventsList().stream().filter(e -> e.hasCreated() && e.getCreated().getContractId().equals(cid)).toList();
                if (creates.size() != 1 || !creates.getFirst().getCreated().getTemplateId().equals(IntakeLedger.id(impl, ServiceLedgerRpc.RULE, "AgendaExecution"))
                        || !creates.getFirst().getCreated().getSignatoriesList().equals(List.of(opener)))
                    throw new IOException("BLOCKED: returned executable creation unavailable");
            }
            found = new Resolver.Resolution(outcome, executions,
                    tx.getUpdateId() + ":" + tx.getOffset() + ":" + java.util.Base64.getEncoder().encodeToString(exercise.toByteArray()));
        }
        return found;
    }
}
