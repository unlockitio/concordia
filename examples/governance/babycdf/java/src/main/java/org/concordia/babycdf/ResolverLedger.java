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
            if (selected.size() != 5 || !voters.equals(members)) continue;
            selected.sort(String::compareTo);
            var ballotValues = ValueOuterClass.List.newBuilder();
            selected.forEach(cid -> ballotValues.addElements(cid(cid)));
            var argument = recordValue(ValueOuterClass.Record.newBuilder().addFields(IntakeLedger.f("proposalCid", cid(event.getContractId())))
                    .addFields(IntakeLedger.f("ballotCids", ValueOuterClass.Value.newBuilder().setList(ballotValues).build()))
                    .addFields(IntakeLedger.f("closure", ValueOuterClass.Value.newBuilder().setVariant(
                            ValueOuterClass.Variant.newBuilder().setConstructor("BallotClosure")
                                    .setValue(ValueOuterClass.Value.newBuilder().setUnit(com.google.protobuf.Empty.getDefaultInstance()))).build())));
            var exercise = CommandsOuterClass.ExerciseCommand.newBuilder().setTemplateId(IntakeLedger.id(impl, ServiceLedgerRpc.RULE, "AgendaGovernor"))
                    .setContractId(governor).setChoice("ResolveAgenda").setChoiceArgument(argument);
            var command = CommandServiceOuterClass.SubmitAndWaitRequest.newBuilder().setCommands(CommandsOuterClass.Commands.newBuilder()
                    .setUserId(user).addActAs(opener).setCommandId(ServiceOperationJournal.resolveIdentity(event.getContractId(), governor, opener))
                    .addCommands(CommandsOuterClass.Command.newBuilder().setExercise(exercise))).build();
            result.add(new Resolver.Candidate(event.getContractId(), governor, opener, yes, time(proposal, "closesAt"), command.toByteArray()));
        }
        return List.copyOf(result);
    }

    @Override public String roundId(Resolver.Candidate candidate) throws IOException {
        var proposals = rpc.active("AgendaProposal").stream().filter(e -> e.getContractId().equals(candidate.proposalCid())).toList();
        if (proposals.size() != 1) throw new IOException("BLOCKED: resolution round unavailable");
        return IntakeLedger.text(proposals.getFirst().getCreateArguments(), "roundId");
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
        for (var tx : rpc.history()) for (var event : tx.getEventsList()) {
            if (!event.hasExercised()) continue;
            var exercise = event.getExercised();
            if (!exercise.getContractId().equals(governor) || !exercise.getChoice().equals("ResolveAgenda")
                    || !exercise.getTemplateId().equals(expected.getTemplateId()) || !exercise.hasChoiceArgument()
                    || !exercise.getChoiceArgument().equals(expected.getChoiceArgument())) continue;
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
