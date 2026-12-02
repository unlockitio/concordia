// SPDX-License-Identifier: Apache-2.0
package org.concordia.babycdf;

import com.daml.ledger.api.v2.*;
import java.io.IOException;
import java.util.*;
import static org.concordia.babycdf.ServiceLedgerValues.*;

final class ExecutorLedger implements Executor.Transport {
    private final ServiceLedgerRpc rpc;
    private final String opener, impl, governor, user, executablePackage;
    private final Map<String, EventOuterClass.CreatedEvent> candidates = new HashMap<>();

    ExecutorLedger(ServiceLedgerRpc rpc, String opener, String impl, String governor, String user, String executablePackage) {
        this.rpc = rpc; this.opener = opener; this.impl = impl; this.governor = governor; this.user = user;
        if (!executablePackage.matches("[0-9a-f]{64}")) throw new IllegalArgumentException("deployed Executable package required");
        this.executablePackage = executablePackage;
    }

    @Override public List<Executor.Candidate> discover() throws IOException {
        var result = new ArrayList<Executor.Candidate>(); candidates.clear();
        for (var event : rpc.active("AgendaExecution")) {
            var args = event.getCreateArguments();
            var agenda = value(args, "agenda");
            if (!agenda.hasVariant() || !Set.of("Grant", "Milestone").contains(agenda.getVariant().getConstructor())) continue;
            if (!ServiceSourceSnapshot.validate(opener, agenda, value(args, "sourceSnapshot"), null)) continue;
            var outcome = value(args, "outcome");
            if (!outcome.hasOptional() || !outcome.getOptional().hasValue()) continue;
            var affirmative = outcome.getOptional().getValue();
            if (!affirmative.hasVariant() || !affirmative.getVariant().getConstructor().equals("AV_Bool")
                    || !affirmative.getVariant().getValue().hasBool() || !affirmative.getVariant().getValue().getBool()) continue;
            var snapshots = value(args, "snapshots");
            if (!snapshots.hasGenMap() || snapshots.getGenMap().getEntriesCount() != 0)
                throw new IOException("BLOCKED: unexpected source execution targets");
            var core = record(args, "core");
            if (!parties(core, "authorities").equals(Set.of(opener))) throw new IOException("BLOCKED: foreign execution authority");
            if (rpc.now().isBefore(time(core, "opensAt"))) continue;
            var expires = value(core, "expiresAt");
            if (!expires.hasOptional()) throw new IOException("BLOCKED: malformed execution expiry");
            if (expires.getOptional().hasValue()) {
                var stamp = expires.getOptional().getValue();
                if (!stamp.hasTimestamp()) throw new IOException("BLOCKED: malformed execution expiry");
                var expiry = java.time.Instant.ofEpochSecond(Math.floorDiv(stamp.getTimestamp(), 1_000_000L), Math.floorMod(stamp.getTimestamp(), 1_000_000L) * 1000);
                if (!rpc.now().isBefore(expiry)) continue;
            }
            var emptyValues = recordValue(ValueOuterClass.Record.newBuilder().addFields(IntakeLedger.f("values",
                    ValueOuterClass.Value.newBuilder().setTextMap(ValueOuterClass.TextMap.getDefaultInstance()).build())));
            var extra = recordValue(ValueOuterClass.Record.newBuilder().addFields(IntakeLedger.f("context", emptyValues))
                    .addFields(IntakeLedger.f("meta", emptyValues)));
            var actors = ValueOuterClass.Value.newBuilder().setList(ValueOuterClass.List.newBuilder()
                    .addElements(ValueOuterClass.Value.newBuilder().setParty(opener))).build();
            var argument = recordValue(ValueOuterClass.Record.newBuilder().addFields(IntakeLedger.f("actors", actors))
                    .addFields(IntakeLedger.f("targetCids", ValueOuterClass.Value.newBuilder().setGenMap(ValueOuterClass.GenMap.getDefaultInstance()).build()))
                    .addFields(IntakeLedger.f("extraArgs", extra)));
            var exercise = CommandsOuterClass.ExerciseCommand.newBuilder().setTemplateId(IntakeLedger.id(executablePackage,
                    "Cap.Governance.ExecutableV1", "Executable")).setContractId(event.getContractId())
                    .setChoice("Executable_Execute").setChoiceArgument(argument);
            var command = CommandServiceOuterClass.SubmitAndWaitRequest.newBuilder().setCommands(CommandsOuterClass.Commands.newBuilder()
                    .setUserId(user).addActAs(opener).setCommandId(ServiceOperationJournal.executeIdentity(event.getContractId(), opener))
                    .addCommands(CommandsOuterClass.Command.newBuilder().setExercise(exercise))).build();
            candidates.put(event.getContractId(), event);
            result.add(new Executor.Candidate(event.getContractId(), opener, command.toByteArray()));
        }
        return List.copyOf(result);
    }

    private EventOuterClass.CreatedEvent snapshot(Executor.Candidate candidate) throws IOException {
        var active = candidates.get(candidate.executableCid());
        if (active != null) return active;
        EventOuterClass.CreatedEvent found = null;
        for (var tx : rpc.history()) for (var event : tx.getEventsList()) {
            if (!event.hasCreated() || !event.getCreated().getContractId().equals(candidate.executableCid())) continue;
            if (found != null) throw new IOException("BLOCKED: ambiguous historical execution");
            found = event.getCreated();
        }
        if (found == null || !found.getTemplateId().equals(IntakeLedger.id(impl, ServiceLedgerRpc.RULE, "AgendaExecution"))
                || !found.getSignatoriesList().equals(List.of(opener))
                || !party(found.getCreateArguments(), "opener").equals(opener))
            throw new IOException("BLOCKED: historical execution snapshot unavailable");
        if (!ServiceSourceSnapshot.validate(opener, value(found.getCreateArguments(), "agenda"),
                value(found.getCreateArguments(), "sourceSnapshot"), null))
            throw new IOException("BLOCKED: historical execution has blocked pin");
        return found;
    }

    @Override public void verifyResolutionLineage(Executor.Candidate candidate) throws IOException {
        var commands = CommandServiceOuterClass.SubmitAndWaitRequest.parseFrom(candidate.command()).getCommands();
        if (!candidate.opener().equals(opener) || !commands.getActAsList().equals(List.of(opener))
                || commands.getReadAsCount() != 0 || !commands.getUserId().equals(user) || commands.getCommandsCount() != 1
                || !commands.getCommandId().equals(ServiceOperationJournal.executeIdentity(candidate.executableCid(), opener))
                || !commands.getCommands(0).hasExercise()
                || !commands.getCommands(0).getExercise().getContractId().equals(candidate.executableCid())
                || !commands.getCommands(0).getExercise().getChoice().equals("Executable_Execute"))
            throw new IOException("BLOCKED: persisted executor authority mismatch");
        var active = snapshot(candidate);
        int matches = 0;
        for (var tx : rpc.history()) for (var event : tx.getEventsList()) {
            if (!event.hasExercised()) continue;
            var exercised = event.getExercised();
            if (!exercised.getChoice().equals("ResolveAgenda") || !exercised.getContractId().equals(governor)
                    || !exercised.getTemplateId().equals(IntakeLedger.id(impl, ServiceLedgerRpc.RULE, "AgendaGovernor"))) continue;
            if (!exercised.getActingPartiesList().equals(List.of(opener)) || !exercised.hasExerciseResult()
                    || !exercised.getExerciseResult().hasRecord()) throw new IOException("BLOCKED: resolution result unavailable");
            var returned = value(exercised.getExerciseResult().getRecord(), "executions");
            if (!returned.hasList()) throw new IOException("BLOCKED: malformed returned execution list");
            boolean contains = returned.getList().getElementsList().stream().anyMatch(v -> v.hasContractId() && v.getContractId().equals(candidate.executableCid()));
            if (!contains) continue;
            var created = tx.getEventsList().stream().filter(e -> e.hasCreated() && e.getCreated().getContractId().equals(candidate.executableCid())).toList();
            if (created.size() != 1 || !created.getFirst().getCreated().getTemplateId().equals(IntakeLedger.id(impl, ServiceLedgerRpc.RULE, "AgendaExecution"))
                    || !created.getFirst().getCreated().getSignatoriesList().equals(List.of(opener))
                    || !created.getFirst().getCreated().getCreateArguments().equals(active.getCreateArguments()))
                throw new IOException("BLOCKED: returned execution creation mismatch");
            matches++;
        }
        if (matches != 1) throw new IOException("BLOCKED: missing, pruned or ambiguous ResolveAgenda lineage");
    }

    @Override public void submit(Executor.Candidate candidate) throws IOException { rpc.submit(candidate.command()); }

    @Override public Executor.Execution reconcile(Executor.Candidate candidate) throws IOException {
        var active = snapshot(candidate);
        var args = active.getCreateArguments();
        String approvalType = value(args, "agenda").getVariant().getConstructor().equals("Grant") ? "ApprovedGrantProposal" : "ApprovedMilestone";
        String subjectName = approvalType.equals("ApprovedGrantProposal") ? "proposal" : "milestone";
        var snapshot = value(args, "sourceSnapshot").getOptional().getValue();
        var subject = value(args, "agenda").getVariant().getValue();
        var approvals = rpc.active(approvalType).stream().filter(e -> {
            try {
                return value(e.getCreateArguments(), "sourceSnapshot").equals(snapshot)
                        && value(e.getCreateArguments(), subjectName).equals(subject)
                        && value(e.getCreateArguments(), "members").equals(value(args, "members"));
            } catch (IOException malformed) { return false; }
        }).toList();
        if (approvals.size() > 1) throw new IOException("BLOCKED: duplicate matching approvals");
        Executor.Execution found = null;
        for (var tx : rpc.history()) for (var event : tx.getEventsList()) {
            if (!event.hasExercised()) continue;
            var exercised = event.getExercised();
            if (!exercised.getContractId().equals(candidate.executableCid()) || !exercised.getChoice().equals("Executable_Execute")) continue;
            if (found != null || !exercised.getConsuming() || !exercised.getActingPartiesList().equals(List.of(opener))
                    || !exercised.hasExerciseResult() || !exercised.getExerciseResult().hasRecord())
                throw new IOException("BLOCKED: execution result unavailable or ambiguous");
            var returned = value(exercised.getExerciseResult().getRecord(), "created");
            if (!returned.hasList() || returned.getList().getElementsCount() != 1 || !returned.getList().getElements(0).hasContractId())
                throw new IOException("BLOCKED: expected exactly one returned approval");
            String cid = returned.getList().getElements(0).getContractId();
            var created = tx.getEventsList().stream().filter(e -> e.hasCreated() && e.getCreated().getContractId().equals(cid)).toList();
            if (created.size() != 1 || !created.getFirst().getCreated().getTemplateId().equals(IntakeLedger.id(impl, ServiceLedgerRpc.RULE, approvalType)))
                throw new IOException("BLOCKED: returned approval creation unavailable");
            var approval = created.getFirst().getCreated().getCreateArguments();
            if (!value(approval, "sourceSnapshot").equals(snapshot) || !value(approval, subjectName).equals(subject)
                    || !value(approval, "members").equals(value(args, "members"))
                    || !party(approval, "opener").equals(opener)
                    || !created.getFirst().getCreated().getSignatoriesList().equals(List.of(opener)))
                throw new IOException("BLOCKED: approval does not match executed source");
            found = new Executor.Execution(List.of(cid), tx.getUpdateId() + ":" + tx.getOffset() + ":"
                    + Base64.getEncoder().encodeToString(exercised.toByteArray()));
        }
        if (found == null && !approvals.isEmpty())
            return new Executor.Execution(List.of(approvals.getFirst().getContractId()), "existing matching approval:" + approvals.getFirst().getContractId());
        return found;
    }
}
