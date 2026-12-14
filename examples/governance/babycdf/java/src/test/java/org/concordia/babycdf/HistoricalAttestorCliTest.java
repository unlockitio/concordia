// SPDX-License-Identifier: Apache-2.0
package org.concordia.babycdf;

import com.daml.ledger.api.v2.*;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class HistoricalAttestorCliTest {
    @TempDir Path root;
    @Test void watchDiscoversHistoricalRoundAfterIdleAndRestartDoesNotReattest() throws Exception {
        String pkg="a".repeat(64), owner="opener", round="historical-round";
        var capture=HistoricalDecisionLedgerTest.mergedCapture(184);
        var clock=Clock.fixed(Instant.parse("2026-11-23T00:00:00Z"),ZoneOffset.UTC);
        var observation=SourceObservation.parse(capture.proposal(),true,clock.instant());
        var wireObservation=SourceCatalogueCodec.observation(observation);
        var fingerprint=SourceCatalogueDigest.digest(wireObservation.getRecord());
        var identity=SourceCatalogueCodec.record("deciderParty",party("decider"),"deciderGithubId",integer(51727488),"credentialCid",cid("credential"));
        var pin=ValueOuterClass.Value.newBuilder().setVariant(ValueOuterClass.Variant.newBuilder().setConstructor("ProposalPin")
                .setValue(SourceCatalogueCodec.record("headCommit",IntakeLedger.txt("a".repeat(40)),"files",ValueOuterClass.Value.newBuilder().setList(
                        ValueOuterClass.List.newBuilder().addElements(SourceCatalogueCodec.record("path",IntakeLedger.txt("proposal.md"),"blob",IntakeLedger.txt("b".repeat(40))))).build()))).build();
        var snapshot=SourceCatalogueCodec.record("opener",party(owner),"roundId",IntakeLedger.txt(round),"originalProposal",integer(184),
                "sourceCid",cid("source"),"observation",wireObservation,"version",integer(1),"previousDigest",SourceOpenerLedger.none(),
                "fingerprint",IntakeLedger.txt(fingerprint),"evidenceDigest",IntakeLedger.txt(observation.bodySha256()),"pin",pin);
        var agenda=ValueOuterClass.Value.newBuilder().setVariant(ValueOuterClass.Variant.newBuilder().setConstructor("Grant").setValue(
                SourceCatalogueCodec.record("kind",IntakeLedger.txt("proposal"),"url",IntakeLedger.txt(observation.url()),"contentVersion",IntakeLedger.txt(fingerprint)))).build();
        var policy=ValueOuterClass.Value.newBuilder().setEnum(ValueOuterClass.Enum.newBuilder().setConstructor("HistoricalDeciderV1")).build();
        var receipt=event("receipt",SourceCatalogueCodec.record("opener",party(owner),"roundId",IntakeLedger.txt(round),"actionCid",cid("action"),
                "baseVersion",integer(0),"policy",policy,"agenda",agenda,"sourceSnapshot",some(snapshot),"historicalIdentity",some(identity)));
        var action=event("action",SourceCatalogueCodec.record("opener",party(owner),"baseVersion",integer(0),"policy",policy,"agenda",agenda,"sourceSnapshot",some(snapshot)));
        var binding=event("binding",SourceCatalogueCodec.record("opener",party(owner),"roundId",IntakeLedger.txt(round),"deciderIdentity",identity));
        var rows=new HashMap<String,List<EventOuterClass.CreatedEvent>>();
        rows.put("AgendaGovernor",new DelegatedVoteServiceTest.Wire().rows.get(DelegatedVoteLedger.RULE+":AgendaGovernor"));
        var sends=new java.util.concurrent.atomic.AtomicInteger();
        var rpc=new ServiceLedgerRpc(owner,pkg) {
            @Override List<EventOuterClass.CreatedEvent> active(String entity) { return rows.getOrDefault(entity,List.of()); }
            @Override List<EventOuterClass.CreatedEvent> active(String module,String entity) { return rows.getOrDefault(entity,List.of()); }
            @Override void submit(byte[] command) throws java.io.IOException {
                sends.incrementAndGet();
                var args=CommandServiceOuterClass.SubmitAndWaitRequest.parseFrom(command).getCommands().getCommands(0).getExercise().getChoiceArgument().getRecord();
                rows.put(HistoricalDecisionLedger.ATTESTATION,List.of(event("attestation",SourceCatalogueCodec.record("opener",party(owner),
                        "deciderParty",party("decider"),"credentialCid",cid("credential"),"members",IntakeLedger.field(args,"members"),"evidence",IntakeLedger.field(args,"evidence")))));
            }
        };
        var sleeps=new java.util.concurrent.atomic.AtomicInteger();
        var connections=new HistoricalAttestorCli.Connections() {
            public Clock clock(){return clock;}
            public SourceCatalogueLedger catalogue(int p,String o,String i,String d,String u,Path j){throw new AssertionError("no catalogue");}
            public ServiceLedgerRpc service(WorkerRoleFactory f,int p,String o,String i){return rpc;}
            public void sleep(long millis)throws InterruptedException{
                if(sleeps.incrementAndGet()==1){
                    var broken=receipt.toBuilder().setContractId("held-receipt");
                    var fields=broken.getCreateArguments().toBuilder().clearFields();
                    for(var field:broken.getCreateArguments().getFieldsList()) fields.addFields(field.getLabel().equals("roundId")
                            ? IntakeLedger.f("roundId",IntakeLedger.txt("held-round")) : field);
                    rows.put("AgendaRoundReceipt",List.of(broken.setCreateArguments(fields).build(),receipt));
                    rows.put("AgendaAction",List.of(action));rows.put("HistoricalRoundBinding",List.of(binding));
                }
                else throw new InterruptedException();
            }
            public SourceEvidenceCollector collector(Map<String,String> env,Clock c){return new SourceEvidenceCollector(new SourceEvidenceFetch((uri,etag)->{
                String body=uri.getPath().endsWith("events")?capture.events().toString():uri.getPath().endsWith("comments")?"[]":capture.proposal().toString();
                return new SourceEvidenceFetch.Response(200,body.getBytes(java.nio.charset.StandardCharsets.UTF_8),"","",Map.of());
            },c));}
        };
        var env=Map.of(HistoricalOpeningConfig.ENABLED,"true",HistoricalOpeningConfig.DECIDER_PARTY,"decider",HistoricalOpeningConfig.CREDENTIAL_CID,"credential",
                HistoricalDecisionReplay.ENABLED,"true",HistoricalDecisionReplay.AUTHORIZATION_CID,"authorization",HistoricalDecisionReplay.DELEGATE,owner);
        String[] args={"--rounds","6865",owner,pkg,pkg,"g","user",root.toRealPath().toString(),"watch"};
        HistoricalAttestorCli.run(args,env,connections);Thread.interrupted();
        assertEquals(1,sends.get());
        args[8]="run-once";HistoricalAttestorCli.run(args,env,connections);
        assertEquals(1,sends.get());
        assertEquals(0,new ProcessBuilder("sh","../demo/compose/check-journal.sh",root.toString()).inheritIO().start().waitFor());
    }
    private static ValueOuterClass.Value party(String p){return ValueOuterClass.Value.newBuilder().setParty(p).build();}
    private static ValueOuterClass.Value cid(String p){return ValueOuterClass.Value.newBuilder().setContractId(p).build();}
    private static ValueOuterClass.Value integer(long n){return ValueOuterClass.Value.newBuilder().setInt64(n).build();}
    private static ValueOuterClass.Value some(ValueOuterClass.Value v){return ValueOuterClass.Value.newBuilder().setOptional(ValueOuterClass.Optional.newBuilder().setValue(v)).build();}
    private static EventOuterClass.CreatedEvent event(String id,ValueOuterClass.Value v){return EventOuterClass.CreatedEvent.newBuilder().setContractId(id).setCreateArguments(v.getRecord()).build();}

    @Test void actualRunOnceIsIdleAndWatchRechecksAfterIdleWithoutSubmissions() throws Exception {
        var wire = new DelegatedVoteServiceTest.Wire();
        var scans = new java.util.concurrent.atomic.AtomicInteger();
        var submits = new java.util.concurrent.atomic.AtomicInteger();
        String pkg = "a".repeat(64);
        var rpc = new ServiceLedgerRpc("opener",pkg) {
            @Override List<EventOuterClass.CreatedEvent> active(String entity) {
                if(entity.equals("AgendaGovernor")) return wire.rows.get(DelegatedVoteLedger.RULE+":AgendaGovernor");
                if(entity.equals("AgendaRoundReceipt")) scans.incrementAndGet();
                return List.of();
            }
            @Override List<EventOuterClass.CreatedEvent> active(String module,String entity) { return List.of(); }
            @Override void submit(byte[] command) { submits.incrementAndGet(); fail("idle cannot submit"); }
        };
        var dependencies = new HistoricalAttestorCli.Connections() {
            public Clock clock() { return Clock.fixed(DelegatedVoteServiceTest.NOW,ZoneOffset.UTC); }
            public SourceCatalogueLedger catalogue(int p,String o,String i,String d,String u,Path j) { throw new AssertionError("consumer must not read catalogue"); }
            public ServiceLedgerRpc service(WorkerRoleFactory f,int p,String o,String i) { return rpc; }
            public SourceEvidenceCollector collector(Map<String,String> env,Clock clock) {
                return new SourceEvidenceCollector(new SourceEvidenceFetch((uri,etag)-> { throw new AssertionError("idle must not fetch source"); },clock));
            }
            public void sleep(long millis) throws InterruptedException {
                if(scans.get() >= 3) throw new InterruptedException();
            }
        };
        var env = Map.of(HistoricalOpeningConfig.ENABLED,"true",HistoricalOpeningConfig.DECIDER_PARTY,"decider",
                HistoricalOpeningConfig.CREDENTIAL_CID,"credential",HistoricalDecisionReplay.ENABLED,"true",
                HistoricalDecisionReplay.AUTHORIZATION_CID,"authorization",HistoricalDecisionReplay.DELEGATE,"opener");
        String[] args = {"--rounds","6865","opener",pkg,pkg,"g","user",root.toRealPath().toString(),"run-once"};
        HistoricalAttestorCli.run(args,env,dependencies);
        assertEquals(1,scans.get());
        args[8]="watch";
        HistoricalAttestorCli.run(args,env,dependencies);
        assertTrue(Thread.interrupted());
        assertEquals(3,scans.get());
        assertEquals(0,submits.get());
        args[8]="run-once";
        HistoricalAttestorCli.run(args,env,dependencies);
        assertEquals(4,scans.get());
    }
}
