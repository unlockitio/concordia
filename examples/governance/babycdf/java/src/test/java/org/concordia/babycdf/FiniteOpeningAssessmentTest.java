// SPDX-License-Identifier: Apache-2.0
package org.concordia.babycdf;

import java.nio.file.*;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class FiniteOpeningAssessmentTest {
    @TempDir Path root;
    @Test void finiteSelectionSkipsHeldSourcesOpensWithinLimitAndRetriesWithoutDuplicates() throws Exception {
        assess("1");
    }
    @Test void allRetainsCapturedSelectionWhenLaterCatalogueSourcesAppear() throws Exception {
        assess("all");
    }
    @Test void interruptedSelectionResumesOriginalMembersWithoutDuplicateOpening() throws Exception {
        assess("1", true);
    }
    @Test void mixedSelectionLimitsTwoNewOpeningsAndResumesAfterFirstCommit() throws Exception {
        multiSource(true);
    }
    @Test void mixedSelectionOpensTwoNewRoundsNotFirstTwoRawSources() throws Exception {
        multiSource(false);
    }
    private void multiSource(boolean interruptAfterFirst) throws Exception {
        String pkg="a".repeat(64);
        var fixtures=new TreeMap<Long,SourceOpenerRealProofFixture>();
        for(long number:List.of(182L,183L,184L,185L,186L)) {
            var fixture=new SourceOpenerRealProofFixture(Files.createDirectory(root.resolve("fixture-"+number))).sourceNumber(number);
            fixture.initialize();fixtures.put(number,fixture);
        }
        assertTrue(fixtures.get(183L).attestWithDeadline());
        var server=new SourceCatalogueLedgerTest.Server();
        var members=new ArrayList<CatalogueGenerationView.Source>();
        members.add(new CatalogueGenerationView.Source(1,"missing","e".repeat(64)));
        for(var entry:fixtures.entrySet()) {
            var event=entry.getValue().createdRows("SourceObservationCredential").getFirst();
            String cid="credential-"+entry.getKey();
            server.active.add(event.toBuilder().setContractId(cid).setTemplateId(IntakeLedger.id(pkg,SourceOpenerLedger.CREDENTIAL,"SourceObservationCredential")).addWitnessParties("opener").build());
            members.add(new CatalogueGenerationView.Source(entry.getKey(),cid,IntakeLedger.text(event.getCreateArguments(),"fingerprint")));
        }
        var context=new CatalogueCohortManifest.Context(SourceEvidenceCollector.REPO,"gov","opener",pkg,pkg,"proposals",0,1,"ALL");
        var manifest=CatalogueCohortManifest.create(context,new CatalogueGenerationView.Cohort(new CatalogueGenerationView.Checkpoint("cp",1,"d".repeat(64),false,true),members));
        Path selection=root.resolve("mixed-selection");
        var latest=new ArrayList<>(members);
        var fail=new java.util.concurrent.atomic.AtomicBoolean(interruptAfterFirst);
        var sent=new ArrayList<Long>();
        SourceOpenerLedger.Rpc rpc=new SourceOpenerLedger.Rpc(){
            public Instant now(){return Instant.parse("2026-11-23T00:00:00Z");}
            public List<com.daml.ledger.api.v2.EventOuterClass.CreatedEvent> active(String module,String entity){
                if(entity.equals("SourceObservationCredential"))return List.copyOf(server.active);
                if(entity.equals("AgendaGovernor")||entity.equals("RegisteredVotingRight"))return fixtures.get(184L).createdRows(entity);
                return fixtures.values().stream().flatMap(f->f.createdRows(entity).stream()).map(event->{
                    if(!entity.equals("AgendaRoundReceipt")&&!entity.equals("AgendaAction")&&!entity.equals("AgendaProposal"))return event;
                    try {
                        var snapshot=IntakeLedger.field(event.getCreateArguments(),"sourceSnapshot").getOptional().getValue().getRecord();
                        long n=IntakeLedger.number(IntakeLedger.field(snapshot,"observation").getRecord(),"number");
                        var changed=snapshot.toBuilder().clearFields();
                        for(var field:snapshot.getFieldsList())changed.addFields(field.getLabel().equals("sourceCid")?IntakeLedger.f("sourceCid",com.daml.ledger.api.v2.ValueOuterClass.Value.newBuilder().setContractId("credential-"+n).build()):field);
                        var args=event.getCreateArguments().toBuilder().clearFields();
                        for(var field:event.getCreateArguments().getFieldsList())args.addFields(field.getLabel().equals("sourceSnapshot")?IntakeLedger.f("sourceSnapshot",com.daml.ledger.api.v2.ValueOuterClass.Value.newBuilder().setOptional(com.daml.ledger.api.v2.ValueOuterClass.Optional.newBuilder().setValue(com.daml.ledger.api.v2.ValueOuterClass.Value.newBuilder().setRecord(changed))).build()):field);
                        return event.toBuilder().setContractId(entity.equals("AgendaAction")?event.getContractId():event.getContractId()+"-"+n).setCreateArguments(args).build();
                    }catch(java.io.IOException malformed){throw new AssertionError(malformed);}
                }).toList();
            }
            public void submit(com.daml.ledger.api.v2.CommandServiceOuterClass.SubmitAndWaitRequest request)throws java.io.IOException{
                String round=IntakeLedger.text(request.getCommands().getCommands(0).getExercise().getChoiceArgument().getRecord(),"roundId");
                long n=Long.parseLong(round.substring(round.lastIndexOf('/')+1));
                boolean loseAcknowledgement=n==185 && fail.getAndSet(false);
                fixtures.get(n).rpc().submit(request);sent.add(n);
                if(loseAcknowledgement)throw new java.io.IOException("offline lost acknowledgement after earlier source committed");
            }
        };
        var connections=new RoundOpenerCli.Connections(){
            public void capture(String[] args)throws Exception{if(!Files.exists(selection))CatalogueCohortManifest.persist(selection,CatalogueCohortManifest.create(context,new CatalogueGenerationView.Cohort(manifest.cohort().checkpoint(),latest)));}
            public Clock clock(){return Clock.fixed(rpc.now(),ZoneOffset.UTC);}
            public SourceCatalogueLedger catalogue(int p,String o,String i,String d,String u,Path j){return new SourceCatalogueLedger(o,d,i,u,j,server);}
            public SourceOpenerLedger opener(WorkerRoleFactory factory,int p,String o,String i,String d,String g,String u,Path j){return factory.opener(o,i,g,u,rpc,new IntakeLedger(o,i,d,g,u,j,r->{},(party,module,entity)->rpc.active(module,entity),false));}
            public SourceEvidenceCollector collector(Map<String,String> env,Clock c){return new SourceEvidenceCollector(new SourceEvidenceFetch((uri,etag)->{
                String path=uri.getPath(),body;
                if(path.endsWith("events")||path.endsWith("comments"))body="[]";
                else if(path.endsWith("files"))body="[{\"filename\":\"proposals/p\",\"status\":\"added\",\"sha\":\""+"c".repeat(40)+"\"}]";
                else if(path.contains("trees"))body="{\"truncated\":false,\"tree\":[{\"type\":\"blob\",\"path\":\"proposals/p\",\"sha\":\""+"c".repeat(40)+"\"}]}";
                else body="{\"created_at\":\"2026-01-01T00:00:00Z\",\"assignees\":"+(path.endsWith("/182")?"[]":"[{\"login\":\"champion\"}]")+",\"head\":{\"sha\":\""+"b".repeat(40)+"\"}}";
                return new SourceEvidenceFetch.Response(200,body.getBytes(java.nio.charset.StandardCharsets.UTF_8),"","",Map.of());
            },c));}
        };
        String[] args={"--selection","6865","opener",pkg,pkg,"gov","user",root.toRealPath().toString(),selection.toString(),"proposals","2"};
        String first=captureOutput(()->RoundOpenerCli.run(args,Map.of(),connections),interruptAfterFirst);
        assertTrue(first.contains("skipped=1"),first);
        assertTrue(first.contains("held=2"),first);
        assertTrue(first.contains(interruptAfterFirst?"failed=1":"opened=2"),first);
        assertTrue(first.contains("shortfall=0"),first);
        if(interruptAfterFirst)assertTrue(first.contains("resumed=1"),first);
        assertTrue(sent.size()<=2,sent.toString());
        if(interruptAfterFirst){assertEquals(List.of(184L,185L),sent);latest.add(new CatalogueGenerationView.Source(999,"new-member","f".repeat(64)));}
        String retry=captureOutput(()->RoundOpenerCli.run(args,Map.of(),connections),false);
        assertTrue(retry.contains("resumed=2"),retry);
        assertTrue(retry.contains("opened=0"),retry);
        assertTrue(retry.contains("shortfall=0"),retry);
        assertEquals(List.of(184L,185L),sent);
        assertEquals(sent.size(),new HashSet<>(sent).size());
        assertEquals(manifest,CatalogueCohortManifest.read(selection,context));
        assertEquals(0,fixtures.get(182L).createdRows("AgendaRoundReceipt").size());
        assertEquals(1,fixtures.get(183L).createdRows("AgendaRoundReceipt").size());
        assertEquals(1,fixtures.get(184L).createdRows("AgendaRoundReceipt").size());
        assertEquals(1,fixtures.get(185L).createdRows("AgendaRoundReceipt").size());
        assertEquals(0,fixtures.get(186L).createdRows("AgendaRoundReceipt").size());
        try(var opener=connections.opener(new WorkerRoleFactory(WorkerRole.ROUND_OPENER,"opener",Set.of(),Set.of(pkg)),6865,"opener",pkg,pkg,"gov","user",root.toRealPath());
            var queue=new SourceOpenerQueue(root.toRealPath(),opener,SourceOpenerQueue.votingWindow(Map.of()),connections.clock())) {
            for(var row:queue.snapshot()) if(Set.of(184L,185L).contains(row.binding().number())) {
                assertTrue(queue.persistedDeadline(row.binding().roundId()).isPresent());
                assertTrue(opener.proof(row.binding(),queue.persistedDeadline(row.binding().roundId())).isPresent());
            }
        }
    }
    private static String captureOutput(AgentPolling.Cycle operation,boolean mayFail)throws Exception{
        var bytes=new java.io.ByteArrayOutputStream();var previous=System.out;
        try{System.setOut(new java.io.PrintStream(bytes));try{operation.run();}catch(java.io.IOException failure){if(!mayFail)throw new java.io.IOException(bytes.toString(),failure);}}
        finally{System.setOut(previous);}return bytes.toString();
    }
    private void assess(String limit) throws Exception { assess(limit, false); }
    private void assess(String limit, boolean failFirst) throws Exception {
        String pkg = "a".repeat(64);
        var fixture = new SourceOpenerRealProofFixture(root.toRealPath());
        fixture.initialize();
        var credential = fixture.createdRows("SourceObservationCredential").getFirst();
        var context = new CatalogueCohortManifest.Context(SourceEvidenceCollector.REPO,"gov","opener",pkg,pkg,"proposals",0,1,"ALL");
        var members = List.of(new CatalogueGenerationView.Source(1,"missing","e".repeat(64)),
                new CatalogueGenerationView.Source(184,credential.getContractId(),IntakeLedger.text(credential.getCreateArguments(),"fingerprint")));
        var manifest = CatalogueCohortManifest.create(context,new CatalogueGenerationView.Cohort(
                new CatalogueGenerationView.Checkpoint("cp",1,"d".repeat(64),false,true),members));
        Path file = root.resolve("selection");
        var server = new SourceCatalogueLedgerTest.Server();
        for (var event : fixture.createdRows("SourceObservationCredential")) server.active.add(event.toBuilder()
                .setTemplateId(IntakeLedger.id(pkg, SourceOpenerLedger.CREDENTIAL, "SourceObservationCredential"))
                .addWitnessParties("opener").build());
        var captures = new java.util.concurrent.atomic.AtomicInteger();
        var latestCatalogue = new java.util.ArrayList<>(members);
        var fail = new java.util.concurrent.atomic.AtomicBoolean(failFirst);
        var connections = new RoundOpenerCli.Connections() {
            public void capture(String[] args) throws Exception {
                captures.incrementAndGet();
                if (!Files.exists(file)) CatalogueCohortManifest.persist(file,CatalogueCohortManifest.create(context,
                        new CatalogueGenerationView.Cohort(manifest.cohort().checkpoint(),latestCatalogue)));
                else assertEquals(manifest,CatalogueCohortManifest.read(file,context));
            }
            public Clock clock() { return Clock.fixed(Instant.parse("2026-11-23T00:00:00Z"),ZoneOffset.UTC); }
            public SourceEvidenceCollector collector(Map<String,String> env,Clock clock) throws java.io.IOException {
                try { return fixture.collector(); } catch(Exception failure) { throw new java.io.IOException(failure); }
            }
            public SourceCatalogueLedger catalogue(int p,String o,String i,String d,String u,Path j) {
                return new SourceCatalogueLedger(o,d,i,u,j,server);
            }
            public SourceOpenerLedger opener(WorkerRoleFactory factory,int p,String o,String i,String d,String g,String u,Path j) throws java.io.IOException {
                if(fail.getAndSet(false)) throw new java.io.IOException("offline interruption before opening");
                var proofs = new IntakeLedger(o,i,d,g,u,j,r->{},(party,module,entity)->fixture.createdRows(entity),false);
                return factory.opener(o,i,g,u,fixture.rpc(),proofs);
            }
        };
        String[] args = {"--selection","6865","opener",pkg,pkg,"gov","user",root.toRealPath().toString(),file.toString(),"proposals",limit};
        if(failFirst) {
            assertThrows(java.io.IOException.class,()->RoundOpenerCli.run(args,Map.of(),connections));
            assertTrue(fixture.createdRows("AgendaRoundReceipt").isEmpty());
            latestCatalogue.add(new CatalogueGenerationView.Source(998,"post-interruption-source","f".repeat(64)));
        }
        var output = new java.io.ByteArrayOutputStream();
        var previous = System.out;
        try {
            System.setOut(new java.io.PrintStream(output));
            RoundOpenerCli.run(args,Map.of(),connections);
        } finally { System.setOut(previous); }
        assertTrue(output.toString().contains("opened=1"));
        assertTrue(output.toString().contains("held=1"));
        assertEquals(1,fixture.createdRows("AgendaRoundReceipt").size());
        latestCatalogue.add(new CatalogueGenerationView.Source(999,"later-source","f".repeat(64)));
        RoundOpenerCli.run(args,Map.of(),connections);
        assertEquals(1,fixture.createdRows("AgendaRoundReceipt").size());
        assertEquals(manifest,CatalogueCohortManifest.read(file,context));
        var changed = args.clone(); changed[10] = limit.equals("all") ? "2" : "all";
        assertThrows(java.io.IOException.class,()->RoundOpenerCli.run(changed,Map.of(),connections));
        assertEquals(failFirst ? 3 : 2,captures.get());
    }
}
