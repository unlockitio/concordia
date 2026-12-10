// SPDX-License-Identifier: Apache-2.0
package org.concordia.babycdf;
import org.junit.jupiter.api.Test;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;

/** Offline classifier rules. No HTTP: every capture is literal captured JSON. */
class HistoricalDecisionInputsTest {
 private static final ObjectMapper JSON=new ObjectMapper();
 private static final Instant CUTOFF=Instant.parse("2026-04-28T00:00:00Z");
 private static final Instant OBSERVED=Instant.parse("2026-11-23T00:00:00Z");
 private static final String WEB="https://github.com/canton-foundation/canton-dev-fund/pull/";
 private static JsonNode proposal(long number,String state,String mergedAt,String mergeCommitSha,long mergedById)
   throws Exception {
  return JSON.readTree("{\"number\":"+number+",\"title\":\"Proposal "+number+"\",\"html_url\":\""+WEB+number
    +"\",\"state\":\""+state+"\",\"body\":\"proposal body "+number+"\",\"updated_at\":\"2026-04-20T10:00:00Z\","
    +"\"merged_at\":"+(mergedAt==null?"null":"\""+mergedAt+"\"")+","
    +"\"merge_commit_sha\":"+(mergeCommitSha==null?"null":"\""+mergeCommitSha+"\"")+","
    +"\"merged_by\":"+(mergedById<=0?"null":"{\"id\":"+mergedById+",\"login\":\"hythloda\"}")+"}");
 }
 private static JsonNode events(String raw)throws Exception { return JSON.readTree(raw); }
 private static String mergedEvent(long id,String at,long actor) {
  return "{\"id\":"+id+",\"event\":\"merged\",\"created_at\":\""+at+"\",\"actor\":{\"id\":"+actor
    +",\"login\":\"hythloda\"}}";
 }
 private static String closedEvent(long id,String at,long actor) {
  return "{\"id\":"+id+",\"event\":\"closed\",\"created_at\":\""+at+"\",\"actor\":{\"id\":"+actor
    +",\"login\":\"hythloda\"}}";
 }
 private static HistoricalDecisionInputs.Capture capture(JsonNode proposal,JsonNode events,JsonNode comments) {
  return new HistoricalDecisionInputs.Capture(proposal,events,comments,true);
 }
 private static HistoricalDecisionInputs.Result classify(JsonNode proposal,JsonNode events)throws Exception {
  return HistoricalDecisionInputs.classify(capture(proposal,events,JSON.createArrayNode()),CUTOFF,OBSERVED);
 }

 @Test void mergedByDeciderIsDecidedMerged()throws Exception {
  String sha="a".repeat(40);
  var result=classify(proposal(197,"closed","2026-04-27T23:59:59Z",sha,51727488L),
    events("["+mergedEvent(900100,"2026-04-27T23:59:59Z",51727488L)
      +","+closedEvent(900101,"2026-04-27T23:59:59Z",51727488L)+"]"));
  assertTrue(result.skipped().isEmpty());
  var evidence=result.evidence().orElseThrow();
  assertEquals(HistoricalDecisionEvidence.Outcome.DECIDED_MERGED,evidence.outcome());
  assertEquals(Instant.parse("2026-04-27T23:59:59Z"),evidence.decidedAt());
  assertEquals(sha,evidence.mergeCommitSha());
  assertEquals(900100L,evidence.githubEventId());
  assertEquals(51727488L,evidence.deciderGithubId());
  assertEquals("canton-foundation/canton-dev-fund",evidence.repo());
  assertEquals(evidence.decisionDigest(),HistoricalDecisionCanonical.decisionDigestOf(evidence));
 }
 @Test void closedUnmergedByDeciderUsesCloseTime()throws Exception {
  var result=classify(proposal(199,"closed",null,null,0),
    events("["+closedEvent(900200,"2026-03-01T12:34:56Z",51727488L)+"]"));
  var evidence=result.evidence().orElseThrow();
  assertEquals(HistoricalDecisionEvidence.Outcome.DECIDED_CLOSED_UNMERGED,evidence.outcome());
  assertEquals(Instant.parse("2026-03-01T12:34:56Z"),evidence.decidedAt());
  assertEquals("",evidence.mergeCommitSha());
  assertEquals(900200L,evidence.githubEventId());
 }
 @Test void proposal198MergeCommitShaWithoutMergedAtIsClosedUnmerged()throws Exception {
  var result=classify(proposal(198,"closed",null,"b".repeat(40),0),
    events("["+closedEvent(900300,"2026-02-02T00:00:00Z",51727488L)+"]"));
  var evidence=result.evidence().orElseThrow();
  assertEquals(HistoricalDecisionEvidence.Outcome.DECIDED_CLOSED_UNMERGED,evidence.outcome());
  assertEquals("b".repeat(40),evidence.mergeCommitSha());
  assertEquals(HistoricalDecisionEvidence.of(evidence.repo(),198L,
    HistoricalDecisionEvidence.Outcome.DECIDED_CLOSED_UNMERGED,Instant.parse("2026-02-02T00:00:00Z"),
    51727488L,900300L,"b".repeat(40),evidence.sourceFingerprint()).decisionDigest(),evidence.decisionDigest());
 }
 @Test void decidedByOtherUserIsExcluded()throws Exception {
  var merged=classify(proposal(200,"closed","2026-04-01T00:00:00Z","c".repeat(40),99L),
    events("["+mergedEvent(900400,"2026-04-01T00:00:00Z",99L)+"]"));
  assertEquals("decided_by_other",merged.skipped().orElseThrow().reason());
  var closed=classify(proposal(201,"closed",null,null,0),
    events("["+closedEvent(900401,"2026-04-01T00:00:00Z",99L)+"]"));
  assertEquals("decided_by_other",closed.skipped().orElseThrow().reason());
 }
 @Test void cutoffIsStrictlyBefore()throws Exception {
  var atCutoff=classify(proposal(202,"closed","2026-04-28T00:00:00Z","d".repeat(40),51727488L),
    events("["+mergedEvent(900500,"2026-04-28T00:00:00Z",51727488L)+"]"));
  assertEquals("after_cutoff",atCutoff.skipped().orElseThrow().reason());
  var afterCutoff=classify(proposal(203,"closed","2026-05-01T00:00:00Z","e".repeat(40),51727488L),
    events("["+mergedEvent(900501,"2026-05-01T00:00:00Z",51727488L)+"]"));
  assertEquals("after_cutoff",afterCutoff.skipped().orElseThrow().reason());
  var justBefore=classify(proposal(204,"closed","2026-04-27T23:59:59.999999Z","f".repeat(40),51727488L),
    events("["+mergedEvent(900502,"2026-04-27T23:59:59.999999Z",51727488L)+"]"));
  assertTrue(justBefore.evidence().isPresent());
 }
 @Test void openProposalIsExcluded()throws Exception {
  var result=classify(proposal(205,"open",null,null,0),JSON.createArrayNode());
  assertEquals("still_open",result.skipped().orElseThrow().reason());
 }
 private static final String CLOSURE_BODY="## Vote closed\\n\\n### Binding votes (1)\\n| User | Vote | | |\\n"
   +"|---|---|---|---|\\n| @hythloda | In favor | | |";
 @Test void gitVoteClosureByTrustedBotIsExcluded()throws Exception {
  var comments=JSON.readTree("[{\"id\":1,\"html_url\":\"https://github.com/canton-foundation/canton-dev-fund/"
    +"pull/206#issuecomment-1\",\"user\":{\"login\":\"git-vote[bot]\",\"type\":\"Bot\",\"id\":106591916},"
    +"\"body\":\""+CLOSURE_BODY+"\"}]");
  var result=HistoricalDecisionInputs.classify(capture(proposal(206,"closed","2026-04-01T00:00:00Z",
    "a".repeat(40),51727488L),events("["+mergedEvent(900600,"2026-04-01T00:00:00Z",51727488L)+"]"),comments),
    CUTOFF,OBSERVED);
  assertEquals("gitvote_closure",result.skipped().orElseThrow().reason());
 }
 @Test void identicalClosureHeadingFromHumanOrImpostorIsNotABallotClosure()throws Exception {
  String[] untrusted={
    "{\"id\":2,\"user\":{\"login\":\"hythloda\",\"type\":\"User\",\"id\":51727488},\"body\":\""+CLOSURE_BODY+"\"}",
    "{\"id\":3,\"user\":{\"login\":\"git-vote[bot]\",\"type\":\"User\",\"id\":106591916},\"body\":\""+CLOSURE_BODY+"\"}",
    "{\"id\":4,\"user\":{\"login\":\"git-vote[bot]\",\"type\":\"Bot\",\"id\":999999},\"body\":\""+CLOSURE_BODY+"\"}",
    "{\"id\":5,\"user\":{\"login\":\"not-git-vote[bot]\",\"type\":\"Bot\",\"id\":106591916},\"body\":\""+CLOSURE_BODY+"\"}",
    "{\"id\":6,\"user\":{\"login\":\"git-vote[bot]\",\"type\":\"Bot\",\"id\":\"106591916\"},\"body\":\""+CLOSURE_BODY+"\"}"};
  long number=220;
  for(String comment:untrusted) {
   var result=HistoricalDecisionInputs.classify(capture(proposal(number,"closed","2026-04-01T00:00:00Z",
     "a".repeat(40),51727488L),events("["+mergedEvent(902000+number,"2026-04-01T00:00:00Z",51727488L)+"]"),
     JSON.readTree("["+comment+"]")),CUTOFF,OBSERVED);
   assertTrue(result.evidence().isPresent(),comment);
   number++;
  }
 }
 @Test void eventAndActorIdentifiersMustBeIntegralAndPositive()throws Exception {
  var good=proposal(230,"closed",null,null,0);
  String[] broken={
    "{\"id\":1.5,\"event\":\"closed\",\"created_at\":\"2026-03-01T00:00:00Z\",\"actor\":{\"id\":51727488}}",
    "{\"id\":\"900001\",\"event\":\"closed\",\"created_at\":\"2026-03-01T00:00:00Z\",\"actor\":{\"id\":51727488}}",
    "{\"id\":0,\"event\":\"closed\",\"created_at\":\"2026-03-01T00:00:00Z\",\"actor\":{\"id\":51727488}}",
    "{\"id\":-5,\"event\":\"closed\",\"created_at\":\"2026-03-01T00:00:00Z\",\"actor\":{\"id\":51727488}}",
    "{\"id\":9223372036854775808,\"event\":\"closed\",\"created_at\":\"2026-03-01T00:00:00Z\",\"actor\":{\"id\":51727488}}",
    "{\"id\":900002,\"event\":\"closed\",\"created_at\":\"2026-03-01T00:00:00Z\"}",
    "{\"id\":900003,\"event\":\"closed\",\"created_at\":\"2026-03-01T00:00:00Z\",\"actor\":{\"id\":51727488.0}}",
    "{\"id\":900004,\"event\":\"closed\",\"created_at\":\"2026-03-01T00:00:00Z\",\"actor\":{\"id\":\"51727488\"}}"};
  for(String event:broken) {
   var result=HistoricalDecisionInputs.classify(capture(good,events("["+event+"]"),JSON.createArrayNode()),
     CUTOFF,OBSERVED);
   assertEquals("ambiguous_close_event",result.skipped().orElseThrow().reason(),event);
  }
  var mergedBroken=classify(proposal(231,"closed","2026-03-01T00:00:00Z","a".repeat(40),51727488L),
    events("[{\"id\":1.5,\"event\":\"merged\",\"created_at\":\"2026-03-01T00:00:00Z\","
      +"\"actor\":{\"id\":51727488}}]"));
  assertEquals("ambiguous_merge_event",mergedBroken.skipped().orElseThrow().reason());
  var mergedByBroken=classify(JSON.readTree("{\"number\":232,\"title\":\"Proposal 232\",\"html_url\":\""+WEB
    +"232\",\"state\":\"closed\",\"body\":\"b\",\"updated_at\":\"2026-04-20T10:00:00Z\","
    +"\"merged_at\":\"2026-03-01T00:00:00Z\",\"merge_commit_sha\":\""+"a".repeat(40)
    +"\",\"merged_by\":{\"id\":\"51727488\",\"login\":\"hythloda\"}}"),
    events("["+mergedEvent(900005,"2026-03-01T00:00:00Z",51727488L)+"]"));
  assertEquals("ambiguous_merge_event",mergedByBroken.skipped().orElseThrow().reason());
 }
 @Test void mergeEventActorMustAgreeWithDeciderAndMergedBy()throws Exception {
  var contradictory=classify(proposal(240,"closed","2026-03-01T00:00:00Z","a".repeat(40),51727488L),
    events("["+mergedEvent(900100,"2026-03-01T00:00:00Z",99L)+"]"));
  assertEquals("ambiguous_merge_event",contradictory.skipped().orElseThrow().reason());
  var missingActor=classify(proposal(241,"closed","2026-03-01T00:00:00Z","a".repeat(40),51727488L),
    events("[{\"id\":900101,\"event\":\"merged\",\"created_at\":\"2026-03-01T00:00:00Z\"}]"));
  assertEquals("ambiguous_merge_event",missingActor.skipped().orElseThrow().reason());
  var agreeing=classify(proposal(242,"closed","2026-03-01T00:00:00Z","a".repeat(40),51727488L),
    events("["+mergedEvent(900102,"2026-03-01T00:00:00Z",51727488L)+"]"));
  assertEquals(900102L,agreeing.evidence().orElseThrow().githubEventId());
 }
 @Test void malformedIdentifierCapturesDoNotContaminateTheFollowingValidOne()throws Exception {
  var floatingId=capture(proposal(250,"closed",null,null,0),
    events("[{\"id\":1.5,\"event\":\"closed\",\"created_at\":\"2026-03-01T00:00:00Z\","
      +"\"actor\":{\"id\":51727488}}]"),JSON.createArrayNode());
  var missingActor=capture(proposal(251,"closed",null,null,0),
    events("[{\"id\":900200,\"event\":\"closed\",\"created_at\":\"2026-03-01T00:00:00Z\"}]"),
    JSON.createArrayNode());
  var contradictoryActor=capture(proposal(252,"closed","2026-03-01T00:00:00Z","a".repeat(40),51727488L),
    events("["+mergedEvent(900201,"2026-03-01T00:00:00Z",99L)+"]"),JSON.createArrayNode());
  var valid=capture(proposal(253,"closed","2026-04-01T00:00:00Z","c".repeat(40),51727488L),
    events("["+mergedEvent(900202,"2026-04-01T00:00:00Z",51727488L)+"]"),JSON.createArrayNode());
  var batch=HistoricalDecisionInputs.classifyBatch(
    List.of(floatingId,missingActor,contradictoryActor,valid),CUTOFF,OBSERVED);
  assertEquals(1,batch.decided().size());
  var evidence=batch.decided().getFirst();
  assertEquals(253L,evidence.number());
  assertEquals(900202L,evidence.githubEventId());
  assertEquals("c".repeat(40),evidence.mergeCommitSha());
  assertEquals(List.of("ambiguous_close_event","ambiguous_close_event","ambiguous_merge_event"),
    batch.skipped().stream().map(HistoricalDecisionInputs.Skip::reason).toList());
  assertEquals(List.of(250L,251L,252L),
    batch.skipped().stream().map(HistoricalDecisionInputs.Skip::number).toList());
 }
 @Test void absentOrNonArrayCommentsFailClosed()throws Exception {
  var qualifying=proposal(260,"closed","2026-04-01T00:00:00Z","a".repeat(40),51727488L);
  var qualifyingEvents=events("["+mergedEvent(902600,"2026-04-01T00:00:00Z",51727488L)+"]");
  for(JsonNode comments:new JsonNode[]{null,JSON.nullNode(),JSON.readTree("{}"),
    JSON.readTree("{\"data\":[]}"),JSON.readTree("\"## Vote closed\"")}) {
   var result=HistoricalDecisionInputs.classify(capture(qualifying,qualifyingEvents,comments),CUTOFF,OBSERVED);
   assertEquals("malformed_comments",result.skipped().orElseThrow().reason(),String.valueOf(comments));
   assertTrue(result.evidence().isEmpty());
  }
  var empty=HistoricalDecisionInputs.classify(capture(qualifying,qualifyingEvents,JSON.createArrayNode()),
    CUTOFF,OBSERVED);
  assertTrue(empty.evidence().isPresent());
 }
 @Test void malformedCommentsDoNotContaminateTheFollowingValidCapture()throws Exception {
  var nullComments=capture(proposal(261,"closed","2026-04-01T00:00:00Z","a".repeat(40),51727488L),
    events("["+mergedEvent(902610,"2026-04-01T00:00:00Z",51727488L)+"]"),null);
  var objectComments=capture(proposal(262,"closed",null,null,0),
    events("["+closedEvent(902620,"2026-03-01T00:00:00Z",51727488L)+"]"),JSON.readTree("{}"));
  var valid=capture(proposal(263,"closed","2026-04-02T00:00:00Z","d".repeat(40),51727488L),
    events("["+mergedEvent(902630,"2026-04-02T00:00:00Z",51727488L)+"]"),JSON.createArrayNode());
  var batch=HistoricalDecisionInputs.classifyBatch(List.of(nullComments,objectComments,valid),CUTOFF,OBSERVED);
  assertEquals(1,batch.decided().size());
  var evidence=batch.decided().getFirst();
  assertEquals(263L,evidence.number());
  assertEquals(902630L,evidence.githubEventId());
  assertEquals("d".repeat(40),evidence.mergeCommitSha());
  assertEquals(List.of("malformed_comments","malformed_comments"),
    batch.skipped().stream().map(HistoricalDecisionInputs.Skip::reason).toList());
  assertEquals(List.of(261L,262L),
    batch.skipped().stream().map(HistoricalDecisionInputs.Skip::number).toList());
 }
 @Test void countVoteCommentIsNotAGitVoteClosure()throws Exception {
  var comments=JSON.readTree("[{\"id\":2,\"user\":{\"login\":\"hythloda\",\"id\":51727488},"
    +"\"body\":\"/count-vote\"}]");
  var result=HistoricalDecisionInputs.classify(capture(proposal(207,"closed","2026-04-01T00:00:00Z",
    "a".repeat(40),51727488L),events("["+mergedEvent(900700,"2026-04-01T00:00:00Z",51727488L)+"]"),comments),
    CUTOFF,OBSERVED);
  assertTrue(result.evidence().isPresent());
 }
 @Test void reopenedAfterDecisionIsDeferred()throws Exception {
  var result=classify(proposal(208,"closed",null,null,0),
    events("["+closedEvent(900800,"2026-03-01T00:00:00Z",51727488L)
      +",{\"id\":900801,\"event\":\"reopened\",\"created_at\":\"2026-03-02T00:00:00Z\","
      +"\"actor\":{\"id\":51727488}}]"));
  assertEquals("reopened_after_decision",result.skipped().orElseThrow().reason());
 }
 @Test void malformedCapturesAreSkippedWithReasonAndBatchContinues()throws Exception {
  var ambiguous=classify(proposal(209,"closed",null,null,0),
    events("["+closedEvent(900900,"2026-03-01T00:00:00Z",51727488L)
      +","+closedEvent(900901,"2026-03-02T00:00:00Z",51727488L)+"]"));
  assertEquals("ambiguous_close_event",ambiguous.skipped().orElseThrow().reason());
  var mismatched=classify(proposal(210,"closed","2026-03-01T00:00:00Z","a".repeat(40),51727488L),
    events("["+mergedEvent(901000,"2026-03-05T00:00:00Z",51727488L)+"]"));
  assertEquals("ambiguous_merge_event",mismatched.skipped().orElseThrow().reason());
  var good=capture(proposal(211,"closed","2026-04-01T00:00:00Z","a".repeat(40),51727488L),
    events("["+mergedEvent(901100,"2026-04-01T00:00:00Z",51727488L)+"]"),JSON.createArrayNode());
  var brokenEvents=capture(proposal(212,"closed",null,null,0),JSON.readTree("{}"),JSON.createArrayNode());
  var brokenProposal=capture(JSON.readTree("{\"number\":0}"),JSON.createArrayNode(),JSON.createArrayNode());
  var incomplete=new HistoricalDecisionInputs.Capture(proposal(213,"closed",null,null,0),
    events("["+closedEvent(901300,"2026-03-01T00:00:00Z",51727488L)+"]"),JSON.createArrayNode(),false);
  var batch=HistoricalDecisionInputs.classifyBatch(List.of(brokenProposal,brokenEvents,incomplete,good),
    CUTOFF,OBSERVED);
  assertEquals(1,batch.decided().size());
  assertEquals(211L,batch.decided().getFirst().number());
  assertEquals(List.of("malformed_proposal","malformed_events","incomplete_capture"),
    batch.skipped().stream().map(HistoricalDecisionInputs.Skip::reason).toList());
 }
 @Test void sourceSeamIsOfflineAndFailureIsASkipNotAnException() {
  HistoricalDecisionInputs.Source offline=number->{ throw new java.io.IOException("offline"); };
  var batch=HistoricalDecisionInputs.classifyBatch(offline,List.of(197L,198L),CUTOFF,OBSERVED);
  assertTrue(batch.decided().isEmpty());
  assertEquals(List.of("capture_unavailable","capture_unavailable"),
    batch.skipped().stream().map(HistoricalDecisionInputs.Skip::reason).toList());
  assertEquals(List.of(197L,198L),batch.skipped().stream().map(HistoricalDecisionInputs.Skip::number).toList());
 }
 @Test void fingerprintIsTheExistingSourceObservationFingerprint()throws Exception {
  var proposal=proposal(214,"closed","2026-04-01T00:00:00Z","a".repeat(40),51727488L);
  var result=classify(proposal,events("["+mergedEvent(901400,"2026-04-01T00:00:00Z",51727488L)+"]"));
  assertEquals(SourceObservation.parse(proposal,true,OBSERVED).fingerprint(),
    result.evidence().orElseThrow().sourceFingerprint());
 }
}
