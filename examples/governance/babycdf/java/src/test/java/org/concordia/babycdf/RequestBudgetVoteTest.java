// SPDX-License-Identifier: Apache-2.0
package org.concordia.babycdf;
import org.junit.jupiter.api.Test;
import java.time.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.atomic.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.concordia.babycdf.DelegatedVoteServiceTest.*;
class RequestBudgetVoteTest extends DelegatedVoteCompositionTest {
 @Test void roundWatermarksDoNotHideAnotherRoundOnSameIssue()throws Exception {
  Path journal=Files.createDirectory(root.resolve("two-rounds")).toRealPath();var collector=collector(701,false,true);var evidence=new DelegatedVoteEvidence(collector,Clock.fixed(AT,ZoneOffset.UTC),new Fake().config).gating(journal,()->Map.of(701L,AT));
  var first=new DelegatedVoteScanner.Topic("first",REPO+"/issues/701/comments/11","auth",new AttributedVoteInputs.Subject(REPO,701,"milestone",SHA));
  var second=new DelegatedVoteScanner.Topic("second",REPO+"/issues/701/comments/21","auth",first.subject());
  evidence.beginCycle();assertTrue(evidence.shouldCollect(first));evidence.round(first);evidence.collected(first);assertTrue(evidence.shouldCollect(second),"same subject must not hide a distinct round");evidence.round(second);
  var watermarks=new SourceCollectionJournal(journal,"round-test.json");watermarks.collected(first.roundId(),AT,AT);watermarks.collected(second.roundId(),AT.plusSeconds(1),AT.plusSeconds(1));
  var restarted=new SourceCollectionJournal(journal,"round-test.json");assertTrue(restarted.unchanged(first.roundId(),AT));assertTrue(restarted.unchanged(second.roundId(),AT.plusSeconds(1)));assertEquals(AT,restarted.observed(first.roundId()));
 }
 @Test void smallWindowRefreshesEachCycleBeforeNextEvaluationExpires()throws Exception {
  assertEquals(0,VerdictRefreshPolicy.refreshAfter(1000,1,30_000));
  long observed=0;for(long evaluation=30_000;evaluation<=120_000;evaluation+=30_000){assertTrue(evaluation-observed<VerdictRefreshPolicy.maxAge(1000,1));observed=evaluation;}
  assertEquals(101_000,VerdictRefreshPolicy.refreshAfter(1000,2,30_000));
 }

 @Test void refreshAtHalfWindowIsConditionalAndCapped()throws Exception {
  var time=new AtomicReference<>(AT);Clock clock=new Clock(){public ZoneId getZone(){return ZoneOffset.UTC;}public Clock withZone(ZoneId zone){return this;}public Instant instant(){return time.get();}};
  var calls=new AtomicInteger();var seenEtags=new ArrayList<String>();
  var fetch=new SourceEvidenceFetch((uri,etag)->{calls.incrementAndGet();seenEtags.add(etag);String body=uri.getPath().endsWith("/comments")?comments(701,false,true).toString():uri.getPath().endsWith("/events")?"[]":issue().toString();return new SourceEvidenceFetch.Response(etag.isEmpty()?200:304,body.getBytes(),"tag","",Map.of());},clock);
  Path journal=Files.createDirectory(root.resolve("refresh")).toRealPath();var config=new Fake().config;
  var evidence=new DelegatedVoteEvidence(new SourceEvidenceCollector(fetch),clock,config).gating(journal,()->Map.of(701L,AT));
  var topic=new DelegatedVoteScanner.Topic("proposal",round("proposal",701),"auth",new AttributedVoteInputs.Subject(REPO,701,"proposal",SHA));
  evidence.beginCycle();evidence.round(topic);evidence.collected(topic);calls.set(0);
  assertEquals(0,VerdictRefreshPolicy.refreshAfter(1000,1,30_000),"small window requires refresh every cycle");
  time.set(AT.plusMillis(65_499));evidence.beginCycle();evidence.ordered(List.of(topic));assertTrue(evidence.shouldCollect(topic));assertEquals(0,calls.get());
  time.set(AT.plusMillis(65_500));evidence.beginCycle();evidence.ordered(List.of(topic));assertTrue(evidence.shouldCollect(topic));evidence.round(topic);evidence.collected(topic);assertEquals(3,calls.get());assertTrue(seenEtags.subList(seenEtags.size()-3,seenEtags.size()).stream().allMatch("tag"::equals));
  var reactionComments=comments(701,false,true);((com.fasterxml.jackson.databind.node.ObjectNode)reactionComments.get(1)).putObject("reactions").put("total_count",0);
  var entry=new SourceEvidence.Entry(AT,"command",REPO,701,12,topic.roundId(),"",Map.of("result",List.of("open",0,0,0,0,"",AT.toString(),12)));
  var capture=new SourceEvidenceCollector.VoteCapture(new SourceEvidenceCollector.Batch(List.of(entry),List.of(),AT,AT),reactionComments,true);
  var verdict=DelegatedNoVoteVerdict.captured(topic,capture,time.get()).orElseThrow();DelegatedNoVoteVerdict.record(journal,verdict);
  assertTrue(DelegatedNoVoteVerdict.read(journal,topic.roundId(),AT.plusSeconds(132),Duration.ofMillis(VerdictRefreshPolicy.maxAge(1000,1))).isPresent());
  evidence.journal(journal);
  time.set(AT.plusSeconds(132));evidence.beginCycle();evidence.ordered(List.of(topic));
  for(int i=0;i<VerdictRefreshPolicy.MAX_REFRESHES_PER_CYCLE;i++)assertTrue(evidence.shouldCollect(topic));
  assertFalse(evidence.shouldCollect(topic));assertEquals(1,evidence.refreshDeferred());
 }

 @Test void unchangedSkipsRequestsAndCommentTimestampMakesNewVotesVisible()throws Exception {
  long number=701;AtomicBoolean missing=new AtomicBoolean(true);AtomicInteger requests=new AtomicInteger();
  AtomicReference<Instant> updated=new AtomicReference<>(AT.minusSeconds(30));
  var collector=new SourceEvidenceCollector(new SourceEvidenceFetch((uri,etag)->{
   requests.incrementAndGet();String body=uri.getPath().endsWith("/comments")?comments(number,false,missing.get()).toString():uri.getPath().endsWith("/events")?"[]":issue().toString();
   return new SourceEvidenceFetch.Response(200,body.getBytes(java.nio.charset.StandardCharsets.UTF_8),"","",Map.of());
  },Clock.fixed(AT,ZoneOffset.UTC)));
  Path journal=Files.createDirectory(root.resolve("vote-budget")).toRealPath();
  var config=new Fake().config;
  var evidence=new DelegatedVoteEvidence(collector,Clock.fixed(AT,ZoneOffset.UTC),config).gating(journal,()->Map.of(number,updated.get()));
  var topic=new DelegatedVoteScanner.Topic("proposal",round("proposal",number),"auth",new AttributedVoteInputs.Subject(REPO,number,"proposal",SHA));
  evidence.beginCycle();assertTrue(evidence.shouldCollect(topic));evidence.round(topic);evidence.collected(topic);
  requests.set(0);evidence.beginCycle();assertTrue(evidence.shouldCollect(topic),"a round without a verdict is never skipped");assertEquals(0,requests.get());
  var restarted=new DelegatedVoteEvidence(collector,Clock.fixed(AT,ZoneOffset.UTC),config).gating(journal,()->Map.of(number,updated.get()));
  restarted.beginCycle();assertTrue(restarted.shouldCollect(topic),"missing verdict remains ungated after restart");assertEquals(0,requests.get());
  missing.set(false);updated.set(AT.minusSeconds(10));restarted.beginCycle();assertTrue(restarted.shouldCollect(topic));
  var input=restarted.round(topic);assertEquals(AttributedVoteInputs.Routing.PRESENT,input.inputs().routing());
  assertEquals(List.of("p1"),input.inputs().ballots().stream().map(AttributedVoteInputs.Ballot::party).toList());assertTrue(requests.get()>0);
 }
}
