package org.concordia.babycdf;
import org.junit.jupiter.api.Test;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * New versus existing votes are observed per voter by the service and propagated to the scanner.
 * They must never be inferred from the round's aggregate status, because a RECORDED round can
 * contain reconciled votes and an UNCERTAIN round can contain a vote that actually landed.
 */
class PerVoteAccountingTest {
 static DelegatedVoteScanner.TopicOutcome outcome(String round,DelegatedVoteService.Status status,
   List<String> newlyRegistered,List<String> previouslyRecorded,int found) {
  var all=new ArrayList<String>(previouslyRecorded);all.addAll(newlyRegistered);
  return new DelegatedVoteScanner.TopicOutcome(round,status,"",all,found,List.of(),
    newlyRegistered,previouslyRecorded);
 }

 @Test void existingPlusNewlyCastRoundReportsEachVoteOnce() {
  // The service returns RECORDED because something was cast, but p1 was merely reconciled.
  var result=new DelegatedVoteScanner.Result(List.of(
    outcome("r1",DelegatedVoteService.Status.RECORDED,List.of("p2"),List.of("p1"),2)));
  var line=result.visibility();
  assertTrue(line.contains("votes_registered_now=1"),line);
  assertTrue(line.contains("votes_already_recorded=1"),line);
  assertTrue(line.contains("rounds_checked=1"),line);
  // The terse status tally is unchanged.
  assertEquals("votes recorded=1",result.summary());
 }

 @Test void landedVoteWithUncertainSiblingIsNotCountedAsAlreadyRecorded() {
  // The service returns UNCERTAIN for the round, yet p1 genuinely landed in this pass.
  var result=new DelegatedVoteScanner.Result(List.of(
    outcome("r1",DelegatedVoteService.Status.UNCERTAIN,List.of("p1"),List.of(),2)));
  var line=result.visibility();
  assertTrue(line.contains("votes_registered_now=1"),line);
  assertTrue(line.contains("votes_already_recorded=0"),line);
  assertTrue(line.contains("uncertain=1"),line);
  assertEquals("votes uncertain=1",result.summary());
 }

 @Test void reconciledOnlyRoundCountsNothingAsNewlyRegistered() {
  var result=new DelegatedVoteScanner.Result(List.of(
    outcome("r1",DelegatedVoteService.Status.ALREADY_RECORDED,List.of(),List.of("p1","p2"),2)));
  var line=result.visibility();
  assertTrue(line.contains("votes_registered_now=0"),line);
  assertTrue(line.contains("votes_already_recorded=2"),line);
  assertEquals("votes already_recorded=1",result.summary());
 }

 @Test void serviceOutcomePartitionsVotersAndTheCompatibilityConstructorIsConservative() {
  var split=new DelegatedVoteService.Outcome(DelegatedVoteService.Status.RECORDED,
    List.of("p1","p2"),"",List.of("p2"),List.of("p1"));
  assertEquals(List.of("p2"),split.newlyRegisteredVoters());
  assertEquals(List.of("p1"),split.previouslyRecordedVoters());
  assertEquals(List.of("p1","p2"),split.recordedVoters());
  // The 3-arg form carries no per-vote observation, so it must not claim anything was cast now.
  var legacy=new DelegatedVoteService.Outcome(DelegatedVoteService.Status.RECORDED,List.of("p1"),"");
  assertTrue(legacy.newlyRegisteredVoters().isEmpty(),"no fabricated new registrations");
  assertEquals(List.of("p1"),legacy.previouslyRecordedVoters());
 }

 @Test void aggregateStatusAloneCannotExplainTheSplit() {
  // Two rounds with the SAME status but opposite per-vote reality must report differently.
  var castNow=new DelegatedVoteScanner.Result(List.of(
    outcome("r1",DelegatedVoteService.Status.RECORDED,List.of("p1"),List.of(),1)));
  var reconciledUnderRecorded=new DelegatedVoteScanner.Result(List.of(
    outcome("r1",DelegatedVoteService.Status.RECORDED,List.of(),List.of("p1"),1)));
  assertTrue(castNow.visibility().contains("votes_registered_now=1"));
  assertTrue(reconciledUnderRecorded.visibility().contains("votes_registered_now=0"));
  assertEquals(castNow.summary(),reconciledUnderRecorded.summary(),
    "the terse status token is identical, which is exactly why the split must be per voter");
 }
}
