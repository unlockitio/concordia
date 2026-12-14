// SPDX-License-Identifier: Apache-2.0
package org.concordia.babycdf;

import com.daml.ledger.api.v2.*;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class VoteImporterCliTest {
    @TempDir Path root;
    @Test void actualCliCapturesTrustedBotAndRecordsThroughGuardedProductionLedger() throws Exception {
        assess(false);
    }
    @Test void independentConsumerIdleWatchLateVoteAndRestartUseAuthoritativeReceipts() throws Exception {
        assess(true);
    }
    @Test void bothConsumerProcessingOrderingsRemainIndependent() throws Exception {
        var historicalRoot=Files.createDirectory(root.resolve("historical-first"));
        var historical=new HistoricalAttestorCliTest(); historical.root=historicalRoot;
        historical.watchDiscoversHistoricalRoundAfterIdleAndRestartDoesNotReattest();
        var importer=new VoteImporterCliTest(); importer.root=Files.createDirectory(root.resolve("importer-second"));
        importer.assess(true);
        var importerFirst=new VoteImporterCliTest(); importerFirst.root=Files.createDirectory(root.resolve("importer-first"));
        importerFirst.assess(true);
        var historicalSecond=new HistoricalAttestorCliTest(); historicalSecond.root=Files.createDirectory(root.resolve("historical-second"));
        historicalSecond.watchDiscoversHistoricalRoundAfterIdleAndRestartDoesNotReattest();
    }
    private void assess(boolean independent) throws Exception {
        String pkg="a".repeat(64),repo=SourceEvidenceCollector.REPO;
        var fixture=new SourceOpenerRealProofFixture(root.toRealPath());
        assertTrue(fixture.attestWithDeadline());
        var binding=fixture.openedRound();
        var context=new CatalogueCohortManifest.Context(repo,"g","opener",pkg,pkg,"proposals",0,50,"ALL");
        var manifest=CatalogueCohortManifest.create(context,fixture.sharedManifest().cohort());
        var file=root.resolve("import-cohort");CatalogueCohortManifest.persist(file,manifest);
        var wire=new DelegatedVoteServiceTest.Wire();
        var original=wire.rows.get(DelegatedVoteLedger.RULE+":AgendaProposal").getFirst();
        var actual=fixture.createdRows("AgendaProposal").getFirst();
        var args=original.getCreateArguments().toBuilder().clearFields();
        for(var field:original.getCreateArguments().getFieldsList()) args.addFields(IntakeLedger.f(field.getLabel(),
                field.getLabel().equals("roundId")?IntakeLedger.txt(binding.roundId()):field.getLabel().equals("sourceSnapshot")?
                IntakeLedger.field(actual.getCreateArguments(),"sourceSnapshot"):field.getValue()));
        wire.rows.put(DelegatedVoteLedger.RULE+":AgendaProposal",new ArrayList<>(List.of(original.toBuilder().setContractId("proposal").setCreateArguments(args).build())));
        var ballot=wire.rows.get(DelegatedVoteLedger.RULE+":AgendaBallot").getFirst();
        var ba=ballot.getCreateArguments().toBuilder().clearFields();
        for(var field:ballot.getCreateArguments().getFieldsList())ba.addFields(IntakeLedger.f(field.getLabel(),field.getLabel().equals("roundId")?IntakeLedger.txt(binding.roundId()):field.getValue()));
        if(independent) {
            var aligned = ba.build().toBuilder().clearFields();
            for(var field : ba.getFieldsList()) aligned.addFields(field.getLabel().equals("actionCid")
                    ? IntakeLedger.f("actionCid",IntakeLedger.field(actual.getCreateArguments(),"actionCid")) : field);
            ba = aligned;
        }
        wire.rows.put(DelegatedVoteLedger.RULE+":AgendaBallot",new ArrayList<>(List.of(ballot.toBuilder().setCreateArguments(ba).build())));
        var identity=root.resolve("identities.json");
        Files.writeString(identity,"["+java.util.stream.IntStream.rangeClosed(1,7).mapToObj(i->"{\"party\":\"p"+i+"\",\"handle\":\"h"+i+"\"}").collect(java.util.stream.Collectors.joining(","))+"]");
        var catalogue=new SourceCatalogueLedgerTest.Server();
        for(var event:fixture.createdRows("SourceObservationCredential"))catalogue.active.add(event.toBuilder().setTemplateId(IntakeLedger.id(pkg,SourceOpenerLedger.CREDENTIAL,"SourceObservationCredential")).addWitnessParties("opener").build());
        var available = new java.util.concurrent.atomic.AtomicBoolean(!independent);
        var votesAvailable = new java.util.concurrent.atomic.AtomicBoolean(!independent);
        var rpc=new DelegatedVoteLedger.Rpc(){
            public Instant now(){return wire.now();}
            public List<EventOuterClass.CreatedEvent> active(String module,String entity,String actor,Set<String> readers) throws java.io.IOException {
                if(entity.equals("AgendaProposal") && !independent)throw new AssertionError("explicit importer must not perform global AgendaProposal ACS");
                if(independent && Set.of("AgendaRoundReceipt","AgendaAction","AgendaProposal").contains(entity)) {
                    if(!available.get()) return List.of();
                    if(entity.equals("AgendaProposal")) {
                        var proposal = wire.rows.get(DelegatedVoteLedger.RULE+":AgendaProposal").getFirst();
                        var fields = proposal.getCreateArguments().toBuilder().clearFields();
                        for(var field : proposal.getCreateArguments().getFieldsList()) {
                            if(field.getLabel().equals("sourceSnapshot")) continue;
                            fields.addFields(field.getLabel().equals("actionCid") ? IntakeLedger.f("actionCid",IntakeLedger.field(actual.getCreateArguments(),"actionCid")) : field);
                        }
                        return List.of(proposal.toBuilder().setTemplateId(IntakeLedger.id(pkg,module,entity)).setCreateArguments(fields).build());
                    }
                    var good = fixture.createdRows(entity).stream().map(event -> event.toBuilder().addWitnessParties("opener").setTemplateId(IntakeLedger.id(pkg,module,entity))
                            .setCreateArguments(event.getCreateArguments().toBuilder().addFields(IntakeLedger.f("policy",ValueOuterClass.Value.newBuilder()
                                    .setEnum(ValueOuterClass.Enum.newBuilder().setConstructor("BallotQuorumV1")).build()))).build()).toList();
                    if(entity.equals("AgendaRoundReceipt")) {
                        var broken = good.getFirst().toBuilder().setContractId("held-receipt");
                        var fields = broken.getCreateArguments().toBuilder().clearFields();
                        for(var field : broken.getCreateArguments().getFieldsList()) fields.addFields(field.getLabel().equals("roundId")
                                ? IntakeLedger.f("roundId",IntakeLedger.txt("held-round")) : field);
                        return List.of(broken.setCreateArguments(fields).build(),good.getFirst());
                    }
                    return good;
                }
                if(entity.equals("AgendaRoundReceipt"))return fixture.createdRows(entity);
                return wire.active(module,entity,actor,readers).stream().map(e->e.toBuilder().setTemplateId(IntakeLedger.id(pkg,module,entity)).build()).toList();
            }
            public List<EventOuterClass.CreatedEvent> knownProposals(Set<String> rounds,String actor,Set<String> readers){
                assertEquals(Set.of(binding.roundId()),rounds);return wire.rows.get(DelegatedVoteLedger.RULE+":AgendaProposal").stream()
                        .map(e->e.toBuilder().setTemplateId(IntakeLedger.id(pkg,DelegatedVoteLedger.RULE,"AgendaProposal")).build()).toList();
            }
            public void submit(CommandServiceOuterClass.SubmitAndWaitRequest request)throws java.io.IOException{
                wire.submit(request);
                var receipts=wire.rows.get(DelegatedVoteLedger.MODULE+":DelegatedVoteEvidence");
                var e=receipts.getFirst();var fields=e.getCreateArguments().toBuilder().clearFields();
                for(var field:e.getCreateArguments().getFieldsList())fields.addFields(IntakeLedger.f(field.getLabel(),field.getLabel().equals("roundId")?IntakeLedger.txt(binding.roundId()):field.getValue()));
                receipts.set(0,e.toBuilder().setCreateArguments(fields).build());
            }
        };
        String[] cli={"--cohort","6865","opener",pkg,pkg,"g","user",root.toRealPath().toString(),file.toString(),"proposals","0","50","ALL"};
        if(independent) cli = new String[]{"--rounds","6865","opener",pkg,pkg,"g","user",root.toRealPath().toString(),"watch"};
        var sleeps = new java.util.concurrent.atomic.AtomicInteger();
        for(int restart=0;restart<2;restart++) {
            Thread.interrupted();
            VoteImporterCli.run(cli,Map.of("INTAKE_LIFECYCLE","batch",DelegatedIdentityFile.PATH,identity.toString(),DelegatedIdentityFile.GOVERNOR,"g"),new VoteImporterCli.Connections(){
            public Clock clock(){return Clock.fixed(DelegatedVoteServiceTest.NOW,ZoneOffset.UTC);}
            public void sleep(long millis) throws InterruptedException {
                int cycle = sleeps.incrementAndGet();
                if(cycle == 1) { assertEquals(0,wire.submissions); available.set(true); }
                else if(cycle == 2) { assertEquals(0,wire.submissions); votesAvailable.set(true); }
                else throw new InterruptedException();
            }
            public SourceCatalogueLedger catalogue(int p,String o,String i,String d,String u,Path j){return new SourceCatalogueLedger(o,d,i,u,j,catalogue);}
            public DelegatedVoteLedger.Rpc delegated(WorkerRoleFactory factory,int p,String i){return rpc;}
            public SourceEvidenceCollector collector(Map<String,String> env,Clock clock){return new SourceEvidenceCollector(new SourceEvidenceFetch((uri,etag)->{
                String body;
                if(uri.getPath().endsWith("events"))body="[]";
                else if(uri.getPath().endsWith("comments"))body="[{\"id\":1,\"body\":\"/vote\",\"created_at\":\"2025-12-30T00:00:00Z\",\"updated_at\":\"2025-12-30T00:00:00Z\",\"html_url\":\"https://github.com/"+repo+"/issues/184#issuecomment-1\",\"user\":{\"id\":51727488,\"login\":\"caller\"}},{\"id\":2,\"body\":\"## Vote created (#184)\",\"created_at\":\"2025-12-30T00:00:04Z\",\"updated_at\":\"2025-12-30T00:00:04Z\",\"html_url\":\"https://github.com/"+repo+"/issues/184#issuecomment-2\",\"user\":{\"id\":106591916,\"type\":\"Bot\",\"login\":\"git-vote[bot]\"}},{\"id\":9,\"body\":\"## Vote closed\\nThe vote **passed**!\\nIn favor: `20.00%` · Against: `0.00%` · Passing threshold: `51%`\\n### Summary\\n| In favor | Against | Abstain | Not voted |\\n| --- | --- | --- | --- |\\n| 1 | 0 | 0 | 4 |\\n### Binding votes (1)\\n| User | Vote | Timestamp |\\n| ---- | ---- | ---- |\\n| @h1 | In favor | now |\",\"created_at\":\"2025-12-31T00:00:00Z\",\"updated_at\":\"2025-12-31T00:00:00Z\",\"html_url\":\"https://github.com/"+repo+"/issues/184#issuecomment-9\",\"user\":{\"id\":106591916,\"type\":\"Bot\",\"login\":\"git-vote[bot]\"}}]";
                else body="{\"number\":184,\"body\":\"\",\"state\":\"open\",\"title\":\"proposal\",\"html_url\":\"https://github.com/"+repo+"/issues/184\",\"created_at\":\"2025-12-29T00:00:00Z\",\"updated_at\":\"2025-12-29T00:00:00Z\"}";
                if(independent && !votesAvailable.get() && uri.getPath().endsWith("comments")) body="[]";
                if(uri.getPath().endsWith("comments")) body=body.replace("\"html_url\":", "\"issue_url\":\"https://api.github.com/repos/"+repo+"/issues/184\",\"html_url\":");
                return new SourceEvidenceFetch.Response(200,body.getBytes(java.nio.charset.StandardCharsets.UTF_8),"","",Map.of());
            },clock));}
        });
        }
        Thread.interrupted();
        assertEquals(1,wire.submissions);
    }
}
