// SPDX-License-Identifier: Apache-2.0
package org.concordia.babycdf;

import com.daml.ledger.api.v2.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Path;
import java.time.Instant;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.concordia.babycdf.SourceCatalogueCodec.record;

class ServiceLifecycleTest {
    static final String PKG = "a".repeat(64), EXEC = "b".repeat(64), OPENER = "opener";
    static final List<String> MEMBERS = List.of("a", "b", "c", "d", "e");
    @TempDir Path root;
    static ValueOuterClass.Value text(String s) { return ValueOuterClass.Value.newBuilder().setText(s).build(); }
    static ValueOuterClass.Value party(String s) { return ValueOuterClass.Value.newBuilder().setParty(s).build(); }
    static ValueOuterClass.Value integer(long n) { return ValueOuterClass.Value.newBuilder().setInt64(n).build(); }
    static ValueOuterClass.Value variant(String name, ValueOuterClass.Value payload) {
        return ValueOuterClass.Value.newBuilder().setVariant(ValueOuterClass.Variant.newBuilder().setConstructor(name).setValue(payload)).build();
    }
    static ValueOuterClass.Value enumeration(String name) {
        return ValueOuterClass.Value.newBuilder().setEnum(ValueOuterClass.Enum.newBuilder().setConstructor(name)).build();
    }
    static ValueOuterClass.Value optional(ValueOuterClass.Value v) {
        var b = ValueOuterClass.Optional.newBuilder(); if (v != null) b.setValue(v);
        return ValueOuterClass.Value.newBuilder().setOptional(b).build();
    }
    static ValueOuterClass.Value list(ValueOuterClass.Value... values) {
        return ValueOuterClass.Value.newBuilder().setList(ValueOuterClass.List.newBuilder().addAllElements(List.of(values))).build();
    }
    static ValueOuterClass.Value time(Instant instant) {
        return ValueOuterClass.Value.newBuilder().setTimestamp(instant.getEpochSecond() * 1_000_000 + instant.getNano() / 1000).build();
    }
    static ValueOuterClass.Value emptyMap() { return ValueOuterClass.Value.newBuilder().setGenMap(ValueOuterClass.GenMap.getDefaultInstance()).build(); }
    static EventOuterClass.CreatedEvent created(String cid, String type, ValueOuterClass.Value args) {
        return EventOuterClass.CreatedEvent.newBuilder().setContractId(cid).setTemplateId(IntakeLedger.id(PKG, ServiceLedgerRpc.RULE, type))
                .setCreateArguments(args.getRecord()).addSignatories(OPENER).addWitnessParties(OPENER).build();
    }
    static class Ledger extends ServiceLedgerRpc {
        final Map<String,List<EventOuterClass.CreatedEvent>> acs = new HashMap<>();
        final List<TransactionOuterClass.Transaction> transactions = new ArrayList<>();
        Instant clock = Instant.parse("2026-01-03T00:00:00Z"), closes = clock.plusSeconds(60);
        ValueOuterClass.Value snapshot, agenda, members = PrimaryRightsFixtures.electorate(MEMBERS);
        int resolves, executes; boolean lostAck, pruned;
        Ledger(int yes, boolean blocked) throws Exception {
            super(OPENER, PKG);
            var source = SourceCatalogueCodecTest.sample();
            snapshot = record("sourceCid", ServiceLedgerValues.cid("source"), "opener", party(OPENER), "observation", SourceCatalogueCodec.observation(source),
                    "fingerprint", text(source.fingerprint()), "version", integer(1), "previousDigest", optional(null),
                    "evidenceDigest", text(source.bodySha256()), "pin", blocked ? variant("BlockedPin", record("reason", text("not pinned"))) :
                            variant("DeliveryPin", record("deliveryCommit", text("c".repeat(40)), "issueDigest", text(source.bodySha256()),
                                    "voteCommentId", integer(1), "voteCommentAt", time(clock))),
                    "roundId", text("round"), "originalProposal", integer(3), "previousRound", optional(null));
            agenda = variant("Milestone", record("kind", text("milestone"), "url", text(source.url()), "contentVersion", text(source.fingerprint())));
            var rights = ValueOuterClass.GenMap.newBuilder();
            var ballots = new ArrayList<EventOuterClass.CreatedEvent>();
            for (int i=0;i<5;i++) {
                var right = variant("RegisteredRight", ServiceLedgerValues.cid("right-"+i));
                rights.addEntries(ValueOuterClass.GenMap.Entry.newBuilder().setKey(party(MEMBERS.get(i))).setValue(right));
                ballots.add(created("ballot-"+i,"AgendaBallot",record("opener",party(OPENER),"voter",party(MEMBERS.get(i)),"roundId",text("round"),
                        "actionCid",ServiceLedgerValues.cid("action"),"closesAt",RoundAuthorityCodec.optional(time(closes)),"consortiumId",text("cdf"),"right",right,
                        "vote",i<yes?variant("Voted",enumeration("Yes")):variant("Absent",ValueOuterClass.Value.getDefaultInstance()))));
            }
            acs.put("AgendaGovernor",List.of(created("governor","AgendaGovernor",record("opener",party(OPENER),"consortiumId",text("cdf"),"permanent",members))));
            acs.put("AgendaAction",List.of(created("action","AgendaAction",record("opener",party(OPENER),"members",members,"agenda",agenda,"baseVersion",integer(0),"sourceSnapshot",optional(snapshot)))));
            acs.put("AgendaProposal",List.of(created("proposal","AgendaProposal",record("opener",party(OPENER),"members",members,"roundId",text("round"),"actionCid",ServiceLedgerValues.cid("action"),
                    "closesAt",RoundAuthorityCodec.optional(time(closes)),"sourceSnapshot",optional(snapshot),"consortiumId",text("cdf"),"primaryRights",ValueOuterClass.Value.newBuilder().setGenMap(rights).build(),RoundAuthorityCodec.FIELD,RoundAuthorityCodec.encode(RoundAuthorityCodec.LEDGER)))));
            acs.put("AgendaBallot",ballots);
            var parentObservation = IntakeLedger.field(snapshot.getRecord(), "observation").getRecord().toBuilder();
            for (int i=0;i<parentObservation.getFieldsCount();i++) {
                var field = parentObservation.getFields(i);
                switch (field.getLabel()) {
                    case "number" -> parentObservation.setFields(i,IntakeLedger.f("number",integer(3)));
                    case "kind" -> parentObservation.setFields(i,IntakeLedger.f("kind",enumeration("SourceProposal")));
                    case "sourceUrl" -> parentObservation.setFields(i,IntakeLedger.f("sourceUrl",text(
                            "https://github.com/" + SourceCatalogueCodec.REPOSITORY + "/pull/3")));
                    case "parentPR" -> parentObservation.setFields(i,IntakeLedger.f("parentPR",optional(null)));
                    default -> { }
                }
            }
            var parentValue = ValueOuterClass.Value.newBuilder().setRecord(parentObservation).build();
            String parentFingerprint = SourceCatalogueDigest.digest(parentObservation.build(),1,null);
            var parentSnapshot = record("sourceCid",ServiceLedgerValues.cid("parent-source"),"opener",party(OPENER),
                    "observation",parentValue,"fingerprint",text(parentFingerprint),"version",integer(1),
                    "previousDigest",optional(null),"evidenceDigest",text(source.bodySha256()),
                    "pin",variant("ProposalPin",record("headCommit",text("c".repeat(40)),"files",list(
                            record("path",text("proposal.md"),"blob",text("d".repeat(40)))))),
                    "roundId",text("parent-round"),"originalProposal",integer(3),"previousRound",optional(null));
            acs.put("ApprovedGrantProposal", List.of(created("parent-approval", "ApprovedGrantProposal",
                    record("opener",party(OPENER),"sourceSnapshot",parentSnapshot,"proposal",record("kind",text("proposal"),
                            "url",text("https://github.com/" + SourceCatalogueCodec.REPOSITORY + "/pull/3"),
                            "contentVersion",text(parentFingerprint))))));
        }
        ValueOuterClass.Value parentKey() {
            return record("authorities", PrimaryRightsFixtures.electorate(List.of(OPENER)), "id",
                    text("babycdf-approved-grant:https://github.com/" + SourceCatalogueCodec.REPOSITORY + "/pull/3"));
        }
        ValueOuterClass.Value parentSnapshots() {
            return ValueOuterClass.Value.newBuilder().setGenMap(ValueOuterClass.GenMap.newBuilder().addEntries(
                    ValueOuterClass.GenMap.Entry.newBuilder().setKey(parentKey())
                            .setValue(record("state", optional(variant("AV_Int", integer(3))), "cid", optional(null))))).build();
        }
        @Override List<EventOuterClass.CreatedEvent> active(String type) { return acs.getOrDefault(type,List.of()); }
        @Override Instant now() { return clock; }
        @Override List<TransactionOuterClass.Transaction> history(String queryKey, long beginExclusive,
                java.util.function.Predicate<TransactionOuterClass.Transaction> keep) throws java.io.IOException {
            if(pruned) throw new java.io.IOException("pruned history"); return transactions.stream().filter(keep).toList();
        }
        @Override void submit(byte[] bytes) throws java.io.IOException {
            var request = CommandServiceOuterClass.SubmitAndWaitRequest.parseFrom(bytes);
            assertEquals(List.of(OPENER),request.getCommands().getActAsList()); assertEquals(0,request.getCommands().getReadAsCount());
            var command = request.getCommands().getCommands(0).getExercise();
            var tx = TransactionOuterClass.Transaction.newBuilder().setUpdateId("tx-"+transactions.size()).setOffset(transactions.size()+1);
            ValueOuterClass.Value result;
            if(command.getChoice().equals("ResolveAgenda")) {
                resolves++; assertEquals(5,IntakeLedger.field(command.getChoiceArgument().getRecord(),"ballotCids").getList().getElementsCount());
                boolean blocked = IntakeLedger.field(snapshot.getRecord(),"pin").getVariant().getConstructor().equals("BlockedPin");
                result = record("verdict",variant("Decided",enumeration("Yes")),"executions",blocked?list():list(ServiceLedgerValues.cid("execution")));
                if(!blocked) {
                    var execution = created("execution","AgendaExecution",record("opener",party(OPENER),"members",members,"agenda",agenda,"baseVersion",integer(0),"sourceSnapshot",optional(snapshot),
                            "core",record("authorities",PrimaryRightsFixtures.electorate(List.of(OPENER)),"opensAt",time(clock),"expiresAt",optional(null)),
                            "snapshots",parentSnapshots(),"outcome",optional(variant("AV_Bool",ValueOuterClass.Value.newBuilder().setBool(true).build()))));
                    acs.put("AgendaExecution",List.of(execution)); tx.addEvents(EventOuterClass.Event.newBuilder().setCreated(execution));
                }
                acs.put("AgendaProposal",List.of()); acs.put("AgendaBallot",List.of());
            } else {
                assertEquals("Executable_Execute",command.getChoice()); executes++;
                var targets = IntakeLedger.field(command.getChoiceArgument().getRecord(), "targetCids").getGenMap();
                assertEquals(1, targets.getEntriesCount());
                assertEquals(parentKey(), targets.getEntries(0).getKey());
                assertEquals("parent-approval", targets.getEntries(0).getValue().getContractId());
                var approval = created("approval","ApprovedMilestone",record("opener",party(OPENER),"members",members,
                        "milestone",agenda.getVariant().getValue(),"sourceSnapshot",snapshot));
                acs.put("ApprovedMilestone",List.of(approval)); acs.put("AgendaExecution",List.of());
                tx.addEvents(EventOuterClass.Event.newBuilder().setCreated(approval));
                result = record("created",list(ServiceLedgerValues.cid("approval")));
            }
            tx.addEvents(EventOuterClass.Event.newBuilder().setExercised(EventOuterClass.ExercisedEvent.newBuilder().setContractId(command.getContractId())
                    .setTemplateId(command.getTemplateId()).setChoice(command.getChoice()).setChoiceArgument(command.getChoiceArgument())
                    .addActingParties(OPENER).setConsuming(command.getChoice().equals("Executable_Execute")).setExerciseResult(result)));
            transactions.add(tx.build()); if(lostAck) throw new java.io.IOException("lost acknowledgement");
        }
    }
    @Test void missingApprovedParentRejectsBeforeSubmission() throws Exception {
        var ledger = new Ledger(3,false);
        new Resolver(new ResolverLedger(ledger,OPENER,PKG,"governor","user-resolver"),root).step();
        ledger.acs.put("ApprovedGrantProposal", List.of());
        assertThrows(java.io.IOException.class, () -> new ExecutorLedger(
                ledger,OPENER,PKG,"governor","user-executor",EXEC).discover());
        assertEquals(0,ledger.executes);
    }
    @Test void wrongParentSnapshotRejectsBeforeSubmission() throws Exception {
        var ledger = new Ledger(3,false);
        new Resolver(new ResolverLedger(ledger,OPENER,PKG,"governor","user-resolver"),root).step();
        var execution = ledger.acs.get("AgendaExecution").getFirst();
        var fields = execution.getCreateArguments().toBuilder();
        for (int i=0;i<fields.getFieldsCount();i++) if (fields.getFields(i).getLabel().equals("snapshots"))
            fields.setFields(i,IntakeLedger.f("snapshots",emptyMap()));
        ledger.acs.put("AgendaExecution",List.of(execution.toBuilder().setCreateArguments(fields).build()));
        assertThrows(java.io.IOException.class, () -> new ExecutorLedger(
                ledger,OPENER,PKG,"governor","user-executor",EXEC).discover());
        assertEquals(0,ledger.executes);
    }
    @Test void independentResolverExecutorAndConsumedRestart() throws Exception {
        var ledger = new Ledger(3,false); ledger.lostAck = true;
        var resolverJournal = java.nio.file.Files.createDirectory(root.resolve("resolver"));
        var executorJournal = java.nio.file.Files.createDirectory(root.resolve("executor"));
        assertEquals(1,new Resolver(new ResolverLedger(ledger,OPENER,PKG,"governor","user-resolver"),resolverJournal).step());
        assertEquals(1,new Executor(new ExecutorLedger(ledger,OPENER,PKG,"governor","user-executor",EXEC),executorJournal).step());
        assertEquals(0,new Resolver(new ResolverLedger(ledger,OPENER,PKG,"governor","user-resolver"),resolverJournal).step());
        assertEquals(0,new Executor(new ExecutorLedger(ledger,OPENER,PKG,"governor","user-executor",EXEC),executorJournal).step());
        assertEquals(1,ledger.resolves); assertEquals(1,ledger.executes); assertEquals(1,ledger.active("ApprovedMilestone").size());
    }
    @Test void productionAdaptersLogRoundAndVerifiedMilestoneEffect() throws Exception {
        var ledger=new Ledger(3,false);
        var logs=new ArrayList<String>();
        var resolver=new Resolver(new ResolverLedger(ledger,OPENER,PKG,"governor","user-resolver"),root,logs::add);
        var executor=new Executor(new ExecutorLedger(ledger,OPENER,PKG,"governor","user-executor",EXEC),root,logs::add);
        resolver.step();executor.step();
        assertTrue(logs.contains("[Resolver] round=round outcome=DecidedYes"));
        assertTrue(logs.contains("[Executor] executable=execution effect=ApprovedMilestone"));
    }
    @Test void noEarlyRejectionAndBlockedPinReturnsNoExecution() throws Exception {
        var ledger = new Ledger(2,false);
        assertEquals(0,new Resolver(new ResolverLedger(ledger,OPENER,PKG,"governor","user-resolver"),root).step());
        assertEquals(0,ledger.resolves);
        var blocked = new Ledger(3,true);
        assertEquals(1,new Resolver(new ResolverLedger(blocked,OPENER,PKG,"governor","user-resolver"),root).step());
        assertTrue(blocked.active("AgendaExecution").isEmpty());
    }
    @Test void restartActuallyReconcilesConsumedIntentsAndBlocksPrunedProof() throws Exception {
        var ledger = new Ledger(3,false);
        var resolverJournal = java.nio.file.Files.createDirectory(root.resolve("resolver"));
        var executorJournal = java.nio.file.Files.createDirectory(root.resolve("executor"));
        new Resolver(new ResolverLedger(ledger,OPENER,PKG,"governor","user-resolver"),resolverJournal).step();
        new Executor(new ExecutorLedger(ledger,OPENER,PKG,"governor","user-executor",EXEC),executorJournal).step();
        assertTrue(ledger.active("AgendaProposal").isEmpty());
        assertTrue(ledger.active("AgendaExecution").isEmpty());
        ledger.pruned=true;
        assertThrows(java.io.IOException.class,()->new Resolver(new ResolverLedger(ledger,OPENER,PKG,"governor","user-resolver"),resolverJournal).step());
        assertThrows(java.io.IOException.class,()->new Executor(new ExecutorLedger(ledger,OPENER,PKG,"governor","user-executor",EXEC),executorJournal).step());
        assertEquals(1,ledger.resolves); assertEquals(1,ledger.executes);
    }
    @Test void persistedForeignCallerCannotReconcile() throws Exception {
        var ledger = new Ledger(3,false);
        var adapter = new ResolverLedger(ledger,OPENER,PKG,"governor","user-resolver");
        var candidate = adapter.discover().getFirst();
        var request = CommandServiceOuterClass.SubmitAndWaitRequest.parseFrom(candidate.command());
        var changed = request.toBuilder().setCommands(request.getCommands().toBuilder().clearActAs().addActAs("foreign")).build();
        var forged = new Resolver.Candidate(candidate.proposalCid(),candidate.governorCid(),OPENER,3,candidate.closesAt(),changed.toByteArray());
        assertThrows(java.io.IOException.class,()->adapter.reconcile(forged));
        assertEquals(0,ledger.resolves);
    }
    @Test void closedNonapprovalReturnsActualVerdictWithoutExecution() throws Exception {
        var ledger = new Ledger(2,false) {
            @Override void submit(byte[] bytes) throws java.io.IOException {
                super.submit(bytes);
                var tx=transactions.getLast().toBuilder();
                tx.clearEvents();
                var command=CommandServiceOuterClass.SubmitAndWaitRequest.parseFrom(bytes).getCommands().getCommands(0).getExercise();
                tx.addEvents(EventOuterClass.Event.newBuilder().setExercised(EventOuterClass.ExercisedEvent.newBuilder()
                        .setContractId(command.getContractId()).setTemplateId(command.getTemplateId()).setChoice(command.getChoice())
                        .setChoiceArgument(command.getChoiceArgument()).addActingParties(OPENER)
                        .setExerciseResult(record("verdict",variant("Lapsed",ValueOuterClass.Value.getDefaultInstance()),"executions",list()))));
                transactions.set(transactions.size()-1,tx.build()); acs.put("AgendaExecution",List.of());
            }
        };
        ledger.clock=ledger.closes;
        var adapter=new ResolverLedger(ledger,OPENER,PKG,"governor","user-resolver");
        var outcome=new Resolver(adapter,root).resolve(adapter.discover().getFirst());
        assertEquals("Lapsed",outcome.verdict()); assertTrue(outcome.executions().isEmpty());
    }
    @Test void tamperedApprovalCannotProveExecution() throws Exception {
        var ledger=new Ledger(3,false) {
            @Override void submit(byte[] bytes) throws java.io.IOException {
                super.submit(bytes);
                if(executes==0) return;
                var tx=transactions.getLast().toBuilder();
                for(int i=0;i<tx.getEventsCount();i++) if(tx.getEvents(i).hasCreated()) {
                    var event=tx.getEvents(i).getCreated();
                    var args=event.getCreateArguments().toBuilder();
                    for(int j=0;j<args.getFieldsCount();j++) if(args.getFields(j).getLabel().equals("members"))
                        args.setFields(j,IntakeLedger.f("members",PrimaryRightsFixtures.electorate(List.of("foreign"))));
                    tx.setEvents(i,EventOuterClass.Event.newBuilder().setCreated(event.toBuilder().setCreateArguments(args)));
                }
                transactions.set(transactions.size()-1,tx.build());
            }
        };
        new Resolver(new ResolverLedger(ledger,OPENER,PKG,"governor","user-resolver"),root).step();
        assertThrows(java.io.IOException.class,()->new Executor(new ExecutorLedger(ledger,OPENER,PKG,"governor","user-executor",EXEC),root).step());
        assertEquals(1,ledger.executes);
    }
    @Test void duplicateAndForeignBallotsFailClosed() throws Exception {
        var ledger = new Ledger(3,false);
        var ballots = new ArrayList<>(ledger.acs.get("AgendaBallot"));
        ballots.set(4,ballots.getFirst()); ledger.acs.put("AgendaBallot",ballots);
        assertThrows(java.io.IOException.class,()->new Resolver(new ResolverLedger(ledger,OPENER,PKG,"governor","user-resolver"),root).step());
        assertEquals(0,ledger.resolves);
    }
    @Test void sourceSnapshotMismatchFailsBeforeSubmission() throws Exception {
        var ledger = new Ledger(3,false);
        var proposal = ledger.acs.get("AgendaProposal").getFirst();
        var fields = proposal.getCreateArguments().toBuilder();
        for(int i=0;i<fields.getFieldsCount();i++) if(fields.getFields(i).getLabel().equals("sourceSnapshot"))
            fields.setFields(i,IntakeLedger.f("sourceSnapshot",optional(null)));
        ledger.acs.put("AgendaProposal",List.of(proposal.toBuilder().setCreateArguments(fields).build()));
        assertThrows(java.io.IOException.class,()->new Resolver(new ResolverLedger(ledger,OPENER,PKG,"governor","user-resolver"),root).step());
        assertEquals(0,ledger.resolves);
    }
    @Test void missingHistoryCannotAuthorizeExecution() throws Exception {
        var ledger = new Ledger(3,false);
        new Resolver(new ResolverLedger(ledger,OPENER,PKG,"governor","user-resolver"),root).step();
        ledger.pruned = true;
        assertThrows(java.io.IOException.class,()->new Executor(new ExecutorLedger(ledger,OPENER,PKG,"governor","user-executor",EXEC),root).step());
        assertEquals(0,ledger.executes);
    }
}
