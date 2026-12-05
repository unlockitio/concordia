package org.concordia.babycdf;
import com.daml.ledger.api.v2.*;
import org.junit.jupiter.api.Test;
import java.time.*;
import java.util.*;
import static org.concordia.babycdf.SourceCatalogueCodec.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * The Reviewer follows EVERY round Intake opened for the configured repository: ordinary
 * non-Concordia proposals and milestones of any parent proposal, each with its own head, path and
 * blob. The repository identity, generic pin validity, head-tree membership and milestone lineage
 * guards all stay enforced, and held rounds are counted by reason.
 */
class ReviewerAllRoundsTest {
 static final Instant NOW=Instant.parse("2026-11-23T00:00:00Z");
 static final String PKG="d".repeat(64);

 static ValueOuterClass.Value party(){return ValueOuterClass.Value.newBuilder().setParty("opener").build();}
 static ValueOuterClass.Value none(){return ValueOuterClass.Value.newBuilder().setOptional(ValueOuterClass.Optional.getDefaultInstance()).build();}
 static ValueOuterClass.Value some(ValueOuterClass.Value v){return ValueOuterClass.Value.newBuilder().setOptional(ValueOuterClass.Optional.newBuilder().setValue(v)).build();}

 /** Distinct head per subject, so no shared-fixture artefact can make a review pass. */
 static String head(long n){return String.format("%040x",0x7EAD0000L+n);}
 /** Distinct eligible path per subject, mostly ordinary non-Concordia names. */
 static String path(long n) {
  long slot=n%4;
  if(slot==0)return "proposals/funding-request-"+n+".md";
  if(slot==1)return "rfps/tooling-rfp-"+n+".md";
  if(slot==2)return "proposals/validator-grant-"+n+".md";
  return "proposals/concordia-"+n+".md";
 }
 static String content(long n){return "immutable evidence for subject "+n+"\n";}

 /** A proposal round with its own pin, or a milestone round whose parent is `parent`. */
 static EventOuterClass.CreatedEvent round(long number,Long parent,String repo)throws Exception {
  boolean milestone=parent!=null;
  var observation=new SourceObservation(number,
    milestone?SourceObservation.Kind.MILESTONE:SourceObservation.Kind.PROPOSAL,
    "https://github.com/"+repo+(milestone?"/issues/":"/pull/")+number,"Subject "+number,
    SourceObservation.hash("body-"+number),"open",NOW,NOW,parent,"",false,
    SourceObservation.hash("body-"+number),false);
  var wire=observation(observation);String fingerprint=SourceCatalogueDigest.digest(wire.getRecord());
  ValueOuterClass.Value pin;
  if(milestone)
   pin=ValueOuterClass.Value.newBuilder().setVariant(ValueOuterClass.Variant.newBuilder()
     .setConstructor("DeliveryPin").setValue(record(
       "deliveryCommit",text(head(number)),"issueDigest",text(observation.bodySha256()),
       "voteCommentId",integer(900000+number),"voteCommentAt",timestamp(NOW)))).build();
  else {
   var files=ValueOuterClass.Value.newBuilder().setList(ValueOuterClass.List.newBuilder()
     .addElements(record("path",text(path(number)),"blob",text(EvidenceBundle.blob(content(number)))))).build();
   pin=ValueOuterClass.Value.newBuilder().setVariant(ValueOuterClass.Variant.newBuilder()
     .setConstructor("ProposalPin").setValue(record("headCommit",text(head(number)),"files",files))).build();
  }
  var snapshot=record("sourceCid",ValueOuterClass.Value.newBuilder().setContractId("credential-"+number).build(),
    "opener",party(),"observation",wire,"fingerprint",text(fingerprint),"version",integer(1),
    "previousDigest",none(),"evidenceDigest",text(observation.bodySha256()),"pin",pin,
    "roundId",text("round-"+number),"originalProposal",integer(milestone?parent:number),"previousRound",none());
  return EventOuterClass.CreatedEvent.newBuilder().setContractId("agenda-"+number)
    .setTemplateId(IntakeLedger.id(PKG,"Cap.Examples.BabyCdf.RuleVote","AgendaProposal"))
    .addSignatories("opener").addWitnessParties("opener")
    .setCreateArguments(record("opener",party(),"roundId",text("round-"+number),
      "subject",record("url",text(observation.url()),"body",text(fingerprint)),
      "sourceSnapshot",some(snapshot)).getRecord()).build();
 }

 /** Serves the tree by commit SHA and the blob by digest, per subject. */
 static Advisory.Api api(Set<Long> subjects,List<String> calls) {
  var byHead=new HashMap<String,Long>();for(long n:subjects)byHead.put(head(n),n);
  var byBlob=new HashMap<String,Long>();for(long n:subjects)byBlob.put(EvidenceBundle.blob(content(n)),n);
  return request->{
   calls.add(request);
   if(request.contains("/commits/")) {
    String sha=request.substring(request.lastIndexOf('/')+1);
    return Advisory.JSON.readTree("{\"sha\":\""+sha+"\",\"commit\":{\"committer\":{\"date\":\"2026-11-22T00:00:00Z\"}}}");
   }
   if(request.contains("/trees/")) {
    String sha=request.substring(request.indexOf("/trees/")+7).replaceAll("\\?.*$","");
    Long owner=byHead.get(sha);
    if(owner==null)return Advisory.JSON.readTree("{\"truncated\":false,\"tree\":[]}");
    return Advisory.JSON.readTree("{\"truncated\":false,\"tree\":[{\"type\":\"blob\",\"path\":\""
      +path(owner)+"\",\"sha\":\""+EvidenceBundle.blob(content(owner))+"\"}]}");
   }
   String blob=request.substring(request.lastIndexOf('/')+1);
   Long owner=byBlob.get(blob);
   String body=owner==null?"":content(owner);
   return Advisory.JSON.readTree("{\"encoding\":\"base64\",\"content\":\""
     +Base64.getEncoder().encodeToString(body.getBytes(java.nio.charset.StandardCharsets.UTF_8))+"\"}");
  };
 }

 static Reviewer.LedgerRuleGateway gateway(List<EventOuterClass.CreatedEvent> events) {
  return new Reviewer.LedgerRuleGateway(){
   public List<Reviewer.EffectiveRule> activeRules(){
    return List.of(new Reviewer.EffectiveRule("rule-1","architecture-review",1,
      List.of(new Advisory.Clause("criterion","anchor","immutable evidence","conflict","forbidden")),null,null));}
   public List<EventOuterClass.CreatedEvent> agendaEvents(){return events;}
   public String roundOutcome(IntegratedAgendaSnapshot agenda){return "PENDING";}
  };
 }

 @Test void everyOpenedRoundIsReviewedIncludingNonConcordiaAndOtherParents()throws Exception {
  // Three ordinary proposals outside the old curated list, and three milestones whose parents
  // are NOT 184. Under the previous curated scope every one of these was dropped as null.
  var subjects=new LinkedHashMap<Long,Long>();
  subjects.put(2000L,null);subjects.put(2001L,null);subjects.put(2002L,null);
  subjects.put(7000L,2000L);subjects.put(7001L,2001L);subjects.put(7002L,2002L);
  var events=new ArrayList<EventOuterClass.CreatedEvent>();
  for(var e:subjects.entrySet())events.add(round(e.getKey(),e.getValue(),ConcordiaDemoScope.REPO));
  var calls=new ArrayList<String>();
  var logs=new ArrayList<String>();
  var review=new AgendaFollowingReview(api(subjects.keySet(),calls));
  review.visibilityLog(logs::add);
  var result=review.cycle(gateway(events));

  assertEquals(6,result.path("reviews").size(),"every opened round must be reviewed: "+result);
  assertTrue(result.path("errors").isEmpty(),result.path("errors").toString());
  var byRound=new HashMap<String,com.fasterxml.jackson.databind.JsonNode>();
  for(var row:result.path("reviews"))byRound.put(row.path("round_id").asText(),row);
  for(long n:subjects.keySet()) {
   var row=byRound.get("round-"+n);
   assertNotNull(row,"missing review for round-"+n);
   assertTrue(row.path("pinned").asBoolean(),"round-"+n+" must be pinned: "+row);
   assertTrue(row.path("immutable_snapshot_verified").asBoolean(),"round-"+n);
   // Each review is bound to its OWN head commit, not a shared one.
   assertEquals(head(n),row.path("head_commit").asText(),"round-"+n+" head");
   assertEquals(subjects.get(n)==null?"proposal_pr":"milestone_issue",row.path("kind").asText());
  }
  // Ordinary non-Concordia names are reviewed, across both eligible roots.
  assertTrue(path(2000).startsWith("proposals/funding-request-"));
  assertTrue(path(2001).startsWith("rfps/tooling-rfp-"));
  // Change-only visibility reports what was actually covered.
  var line=logs.stream().filter(l->l.startsWith("[Reviewer] rounds")).findFirst().orElseThrow();
  assertTrue(line.contains("seen=6"),line);
  assertTrue(line.contains("reviewed=6"),line);
  assertTrue(line.contains("held=0"),line);
  assertTrue(line.contains("skipped=none"),line);
 }

 @Test void foreignRepositorySubjectIsStillSkipped()throws Exception {
  // Defence in depth, both layers asserted. First, a catalogued observation cannot even carry a
  // foreign URL: SourceObservation rejects it outright.
  assertThrows(IllegalArgumentException.class,()->round(2000,null,"foreign/repo"),
    "a foreign repository URL is not a constructible observation");
  // Second, the Reviewer's own repository identity check: a snapshot whose observed URL does not
  // name the configured repository yields no snapshot, so it is never reviewed or fetched.
  var good=round(2000,null,ConcordiaDemoScope.REPO);
  var args=good.getCreateArguments().toBuilder();
  for(int i=0;i<args.getFieldsCount();i++){
   var field=args.getFields(i);
   if(!field.getLabel().equals("subject"))continue;
   var subject=field.getValue().getRecord().toBuilder();
   for(int j=0;j<subject.getFieldsCount();j++)
    if(subject.getFields(j).getLabel().equals("url"))
     subject.setFields(j,subject.getFields(j).toBuilder().setValue(text("https://github.com/foreign/repo/pull/2000")));
   args.setFields(i,field.toBuilder().setValue(ValueOuterClass.Value.newBuilder().setRecord(subject).build()));
  }
  var foreign=good.toBuilder().setCreateArguments(args).build();
  // The subject/snapshot binding check rejects it before any scope question arises.
  assertThrows(java.io.IOException.class,()->IntegratedAgendaSnapshot.decode(foreign));
 }

 @Test void brokenMilestoneLineageIsRejectedNotReviewed()throws Exception {
  // originalProposal must equal the milestone's OWN parent. A milestone claiming a different
  // parent fails the generic lineage check, which replaced the fixed `== 184` rule.
  var good=round(7000,2000L,ConcordiaDemoScope.REPO);
  var args=good.getCreateArguments().toBuilder();
  for(int i=0;i<args.getFieldsCount();i++) {
   var field=args.getFields(i);
   if(!field.getLabel().equals("sourceSnapshot"))continue;
   var snapshot=field.getValue().getOptional().getValue().getRecord().toBuilder();
   for(int j=0;j<snapshot.getFieldsCount();j++)
    if(snapshot.getFields(j).getLabel().equals("originalProposal"))
     snapshot.setFields(j,snapshot.getFields(j).toBuilder().setValue(integer(999)));
   args.setFields(i,field.toBuilder().setValue(some(ValueOuterClass.Value.newBuilder().setRecord(snapshot).build())));
  }
  var broken=good.toBuilder().setCreateArguments(args).build();
  assertThrows(java.io.IOException.class,()->IntegratedAgendaSnapshot.decode(broken),
    "a milestone must reference its own actual proposal");
  // Through the cycle the bad round is an explicit counted error, never a silent pass.
  var calls=new ArrayList<String>();var logs=new ArrayList<String>();
  var review=new AgendaFollowingReview(api(Set.of(7000L,2000L),calls));
  review.visibilityLog(logs::add);
  var result=review.cycle(gateway(List.of(round(2000,null,ConcordiaDemoScope.REPO),broken)));
  assertEquals("partial",result.path("status").asText(),result.toString());
  assertEquals(1,result.path("errors").size(),result.path("errors").toString());
  var line=logs.stream().filter(l->l.startsWith("[Reviewer] rounds")).findFirst().orElseThrow();
  assertTrue(line.contains("seen=2"),line);
  assertTrue(line.contains("held=1"),line);
  assertTrue(line.contains("lineage_mismatch=1"),line);
 }

 @Test void pinNotInTheImmutableHeadTreeIsRejected()throws Exception {
  // Head-tree membership is still verified: a tree that does not contain the pinned blob makes
  // the round an explicit error rather than a review.
  var events=List.of(round(2000,null,ConcordiaDemoScope.REPO));
  Advisory.Api mismatched=request->request.contains("/trees/")
    ? Advisory.JSON.readTree("{\"truncated\":false,\"tree\":[{\"type\":\"blob\",\"path\":\""+path(2000)+"\",\"sha\":\""+"f".repeat(40)+"\"}]}")
    : Advisory.JSON.readTree("{\"encoding\":\"base64\",\"content\":\"\"}");
  var logs=new ArrayList<String>();
  var review=new AgendaFollowingReview(mismatched);review.visibilityLog(logs::add);
  // A single round surfaces the guard directly.
  assertThrows(java.io.IOException.class,()->review.cycle(gateway(events)));
  // With a sibling round present, the same failure is isolated and counted by reason.
  var calls=new ArrayList<String>();
  Advisory.Api mixed=request->request.contains(head(2000))&&request.contains("/trees/")
    ? Advisory.JSON.readTree("{\"truncated\":false,\"tree\":[{\"type\":\"blob\",\"path\":\""+path(2000)+"\",\"sha\":\""+"f".repeat(40)+"\"}]}")
    : api(Set.of(2000L,2001L),calls).get(request);
  var paired=new AgendaFollowingReview(mixed);var pairedLogs=new ArrayList<String>();paired.visibilityLog(pairedLogs::add);
  var result=paired.cycle(gateway(List.of(round(2000,null,ConcordiaDemoScope.REPO),round(2001,null,ConcordiaDemoScope.REPO))));
  assertEquals("partial",result.path("status").asText(),result.toString());
  assertEquals(1,result.path("errors").size(),result.path("errors").toString());
  var line=pairedLogs.stream().filter(l->l.startsWith("[Reviewer] rounds")).findFirst().orElseThrow();
  assertTrue(line.contains("seen=2"),line);
  assertTrue(line.contains("reviewed=1"),line);
  assertTrue(line.contains("invalid_pin=1"),line);
 }

 @Test void blockedPinMilestoneStaysInconclusiveAndIsCounted()throws Exception {
  // A BlockedPin milestone carries no delivery proof: it must be INCONCLUSIVE, counted as held,
  // and must never fetch evidence.
  var observation=new SourceObservation(7005,SourceObservation.Kind.MILESTONE,
    "https://github.com/"+ConcordiaDemoScope.REPO+"/issues/7005","Subject",SourceObservation.hash("body"),
    "open",NOW,NOW,2000L,"parent",false,SourceObservation.hash("body"),false);
  var wire=observation(observation);String fingerprint=SourceCatalogueDigest.digest(wire.getRecord());
  var pin=ValueOuterClass.Value.newBuilder().setVariant(ValueOuterClass.Variant.newBuilder()
    .setConstructor("BlockedPin").setValue(record("reason",text("delivery evidence incomplete")))).build();
  var snapshot=record("sourceCid",ValueOuterClass.Value.newBuilder().setContractId("credential").build(),
    "opener",party(),"observation",wire,"fingerprint",text(fingerprint),"version",integer(1),
    "previousDigest",none(),"evidenceDigest",text(observation.bodySha256()),"pin",pin,
    "roundId",text("round-7005"),"originalProposal",integer(2000),"previousRound",none());
  var event=EventOuterClass.CreatedEvent.newBuilder().setContractId("agenda-7005")
    .addSignatories("opener").addWitnessParties("opener")
    .setCreateArguments(record("opener",party(),"roundId",text("round-7005"),
      "subject",record("url",text(observation.url()),"body",text(fingerprint)),
      "sourceSnapshot",some(snapshot)).getRecord()).build();
  var logs=new ArrayList<String>();
  var calls=new ArrayList<String>();
  var review=new AgendaFollowingReview(request->{
   if(request.contains("7005"))throw new AssertionError("a blocked-pin milestone must not fetch evidence");
   return api(Set.of(2000L),calls).get(request);
  });
  review.visibilityLog(logs::add);
  var result=review.cycle(gateway(List.of(event,round(2000,null,ConcordiaDemoScope.REPO))));
  var blocked=java.util.stream.StreamSupport.stream(result.path("reviews").spliterator(),false)
    .filter(row->row.path("round_id").asText().equals("round-7005")).findFirst().orElseThrow();
  assertEquals("INCONCLUSIVE",blocked.path("status").asText(),blocked.toString());
  assertFalse(blocked.path("pinned").asBoolean());
  var line=logs.stream().filter(l->l.startsWith("[Reviewer] rounds")).findFirst().orElseThrow();
  assertTrue(line.contains("held=1"),line);
 }

 @Test void visibilityIsLoggedOnlyWhenItChanges()throws Exception {
  var events=List.of(round(2000,null,ConcordiaDemoScope.REPO),round(2001,null,ConcordiaDemoScope.REPO));
  var calls=new ArrayList<String>();var logs=new ArrayList<String>();
  var review=new AgendaFollowingReview(api(Set.of(2000L,2001L),calls));
  review.visibilityLog(logs::add);
  var ledger=gateway(events);
  for(int i=0;i<4;i++)review.cycle(ledger);
  assertEquals(1,logs.size(),"an unchanged Reviewer cycle must not repeat its line: "+logs);
  assertTrue(logs.getFirst().contains("seen=2"),logs.toString());
  assertTrue(logs.getFirst().contains("reviewed=2"),logs.toString());
 }
}
