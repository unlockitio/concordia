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
            if (!agenda.hasVariant() || !Set.of("Architecture", "Grant", "Milestone").contains(agenda.getVariant().getConstructor())) continue;
            boolean rules = agenda.getVariant().getConstructor().equals("Architecture");
            if (rules) validateRules(args);
            else if (!ServiceSourceSnapshot.validate(opener, agenda, value(args, "sourceSnapshot"), null)) continue;
            // `outcome` is the LAST declared field of AgendaExecution, so the Ledger API elides it
            // while the agenda is still undecided. An absent label is that None: skip this
            // candidate, exactly as an explicit None does, instead of aborting the whole scan.
            var outcome = optionalValue(args, "outcome");
            if (!outcome.getOptional().hasValue()) continue;
            var affirmative = outcome.getOptional().getValue();
            if (!affirmative.hasVariant() || !affirmative.getVariant().getConstructor().equals("AV_Bool")
                    || !affirmative.getVariant().getValue().hasBool() || !affirmative.getVariant().getValue().getBool()) continue;
            var snapshots = value(args, "snapshots");
            boolean milestone = agenda.getVariant().getConstructor().equals("Milestone");
            if (!snapshots.hasGenMap() || (!rules && !milestone && snapshots.getGenMap().getEntriesCount() != 0))
                throw new IOException("BLOCKED: unexpected source execution targets");
            var targets = rules ? ruleTargets(args)
                    : agenda.getVariant().getConstructor().equals("Milestone") ? parentTargets(args)
                    : ValueOuterClass.Value.newBuilder()
                    .setGenMap(ValueOuterClass.GenMap.getDefaultInstance()).build();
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
                    .addFields(IntakeLedger.f("targetCids", targets))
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

    private void validateRules(ValueOuterClass.Record args) throws IOException {
        var source = value(args, "sourceSnapshot");
        var draft = value(args, "agenda").getVariant().getValue().getRecord();
        long base = IntakeLedger.number(args, "baseVersion");
        if (!source.hasOptional() || source.getOptional().hasValue()
                || !IntakeLedger.text(draft, "ruleId").equals("architecture-review")
                || base != 1 || IntakeLedger.number(draft, "version") != 2)
            throw new IOException("BLOCKED: invalid rules execution");
        var snapshots = value(args, "snapshots");
        if (!snapshots.hasGenMap() || snapshots.getGenMap().getEntriesCount() != 1)
            throw new IOException("BLOCKED: rules registry snapshot required");
        var entry = snapshots.getGenMap().getEntries(0);
        if (!entry.getKey().hasRecord() || !entry.getValue().hasRecord()
                || !parties(entry.getKey().getRecord(), "authorities").equals(Set.of(opener))
                || !IntakeLedger.text(entry.getKey().getRecord(), "id").equals("babycdf-architecture-registry"))
            throw new IOException("BLOCKED: foreign rules registry key");
        // Snapshot declares state (1/2) then cid (2/2), BOTH Optional. This check requires
        // cid == None, so the Ledger API ALWAYS elides it here, and a strict read could never
        // succeed on a real rules execution. When the last K fields are Optional and None, all K
        // are elided; matching by label resolves each one independently.
        var state = optionalValue(entry.getValue().getRecord(), "state");
        var cid = optionalValue(entry.getValue().getRecord(), "cid");
        if (!state.hasOptional() || !state.getOptional().hasValue()
                || !state.getOptional().getValue().hasVariant()
                || !state.getOptional().getValue().getVariant().getConstructor().equals("AV_Int")
                || !state.getOptional().getValue().getVariant().getValue().hasInt64()
                || state.getOptional().getValue().getVariant().getValue().getInt64() != base
                || !cid.hasOptional() || cid.getOptional().hasValue())
            throw new IOException("BLOCKED: rules registry version pin mismatch");
    }

    private ValueOuterClass.Value parentTargets(ValueOuterClass.Record args) throws IOException {
        var snapshot = value(args, "sourceSnapshot").getOptional().getValue().getRecord();
        long parent = IntakeLedger.number(snapshot, "originalProposal");
        var parentPR = optionalValue(record(snapshot, "observation"), "parentPR");
        if (!parentPR.hasOptional() || !parentPR.getOptional().hasValue()
                || !parentPR.getOptional().getValue().hasInt64()
                || parentPR.getOptional().getValue().getInt64() != parent)
            throw new IOException("BLOCKED: milestone parent identity mismatch");
        var approvals = rpc.active("ApprovedGrantProposal").stream().filter(event -> {
            try {
                var fields = event.getCreateArguments();
                var parentSnapshot = value(fields, "sourceSnapshot").getRecord();
                return event.getSignatoriesList().equals(List.of(opener))
                        && party(fields, "opener").equals(opener)
                        && IntakeLedger.number(parentSnapshot, "originalProposal") == parent
                        && IntakeLedger.number(record(parentSnapshot, "observation"), "number") == parent
                        && ServiceSourceSnapshot.validate(opener, ValueOuterClass.Value.newBuilder().setVariant(
                                ValueOuterClass.Variant.newBuilder().setConstructor("Grant")
                                        .setValue(value(fields, "proposal"))).build(),
                                ValueOuterClass.Value.newBuilder().setOptional(ValueOuterClass.Optional.newBuilder()
                                        .setValue(value(fields, "sourceSnapshot"))).build(), null);
            } catch (IOException malformed) { return false; }
        }).toList();
        if (approvals.size() != 1) throw new IOException("BLOCKED: approved grant parent missing or ambiguous");
        String keyId = "babycdf-approved-grant:https://github.com/" + SourceCatalogueCodec.REPOSITORY
                + "/pull/" + parent;
        var snapshots = value(args, "snapshots");
        if (!snapshots.hasGenMap() || snapshots.getGenMap().getEntriesCount() != 1)
            throw new IOException("BLOCKED: approved parent snapshot required");
        var entry = snapshots.getGenMap().getEntries(0);
        if (!entry.getKey().hasRecord()
                || !parties(entry.getKey().getRecord(), "authorities").equals(Set.of(opener))
                || !IntakeLedger.text(entry.getKey().getRecord(), "id").equals(keyId)
                || !entry.getValue().hasRecord())
            throw new IOException("BLOCKED: approved parent snapshot key mismatch");
        var state = optionalValue(entry.getValue().getRecord(), "state");
        var pinnedCid = optionalValue(entry.getValue().getRecord(), "cid");
        if (!state.hasOptional() || !state.getOptional().hasValue()
                || !state.getOptional().getValue().hasVariant()
                || !state.getOptional().getValue().getVariant().getConstructor().equals("AV_Int")
                || !state.getOptional().getValue().getVariant().getValue().hasInt64()
                || state.getOptional().getValue().getVariant().getValue().getInt64() != parent
                || !pinnedCid.hasOptional() || pinnedCid.getOptional().hasValue())
            throw new IOException("BLOCKED: approved parent snapshot state mismatch");
        return ValueOuterClass.Value.newBuilder().setGenMap(ValueOuterClass.GenMap.newBuilder().addEntries(
                ValueOuterClass.GenMap.Entry.newBuilder().setKey(entry.getKey())
                        .setValue(cid(approvals.getFirst().getContractId())))).build();
    }

    private ValueOuterClass.Value ruleTargets(ValueOuterClass.Record args) throws IOException {
        validateRules(args);
        var registries = rpc.active("RuleRegistry");
        if (registries.size() != 1) throw new IOException("BLOCKED: rules registry missing or ambiguous");
        var registry = registries.getFirst();
        var fields = registry.getCreateArguments();
        if (!registry.getSignatoriesList().equals(List.of(opener)) || !party(fields, "opener").equals(opener)
                || !value(fields, "members").equals(value(args, "members"))
                || IntakeLedger.number(fields, "version") != IntakeLedger.number(args, "baseVersion"))
            throw new IOException("BLOCKED: stale or foreign rules registry");
        var key = value(args, "snapshots").getGenMap().getEntries(0).getKey();
        return ValueOuterClass.Value.newBuilder().setGenMap(ValueOuterClass.GenMap.newBuilder().addEntries(
                ValueOuterClass.GenMap.Entry.newBuilder().setKey(key).setValue(cid(registry.getContractId())))).build();
    }

    private List<TransactionOuterClass.Transaction> history(Executor.Candidate candidate) throws IOException {
        String cid = candidate.executableCid();
        var governorTemplate = IntakeLedger.id(impl, ServiceLedgerRpc.RULE, "AgendaGovernor");
        return rpc.history(ServiceOperationJournal.executeIdentity(cid, opener), 0, tx -> tx.getEventsList().stream().anyMatch(event -> {
            if (event.hasCreated()) return event.getCreated().getContractId().equals(cid);
            if (!event.hasExercised()) return false;
            var exercised = event.getExercised();
            if (exercised.getContractId().equals(cid) && exercised.getChoice().equals("Executable_Execute")) return true;
            if (!exercised.getChoice().equals("ResolveAgenda") || !exercised.getContractId().equals(governor)
                    || !exercised.getTemplateId().equals(governorTemplate)) return false;
            if (!exercised.getActingPartiesList().equals(List.of(opener)) || !exercised.hasExerciseResult()
                    || !exercised.getExerciseResult().hasRecord()) return true;
            try {
                var returned = value(exercised.getExerciseResult().getRecord(), "executions");
                return !returned.hasList() || returned.getList().getElementsList().stream()
                        .anyMatch(v -> v.hasContractId() && v.getContractId().equals(cid));
            } catch (IOException malformed) { return true; }
        }));
    }

    private Executor.Execution reconcileRules(Executor.Candidate candidate, ValueOuterClass.Record args) throws IOException {
        validateRules(args);
        Executor.Execution found = null;
        for (var tx : history(candidate)) for (var event : tx.getEventsList()) {
            if (!event.hasExercised()) continue;
            var exercised = event.getExercised();
            if (!exercised.getContractId().equals(candidate.executableCid())
                    || !exercised.getChoice().equals("Executable_Execute")) continue;
            if (found != null || !exercised.getConsuming() || !exercised.getActingPartiesList().equals(List.of(opener))
                    || !exercised.hasExerciseResult() || !exercised.getExerciseResult().hasRecord())
                throw new IOException("BLOCKED: rules execution result unavailable or ambiguous");
            var returned = value(exercised.getExerciseResult().getRecord(), "created");
            if (!returned.hasList() || returned.getList().getElementsCount() != 2
                    || returned.getList().getElementsList().stream().anyMatch(v -> !v.hasContractId()))
                throw new IOException("BLOCKED: expected returned registry and effective rule");
            var ids = returned.getList().getElementsList().stream().map(ValueOuterClass.Value::getContractId).toList();
            for (int i = 0; i < 2; i++) {
                String id = ids.get(i), type = i == 0 ? "RuleRegistry" : "EffectiveRule";
                var created = tx.getEventsList().stream().filter(e -> e.hasCreated() && e.getCreated().getContractId().equals(id)).toList();
                if (created.size() != 1 || !created.getFirst().getCreated().getTemplateId().equals(IntakeLedger.id(impl, ServiceLedgerRpc.RULE, type))
                        || !created.getFirst().getCreated().getSignatoriesList().equals(List.of(opener)))
                    throw new IOException("BLOCKED: returned rules effect creation unavailable");
                var effect = created.getFirst().getCreated().getCreateArguments();
                if (!party(effect, "opener").equals(opener) || !value(effect, "members").equals(value(args, "members"))
                        || (i == 0 ? IntakeLedger.number(effect, "version") != 2
                        : !value(effect, "draft").equals(value(args, "agenda").getVariant().getValue())))
                    throw new IOException("BLOCKED: returned rules effects mismatch");
            }
            found = new Executor.Execution(ids, tx.getUpdateId() + ":" + tx.getOffset() + ":"
                    + Base64.getEncoder().encodeToString(exercised.toByteArray()));
        }
        return found;
    }

    private EventOuterClass.CreatedEvent snapshot(Executor.Candidate candidate) throws IOException {
        var active = candidates.get(candidate.executableCid());
        if (active != null) return active;
        EventOuterClass.CreatedEvent found = null;
        for (var tx : history(candidate)) for (var event : tx.getEventsList()) {
            if (!event.hasCreated() || !event.getCreated().getContractId().equals(candidate.executableCid())) continue;
            if (found != null) throw new IOException("BLOCKED: ambiguous historical execution");
            found = event.getCreated();
        }
        if (found == null || !found.getTemplateId().equals(IntakeLedger.id(impl, ServiceLedgerRpc.RULE, "AgendaExecution"))
                || !found.getSignatoriesList().equals(List.of(opener))
                || !party(found.getCreateArguments(), "opener").equals(opener))
            throw new IOException("BLOCKED: historical execution snapshot unavailable");
        if (value(found.getCreateArguments(), "agenda").getVariant().getConstructor().equals("Architecture"))
            validateRules(found.getCreateArguments());
        else if (!ServiceSourceSnapshot.validate(opener, value(found.getCreateArguments(), "agenda"),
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
        for (var tx : history(candidate)) for (var event : tx.getEventsList()) {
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

    @Override public String effect(Executor.Candidate candidate, Executor.Execution execution) throws IOException {
        var event = candidates.get(candidate.executableCid());
        if (event == null) throw new IOException("BLOCKED: execution effect unavailable");
        return switch (value(event.getCreateArguments(), "agenda").getVariant().getConstructor()) {
            case "Architecture" -> "rule v2 activated";
            case "Grant" -> "ApprovedGrantProposal";
            case "Milestone" -> "ApprovedMilestone";
            default -> throw new IOException("BLOCKED: unknown execution effect");
        };
    }
    @Override public void submit(Executor.Candidate candidate) throws IOException { rpc.submit(candidate.command()); }

    @Override public Executor.Execution reconcile(Executor.Candidate candidate) throws IOException {
        var active = snapshot(candidate);
        var args = active.getCreateArguments();
        if (value(args, "agenda").getVariant().getConstructor().equals("Architecture"))
            return reconcileRules(candidate, args);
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
        for (var tx : history(candidate)) for (var event : tx.getEventsList()) {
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
