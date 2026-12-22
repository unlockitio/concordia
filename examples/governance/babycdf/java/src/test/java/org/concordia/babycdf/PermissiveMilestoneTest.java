// SPDX-License-Identifier: Apache-2.0
package org.concordia.babycdf;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class PermissiveMilestoneTest {
    static SourceObservation parse(long number,String title,String body,boolean pulls) throws Exception {
        var row=new ObjectMapper().createObjectNode().put("number",number).put("title",title)
                .put("body",body).put("state","open")
                .put("html_url","https://github.com/canton-foundation/canton-dev-fund/"+(pulls?"pull/":"issues/")+number)
                .put("updated_at","2026-01-01T00:00:00Z").putNull("merged_at");
        return SourceObservation.parse(row,pulls,Instant.parse("2026-01-02T00:00:00Z"));
    }
    @Test void unresolvedCandidatesAreRetainedWithoutInventingParents() throws Exception {
        var titles=List.of("Delivery MILESTONE without an ordinal","Project #53 Milestone 1",
                "Project #53 - Milestone 1: Delivery","Project #540 - Milestone 1: Delivery",
                "Milestone bot update PR: #53");
        var bodies=List.of("","","_Originally posted by @author in https://github.com/canton-foundation/canton-dev-fund/issues/54#issuecomment-1_","","");
        var reasons=List.of(SourceObservation.TITLE_UNRECOGNIZED,SourceObservation.TRAILER_MISSING,
                SourceObservation.PARENT_MISMATCH,SourceObservation.PARENT_SELF,SourceObservation.TITLE_UNRECOGNIZED);
        for(int i=0;i<titles.size();i++) {
            var observation=parse(540,titles.get(i),bodies.get(i),false);
            assertNotNull(observation,titles.get(i));
            assertEquals(SourceObservation.Kind.MILESTONE,observation.kind());
            assertNull(observation.parentPR());
            assertEquals("",observation.linkEvidence());
            assertEquals(reasons.get(i),SourceObservation.milestoneLink(540,titles.get(i),bodies.get(i)).rejection());
        }
    }
    @org.junit.jupiter.api.io.TempDir java.nio.file.Path journal;
    @Test void unresolvedCredentialRoundTripsAndBatchNeverOpens() throws Exception {
        var source=parse(540,"Milestone bot PR: #53","",false);
        var encoded=SourceCatalogueCodec.observation(source);
        String fingerprint=SourceCatalogueDigest.digest(encoded.getRecord());
        var credential=com.daml.ledger.api.v2.EventOuterClass.CreatedEvent.newBuilder()
                .setContractId("credential").addSignatories("opener")
                .setCreateArguments(SourceCatalogueCodec.record("opener",
                        com.daml.ledger.api.v2.ValueOuterClass.Value.newBuilder().setParty("opener").build(),
                        "repo",SourceCatalogueCodec.text(SourceCatalogueCodec.REPOSITORY),"observation",encoded,
                        "fingerprint",SourceCatalogueCodec.text(fingerprint),"version",SourceCatalogueCodec.integer(1),
                        "previousDigest",SourceOpenerLedger.none()).getRecord()).build();
        var decoded=CanonicalSourceCredential.decode(credential,"opener").observation();
        assertEquals(source.parentPR(),decoded.parentPR());
        assertEquals(source.number(),decoded.number());
        assertEquals("",decoded.linkEvidence());
        assertThrows(java.io.IOException.class,()->CanonicalSourceCredential.decode(
                credential.toBuilder().clearSignatories().addSignatories("foreign").build(),"opener"));
        var requests=new java.util.ArrayList<String>();
        var submissions=new java.util.ArrayList<com.daml.ledger.api.v2.CommandServiceOuterClass.SubmitAndWaitRequest>();
        var rpc=new SourceOpenerLedger.Rpc() {
            public Instant now(){return source.observedAt();}
            public List<com.daml.ledger.api.v2.EventOuterClass.CreatedEvent> active(String module,String entity){
                requests.add(entity);
                return entity.equals("SourceObservationCredential")?List.of(credential):List.of();
            }
            public void submit(com.daml.ledger.api.v2.CommandServiceOuterClass.SubmitAndWaitRequest request){submissions.add(request);}
        };
        String pkg="a".repeat(64);
        var proof=new IntakeLedger("opener",pkg,pkg,"gov","user",journal.toRealPath(),r->{fail("unexpected proof submit");},(p,m,e)->List.of(),false);
        try(var ledger=new SourceOpenerLedger("opener",pkg,"gov","user",rpc,proof)) {
            assertEquals(List.of(540L),ledger.inventory("milestone"));
            assertTrue(ledger.milestoneParents().isEmpty());
            var catalogue=new IntakeBatchDriver.Catalogue() {
                public List<Long> inventory(String kind)throws java.io.IOException{return ledger.inventory("milestone");}
                public java.util.Map<Long,Instant> sourceUpdates()throws java.io.IOException{return ledger.sourceUpdates();}
                public java.util.Map<Long,Long> milestoneParents()throws java.io.IOException{return ledger.milestoneParents();}
                public java.util.Map<Long,SourceOpenerLedger.ParentState> parentStates(java.util.Set<Long> parents)throws java.io.IOException{
                    assertTrue(parents.isEmpty());return ledger.parentStates(parents);
                }
            };
            var queue=new IntakeBatchDriverTest.Queue();
            var chunk=new IntakeBatchDriverTest.Chunk(queue);
            var driver=new IntakeBatchDriver(new IntakeBatchConfig("milestones",1,50),catalogue,chunk,queue,
                    IntakeBatchDriverTest.noVotes(),line->{});
            assertEquals(0,driver.partition().batchCount());
            var empty=assertThrows(IllegalArgumentException.class,driver::run);
            assertTrue(empty.getMessage().contains("0 batches"));
            assertTrue(chunk.collected.isEmpty());
            assertEquals(0,queue.submissions);
            assertTrue(submissions.isEmpty());
            assertFalse(requests.contains("ApprovedGrantProposal"));
        }
    }
    @Test void mixedBatchRunsOnlyEligibleMilestoneWithoutLookingUpUnresolvedParent() throws Exception {
        var unresolved=parse(540,"Milestone bot PR: #53","",false);
        var eligible=parse(541,"Project #53 - Milestone 1: Delivery","",false);
        var credentials=new java.util.ArrayList<com.daml.ledger.api.v2.EventOuterClass.CreatedEvent>();
        for(var source:List.of(unresolved,eligible)) {
            var encoded=SourceCatalogueCodec.observation(source);
            credentials.add(com.daml.ledger.api.v2.EventOuterClass.CreatedEvent.newBuilder()
                    .setContractId("credential-"+source.number()).addSignatories("opener")
                    .setCreateArguments(SourceCatalogueCodec.record("opener",
                            com.daml.ledger.api.v2.ValueOuterClass.Value.newBuilder().setParty("opener").build(),
                            "repo",SourceCatalogueCodec.text(SourceCatalogueCodec.REPOSITORY),"observation",encoded,
                            "fingerprint",SourceCatalogueCodec.text(SourceCatalogueDigest.digest(encoded.getRecord())),
                            "version",SourceCatalogueCodec.integer(1),"previousDigest",SourceOpenerLedger.none()).getRecord()).build());
        }
        var approval=SourceOpenerParentGateTest.approval(53);
        var submissions=new java.util.ArrayList<com.daml.ledger.api.v2.CommandServiceOuterClass.SubmitAndWaitRequest>();
        var rpc=new SourceOpenerLedger.Rpc() {
            public Instant now(){return unresolved.observedAt();}
            public List<com.daml.ledger.api.v2.EventOuterClass.CreatedEvent> active(String module,String entity){
                return entity.equals("SourceObservationCredential")?credentials:
                        entity.equals("ApprovedGrantProposal")?List.of(approval):List.of();
            }
            public void submit(com.daml.ledger.api.v2.CommandServiceOuterClass.SubmitAndWaitRequest request){submissions.add(request);}
        };
        String pkg="a".repeat(64);
        var proof=new IntakeLedger("opener",pkg,pkg,"gov","user",journal.toRealPath(),r->{fail("unexpected proof submit");},(p,m,e)->List.of(),false);
        try(var ledger=new SourceOpenerLedger("opener",pkg,"gov","user",rpc,proof)) {
            assertEquals(List.of(540L,541L),ledger.inventory("milestone"));
            var lookups=new java.util.ArrayList<java.util.Set<Long>>();
            var catalogue=new IntakeBatchDriver.Catalogue() {
                public List<Long> inventory(String kind)throws java.io.IOException{return ledger.inventory(kind);}
                public java.util.Map<Long,Instant> sourceUpdates()throws java.io.IOException{return ledger.sourceUpdates();}
                public java.util.Map<Long,Long> milestoneParents()throws java.io.IOException{return ledger.milestoneParents();}
                public java.util.Map<Long,SourceOpenerLedger.ParentState> parentStates(java.util.Set<Long> parents)throws java.io.IOException{
                    lookups.add(java.util.Set.copyOf(parents));
                    assertEquals(java.util.Set.of(53L),parents);
                    return ledger.parentStates(parents);
                }
            };
            var queue=new IntakeBatchDriverTest.Queue();
            var chunk=new IntakeBatchDriverTest.Chunk(queue);
            var driver=new IntakeBatchDriver(new IntakeBatchConfig("milestones",1,50),catalogue,chunk,queue,
                    IntakeBatchDriverTest.noVotes(),line->{});
            assertDoesNotThrow(driver::run);
            assertEquals(List.of(java.util.Set.of(53L)),lookups);
            assertEquals(List.of(541L),chunk.collected);
            assertEquals(1,queue.submissions);
            assertEquals(List.of(541L),queue.snapshot().stream().map(row->row.binding().number()).toList());
            assertTrue(queue.snapshot().stream().allMatch(row->row.state()==SourceOpenerQueue.State.proven_open));
            assertTrue(submissions.isEmpty(),"no direct ledger or ApprovedMilestone submission");
        }
    }
    @Test void malformedCandidateStillFailsPageParsing() throws Exception {
        var row=new ObjectMapper().createObjectNode().put("number",540).put("title","Milestone")
                .put("body","").put("state","open")
                .put("html_url","https://github.com/canton-foundation/canton-dev-fund/issues/540")
                .put("updated_at","not-a-time");
        assertThrows(java.io.IOException.class,()->SourceObservation.parse(row,false,Instant.parse("2026-01-02T00:00:00Z")));
    }
    @Test void sourcePageReportsRetainedUnresolvedReasonsSeparately() throws Exception {
        var logs=new java.util.ArrayList<String>();
        String body="["+GitHubSourcePagesTest.row(540,"Milestone bot PR: #53","",false)+"]";
        var pages=new GitHubSourcePages((uri,timeout)->new GitHubDiscovery.Response(200,List.of(),body),
                GitHubSourcePagesTest.CLOCK,logs::add);
        var page=pages.next(GitHubSourcePagesTest.cp("full-v1:issues:1:0:"));
        assertEquals(1,page.items().size());
        assertNull(page.items().getFirst().parentPR());
        assertEquals(List.of("[Intake] source page issues:1 milestone candidates observed unresolved=1 milestone_title_unrecognized=1[#540]"),logs);
        assertTrue(logs.stream().noneMatch(line->line.contains("rejected")));
    }
    @Test void pullsKeepProposalPrecedenceAndOrdinaryIssuesRemainExcluded() throws Exception {
        assertEquals(SourceObservation.Kind.PROPOSAL,parse(53,"Milestone bot PR: #12","",true).kind());
        assertNull(parse(540,"ordinary issue","",false));
        var row=new ObjectMapper().createObjectNode().put("number",540).put("title","Milestone");
        row.putObject("pull_request");
        assertNull(SourceObservation.parse(row,false,Instant.parse("2026-01-02T00:00:00Z")));
    }
}
