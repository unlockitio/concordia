package org.concordia.babycdf;
import org.junit.jupiter.api.Test;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * A GitHub login outside the configured seven-identity mapping is excluded from attribution and
 * counted as unmapped; it no longer invalidates the whole round. Every other invalidity still
 * fails the round closed, and a mapped member who did not vote is never synthesized into a vote.
 */
class UnmappedVoterAttributionTest {
 static final String REPO=SourceEvidenceCollector.REPO;
 static final String SHA="d".repeat(40);
 static final AttributedVoteInputs.Subject SUBJECT=new AttributedVoteInputs.Subject(REPO,701,"proposal",SHA);

 static DelegatedIdentityConfig config() {
  var identities=new ArrayList<DelegatedIdentityConfig.Identity>();
  for(int i=1;i<=7;i++)identities.add(new DelegatedIdentityConfig.Identity("p"+i,"h"+i));
  return new DelegatedIdentityConfig(identities);
 }
 static AttributedVoteInputs.Observation vote(String login,AttributedVoteInputs.Choice choice) {
  return new AttributedVoteInputs.Observation(login,choice,
    new AttributedVoteInputs.Evidence("https://github.com/"+REPO+"/pull/701#issuecomment-13","13",SHA));
 }
 static AttributedVoteInputs.Result prepare(List<AttributedVoteInputs.Observation> votes) {
  return AttributedVoteInputs.prepare(SUBJECT,"run",config(),true,true,votes);
 }

 @Test void mappedAndUnmappedVotersRegisterOnlyTheMappedSubset() {
  var result=prepare(List.of(vote("h1",AttributedVoteInputs.Choice.YES),
    vote("outsider-one",AttributedVoteInputs.Choice.NO),
    vote("h2",AttributedVoteInputs.Choice.NO),
    vote("outsider-two",AttributedVoteInputs.Choice.YES)));
  assertEquals(AttributedVoteInputs.Routing.PRESENT,result.routing());
  assertEquals(List.of("p1","p2"),result.ballots().stream().map(AttributedVoteInputs.Ballot::party).toList());
  // The unmapped voters are reported, never attributed and never hidden from the evidence.
  assertEquals(Set.of("outsider-one","outsider-two"),result.unmappedHandles());
  assertEquals("",result.reason());
  // The mapped members who did not vote stay not-voted; absence is never a vote.
  assertTrue(result.absentHandles().containsAll(Set.of("h3","h4","h5","h6","h7")));
  assertEquals(2,result.ballots().size());
 }

 @Test void onlyUnmappedVotersRegistersNothingAndSkipsWithReasonUnmapped() {
  var result=prepare(List.of(vote("outsider-one",AttributedVoteInputs.Choice.YES),
    vote("outsider-two",AttributedVoteInputs.Choice.NO)));
  assertEquals(AttributedVoteInputs.Routing.NONE,result.routing());
  assertTrue(result.ballots().isEmpty());
  assertEquals("unmapped",result.reason());
  assertEquals(Set.of("outsider-one","outsider-two"),result.unmappedHandles());
 }

 @Test void mappedNonVoterIsNeverSynthesizedIntoAVote() {
  var result=prepare(List.of(vote("h1",AttributedVoteInputs.Choice.YES)));
  assertEquals(List.of("p1"),result.ballots().stream().map(AttributedVoteInputs.Ballot::party).toList());
  for(var ballot:result.ballots())assertNotNull(ballot.choice());
  // Six mapped members did not vote and produce no ballot of any kind, including no abstention.
  assertEquals(6,result.absentHandles().size());
  assertTrue(result.ballots().stream().map(AttributedVoteInputs.Ballot::handle).noneMatch(h->h.equals("h2")));
 }

 @Test void everyOtherInvalidityStillFailsTheWholeRoundClosed() {
  // A duplicate vote by a MAPPED login remains a whole-round invalidity.
  var duplicate=prepare(List.of(vote("h1",AttributedVoteInputs.Choice.YES),vote("h1",AttributedVoteInputs.Choice.NO)));
  assertEquals(AttributedVoteInputs.Routing.INVALID,duplicate.routing());
  assertEquals("duplicate participating handle",duplicate.reason());
  assertTrue(duplicate.ballots().isEmpty());
  // Case-insensitive duplicate of a mapped login is still a duplicate, not an unmapped voter.
  var mixedCase=prepare(List.of(vote("h1",AttributedVoteInputs.Choice.YES),vote("H1",AttributedVoteInputs.Choice.YES)));
  assertEquals(AttributedVoteInputs.Routing.INVALID,mixedCase.routing());
  // A subject SHA mismatch (edited or foreign evidence) invalidates the round.
  var wrongSha=AttributedVoteInputs.prepare(SUBJECT,"run",config(),true,true,
    List.of(new AttributedVoteInputs.Observation("h1",AttributedVoteInputs.Choice.YES,
      new AttributedVoteInputs.Evidence("https://github.com/"+REPO+"/pull/701#issuecomment-13","13","e".repeat(40)))));
  assertEquals(AttributedVoteInputs.Routing.INVALID,wrongSha.routing());
  assertEquals("subject SHA mismatch",wrongSha.reason());
  // An incomplete capture invalidates the round.
  var incomplete=AttributedVoteInputs.prepare(SUBJECT,"run",config(),true,false,
    List.of(vote("h1",AttributedVoteInputs.Choice.YES)));
  assertEquals(AttributedVoteInputs.Routing.INVALID,incomplete.routing());
  // A malformed row invalidates the round.
  var malformed=prepare(List.of(new AttributedVoteInputs.Observation("h1",null,
    new AttributedVoteInputs.Evidence("https://github.com/"+REPO+"/pull/701#issuecomment-13","13",SHA))));
  assertEquals(AttributedVoteInputs.Routing.INVALID,malformed.routing());
  assertEquals("malformed participating vote",malformed.reason());
 }

 @Test void noVotesAtAllStaysNoneAndNeverBecomesAnAbstention() {
  var result=AttributedVoteInputs.prepare(SUBJECT,"run",config(),false,true,List.of());
  assertEquals(AttributedVoteInputs.Routing.NONE,result.routing());
  assertTrue(result.ballots().isEmpty());
  assertTrue(result.unmappedHandles().isEmpty());
  assertEquals(7,result.absentHandles().size());
 }
}
