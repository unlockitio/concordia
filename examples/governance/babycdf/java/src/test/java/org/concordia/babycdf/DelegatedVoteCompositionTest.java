package org.concordia.babycdf;

import com.daml.ledger.api.v2.*;
import com.fasterxml.jackson.databind.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.concordia.babycdf.DelegatedVoteServiceTest.*;

class DelegatedVoteCompositionTest {
    @TempDir Path root;
    static final String REPO = SourceEvidenceCollector.REPO;
    static final Instant AT = Instant.parse("2026-01-01T00:00:00Z");
    final ObjectMapper json = new ObjectMapper();

    JsonNode issue() throws java.io.IOException {
        return json.readTree("{\"body\":\"proposal\",\"updated_at\":\"2025-12-31T00:00:00Z\"}");
    }
    JsonNode comments(long number, boolean multiple, boolean missing) {
        var rows = json.createArrayNode();
        add(rows,number,11,"/vote",AT.minusSeconds(30),false);
        add(rows,number,12,"## Vote created (#"+number+")",AT.minusSeconds(29),true);
        if(!missing) add(rows,number,13,"## Vote closed\n**passed**\nIn favor: `100%`\n| 1 | 0 | 0 | 6 |\n### Binding votes (1)\n| User | Vote | Time |\n| --- | --- | --- |\n| @h1 | In favor | now |",AT.minusSeconds(20),true);
        if(multiple) {
            add(rows,number,21,"/vote",AT.minusSeconds(10),false);
            add(rows,number,22,"## Vote created (#"+number+")",AT.minusSeconds(9),true);
        }
        return rows;
    }
    void add(com.fasterxml.jackson.databind.node.ArrayNode rows,long number,long id,String body,Instant at,boolean bot) {
        var row=rows.addObject().put("id",id).put("body",body).put("created_at",at.toString()).put("updated_at",at.toString());
        row.put("issue_url","https://api.github.com/repos/"+REPO+"/issues/"+number);
        row.put("html_url","https://github.com/"+REPO+"/issues/"+number+"#issuecomment-"+id);
        row.putObject("user").put("login",bot?"git-vote[bot]":"h1").put("type",bot?"Bot":"User").put("id",bot?106591916L:1L);
    }
    SourceEvidenceCollector collector(long number,boolean multiple,boolean missing) {
        return new SourceEvidenceCollector(new SourceEvidenceFetch((uri,etag)-> {
            String body=uri.getPath().endsWith("/comments")?comments(number,multiple,missing).toString():uri.getPath().endsWith("/events")?"[]":issue().toString();
            return new SourceEvidenceFetch.Response(200,body.getBytes(java.nio.charset.StandardCharsets.UTF_8),"","",Map.of());
        },Clock.fixed(AT,ZoneOffset.UTC)));
    }
    String round(String kind,long number) { return REPO+(kind.equals("proposal")?"/pull/"+number:"/issues/"+number+"/comments/11"); }

    Wire wire(String kind,long number) throws Exception {
        var wire=new Wire();
        String round=round(kind,number);
        var proposals=wire.rows.get(DelegatedVoteLedger.RULE+":AgendaProposal");
        var event=proposals.getFirst();
        var p=event.getCreateArguments();
        var snapshot=IntakeLedger.field(p,"sourceSnapshot").getOptional().getValue().getRecord();
        var observation=rec("number",ValueOuterClass.Value.newBuilder().setInt64(number).build(),
                "kind",ValueOuterClass.Value.newBuilder().setEnum(ValueOuterClass.Enum.newBuilder().setConstructor(kind.equals("proposal")?"SourceProposal":"SourceMilestone")).build(),
                "sourceUrl",IntakeLedger.txt("https://github.com/"+REPO+(kind.equals("proposal")?"/pull/":"/issues/")+number));
        var pin=ValueOuterClass.Value.newBuilder().setVariant(ValueOuterClass.Variant.newBuilder().setConstructor(kind.equals("proposal")?"ProposalPin":"DeliveryPin")
                .setValue(rec(kind.equals("proposal")?"headCommit":"deliveryCommit",IntakeLedger.txt(SHA)))).build();
        var copied=rec("opener",party("opener"),"roundId",IntakeLedger.txt(round),"observation",observation,"pin",pin);
        var changed=p.toBuilder().clearFields();
        for(var field:p.getFieldsList()) changed.addFields(switch(field.getLabel()) {
            case "roundId" -> IntakeLedger.f("roundId",IntakeLedger.txt(round));
            case "sourceSnapshot" -> IntakeLedger.f("sourceSnapshot",ValueOuterClass.Value.newBuilder().setOptional(ValueOuterClass.Optional.newBuilder().setValue(copied)).build());
            default -> field;
        });
        proposals.set(0,event.toBuilder().setCreateArguments(changed).build());
        var ballots=wire.rows.get(DelegatedVoteLedger.RULE+":AgendaBallot");
        var b=ballots.getFirst();var args=b.getCreateArguments().toBuilder().clearFields();
        for(var field:b.getCreateArguments().getFieldsList()) args.addFields(field.getLabel().equals("roundId")?IntakeLedger.f("roundId",IntakeLedger.txt(round)):field);
        ballots.set(0,b.toBuilder().setCreateArguments(args).build());
        return wire;
    }
    DelegatedVoteLedger.Rpc transport(Wire wire,String round) {
        return new DelegatedVoteLedger.Rpc() {
            public Instant now(){return AT;}
            public List<EventOuterClass.CreatedEvent> active(String m,String e,String d,Set<String> readAs){return wire.active(m,e,d,readAs);}
            public void submit(CommandServiceOuterClass.SubmitAndWaitRequest request) throws java.io.IOException {
                wire.submit(request);
                var receipts=wire.rows.get(DelegatedVoteLedger.MODULE+":DelegatedVoteEvidence");
                var receipt=receipts.getLast();var changed=receipt.getCreateArguments().toBuilder().clearFields();
                for(var field:receipt.getCreateArguments().getFieldsList()) changed.addFields(field.getLabel().equals("roundId")?IntakeLedger.f("roundId",IntakeLedger.txt(round)):field);
                receipts.set(receipts.size()-1,receipt.toBuilder().setCreateArguments(changed).build());
            }
        };
    }
    Map<String,String> environment() throws Exception {
        var document=json.createObjectNode();var identities=document.putArray("identities");
        for(int i=1;i<=7;i++)identities.addObject().put("party","p"+i).put("handle","h"+i);
        Path file=root.resolve("identities.json");Files.writeString(file,document.toString());
        return Map.of(DelegatedIdentityFile.PATH,file.toString(),DelegatedIdentityFile.GOVERNOR,"g");
    }
    @Test void actualCompositionRecordsProposalAndMilestoneAndReconcilesRepeats() throws Exception {
        for(String kind:List.of("proposal","milestone")) {
            long number=kind.equals("proposal")?701:903;
            Path journal=Files.createDirectory(root.resolve(kind)).toRealPath();
            var wire=wire(kind,number);var rpc=transport(wire,round(kind,number));
            int[] catalogued={0};
            try(var composition=IntakeComposition.configured(environment(),"opener","package","g","user",journal,
                    ()->{catalogued[0]++;return "opened";},()->rpc,()->collector(number,false,false),Clock.fixed(AT,ZoneOffset.UTC))) {
                assertEquals("configured (electorate matched)",composition.voteStatus());
                var cycle=composition.cycle();
                assertFalse(cycle.catalogueFailed());assertFalse(cycle.votesFailed(),cycle.votesFailure());
                assertEquals("votes recorded=1",cycle.votes());assertEquals(1,wire.submissions);
                var snapshot=new DelegatedVoteLedger("opener","package","user",rpc).read("auth","proposal");
                assertEquals(1,snapshot.receipts().size());var receipt=snapshot.receipts().getFirst();
                assertEquals("p1",receipt.voter());assertEquals(round(kind,number),receipt.roundId());
                assertEquals("13",receipt.evidence().commentOrVoteId());assertEquals(SHA,receipt.evidence().sha());
                assertEquals(AttributedVoteInputs.Choice.YES,receipt.choice());
                assertEquals("votes already_recorded=1",composition.cycle().votes());
                assertEquals(1,wire.submissions);assertEquals(2,catalogued[0]);
            }
        }
    }
    @Test void oneProposalIntervalBindsTheActualOpeningRound() throws Exception {
        long n=701;var subject=new AttributedVoteInputs.Subject(REPO,n,"proposal",SHA);
        var input=new DelegatedVoteEvidence(collector(n,false,false),Clock.fixed(AT,ZoneOffset.UTC),new Fake().config)
                .round(new DelegatedVoteScanner.Topic("proposal",round("proposal",n),"auth",subject));
        assertEquals(round("proposal",n),input.roundId());assertEquals(AttributedVoteInputs.Routing.PRESENT,input.inputs().routing());
        assertEquals(List.of("p1"),input.inputs().ballots().stream().map(AttributedVoteInputs.Ballot::party).toList());
    }
    @Test void ambiguousOrMissingProposalResultNeverSubmitsOrFallsBack() throws Exception {
        for(boolean multiple:List.of(true,false)) {
            long n=701;var wire=wire("proposal",n);var rpc=transport(wire,round("proposal",n));
            Path journal=Files.createDirectory(root.resolve("blocked-"+multiple)).toRealPath();
            try(var composition=IntakeComposition.configured(environment(),"opener","package","g","user",journal,
                    ()->"opened",()->rpc,()->collector(n,multiple,!multiple),Clock.fixed(AT,ZoneOffset.UTC))) {
                var cycle=composition.cycle();assertEquals("opened",cycle.catalogue());
                assertEquals("votes blocked=1",cycle.votes());assertEquals(0,wire.submissions);
                assertTrue(wire.rows.getOrDefault(DelegatedVoteLedger.MODULE+":DelegatedVoteEvidence",List.of()).isEmpty());
            }
        }
    }
}
