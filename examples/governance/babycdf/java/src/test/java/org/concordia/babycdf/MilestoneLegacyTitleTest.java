// SPDX-License-Identifier: Apache-2.0
package org.concordia.babycdf;

import org.junit.jupiter.api.Test;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicLong;
import static org.junit.jupiter.api.Assertions.*;

class MilestoneLegacyTitleTest {
    static final String ISSUES="https://github.com/canton-foundation/canton-dev-fund/issues/";
    static final JsonNode PUBLIC=load();
    static JsonNode load() {
        try(var in=MilestoneLegacyTitleTest.class.getResourceAsStream("public-milestone-issues.json")) {
            return new ObjectMapper().readTree(in);
        } catch(Exception e) { throw new IllegalStateException(e); }
    }
    static String title(long n){return PUBLIC.get(Long.toString(n)).get("title").textValue();}
    static String body(long n){return PUBLIC.get(Long.toString(n)).get("body").textValue();}
    static String trailer(String user,String parent,String comment) {
        return "_Originally posted by @"+user+" in "+ISSUES+parent+"#issuecomment-"+comment+"_\r\n ";
    }
    static String row(long n,String title,String body){return GitHubSourcePagesTest.rowUnchecked(n,title,body,false);}
    static SourceObservation parse(long n,String title,String body)throws Exception {
        return SourceObservation.parse(new ObjectMapper().readTree(row(n,title,body)),false,GitHubSourcePagesTest.CLOCK.instant());
    }
    static String reason(long n,String title,String body)throws Exception {
        return SourceObservation.milestoneRejection(new ObjectMapper().readTree(row(n,title,body)));
    }
    static String withoutTrailer(String body){return body.substring(0,body.lastIndexOf("_Originally posted by"));}

    @Test void publicFixturesEndWithTheirTrailer() {
        for(long n:List.of(199L,210L,221L,434L,450L)) assertTrue(body(n).matches("(?s).*_Originally posted by @[^\\s]+ in "
                +java.util.regex.Pattern.quote(ISSUES)+"[0-9]+#issuecomment-[0-9]+_\\s*"),Long.toString(n));
    }
    @Test void currentTitlesKeepTitleConventionParent()throws Exception {
        var o434=parse(434,title(434),body(434));
        assertEquals(97L,o434.parentPR());assertEquals("title convention: "+title(434),o434.linkEvidence());
        var o450=parse(450,title(450),body(450));
        assertEquals(94L,o450.parentPR());assertEquals("title convention: "+title(450),o450.linkEvidence());
        assertEquals(10L,parse(12,"Grant #10 - Milestone 1: work","").parentPR());
        assertNull(reason(434,title(434),body(434)));
    }
    @Test void legacyTitlesWithMatchingTrailerAreCataloguedWithTrailerParent()throws Exception {
        for(var c:Map.of(199L,32L,210L,53L,221L,159L).entrySet()) {
            long n=c.getKey();
            var o=parse(n,title(n),body(n));
            assertEquals(SourceObservation.Kind.MILESTONE,o.kind());
            assertEquals(c.getValue(),o.parentPR());
            assertTrue(o.linkEvidence().startsWith("body trailer: "+ISSUES+c.getValue()+"#issuecomment-"));
            assertNull(reason(n,title(n),body(n)));
        }
    }
    @Test void titleNumberNeverLinksAlone()throws Exception {
        assertNull(parse(199,title(199),withoutTrailer(body(199))).parentPR());
        assertEquals(SourceObservation.TRAILER_MISSING,reason(199,title(199),withoutTrailer(body(199))));
        String other=body(221).replace("/issues/159#","/issues/158#");
        assertNull(parse(221,title(221),other).parentPR());
        assertEquals(SourceObservation.PARENT_MISMATCH,reason(221,title(221),other));
    }
    @Test void currentTitleTrailerMismatchRemainsUnresolved()throws Exception {
        String body=body(434).replace("/issues/97#","/issues/96#");
        assertNull(parse(434,title(434),body).parentPR());
        assertEquals(SourceObservation.PARENT_MISMATCH,reason(434,title(434),body));
    }
    @Test void currentTitleWithMultipleOrMalformedTrailerIsAcceptedByTitle()throws Exception {
        for(String body:List.of(body(434)+trailer("pedrodneves","96","1"),
                body(434).replace("#issuecomment-4659100925","#discussion_r1"),
                body(434).replace("canton-foundation/canton-dev-fund","evil/canton-dev-fund"))) {
            var o=parse(434,title(434),body);
            assertEquals(97L,o.parentPR(),body);assertEquals("title convention: "+title(434),o.linkEvidence());
        }
    }
    @Test void multipleForeignMalformedOrNonFinalTrailersRemainUnresolved()throws Exception {
        List<String> bodies=List.of(
                body(210)+"\r\n"+trailer("hythloda","53","1"),
                body(210).replace("canton-foundation/canton-dev-fund","evil/canton-dev-fund"),
                body(210).replace("canton-foundation/canton-dev-fund","canton-foundation/canton-dev-fund-fork"),
                body(210).replace("/issues/53#","/pull/53#"),
                body(210).replace("#issuecomment-4254774313","#issuecomment-"),
                body(210).replace("#issuecomment-4254774313","#discussion_r1"),
                body(210)+"\r\nEdited after the trailer.");
        for(String body:bodies) {
            assertNull(parse(210,title(210),body).parentPR(),body);
            assertEquals(SourceObservation.TRAILER_MISSING,reason(210,title(210),body),body);
        }
    }
    @Test void unrecognizedMilestoneTitleIsRetainedAndOrdinaryIssuesIgnored()throws Exception {
        assertNull(parse(300,"Milestone planning question",body(210)).parentPR());
        assertEquals(SourceObservation.TITLE_UNRECOGNIZED,reason(300,"Milestone planning question",body(210)));
        assertNull(parse(301,"Ordinary issue",body(210)));
        assertNull(reason(301,"Ordinary issue",body(210)));
        assertNull(SourceObservation.milestoneRejection(new ObjectMapper().readTree("{\"number\":5,\"title\":\"A #1 Milestone 2\",\"pull_request\":{}}")));
    }
    @Test void overflowAndSelfReferenceRemainUnresolved()throws Exception {
        String huge="12345678901234567890";
        assertEquals(SourceObservation.TRAILER_MISSING,reason(210,title(210),withoutTrailer(body(210))+trailer("hythloda",huge,"4254774313")));
        assertEquals(SourceObservation.TITLE_UNRECOGNIZED,reason(434,"Token Standard V2 #"+huge+" - Milestone 4: x",body(434)));
        assertEquals(SourceObservation.TITLE_UNRECOGNIZED,reason(210,"ISS-Based BFT #"+huge+" Milestone 3",body(210)));
        assertEquals(SourceObservation.PARENT_SELF,reason(53,title(210),body(210)));
        assertEquals(SourceObservation.PARENT_SELF,reason(97,title(434),body(434)));
        assertNull(parse(53,title(210),body(210)).parentPR());
    }
    @Test void sourcePagesRetainAndLogUnresolvedWithoutFailingPage()throws Exception {
        String huge="12345678901234567890";
        List<String> logs=new ArrayList<>();
        String issues="["+String.join(",",row(199,title(199),body(199)),
                row(210,title(210),withoutTrailer(body(210))),
                row(221,title(221),body(221).replace("/issues/159#","/issues/32#")),
                row(300,"Milestone planning question",""),
                row(301,"Ordinary issue",""),
                row(302,title(210),withoutTrailer(body(210))+trailer("hythloda",huge,"1")),
                row(303,"Token Standard V2 #"+huge+" - Milestone 4: x",body(434)),
                row(97,title(434),body(434)),
                row(434,title(434),body(434)))+"]";
        var pages=new GitHubSourcePages((uri,t)->new GitHubDiscovery.Response(200,List.of(),issues),GitHubSourcePagesTest.CLOCK,logs::add);
        var page=pages.next(GitHubSourcePagesTest.cp("full-v1:issues:1:0:"));
        assertTrue(page.complete());
        assertEquals(List.of(199L,210L,221L,300L,302L,303L,97L,434L),page.items().stream().map(SourceObservation::number).toList());
        assertEquals(32L,page.items().getFirst().parentPR());
        assertEquals(List.of("[Intake] source page issues:1 milestone candidates observed unresolved=6"
                +" milestone_parent_mismatch=1[#221] milestone_parent_self=1[#97] milestone_parent_trailer_missing=2[#210,#302]"
                +" milestone_title_unrecognized=2[#300,#303]"),logs);
        logs.clear();
        new GitHubSourcePages((uri,t)->new GitHubDiscovery.Response(200,List.of(),"["+row(434,title(434),body(434))+"]"),
                GitHubSourcePagesTest.CLOCK,logs::add).next(GitHubSourcePagesTest.cp("full-v1:issues:1:0:"));
        assertTrue(logs.isEmpty());
    }
    @Test void discoveryInventoryCountsAndRendersUnresolved()throws Exception {
        String issues="["+String.join(",",row(199,title(199),body(199)),
                row(210,title(210),body(210).replace("/issues/53#","/issues/54#")),
                row(301,"Ordinary issue",""),
                row(450,title(450),body(450)))+"]";
        var discovery=new GitHubDiscovery((uri,t)->new GitHubDiscovery.Response(200,List.of(),
                uri.getPath().endsWith("pulls")?"[]":issues),GitHubDiscovery.Limits.defaults(),
                Clock.fixed(Instant.parse("2026-11-20T12:00:00Z"),ZoneOffset.UTC),new AtomicLong()::get);
        var report=discovery.discover();
        assertTrue(report.complete());
        assertEquals(Set.of(199L,450L),report.issues().milestoneIssueNumbers());
        assertEquals(Map.of(210L,SourceObservation.PARENT_MISMATCH),report.issues().milestoneUnresolved());
        String text=IntakeInventory.render("fixture",report);
        assertTrue(text.contains("resolvedMilestones=2 milestoneCandidatesUnresolved=1 "));
        assertTrue(text.contains("retained as candidates even without a resolved parent; no ordinal is required for retention"));
        assertTrue(text.contains("[DISCOVERY] milestone candidates observed unresolved=1 milestone_parent_mismatch=1[#210]\n"));
        var sources=discovery.discoverSources();
        assertEquals(List.of(199L,210L,450L),sources.observations().stream().map(SourceObservation::number).toList());
    }
    static SourceObservation revised(SourceObservation o,Long parent,String body) {
        return new SourceObservation(o.number(),o.kind(),o.url(),o.title(),SourceObservation.hash(body),o.state(),
                o.updatedAt().plusSeconds(1),o.observedAt(),parent,o.linkEvidence(),false,SourceObservation.hash(body),false);
    }
    @Test void cataloguedParentIsImmutableButBodyRevisionsContinue()throws Exception {
        var stored=parse(210,title(210),body(210));
        var ledger=new JavaSourceIngestionTest.Ledger();
        ledger.items.put(210L,new JavaSourceIngestion.Stored(stored,1));
        var logs=new ArrayList<String>();
        var moved=revised(stored,54L,"moved");
        new JavaSourceIngestion(ledger,c->new JavaSourceIngestion.Page(List.of(moved),"",true),logs::add).cycle();
        assertTrue(ledger.submitted.page().items().isEmpty());
        assertEquals(stored,ledger.items.get(210L).observation());assertEquals(1,ledger.items.get(210L).version());
        assertEquals(List.of("[Intake] catalogue milestone candidates rejected=1 milestone_parent_changed=1[#210]"),logs);
        logs.clear();
        var edited=revised(stored,53L,"edited body");
        new JavaSourceIngestion(ledger,c->new JavaSourceIngestion.Page(List.of(edited),"",true),logs::add).cycle();
        assertEquals(List.of(edited),ledger.submitted.page().items());
        assertEquals(2,ledger.items.get(210L).version());
        assertEquals(List.of("Milestone #210 updated"),logs);
    }
}
