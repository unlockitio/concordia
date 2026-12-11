// SPDX-License-Identifier: Apache-2.0
package org.concordia.babycdf;

import com.daml.ledger.api.v2.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Path;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.concordia.babycdf.ServiceLifecycleTest.*;
import static org.concordia.babycdf.SourceCatalogueCodec.record;

class RulesServiceTest {
    @TempDir Path root;
    static class RulesLedger extends Ledger {
        final ValueOuterClass.Value draft, snapshots;
        RulesLedger(int yes) throws Exception {
            super(yes, false);
            draft = record("ruleId",text("architecture-review"),"version",integer(2),"designText",text("v2"),
                    "ruleRef",record("location",text("rules/rule-v2.json"),"sha256",text("a".repeat(64))));
            agenda = variant("Architecture", draft);
            var key = record("authorities",PrimaryRightsFixtures.electorate(List.of(OPENER)),"id",text("babycdf-architecture-registry"));
            snapshots = ValueOuterClass.Value.newBuilder().setGenMap(ValueOuterClass.GenMap.newBuilder().addEntries(
                    ValueOuterClass.GenMap.Entry.newBuilder().setKey(key).setValue(record("state",optional(variant("AV_Int",integer(1))),"cid",optional(null))))).build();
            acs.put("RuleRegistry",List.of(created("registry-v1","RuleRegistry",record("opener",party(OPENER),"members",members,"version",integer(1)))));
            acs.put("AgendaAction",List.of(created("action","AgendaAction",record("opener",party(OPENER),"members",members,"agenda",agenda,"baseVersion",integer(1),"sourceSnapshot",optional(null)))));
            var proposal = acs.get("AgendaProposal").getFirst();
            var fields = proposal.getCreateArguments().toBuilder();
            for(int i=0;i<fields.getFieldsCount();i++) if(fields.getFields(i).getLabel().equals("sourceSnapshot"))
                fields.setFields(i,IntakeLedger.f("sourceSnapshot",optional(null)));
            acs.put("AgendaProposal",List.of(proposal.toBuilder().setCreateArguments(fields).build()));
        }
        @Override void submit(byte[] bytes) throws java.io.IOException {
            var command = CommandServiceOuterClass.SubmitAndWaitRequest.parseFrom(bytes).getCommands().getCommands(0).getExercise();
            var tx = TransactionOuterClass.Transaction.newBuilder().setUpdateId("rules-"+transactions.size()).setOffset(transactions.size()+1);
            ValueOuterClass.Value result;
            if(command.getChoice().equals("ResolveAgenda")) {
                var closure = IntakeLedger.field(command.getChoiceArgument().getRecord(), "closure");
                assertTrue(closure.hasVariant());
                assertEquals("BallotClosure", closure.getVariant().getConstructor());
                assertTrue(closure.getVariant().getValue().hasUnit());
                resolves++;
                var execution = created("execution","AgendaExecution",record("opener",party(OPENER),"members",members,"agenda",agenda,"baseVersion",integer(1),"sourceSnapshot",optional(null),
                        "core",record("authorities",PrimaryRightsFixtures.electorate(List.of(OPENER)),"opensAt",time(clock),"expiresAt",optional(null)),
                        "snapshots",snapshots,"outcome",optional(variant("AV_Bool",ValueOuterClass.Value.newBuilder().setBool(true).build()))));
                acs.put("AgendaExecution",List.of(execution)); acs.put("AgendaProposal",List.of()); acs.put("AgendaBallot",List.of());
                tx.addEvents(EventOuterClass.Event.newBuilder().setCreated(execution));
                result=record("verdict",variant("Decided",enumeration("Yes")),"executions",list(ServiceLedgerValues.cid("execution")));
            } else {
                assertEquals("Executable_Execute",command.getChoice()); executes++;
                var targets=IntakeLedger.field(command.getChoiceArgument().getRecord(),"targetCids");
                assertEquals("registry-v1",targets.getGenMap().getEntries(0).getValue().getContractId());
                var registry=created("registry-v2","RuleRegistry",record("opener",party(OPENER),"members",members,"version",integer(2)));
                var rule=created("rule-v2","EffectiveRule",record("opener",party(OPENER),"members",members,"draft",draft));
                acs.put("RuleRegistry",List.of(registry)); acs.put("EffectiveRule",List.of(rule)); acs.put("AgendaExecution",List.of());
                tx.addEvents(EventOuterClass.Event.newBuilder().setCreated(registry)); tx.addEvents(EventOuterClass.Event.newBuilder().setCreated(rule));
                result=record("created",list(ServiceLedgerValues.cid("registry-v2"),ServiceLedgerValues.cid("rule-v2")));
            }
            tx.addEvents(EventOuterClass.Event.newBuilder().setExercised(EventOuterClass.ExercisedEvent.newBuilder().setContractId(command.getContractId())
                    .setTemplateId(command.getTemplateId()).setChoice(command.getChoice()).setChoiceArgument(command.getChoiceArgument())
                    .addActingParties(OPENER).setConsuming(command.getChoice().equals("Executable_Execute")).setExerciseResult(result)));
            transactions.add(tx.build()); if(lostAck) throw new java.io.IOException("lost acknowledgement");
        }
    }
    @Test void rulesResolveExecuteAndReconcileLostAcknowledgementsWithoutReplay() throws Exception {
        var ledger=new RulesLedger(3); ledger.lostAck=true;
        var r=root.resolve("resolver"); var e=root.resolve("executor");
        java.nio.file.Files.createDirectories(r); java.nio.file.Files.createDirectories(e);
        assertEquals(1,new Resolver(new ResolverLedger(ledger,OPENER,PKG,"governor","resolver"),r).step());
        assertEquals(1,new Executor(new ExecutorLedger(ledger,OPENER,PKG,"governor","executor",EXEC),e).step());
        assertEquals(0,new Resolver(new ResolverLedger(ledger,OPENER,PKG,"governor","resolver"),r).step());
        assertEquals(0,new Executor(new ExecutorLedger(ledger,OPENER,PKG,"governor","executor",EXEC),e).step());
        assertEquals(1,ledger.resolves); assertEquals(1,ledger.executes);
        assertEquals(2,IntakeLedger.number(ledger.active("RuleRegistry").getFirst().getCreateArguments(),"version"));
        assertEquals(ledger.draft,IntakeLedger.field(ledger.active("EffectiveRule").getFirst().getCreateArguments(),"draft"));
    }
    @Test void rulesDoNotResolveEarlyWithoutThreeYes() throws Exception {
        var ledger=new RulesLedger(2);
        assertEquals(0,new Resolver(new ResolverLedger(ledger,OPENER,PKG,"governor","resolver"),root).step());
        assertEquals(0,ledger.resolves);
    }
    @Test void closedRulesRoundReturnsNonapprovalWithoutExecution() throws Exception {
        var ledger=new RulesLedger(2) {
            @Override void submit(byte[] bytes) throws java.io.IOException {
                super.submit(bytes);
                var tx=transactions.getLast().toBuilder();
                var command=CommandServiceOuterClass.SubmitAndWaitRequest.parseFrom(bytes).getCommands().getCommands(0).getExercise();
                tx.clearEvents().addEvents(EventOuterClass.Event.newBuilder().setExercised(EventOuterClass.ExercisedEvent.newBuilder()
                        .setContractId(command.getContractId()).setTemplateId(command.getTemplateId()).setChoice(command.getChoice())
                        .setChoiceArgument(command.getChoiceArgument()).addActingParties(OPENER)
                        .setExerciseResult(record("verdict",variant("Lapsed",ValueOuterClass.Value.getDefaultInstance()),"executions",list()))));
                transactions.set(transactions.size()-1,tx.build()); acs.put("AgendaExecution",List.of());
            }
        };
        ledger.clock=ledger.closes;
        var adapter=new ResolverLedger(ledger,OPENER,PKG,"governor","resolver");
        var outcome=new Resolver(adapter,root).resolve(adapter.discover().getFirst());
        assertEquals("Lapsed",outcome.verdict()); assertTrue(outcome.executions().isEmpty());
        assertEquals(1,ledger.resolves); assertEquals(0,ledger.executes);
    }
    @Test void staleRegistryAndMissingLineageFailClosed() throws Exception {
        var ledger=new RulesLedger(3);
        var resolver=new ResolverLedger(ledger,OPENER,PKG,"governor","resolver"); resolver.submit(resolver.discover().getFirst());
        var executor=new ExecutorLedger(ledger,OPENER,PKG,"governor","executor",EXEC);
        var candidate=executor.discover().getFirst();
        ledger.transactions.clear();
        assertThrows(java.io.IOException.class,()->executor.verifyResolutionLineage(candidate));
        ledger.acs.put("RuleRegistry",List.of(created("stale","RuleRegistry",record("opener",party(OPENER),"members",ledger.members,"version",integer(2)))));
        assertThrows(java.io.IOException.class,executor::discover);
        assertEquals(0,ledger.executes);
    }
}
