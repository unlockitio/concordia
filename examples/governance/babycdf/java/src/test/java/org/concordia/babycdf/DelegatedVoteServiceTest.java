package org.concordia.babycdf;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import java.util.*;

class DelegatedVoteServiceTest {
    static final String SHA = "a".repeat(40);
    static final java.time.Instant NOW = java.time.Instant.parse("2026-01-01T00:00:00Z");
    static class Fake implements DelegatedVoteService.Ledger {
        DelegatedIdentityConfig config;
        DelegatedVoteService.Snapshot state;
        int submissions;
        boolean fail;
        Fake() {
            var identities = new ArrayList<DelegatedIdentityConfig.Identity>();
            for (int i=1;i<=7;i++) identities.add(new DelegatedIdentityConfig.Identity("p"+i,"h"+i));
            config = new DelegatedIdentityConfig(identities,"g").validateElectorate(Set.of("p1","p2","p3","p4","p5","p6","p7"));
            var consentIds = new ArrayList<String>(); var consents = new ArrayList<DelegatedVoteService.Consent>();
            for (int i=1;i<=7;i++) { consentIds.add("c"+i); consents.add(new DelegatedVoteService.Consent("c"+i,"opener","p"+i,"opener","g",config.digest(),identities,NOW.minusSeconds(1),NOW.plusSeconds(120))); }
            state = new DelegatedVoteService.Snapshot(NOW,new DelegatedVoteService.Governor("g","opener",Set.of("p1","p2","p3","p4","p5"),Set.of("p6","p7")),
                new DelegatedVoteService.Authorization("auth","opener","opener","g",config.digest(),identities,consentIds,NOW.minusSeconds(1),NOW.plusSeconds(120)),consents,
                new DelegatedVoteService.Proposal("proposal","opener","round","action",NOW.plusSeconds(60),Set.of("p1","p2","p3","p4","p5"),new AttributedVoteInputs.Subject("org/repo",1,"proposal",SHA)),
                List.of(ballot("p1",null),ballot("p2",null)),List.of());
        }
        static DelegatedVoteService.Ballot ballot(String party,AttributedVoteInputs.Choice choice) { return new DelegatedVoteService.Ballot("b"+party,"opener",party,"round","action",NOW.plusSeconds(60),choice); }
        public DelegatedVoteService.Snapshot read(String a,String p) { return state; }
        public void cast(String opener,String a,String c,String p,String b,AttributedVoteInputs.Ballot vote) throws java.io.IOException {
            assertEquals("opener",opener); assertEquals("auth",a); assertEquals("c"+vote.party().substring(1),c);
            submissions++; if(fail) throw new java.io.IOException("timeout");
            var ballots = new ArrayList<>(state.ballots()); ballots.removeIf(x->x.voter().equals(vote.party())); ballots.add(ballot(vote.party(),vote.choice()));
            var receipts = new ArrayList<>(state.receipts()); receipts.add(new DelegatedVoteService.Receipt("receipt"+submissions,opener,vote.party(),"opener","g","proposal",config.digest(),"round","b"+vote.party(),vote.choice(),vote.evidence()));
            replace(ballots,receipts);
        }
        void replace(List<DelegatedVoteService.Ballot> b,List<DelegatedVoteService.Receipt> r) { state = new DelegatedVoteService.Snapshot(state.now(),state.governor(),state.authorization(),state.consents(),state.proposal(),b,r); }
        GitVoteTableInputs.RoundInputs input(String party,AttributedVoteInputs.Choice choice) {
            var subject = new AttributedVoteInputs.Subject("org/repo",1,"proposal",SHA);
            return new GitVoteTableInputs.RoundInputs("round",AttributedVoteInputs.prepare(subject,"run",config,true,true,List.of(new AttributedVoteInputs.Observation("h"+party.substring(1),choice,new AttributedVoteInputs.Evidence("https://github.com/org/repo/pull/1#issuecomment-9","9",SHA)))));
        }
        DelegatedVoteService.Outcome run(DelegatedVoteService service) { return service.record("opener","auth","proposal",config,input("p1",AttributedVoteInputs.Choice.YES)); }
    }
    @Test void recordAndDoubleInvocationReconcilesWithoutResubmitting() {
        var f = new Fake(); var service = new DelegatedVoteService(f);
        assertEquals(DelegatedVoteService.Status.RECORDED,f.run(service).status());
        assertEquals(DelegatedVoteService.Status.ALREADY_RECORDED,f.run(service).status());
        assertEquals(1,f.submissions); assertEquals(1,f.state.receipts().size());
    }
    @Test void uncertainNeverResubmitsAndCanReadOnlyReconcile() throws Exception {
        var f = new Fake(); var service = new DelegatedVoteService(f); f.fail=true;
        assertEquals(DelegatedVoteService.Status.UNCERTAIN,f.run(service).status());
        f.fail=false;
        assertEquals(DelegatedVoteService.Status.UNCERTAIN,f.run(service).status()); assertEquals(1,f.submissions);
        f.cast("opener","auth","c1","proposal","bp1",f.input("p1",AttributedVoteInputs.Choice.YES).inputs().ballots().getFirst());
        assertEquals(DelegatedVoteService.Status.ALREADY_RECORDED,f.run(service).status()); assertEquals(2,f.submissions);
    }
    @Test void duplicatesAndMismatchedEvidenceBlock() {
        var f = new Fake(); var service = new DelegatedVoteService(f); f.run(service);
        var receipt = f.state.receipts().getFirst();
        f.replace(f.state.ballots(),List.of(receipt,receipt));
        assertEquals(DelegatedVoteService.Status.BLOCKED,f.run(service).status()); assertEquals(1,f.submissions);
        f.replace(f.state.ballots(),List.of(new DelegatedVoteService.Receipt("r","opener","p1","other","g","proposal",f.config.digest(),"round","bp1",AttributedVoteInputs.Choice.YES,receipt.evidence())));
        assertEquals(DelegatedVoteService.Status.BLOCKED,f.run(service).status()); assertEquals(1,f.submissions);
    }
    @Test void pendingConfigAndAlternatesCannotSubmit() {
        var f = new Fake(); var service = new DelegatedVoteService(f);
        assertEquals(DelegatedVoteService.Status.BLOCKED,service.record("opener","auth","proposal",new DelegatedIdentityConfig(f.config.identities()),f.input("p1",AttributedVoteInputs.Choice.YES)).status());
        assertEquals(DelegatedVoteService.Status.BLOCKED,service.record("opener","auth","proposal",f.config,f.input("p6",AttributedVoteInputs.Choice.YES)).status()); assertEquals(0,f.submissions);
    }
    @Test void wrongTopicBlocksEntireSubject() {
        var f = new Fake(); var service = new DelegatedVoteService(f);
        f.replace(List.of(new DelegatedVoteService.Ballot("b","opener","p1","wrong","action",NOW.plusSeconds(60),null)),List.of());
        assertEquals(DelegatedVoteService.Status.BLOCKED,f.run(service).status()); assertEquals(0,f.submissions);
    }
    @Test void shaAndUrlAndCommentAreChecked() {
        var s = new AttributedVoteInputs.Subject("org/repo",1,"proposal",SHA);
        assertThrows(IllegalArgumentException.class,()->DelegatedVoteService.evidence(s,new AttributedVoteInputs.Evidence("https://github.com/org/repo/pull/2#issuecomment-9","9",SHA)));
        assertThrows(IllegalArgumentException.class,()->DelegatedVoteService.evidence(s,new AttributedVoteInputs.Evidence("https://github.com/org/repo/pull/1#issuecomment-9","9","b".repeat(40))));
        assertThrows(IllegalArgumentException.class,()->DelegatedVoteService.evidence(s,new AttributedVoteInputs.Evidence("https://github.com/org/repo/pull/1#issuecomment-9","bad",SHA)));
    }
    @Test void commandUsesOnlyOpenerAndAtomicEvidenceChoice() throws Exception {
        var f = new Fake(); var sent = new ArrayList<com.daml.ledger.api.v2.CommandServiceOuterClass.SubmitAndWaitRequest>();
        var adapter = new DelegatedVoteLedger("opener","package","user",new DelegatedVoteLedger.Rpc() {
            public java.time.Instant now() { return NOW; }
            public List<com.daml.ledger.api.v2.EventOuterClass.CreatedEvent> active(String m,String e,String delegate,Set<String> readAs) { return List.of(); }
            public void submit(com.daml.ledger.api.v2.CommandServiceOuterClass.SubmitAndWaitRequest r) { sent.add(r); }
        });
        for(var choice:AttributedVoteInputs.Choice.values()) adapter.cast("opener","auth","c1","proposal","bp1",f.input("p1",choice).inputs().ballots().getFirst());
        for(var request:sent) {
            var commands=request.getCommands(); assertEquals(List.of("opener"),commands.getActAsList()); assertEquals(1,commands.getCommandsCount());
            var exercise=commands.getCommands(0).getExercise(); assertEquals("RecordDelegatedVote",exercise.getChoice()); assertEquals("auth",exercise.getContractId());
            var args=exercise.getChoiceArgument().getRecord(); assertEquals("p1",IntakeLedger.text(args,"ownerId"));
            var evidence=IntakeLedger.field(args,"evidence").getRecord(); assertEquals("9",IntakeLedger.text(evidence,"voteId")); assertEquals(SHA,IntakeLedger.field(evidence,"sha").getOptional().getValue().getText());
        }
        assertThrows(java.io.IOException.class,()->adapter.cast("p1","auth","c1","proposal","bp1",f.input("p1",AttributedVoteInputs.Choice.YES).inputs().ballots().getFirst()));
    }
    @Test void closedMissingAuthorizationWrongDelegateDigestElectorateFailWithoutWrite() {
        for(int mutation=0;mutation<5;mutation++) {
            var f=new Fake(); var s=f.state; var a=s.authorization(); var g=s.governor();
            if(mutation==0) a=null;
            if(mutation==1 || mutation==2) a=new DelegatedVoteService.Authorization(a.cid(),a.opener(),mutation==1?"wrong":a.authorizedDelegate(),a.governorCid(),mutation==2?"wrong":a.digest(),a.identities(),a.consentCids(),a.validFrom(),a.expiresAt());
            if(mutation==3) g=new DelegatedVoteService.Governor("g","opener",Set.of("p1","p2","p3","p4","other"),Set.of("p6","p7"));
            f.state=new DelegatedVoteService.Snapshot(mutation==4?NOW.plusSeconds(60):NOW,g,a,s.consents(),s.proposal(),s.ballots(),s.receipts());
            assertEquals(DelegatedVoteService.Status.BLOCKED,f.run(new DelegatedVoteService(f)).status()); assertEquals(0,f.submissions);
        }
    }
    @Test void lateInvalidParticipantPreventsAnySubmissionAndAbsentIsNotCast() {
        var f=new Fake(); var subject=f.input("p1",AttributedVoteInputs.Choice.YES).inputs().subject();
        var result=AttributedVoteInputs.prepare(subject,"run",f.config,true,true,List.of(
            new AttributedVoteInputs.Observation("h1",AttributedVoteInputs.Choice.YES,new AttributedVoteInputs.Evidence("https://github.com/org/repo/issues/1#issuecomment-9","9",SHA)),
            new AttributedVoteInputs.Observation("h6",AttributedVoteInputs.Choice.ABSTAIN,new AttributedVoteInputs.Evidence("https://github.com/org/repo/issues/1#issuecomment-9","9",SHA))));
        assertEquals(DelegatedVoteService.Status.BLOCKED,new DelegatedVoteService(f).record("opener","auth","proposal",f.config,new GitVoteTableInputs.RoundInputs("round",result)).status()); assertEquals(0,f.submissions);
        var none=AttributedVoteInputs.prepare(subject,"run",f.config,false,true,List.of());
        assertEquals(DelegatedVoteService.Status.NO_PARTICIPANTS,new DelegatedVoteService(f).record("opener","auth","proposal",f.config,new GitVoteTableInputs.RoundInputs("round",none)).status()); assertEquals(0,f.submissions);
    }
    @Test void uncertaintyCannotBeClearedByDifferentSubject() {
        var f=new Fake(); var service=new DelegatedVoteService(f); f.fail=true;
        assertEquals(DelegatedVoteService.Status.UNCERTAIN,f.run(service).status());
        f.fail=false;
        assertEquals(DelegatedVoteService.Status.UNCERTAIN,service.record("opener","auth","proposal",f.config,f.input("p2",AttributedVoteInputs.Choice.NO)).status());
        assertEquals(DelegatedVoteService.Status.UNCERTAIN,f.run(service).status()); assertEquals(1,f.submissions);
    }
    static com.daml.ledger.api.v2.ValueOuterClass.Value rec(Object... fields) {
        var r=com.daml.ledger.api.v2.ValueOuterClass.Record.newBuilder();
        for(int i=0;i<fields.length;i+=2) r.addFields(IntakeLedger.f((String)fields[i],(com.daml.ledger.api.v2.ValueOuterClass.Value)fields[i+1]));
        return com.daml.ledger.api.v2.ValueOuterClass.Value.newBuilder().setRecord(r).build();
    }
    static com.daml.ledger.api.v2.ValueOuterClass.Value party(String p) { return com.daml.ledger.api.v2.ValueOuterClass.Value.newBuilder().setParty(p).build(); }
    static com.daml.ledger.api.v2.ValueOuterClass.Value cid(String p) { return com.daml.ledger.api.v2.ValueOuterClass.Value.newBuilder().setContractId(p).build(); }
    static com.daml.ledger.api.v2.ValueOuterClass.Value list(List<com.daml.ledger.api.v2.ValueOuterClass.Value> vs) { return com.daml.ledger.api.v2.ValueOuterClass.Value.newBuilder().setList(com.daml.ledger.api.v2.ValueOuterClass.List.newBuilder().addAllElements(vs)).build(); }
    static com.daml.ledger.api.v2.ValueOuterClass.Value set(Set<String> ps) {
        var map=com.daml.ledger.api.v2.ValueOuterClass.GenMap.newBuilder();
        for(var p:ps) map.addEntries(com.daml.ledger.api.v2.ValueOuterClass.GenMap.Entry.newBuilder().setKey(party(p)).setValue(com.daml.ledger.api.v2.ValueOuterClass.Value.newBuilder().setUnit(com.google.protobuf.Empty.getDefaultInstance())));
        return rec("map",com.daml.ledger.api.v2.ValueOuterClass.Value.newBuilder().setGenMap(map).build());
    }
    static class Wire implements DelegatedVoteLedger.Rpc {
        Fake f=new Fake();
        Map<String,List<com.daml.ledger.api.v2.EventOuterClass.CreatedEvent>> rows=new HashMap<>();
        int submissions;
        Wire() {
            var config=rec("governorCid",cid("g"),"handles",list(f.config.identities().stream().map(i->rec("_1",party(i.party()),"_2",IntakeLedger.txt(i.handle()))).toList()));
            var validFrom=com.daml.ledger.api.v2.ValueOuterClass.Value.newBuilder().setTimestamp(NOW.minusSeconds(1).getEpochSecond()*1000000).build();
            var expiresAt=com.daml.ledger.api.v2.ValueOuterClass.Value.newBuilder().setTimestamp(NOW.plusSeconds(120).getEpochSecond()*1000000).build();
            put(DelegatedVoteLedger.MODULE,"ActiveIntakeAuthorization","auth",rec("opener",party("opener"),"authorizedDelegate",party("opener"),"validFrom",validFrom,"expiresAt",expiresAt,"config",config,"configDigest",IntakeLedger.txt(f.config.digest()),"consentCids",list(java.util.stream.IntStream.rangeClosed(1,7).mapToObj(i->cid("c"+i)).toList())),List.of("opener","p1","p2","p3","p4","p5","p6","p7"));
            for(int i=1;i<=7;i++) put(DelegatedVoteLedger.MODULE,"DelegatedVoteConsent","c"+i,rec("opener",party("opener"),"voter",party("p"+i),"authorizedDelegate",party("opener"),"validFrom",validFrom,"expiresAt",expiresAt,"config",config,"configDigest",IntakeLedger.txt(f.config.digest())),List.of("opener","p"+i));
            put(DelegatedVoteLedger.RULE,"AgendaGovernor","g",rec("opener",party("opener"),"permanent",set(f.state.governor().permanent()),"alternates",set(f.state.governor().alternates())),List.of("opener"));
            var deadline=RoundAuthorityCodec.optional(com.daml.ledger.api.v2.ValueOuterClass.Value.newBuilder().setTimestamp(NOW.plusSeconds(60).getEpochSecond()*1000000).build());
            put(DelegatedVoteLedger.RULE,"AgendaProposal","proposal",rec("opener",party("opener"),"roundId",IntakeLedger.txt("round"),"actionCid",cid("action"),"closesAt",deadline,"members",set(f.state.proposal().members()),"sourceSnapshot",com.daml.ledger.api.v2.ValueOuterClass.Value.newBuilder().setOptional(com.daml.ledger.api.v2.ValueOuterClass.Optional.newBuilder().setValue(rec("opener",party("opener"),"roundId",IntakeLedger.txt("round"),"observation",rec("number",com.daml.ledger.api.v2.ValueOuterClass.Value.newBuilder().setInt64(1).build(),"kind",com.daml.ledger.api.v2.ValueOuterClass.Value.newBuilder().setEnum(com.daml.ledger.api.v2.ValueOuterClass.Enum.newBuilder().setConstructor("SourceProposal")).build(),"sourceUrl",IntakeLedger.txt("https://github.com/org/repo/pull/1")),"pin",com.daml.ledger.api.v2.ValueOuterClass.Value.newBuilder().setVariant(com.daml.ledger.api.v2.ValueOuterClass.Variant.newBuilder().setConstructor("ProposalPin").setValue(rec("headCommit",IntakeLedger.txt(SHA)))).build()))).build()),List.of("opener"));
            put(DelegatedVoteLedger.RULE,"AgendaBallot","bp1",rec("opener",party("opener"),"voter",party("p1"),"roundId",IntakeLedger.txt("round"),"actionCid",cid("action"),"closesAt",deadline,"vote",com.daml.ledger.api.v2.ValueOuterClass.Value.newBuilder().setVariant(com.daml.ledger.api.v2.ValueOuterClass.Variant.newBuilder().setConstructor("Absent").setValue(com.daml.ledger.api.v2.ValueOuterClass.Value.newBuilder().setUnit(com.google.protobuf.Empty.getDefaultInstance()))).build()),List.of("opener"));
        }
        void put(String module,String entity,String id,com.daml.ledger.api.v2.ValueOuterClass.Value value,List<String> signatories) {
            rows.computeIfAbsent(module+":"+entity,k->new ArrayList<>()).add(com.daml.ledger.api.v2.EventOuterClass.CreatedEvent.newBuilder().setContractId(id).setTemplateId(IntakeLedger.id("package",module,entity)).setCreateArguments(value.getRecord()).addWitnessParties("opener").addAllSignatories(signatories).build());
        }
        public java.time.Instant now() { return NOW; }
        public List<com.daml.ledger.api.v2.EventOuterClass.CreatedEvent> active(String module,String entity,String delegate,Set<String> readAs) { assertEquals("opener",delegate); assertTrue(readAs.isEmpty()); return rows.getOrDefault(module+":"+entity,List.of()); }
        public void submit(com.daml.ledger.api.v2.CommandServiceOuterClass.SubmitAndWaitRequest request) throws java.io.IOException {
            submissions++; assertEquals(List.of("opener"),request.getCommands().getActAsList()); assertEquals(1,request.getCommands().getCommandsCount());
            var exercise=request.getCommands().getCommands(0).getExercise(); assertEquals("RecordDelegatedVote",exercise.getChoice());
            var args=exercise.getChoiceArgument().getRecord(); assertEquals("p1",IntakeLedger.text(args,"ownerId"));
            var ballots=rows.get(DelegatedVoteLedger.RULE+":AgendaBallot"); var old=ballots.getFirst();
            var b=old.getCreateArguments().toBuilder().clearFields();
            for(var field:old.getCreateArguments().getFieldsList()) b.addFields(field.getLabel().equals("vote")?IntakeLedger.f("vote",IntakeLedger.field(args,"option")):field);
            ballots.set(0,old.toBuilder().setContractId("voted").setCreateArguments(b).build());
            put(DelegatedVoteLedger.MODULE,"DelegatedVoteEvidence","receipt",rec("opener",party("opener"),"voter",party("p1"),"authorizedDelegate",party("opener"),"governorCid",cid("g"),"proposalCid",cid("proposal"),"configDigest",IntakeLedger.txt(f.config.digest()),"roundId",IntakeLedger.txt("round"),"ballotCid",cid("voted"),"option",IntakeLedger.field(args,"option"),"evidence",IntakeLedger.field(args,"evidence")),List.of("opener","p1"));
        }
    }
    @Test void actualAdapterReadsAllSevenAndReconcilesAtomicChoiceEvidence() throws Exception {
        for(var choice:AttributedVoteInputs.Choice.values()) {
            var wire=new Wire(); var adapter=new DelegatedVoteLedger("opener","package","user",wire); var service=new DelegatedVoteService(adapter);
            assertEquals(7,adapter.read("auth","proposal").consents().size());
            assertEquals(DelegatedVoteService.Status.RECORDED,service.record("opener","auth","proposal",wire.f.config,wire.f.input("p1",choice)).status());
            assertEquals(DelegatedVoteService.Status.ALREADY_RECORDED,service.record("opener","auth","proposal",wire.f.config,wire.f.input("p1",choice)).status());
            var receipt=adapter.read("auth","proposal").receipts().getFirst(); assertEquals(choice,receipt.choice()); assertEquals(SHA,receipt.evidence().sha()); assertEquals("9",receipt.evidence().commentOrVoteId()); assertEquals("voted",receipt.ballotCid()); assertEquals(1,wire.submissions);
        }
    }
    @Test void actualAdapterMissingConsentOrForeignPackageCannotSubmit() {
        for(boolean missing:List.of(true,false)) {
            var wire=new Wire(); var consents=wire.rows.get(DelegatedVoteLedger.MODULE+":DelegatedVoteConsent");
            if(missing) consents.removeLast(); else consents.set(0,consents.getFirst().toBuilder().setTemplateId(IntakeLedger.id("foreign",DelegatedVoteLedger.MODULE,"DelegatedVoteConsent")).build());
            var service=new DelegatedVoteService(new DelegatedVoteLedger("opener","package","user",wire));
            assertEquals(DelegatedVoteService.Status.BLOCKED,service.record("opener","auth","proposal",wire.f.config,wire.f.input("p1",AttributedVoteInputs.Choice.YES)).status()); assertEquals(0,wire.submissions);
        }
    }
    @Test void stageThreeShaMismatchAndSubjectUrlPreservation() throws Exception {
        var f=new Fake(); var subject=f.input("p1",AttributedVoteInputs.Choice.YES).inputs().subject();
        var mismatch=AttributedVoteInputs.prepare(subject,"run",f.config,true,true,List.of(new AttributedVoteInputs.Observation("h1",AttributedVoteInputs.Choice.YES,new AttributedVoteInputs.Evidence("https://github.com/org/repo/issues/1#issuecomment-9","9","b".repeat(40)))));
        assertEquals(AttributedVoteInputs.Routing.INVALID,mismatch.routing()); assertTrue(mismatch.ballots().isEmpty());
        var json=new com.fasterxml.jackson.databind.ObjectMapper();
        var comments=json.createArrayNode(); var c=comments.addObject(); c.put("id",9); c.put("html_url","https://github.com/org/repo/pull/1#issuecomment-9");
        c.putObject("user").put("login","git-vote[bot]").put("type","Bot").put("id",106591916L);
        c.put("body","## Vote closed\n### Binding votes (1)\n| User | Vote | Time |\n| --- | --- | --- |\n| @h1 | Abstain | now |");
        var result=GitVoteTableInputs.extract(subject,"run",f.config,comments,true);
        assertEquals(AttributedVoteInputs.Routing.PRESENT,result.routing()); assertEquals(subject,result.subject());
        assertEquals(subject,result.ballots().getFirst().subject()); assertEquals(SHA,result.ballots().getFirst().evidence().sha()); assertEquals(c.path("html_url").asText(),result.ballots().getFirst().evidence().url());
        c.put("html_url","https://github.com/org/other/pull/1#issuecomment-9");
        assertEquals(AttributedVoteInputs.Routing.INVALID,GitVoteTableInputs.extract(subject,"run",f.config,comments,true).routing());
    }
    @Test void independentlyEncodedEnumBallotsAndReceiptsReconcile() throws Exception {
        for(String constructor:List.of("Yes","No")) {
            var wire=new Wire();
            var enumValue=com.daml.ledger.api.v2.ValueOuterClass.Value.newBuilder().setEnum(com.daml.ledger.api.v2.ValueOuterClass.Enum.newBuilder().setConstructor(constructor)).build();
            var voted=com.daml.ledger.api.v2.ValueOuterClass.Value.newBuilder().setVariant(com.daml.ledger.api.v2.ValueOuterClass.Variant.newBuilder().setConstructor("Voted").setValue(enumValue)).build();
            var ballots=wire.rows.get(DelegatedVoteLedger.RULE+":AgendaBallot");
            var old=ballots.getFirst(); var record=old.getCreateArguments().toBuilder().clearFields();
            for(var field:old.getCreateArguments().getFieldsList()) record.addFields(field.getLabel().equals("vote")?IntakeLedger.f("vote",voted):field);
            ballots.set(0,old.toBuilder().setCreateArguments(record).build());
            var sha=com.daml.ledger.api.v2.ValueOuterClass.Value.newBuilder().setOptional(com.daml.ledger.api.v2.ValueOuterClass.Optional.newBuilder().setValue(IntakeLedger.txt(SHA))).build();
            wire.put(DelegatedVoteLedger.MODULE,"DelegatedVoteEvidence","independent",rec("opener",party("opener"),"voter",party("p1"),"authorizedDelegate",party("opener"),"governorCid",cid("g"),"proposalCid",cid("proposal"),"configDigest",IntakeLedger.txt(wire.f.config.digest()),"roundId",IntakeLedger.txt("round"),"ballotCid",cid("bp1"),"option",voted,"evidence",rec("reference",IntakeLedger.txt("https://github.com/org/repo/pull/1#issuecomment-9"),"voteId",IntakeLedger.txt("9"),"sha",sha)),List.of("opener","p1"));
            var adapter=new DelegatedVoteLedger("opener","package","user",wire);
            var expected=constructor.equals("Yes")?AttributedVoteInputs.Choice.YES:AttributedVoteInputs.Choice.NO;
            assertEquals(expected,adapter.read("auth","proposal").ballots().getFirst().choice());
            assertEquals(expected,adapter.read("auth","proposal").receipts().getFirst().choice());
            assertEquals(DelegatedVoteService.Status.ALREADY_RECORDED,new DelegatedVoteService(adapter).record("opener","auth","proposal",wire.f.config,wire.f.input("p1",expected)).status());
            assertEquals(0,wire.submissions);
        }
    }
    @Test void actualSnapshotSubjectMismatchPreventsSubmission() {
        for(var subject:List.of(new AttributedVoteInputs.Subject("org/other",1,"proposal",SHA),
                new AttributedVoteInputs.Subject("org/repo",2,"proposal",SHA),
                new AttributedVoteInputs.Subject("org/repo",1,"milestone",SHA),
                new AttributedVoteInputs.Subject("org/repo",1,"proposal","b".repeat(40)))) {
            var wire=new Wire(); var inputs=AttributedVoteInputs.prepare(subject,"run",wire.f.config,true,true,List.of(new AttributedVoteInputs.Observation("h1",AttributedVoteInputs.Choice.YES,new AttributedVoteInputs.Evidence("https://github.com/"+subject.repository()+"/issues/"+subject.number()+"#issuecomment-9","9",subject.sha()))));
            var service=new DelegatedVoteService(new DelegatedVoteLedger("opener","package","user",wire));
            assertEquals(DelegatedVoteService.Status.BLOCKED,service.record("opener","auth","proposal",wire.f.config,new GitVoteTableInputs.RoundInputs("round",inputs)).status());
            assertEquals(0,wire.submissions);
        }
    }
    @Test void castBallotWithoutReceiptRemainsBlocked() {
        var f=new Fake(); f.replace(List.of(Fake.ballot("p1",AttributedVoteInputs.Choice.YES)),List.of());
        assertEquals(DelegatedVoteService.Status.BLOCKED,f.run(new DelegatedVoteService(f)).status()); assertEquals(0,f.submissions);
    }
    @Test void missingActualSourceSnapshotBlocksBeforeSubmission() {
        var wire=new Wire(); var proposals=wire.rows.get(DelegatedVoteLedger.RULE+":AgendaProposal");
        var old=proposals.getFirst(); var record=old.getCreateArguments().toBuilder().clearFields();
        for(var field:old.getCreateArguments().getFieldsList()) record.addFields(field.getLabel().equals("sourceSnapshot")?IntakeLedger.f("sourceSnapshot",com.daml.ledger.api.v2.ValueOuterClass.Value.newBuilder().setOptional(com.daml.ledger.api.v2.ValueOuterClass.Optional.getDefaultInstance()).build()):field);
        proposals.set(0,old.toBuilder().setCreateArguments(record).build());
        var service=new DelegatedVoteService(new DelegatedVoteLedger("opener","package","user",wire));
        assertEquals(DelegatedVoteService.Status.BLOCKED,service.record("opener","auth","proposal",wire.f.config,wire.f.input("p1",AttributedVoteInputs.Choice.YES)).status()); assertEquals(0,wire.submissions);
    }
    @Test void voteEncodingNeverUsesAbsent() {
        for (var choice : AttributedVoteInputs.Choice.values()) {
            var value = DelegatedVoteLedger.option(choice).getVariant();
            assertEquals(choice == AttributedVoteInputs.Choice.ABSTAIN ? "Abstained" : "Voted", value.getConstructor());
            if (choice != AttributedVoteInputs.Choice.ABSTAIN) {
                assertTrue(value.getValue().hasEnum());
                assertFalse(value.getValue().hasVariant());
                assertEquals(choice == AttributedVoteInputs.Choice.YES ? "Yes" : "No", value.getValue().getEnum().getConstructor());
            }
        }
    }
}
