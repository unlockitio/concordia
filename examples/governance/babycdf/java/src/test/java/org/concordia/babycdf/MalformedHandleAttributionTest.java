package org.concordia.babycdf;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import java.time.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * End-to-end from the captured GitVote table through attribution: a malformed handle is a
 * malformed capture, never an outside voter. Only a syntactically valid login that is outside the
 * configured mapping may be excluded and counted as unmapped.
 */
class MalformedHandleAttributionTest {
 static final String REPO=SourceEvidenceCollector.REPO;
 static final Instant AT=Instant.parse("2026-01-01T00:00:00Z");
 static final long NUMBER=701;
 final ObjectMapper json=new ObjectMapper();

 static DelegatedIdentityConfig config() {
  var identities=new ArrayList<DelegatedIdentityConfig.Identity>();
  for(int i=1;i<=7;i++)identities.add(new DelegatedIdentityConfig.Identity("p"+i,"h"+i));
  return new DelegatedIdentityConfig(identities);
 }

 /** A real closure comment whose binding-votes table carries the given "User" cells verbatim. */
 com.fasterxml.jackson.databind.JsonNode comments(List<String> handleCells) {
  var rows=json.createArrayNode();
  add(rows,11,"/vote",AT.minusSeconds(30),false);
  add(rows,12,"## Vote created (#"+NUMBER+")",AT.minusSeconds(29),true);
  var table=new StringBuilder("## Vote closed\n**passed**\nIn favor: `100%`\n| 1 | 0 | 0 | 6 |\n")
    .append("### Binding votes (").append(handleCells.size()).append(")\n| User | Vote | Time |\n| --- | --- | --- |\n");
  for(String cell:handleCells)table.append("| ").append(cell).append(" | In favor | now |\n");
  add(rows,13,table.toString(),AT.minusSeconds(20),true);
  return rows;
 }
 void add(com.fasterxml.jackson.databind.node.ArrayNode rows,long id,String body,Instant at,boolean bot) {
  var row=rows.addObject().put("id",id).put("body",body).put("created_at",at.toString()).put("updated_at",at.toString());
  row.put("issue_url","https://api.github.com/repos/"+REPO+"/issues/"+NUMBER);
  row.put("html_url","https://github.com/"+REPO+"/issues/"+NUMBER+"#issuecomment-"+id);
  row.putObject("user").put("login",bot?"git-vote[bot]":"h1").put("type",bot?"Bot":"User").put("id",bot?106591916L:1L);
 }
 AttributedVoteInputs.Result extract(List<String> handleCells) {
  var subject=new AttributedVoteInputs.Subject(REPO,NUMBER,"proposal","d".repeat(40));
  return GitVoteTableInputs.extract(subject,"run",config(),comments(handleCells),true);
 }

 @Test void mappedVotePlusDoubleMarkerHandleInvalidatesTheWholeRound() {
  var result=extract(List.of("@h1","@@h1"));
  assertEquals(AttributedVoteInputs.Routing.INVALID,result.routing());
  assertTrue(result.ballots().isEmpty(),"a malformed row must not let the mapped vote register");
  assertTrue(result.unmappedHandles().isEmpty(),"a malformed handle is not an outside voter");
 }

 @Test void mappedVotePlusTrailingTextHandleInvalidatesTheWholeRound() {
  var result=extract(List.of("@h1","@h1 extra"));
  assertEquals(AttributedVoteInputs.Routing.INVALID,result.routing());
  assertTrue(result.ballots().isEmpty());
  assertTrue(result.unmappedHandles().isEmpty());
 }

 @Test void mappedVotePlusValidOutsideLoginRegistersTheMappedSubset() {
  var result=extract(List.of("@h1","@outsider-one"));
  assertEquals(AttributedVoteInputs.Routing.PRESENT,result.routing());
  assertEquals(List.of("p1"),result.ballots().stream().map(AttributedVoteInputs.Ballot::party).toList());
  assertEquals(1,result.unmappedHandles().size());
  assertEquals(Set.of("outsider-one"),result.unmappedHandles());
 }

 @Test void loginSyntaxRulesAreEnforcedDirectly() {
  assertTrue(AttributedVoteInputs.validLogin("h1"));
  assertTrue(AttributedVoteInputs.validLogin("outsider-one"));
  assertTrue(AttributedVoteInputs.validLogin("a".repeat(39)));
  assertTrue(AttributedVoteInputs.validLogin("EduardoFromTheFuture"));
  assertFalse(AttributedVoteInputs.validLogin("a".repeat(40)),"39 characters maximum");
  assertFalse(AttributedVoteInputs.validLogin("-leading"),"no leading hyphen");
  assertFalse(AttributedVoteInputs.validLogin("trailing-"),"no trailing hyphen");
  assertFalse(AttributedVoteInputs.validLogin("double--hyphen"),"no consecutive hyphens");
  assertFalse(AttributedVoteInputs.validLogin("@h1"),"the table marker is not part of the login");
  assertFalse(AttributedVoteInputs.validLogin("h1 extra"),"no whitespace");
  assertFalse(AttributedVoteInputs.validLogin(""));
  assertFalse(AttributedVoteInputs.validLogin(null));
 }

 @Test void mappingStaysCaseInsensitiveAndMappedDuplicatesStillFailClosed() {
  // A mapped login in different case is still the same mapped voter, hence a duplicate.
  var duplicate=extract(List.of("@h1","@H1"));
  assertEquals(AttributedVoteInputs.Routing.INVALID,duplicate.routing());
  assertTrue(duplicate.ballots().isEmpty());
  // A single mapped login in upper case still attributes to its party.
  var upper=extract(List.of("@H1"));
  assertEquals(AttributedVoteInputs.Routing.PRESENT,upper.routing());
  assertEquals(List.of("p1"),upper.ballots().stream().map(AttributedVoteInputs.Ballot::party).toList());
 }

 @Test void integrityChecksRunOnEveryObservationBeforeUnmappedExclusion() {
  var subject=new AttributedVoteInputs.Subject(REPO,NUMBER,"proposal","d".repeat(40));
  String wrongSha="e".repeat(40);
  java.util.function.BiFunction<String,String,AttributedVoteInputs.Observation> vote=(login,sha)->
    new AttributedVoteInputs.Observation(login,AttributedVoteInputs.Choice.YES,
      new AttributedVoteInputs.Evidence("https://github.com/"+REPO+"/pull/"+NUMBER+"#issuecomment-13","13",sha));
  // A mapped voter plus an UNMAPPED voter carrying the wrong SHA invalidates the whole round:
  // the SHA check must not be skipped by excluding the unmapped observation first.
  var mixed=AttributedVoteInputs.prepare(subject,"run",config(),true,true,
    List.of(vote.apply("h1",subject.sha()),vote.apply("outsider-one",wrongSha)));
  assertEquals(AttributedVoteInputs.Routing.INVALID,mixed.routing());
  assertEquals("subject SHA mismatch",mixed.reason());
  assertTrue(mixed.ballots().isEmpty());
  // Only unmapped voters, one with the wrong SHA, is still INVALID rather than a quiet skip.
  var unmappedOnly=AttributedVoteInputs.prepare(subject,"run",config(),true,true,
    List.of(vote.apply("outsider-one",subject.sha()),vote.apply("outsider-two",wrongSha)));
  assertEquals(AttributedVoteInputs.Routing.INVALID,unmappedOnly.routing());
  assertEquals("subject SHA mismatch",unmappedOnly.reason());
  assertTrue(unmappedOnly.unmappedHandles().isEmpty());
 }
}
