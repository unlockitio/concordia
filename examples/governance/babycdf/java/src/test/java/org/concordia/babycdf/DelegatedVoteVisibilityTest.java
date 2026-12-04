package org.concordia.babycdf;
import org.junit.jupiter.api.Test;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Every cycle makes the delegated-vote outcome visible: rounds checked, votes found on GitHub,
 * votes registered, and skips counted by reason including unmapped. The line is additive and the
 * existing terse "votes <status>=<n>" tokens are unchanged.
 */
class DelegatedVoteVisibilityTest {
 /**
  * Per-voter observation is explicit: a RECORDED outcome reports its voters as newly registered,
  * anything else reports them as previously recorded. Status is never used to infer the split.
  */
 static DelegatedVoteScanner.TopicOutcome outcome(String round,DelegatedVoteService.Status status,
   List<String> recorded,int found,List<String> unmapped) {
  boolean cast=status==DelegatedVoteService.Status.RECORDED;
  return new DelegatedVoteScanner.TopicOutcome(round,status,"",recorded,found,unmapped,
    cast?recorded:List.of(),cast?List.of():recorded);
 }

 @Test void visibilityReportsCheckedFoundRegisteredAndSkipReasons() {
  var result=new DelegatedVoteScanner.Result(List.of(
    outcome("r1",DelegatedVoteService.Status.RECORDED,List.of("p1","p2"),3,List.of("outsider")),
    outcome("r2",DelegatedVoteService.Status.NO_PARTICIPANTS,List.of(),0,List.of()),
    outcome("r3",DelegatedVoteService.Status.ALREADY_RECORDED,List.of("p1"),1,List.of())));
  var line=result.visibility();
  assertTrue(line.startsWith("[Intake] delegated votes "),line);
  assertTrue(line.contains("rounds_checked=3"),line);
  assertTrue(line.contains("votes_found_on_github=4"),line);
  // Votes actually cast in THIS cycle are reported apart from votes that merely reconciled.
  assertTrue(line.contains("votes_registered_now=2"),line);
  assertTrue(line.contains("votes_already_recorded=1"),line);
  assertTrue(line.contains("unmapped=1"),line);
  assertTrue(line.contains("no_evidence=1"),line);
  assertTrue(line.contains("already_voted=1"),line);
 }

 @Test void unmappedOnlyRoundIsVisibleAsASkipNotAsARegistration() {
  var result=new DelegatedVoteScanner.Result(List.of(
    outcome("r1",DelegatedVoteService.Status.NO_PARTICIPANTS,List.of(),2,List.of("a","b"))));
  var line=result.visibility();
  assertTrue(line.contains("rounds_checked=1"),line);
  assertTrue(line.contains("votes_found_on_github=2"),line);
  assertTrue(line.contains("votes_registered_now=0"),line);
  assertTrue(line.contains("votes_already_recorded=0"),line);
  assertTrue(line.contains("unmapped=2"),line);
 }

 @Test void idleScanIsStillVisibleAndTerseTokensAreUnchanged() {
  var empty=new DelegatedVoteScanner.Result(List.of());
  // The existing terse token format is relied upon by callers and must not change.
  assertEquals("votes idle",empty.summary());
  var line=empty.visibility();
  assertTrue(line.contains("rounds_checked=0"),line);
  assertTrue(line.contains("votes_registered_now=0"),line);
  assertTrue(line.contains("votes_already_recorded=0"),line);
  assertTrue(line.contains("skipped=none"),line);
  var recorded=new DelegatedVoteScanner.Result(List.of(
    outcome("r1",DelegatedVoteService.Status.RECORDED,List.of("p1"),1,List.of())));
  assertEquals("votes recorded=1",recorded.summary());
 }

 @Test void blockedAndUncertainRoundsAreCountedByReason() {
  var result=new DelegatedVoteScanner.Result(List.of(
    outcome("r1",DelegatedVoteService.Status.BLOCKED,List.of(),0,List.of()),
    outcome("r2",DelegatedVoteService.Status.UNCERTAIN,List.of(),1,List.of())));
  var line=result.visibility();
  assertTrue(line.contains("blocked=1"),line);
  assertTrue(line.contains("uncertain=1"),line);
 }

 @Test void visibilityIsLoggedOnlyWhenItChanges() {
  var state=new IntakeLogState();var lines=new ArrayList<String>();
  var steady=new DelegatedVoteScanner.Result(List.of(
    outcome("r1",DelegatedVoteService.Status.ALREADY_RECORDED,List.of("p1"),1,List.of())));
  for(int i=0;i<5;i++)state.observed(steady.visibility(),lines::add);
  assertEquals(1,lines.size(),lines.toString());
  var changed=new DelegatedVoteScanner.Result(List.of(
    outcome("r1",DelegatedVoteService.Status.RECORDED,List.of("p1","p2"),2,List.of())));
  state.observed(changed.visibility(),lines::add);
  assertEquals(2,lines.size(),lines.toString());
 }

 @Test void cycleCarriesVisibilityAndKeepsSummaryTokens() {
  var actions=new IntakeActions(()->"opened",()->new DelegatedVoteScanner.Result(List.of(
    outcome("r1",DelegatedVoteService.Status.RECORDED,List.of("p1"),2,List.of("outsider")))));
  var cycle=actions.cycle();
  assertFalse(cycle.catalogueFailed());
  assertFalse(cycle.votesFailed(),cycle.votesFailure());
  assertEquals("votes recorded=1",cycle.votes());
  assertTrue(cycle.summary().contains("catalogue=opened"),cycle.summary());
  assertNotNull(cycle.votesVisibility());
  assertTrue(cycle.votesVisibility().contains("unmapped=1"),cycle.votesVisibility());
 }

 @Test void aFailedVoteActionHasNoVisibilityLineButStillReportsFailure() {
  var actions=new IntakeActions(()->"opened",()->{throw new java.io.IOException("no active delegation");});
  var cycle=actions.cycle();
  assertTrue(cycle.votesFailed());
  assertEquals("no active delegation",cycle.votesFailure());
  assertNull(cycle.votesVisibility());
  assertFalse(cycle.catalogueFailed());
 }
}
