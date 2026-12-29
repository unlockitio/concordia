package org.concordia.babycdf;
import org.junit.jupiter.api.Test;import org.junit.jupiter.api.io.TempDir;import com.daml.ledger.api.v2.*;
import java.nio.file.*;import java.time.*;import java.util.*;
import static org.junit.jupiter.api.Assertions.*;import static org.concordia.babycdf.SourceCatalogueCodec.*;

/**
 * The live demo opens a round for EVERY generically eligible catalogued source, with no curated
 * proposal allowlist and no 538-545 milestone range. Each proposal carries its OWN head commit,
 * its own eligible path and its own blob, mostly ordinary non-Concordia names, so the pins are
 * distinct per round and a shared-fixture artefact cannot make the test pass. Repository identity,
 * pin, lineage and capability guards stay enforced, and ineligible sources are skipped and counted.
 */
class AllEligibleSourceRoundsTest {
 @TempDir Path root;
 static final Instant NOW=Instant.parse("2026-11-23T00:00:00Z");
 static final String PKG="a".repeat(64);

 /** Distinct 40-hex head per subject, so every round pins a different commit. */
 static String head(long number){return String.format("%040x",0x7EAD0000L+number);}
 /** Distinct 40-hex blob per subject. */
 static String blob(long number){return String.format("%040x",0xB10BL+number);}
 /**
  * Distinct eligible path per subject, mostly ordinary non-Concordia names, spread across the
  * two eligible roots. On the GENERIC path these all produce a ready pin.
  */
 static String path(long number) {
  long slot=number%4;
  if(slot==0)return "proposals/funding-request-"+number+".md";
  if(slot==1)return "rfps/tooling-rfp-"+number+".md";
  if(slot==2)return "proposals/validator-grant-"+number+".md";
  return "proposals/concordia-"+number+".md";
 }

 static EventOuterClass.CreatedEvent credential(long number,boolean proposal,String repo)throws Exception {
  var o=new SourceObservation(number,proposal?SourceObservation.Kind.PROPOSAL:SourceObservation.Kind.MILESTONE,
    "https://github.com/"+SourceEvidenceCollector.REPO+(proposal?"/pull/":"/issues/")+number,"Subject "+number,
    SourceObservation.hash("body"),"open",NOW,NOW,proposal?null:184L,"",false,SourceObservation.hash("body"),false);
  var wire=observation(o);
  return EventOuterClass.CreatedEvent.newBuilder().setContractId("credential-"+repo+"-"+number)
    .addSignatories("opener").setCreateArguments(record("opener",
      ValueOuterClass.Value.newBuilder().setParty("opener").build(),"repo",text(repo),"observation",wire,
      "version",integer(1),"fingerprint",text(SourceCatalogueDigest.digest(wire.getRecord())),
      "previousDigest",SourceOpenerLedger.none()).getRecord()).build();
 }

 /**
  * Serves per-subject evidence. The head tree is requested by commit SHA, so the tree served for
  * head(n) must contain exactly the path and blob of subject n; otherwise the pin is downgraded.
  * {@code mismatchMembership} deliberately serves a tree whose blob disagrees with the file list.
  */
 SourceEvidenceCollector collector(java.util.function.Consumer<String> seen,Set<Long> mismatchMembership) {
  var headToNumber=new HashMap<String,Long>();
  for(long n=2000;n<2060;n++)headToNumber.put(head(n),n);
  for(long n=7000;n<7055;n++)headToNumber.put(head(n),n);
  return new SourceEvidenceCollector(new SourceEvidenceFetch((uri,etag)->{
   String p=uri.getPath();seen.accept(p);String body;
   long number=number(p);
   if(p.contains("/trees/")) {
    String sha=p.substring(p.indexOf("/trees/")+7).replaceAll("\\?.*$","");
    Long owner=headToNumber.get(sha);
    if(owner==null)body="{\"truncated\":false,\"tree\":[]}";
    else {
     String treeBlob=mismatchMembership.contains(owner)?blob(owner+900000):blob(owner);
     body="{\"truncated\":false,\"tree\":[{\"path\":\""+path(owner)+"\",\"type\":\"blob\",\"sha\":\""+treeBlob+"\"}]}";
    }
   }
   else if(p.endsWith("/comments"))
    body="[{\"id\":"+(900000+number)+",\"issue_url\":\"https://api.github.com/repos/"
      +SourceEvidenceCollector.REPO+"/issues/"+number+"\",\"html_url\":\"https://github.com/"
      +SourceEvidenceCollector.REPO+"/issues/"+number+"#issuecomment-"+(900000+number)
      +"\",\"body\":\"/vote\",\"created_at\":\"2026-11-22T02:00:00Z\",\"updated_at\":\"2026-11-22T02:00:00Z\"}"
       +(number<7000?",{\"id\":"+(1900000+number)+",\"issue_url\":\"https://api.github.com/repos/"+SourceEvidenceCollector.REPO+"/issues/"+number+"\",\"html_url\":\"https://github.com/"+SourceEvidenceCollector.REPO+"/issues/"+number+"#issuecomment-"+(1900000+number)+"\",\"body\":\"## Vote created (#"+number+")\",\"created_at\":\"2026-11-22T02:00:01Z\",\"updated_at\":\"2026-11-22T02:00:01Z\",\"user\":{\"login\":\"git-vote[bot]\",\"type\":\"Bot\",\"id\":106591916}}":"")+"]";
   else if(p.endsWith("/events"))body="[]";
   else if(p.contains("/commits"))body="{\"sha\":\""+head(number)+"\",\"commit\":{\"committer\":{\"date\":\"2026-11-21T00:00:00Z\"}}}";
   else if(p.endsWith("/files"))body="[{\"filename\":\""+path(number)+"\",\"status\":\"added\",\"sha\":\""+blob(number)+"\"}]";
   else body="{\"number\":"+number+",\"merged_at\":null,\"body\":\"body\",\"updated_at\":\"2026-11-21T00:00:00Z\",\"created_at\":\"2026-01-01T00:00:00Z\",\"state\":\"open\",\"assignees\":[{\"login\":\"champion\"}],\"head\":{\"sha\":\""+head(number)+"\"}}";
   return new SourceEvidenceFetch.Response(200,body.getBytes(java.nio.charset.StandardCharsets.UTF_8),"","",Map.of());
  },Clock.fixed(NOW,ZoneOffset.UTC)));
 }
 SourceEvidenceCollector collector(java.util.function.Consumer<String> seen){return collector(seen,Set.of());}
 static long number(String path) {
  var matcher=java.util.regex.Pattern.compile("/(?:pulls|issues)/(\\d+)").matcher(path);
  return matcher.find()?Long.parseLong(matcher.group(1)):0L;
 }

 static List<EventOuterClass.CreatedEvent> settledGovernors(){
   return List.of(PrimaryRightsFixtures.governor(event("gov",record("opener",party())),"test-cdf",HistoricalSelectionIntegrityTest.PRIMARIES));
  }
  /** Commits the submitted round: the proposal, receipt and action rows its proof reads. */
  static void publish(Map<String,List<EventOuterClass.CreatedEvent>> rows,List<EventOuterClass.CreatedEvent> credentials,
    CommandServiceOuterClass.SubmitAndWaitRequest r)throws java.io.IOException {
    var args=r.getCommands().getCommands(0).getExercise().getChoiceArgument().getRecord();
    String round=IntakeLedger.text(args,"roundId");
    var source=IntakeLedger.field(args,"source").getOptional().getValue().getRecord();
    String credentialCid=IntakeLedger.field(source,"credentialCid").getContractId();
    var credential=credentials.stream().filter(c->c.getContractId().equals(credentialCid)).findFirst().orElseThrow();
    var credentialArgs=credential.getCreateArguments();
    long number=IntakeLedger.number(source,"originalProposal");
    var copied=record("sourceCid",IntakeLedger.field(source,"credentialCid"),"opener",party(),
      "observation",IntakeLedger.field(credentialArgs,"observation"),
      "fingerprint",IntakeLedger.field(credentialArgs,"fingerprint"),"version",integer(1),
      "previousDigest",ValueOuterClass.Value.newBuilder().setOptional(ValueOuterClass.Optional.newBuilder()).build(),
      "evidenceDigest",text(SourceObservation.hash("body")),"pin",IntakeLedger.field(source,"pin"),
      "roundId",text(round),"originalProposal",integer(number),
      "previousRound",IntakeLedger.field(source,"previousRound"));
    String suffix="-"+(rows.getOrDefault("AgendaRoundReceipt",List.of()).size()+1);
    for(var entry:Map.of(
      "AgendaProposal",event("pending"+suffix,record("opener",party(),"proposer",IntakeLedger.field(args,"proposer"),
        "actionCid",cid("action"+suffix),"roundId",text(round),"closesAt",IntakeLedger.field(args,"closesAt"),"authority",IntakeLedger.field(args,"authority"),
        "subject",record("url",text("https://github.com/"+SourceEvidenceCollector.REPO+"/pull/"+number),
          "body",IntakeLedger.field(credentialArgs,"fingerprint")),"sourceSnapshot",some(copied))),
      "AgendaRoundReceipt",event("receipt"+suffix,record("opener",party(),"proposer",party(),"roundId",text(round),
        "baseVersion",integer(0),"agenda",IntakeLedger.field(args,"agenda"),"actionCid",cid("action"+suffix),
        "sourceSnapshot",some(copied))),
      "AgendaAction",event("action"+suffix,record("opener",party(),"baseVersion",integer(0),
        "agenda",IntakeLedger.field(args,"agenda"),"sourceSnapshot",some(copied)))).entrySet()) {
     var existing=new ArrayList<>(rows.getOrDefault(entry.getKey(),List.of()));
     existing.add(entry.getValue());rows.put(entry.getKey(),existing);
    }
   }
  SourceOpenerQueue lastQueue;

 SourceOpenerScheduler scheduler(List<EventOuterClass.CreatedEvent> rows,Path journal,
   List<String> logs,SourceEvidenceCollector collector)throws Exception {
   return scheduler(rows,journal,logs,collector,false);
  }
  SourceOpenerScheduler scheduler(List<EventOuterClass.CreatedEvent> rows,Path journal,
    List<String> logs,SourceEvidenceCollector collector,boolean settled)throws Exception {
  // Milestones open only once their parent proposal is approved on the demo ledger, and every
  // milestone credential here names parent 184, so the fixture publishes that one approval.
  var approvals=List.of(ParentApprovalFixtures.approval(184L,NOW));
  var published=new HashMap<String,List<EventOuterClass.CreatedEvent>>();
  var rpc=new SourceOpenerLedger.Rpc(){
   public Instant now(){return NOW;}
   public List<EventOuterClass.CreatedEvent> active(String m,String e){
    if(published.containsKey(e))return published.get(e);
    if(settled&&e.equals("AgendaGovernor"))return settledGovernors();
     if(settled&&e.equals("RegisteredVotingRight"))return PrimaryRightsFixtures.rights("opener","test-cdf",HistoricalSelectionIntegrityTest.PRIMARIES,NOW);
     return e.equals("SourceObservationCredential")?rows:e.equals("ApprovedGrantProposal")?approvals:List.of();}
    public void submit(CommandServiceOuterClass.SubmitAndWaitRequest r)throws java.io.IOException { if(settled)publish(published,rows,r); }
   };
   var proof=new IntakeLedger("opener",PKG,PKG,"gov","user",journal,r->{},(p,m,e)->published.getOrDefault(e,List.of()),false);
  var ledger=new SourceOpenerLedger("opener",PKG,"gov","user",rpc,proof);
  var queue=new SourceOpenerQueue(journal,ledger,Duration.ofDays(21),Clock.fixed(NOW,ZoneOffset.UTC),logs::add);
  lastQueue=queue;
  return new SourceOpenerScheduler(collector,ledger,queue,Clock.fixed(NOW,ZoneOffset.UTC),
    SourceOpenerScheduler.callerScope("--integrated-demo"),logs::add);
 }

 static ValueOuterClass.Value party(){return ValueOuterClass.Value.newBuilder().setParty("opener").build();}
 static ValueOuterClass.Value some(ValueOuterClass.Value v){return ValueOuterClass.Value.newBuilder().setOptional(ValueOuterClass.Optional.newBuilder().setValue(v)).build();}
 static ValueOuterClass.Value cid(String v){return ValueOuterClass.Value.newBuilder().setContractId(v).build();}
 static EventOuterClass.CreatedEvent event(String id,ValueOuterClass.Value value){
  return EventOuterClass.CreatedEvent.newBuilder().setContractId(id).addSignatories("opener")
    .addWitnessParties("opener").setCreateArguments(value.getRecord()).build();}

 @Test void openedCountsOnlyRoundsNewlyOpenedInThisCycle()throws Exception {
  // A proof-backed opener: the submit handler publishes the proposal, receipt and action rows
  // that the proof ledger needs, so tick() can transition the round to proven_open.
  var credentials=new ArrayList<EventOuterClass.CreatedEvent>();
  for(long n=2000;n<2003;n++)credentials.add(credential(n,true,SourceEvidenceCollector.REPO));
  var rows=new HashMap<String,List<EventOuterClass.CreatedEvent>>();
  rows.put("SourceObservationCredential",credentials);
  rows.put("AgendaGovernor",List.of(PrimaryRightsFixtures.governor(event("gov",record("opener",party())),
    "test-cdf",List.of("primary-a","primary-b","primary-c","primary-d","primary-e"))));
  rows.put("RegisteredVotingRight",PrimaryRightsFixtures.rights("opener","test-cdf",
    List.of("primary-a","primary-b","primary-c","primary-d","primary-e"),NOW));
  var rpc=new SourceOpenerLedger.Rpc(){
   public Instant now(){return NOW;}
   public List<EventOuterClass.CreatedEvent> active(String m,String e){return rows.getOrDefault(e,List.of());}
   public void submit(CommandServiceOuterClass.SubmitAndWaitRequest r)throws java.io.IOException {
    publish(rows,credentials,r);
   }
  };
  Path journal=Files.createDirectory(root.resolve("proofbacked")).toRealPath();
  var logs=new ArrayList<String>();
  var proofs=new IntakeLedger("opener",PKG,PKG,"gov","user",journal,r->{},(p,m,e)->rows.getOrDefault(e,List.of()),false);
  try(var ledger=new SourceOpenerLedger("opener",PKG,"gov","user",rpc,proofs);
      var queue=new SourceOpenerQueue(journal,ledger,Duration.ofDays(21),Clock.fixed(NOW,ZoneOffset.UTC),logs::add)) {
   var scheduler=new SourceOpenerScheduler(collector(p->{}),ledger,queue,Clock.fixed(NOW,ZoneOffset.UTC),
     SourceOpenerScheduler.callerScope("--integrated-demo"),logs::add);
   // Each cycle may prove further rounds open, because proof becomes available progressively.
   // Every cycle must report ONLY its own transitions, and the running total of reported
   // openings must never exceed the number of rounds actually proven open.
   long reportedTotal=0;var perCycle=new ArrayList<Long>();
   for(int cycle=0;cycle<6;cycle++) {
    logs.clear();
    scheduler.automaticCycle(null);
    var summary=logs.stream().filter(l->l.startsWith("[Intake] catalogue summary")).findFirst().orElseThrow();
    var reported=Long.parseLong(summary.replaceAll(".*opened=(\\d+).*","$1"));
    perCycle.add(reported);reportedTotal+=reported;
    long provenNow=queue.snapshot().stream().filter(row->row.state()==SourceOpenerQueue.State.proven_open).count();
    assertEquals(provenNow,reportedTotal,
      "cycle "+cycle+" cumulative reported openings must equal rounds actually proven open: "+summary);
   }
   long proven=queue.snapshot().stream().filter(row->row.state()==SourceOpenerQueue.State.proven_open).count();
   assertTrue(proven>0,"the fixture must prove at least one round open: "+queue.snapshot());
   assertEquals(proven,reportedTotal,"each opening is reported exactly once across cycles");
   // Once the set is stable, a further unchanged cycle reports nothing newly opened.
   logs.clear();
   scheduler.automaticCycle(null);
   var settled=logs.stream().filter(l->l.startsWith("[Intake] catalogue summary")).findFirst().orElseThrow();
   assertTrue(settled.contains("opened=0"),"a settled cycle must not recount opened rounds: "+settled);
   assertTrue(settled.contains("accepted_for_opening=0"),settled);
   assertEquals(proven,queue.snapshot().stream().filter(row->row.state()==SourceOpenerQueue.State.proven_open).count(),
     "the proven-open set must be stable once settled");
   assertTrue(perCycle.stream().anyMatch(n->n>0),"at least one cycle reported a real opening: "+perCycle);
  }
 }

 @Test void everyEligibleSourceOpensItsOwnRoundWithItsOwnPin()throws Exception {
  var rows=new ArrayList<EventOuterClass.CreatedEvent>();
  for(long n=2000;n<2060;n++)rows.add(credential(n,true,SourceEvidenceCollector.REPO));   // 60 non-curated proposals
  for(long n=7000;n<7055;n++)rows.add(credential(n,false,SourceEvidenceCollector.REPO));  // 55 milestones outside 538-545
  assertEquals(115,rows.size());
  Path journal=Files.createDirectory(root.resolve("mixed")).toRealPath();
  var logs=new ArrayList<String>();var paths=new ArrayList<String>();
  scheduler(rows,journal,logs,collector(paths::add)).automaticCycle(null);

  var byRound=new HashMap<String,SourceOpenerQueue.Binding>();
  for(var row:lastQueue.snapshot())byRound.put(row.binding().roundId(),row.binding());
  assertEquals(115,byRound.size(),"one round per eligible source, no duplicates");

  // Each proposal round pins its OWN head and its OWN file path and blob.
  var json=new com.fasterxml.jackson.databind.ObjectMapper();
  for(long n=2000;n<2060;n++) {
   // Each proposal fixture carries one active GitVote, whose creation comment names the round.
   String round=SourceEvidenceCollector.REPO+"/pull/"+n+"/vote/"+(1900000+n);
   var binding=byRound.get(round);
   assertNotNull(binding,"missing proposal round "+n);
   var pin=json.readTree(binding.pinJson());
   assertEquals(head(n),pin.get(0).asText(),"round "+n+" must pin its own head");
   assertEquals(1,pin.get(1).size(),"round "+n+" pins exactly its own file");
   assertEquals(path(n),pin.get(1).get(0).get(0).asText(),"round "+n+" file path");
   assertEquals(blob(n),pin.get(1).get(0).get(2).asText(),"round "+n+" blob");
   assertEquals("proposal",binding.kind());
  }
  // Ordinary non-Concordia names are eligible on the GENERIC path, across both roots.
  assertTrue(path(2000).startsWith("proposals/funding-request-"));
  assertTrue(path(2001).startsWith("rfps/tooling-rfp-"));
  assertEquals(45,java.util.stream.LongStream.range(2000,2060).filter(n->!path(n).contains("concordia")).count(),
    "most pinned paths are ordinary non-Concordia names");

  // Each milestone round is identified by its own observed vote comment.
  for(long n=7000;n<7055;n++) {
   String round=SourceEvidenceCollector.REPO+"/issues/"+n+"/comments/"+(900000+n);
   var binding=byRound.get(round);
   assertNotNull(binding,"missing milestone round "+n);
   assertEquals("milestone",binding.kind());
   assertEquals(900000+n,binding.sourceId());
  }
  // Every subject was actually visited.
  for(long n:List.of(2000L,2059L))assertTrue(paths.stream().anyMatch(p->p.contains("/pulls/"+n)),"proposal "+n);
  for(long n:List.of(7000L,7054L))assertTrue(paths.stream().anyMatch(p->p.contains("/issues/"+n)),"milestone "+n);
  // Progress and honest counters.
  assertTrue(logs.contains("[Intake] catalogue inventory proposals=60 milestones=55"),logs.toString());
  assertTrue(logs.contains("[Intake] catalogue 50/60 proposals"),logs.toString());
  assertTrue(logs.contains("[Intake] catalogue 60/60 proposals"),logs.toString());
  assertTrue(logs.contains("[Intake] catalogue 50/55 milestones"),logs.toString());
  assertTrue(logs.contains("[Intake] catalogue 55/55 milestones"),logs.toString());
  var summary=logs.stream().filter(l->l.startsWith("[Intake] catalogue summary")).findFirst().orElseThrow();
  assertTrue(summary.contains("seen=115"),summary);
  assertTrue(summary.contains("eligible=115"),summary);
  assertTrue(summary.contains("accepted_for_opening=115"),summary);
  assertTrue(summary.contains("already_known=0"),summary);
  // No proof is available in this fixture, so no round may be reported as opened.
  assertTrue(summary.contains("opened=0"),summary);
 }

 @Test void repeatedCycleReportsAlreadyKnownRatherThanReopening()throws Exception {
  var rows=new ArrayList<EventOuterClass.CreatedEvent>();
  for(long n=2000;n<2005;n++)rows.add(credential(n,true,SourceEvidenceCollector.REPO));
  Path journal=Files.createDirectory(root.resolve("repeat")).toRealPath();
  var logs=new ArrayList<String>();
  var scheduler=scheduler(rows,journal,logs,collector(p->{}));
  scheduler.automaticCycle(null);
  logs.clear();
  scheduler.automaticCycle(null);
  var summary=logs.stream().filter(l->l.startsWith("[Intake] catalogue summary")).findFirst().orElseThrow();
  assertTrue(summary.contains("accepted_for_opening=0"),summary);
  assertTrue(summary.contains("already_known=5"),summary);
  assertEquals(5,lastQueue.snapshot().size(),"a repeat cycle must not duplicate rounds");
 }

 @Test void mismatchedHeadTreeMembershipStaysRejected()throws Exception {
  var rows=List.of(credential(2000,true,SourceEvidenceCollector.REPO));
  Path journal=Files.createDirectory(root.resolve("mismatch")).toRealPath();
  var logs=new ArrayList<String>();
  // The head tree contains the path but a DIFFERENT blob: membership is unproven, so the pin is
  // downgraded and the source must not open.
  scheduler(rows,journal,logs,collector(p->{},Set.of(2000L))).automaticCycle(null);
  var summary=logs.stream().filter(l->l.startsWith("[Intake] catalogue summary")).findFirst().orElseThrow();
  assertTrue(summary.contains("no_complete_ready_pin=1"),summary);
  assertTrue(summary.contains("accepted_for_opening=0"),summary);
  assertTrue(lastQueue.snapshot().isEmpty(),"a mismatched membership must not open a round");
 }

 @Test void foreignRepositoryCredentialIsNeverCollectedOrOpened()throws Exception {
  var rows=List.of(credential(2000,true,"foreign/repo"));
  Path journal=Files.createDirectory(root.resolve("foreign")).toRealPath();
  var logs=new ArrayList<String>();var paths=new ArrayList<String>();
  // Unchanged and stronger than a silent skip: a foreign credential fails the inventory closed.
  var scheduler=scheduler(rows,journal,logs,collector(paths::add));
  assertThrows(CredentialDecodeFailure.class,()->scheduler.automaticCycle(null));
  assertTrue(paths.isEmpty(),paths.toString());
 }

 @Test void proposalWithNoChangedFilesIsSkippedAndCounted()throws Exception {
  var rows=List.of(credential(2000,true,SourceEvidenceCollector.REPO));
  Path journal=Files.createDirectory(root.resolve("nofiles")).toRealPath();
  var logs=new ArrayList<String>();
  // An EMPTY changed-file list yields no eligible pin. This is not about Concordia naming: on
  // the GENERIC path ordinary non-Concordia files do produce a ready pin, as asserted above.
  var collector=new SourceEvidenceCollector(new SourceEvidenceFetch((uri,etag)->{
   String p=uri.getPath();String body=p.endsWith("/events")?"[]":p.endsWith("/comments")?OpenerClassificationIsolationTest.openingVoteComments(2000):p.endsWith("/files")?"[]"
     :p.contains("/trees")?"{\"truncated\":false,\"tree\":[]}"
     :"{\"number\":2000,\"state\":\"open\",\"merged_at\":null,\"created_at\":\"2026-01-01T00:00:00Z\",\"updated_at\":\"2026-11-21T00:00:00Z\",\"assignees\":[{\"login\":\"champion\"}],\"head\":{\"sha\":\""+head(2000)+"\"}}";
   return new SourceEvidenceFetch.Response(200,body.getBytes(),"","",Map.of());
  },Clock.fixed(NOW,ZoneOffset.UTC)));
  scheduler(rows,journal,logs,collector).automaticCycle(null);
  var summary=logs.stream().filter(l->l.startsWith("[Intake] catalogue summary")).findFirst().orElseThrow();
  assertTrue(summary.contains("not_a_proposal_change=1"),summary);
  assertTrue(summary.contains("accepted_for_opening=0"),summary);
 }

 @Test void inventoryBeyondTheHardBoundFailsClosed()throws Exception {
  var rows=new ArrayList<EventOuterClass.CreatedEvent>();
  for(long n=2000;n<3001;n++)rows.add(credential(n,true,SourceEvidenceCollector.REPO));
  assertEquals(1001,rows.size());
  Path journal=Files.createDirectory(root.resolve("overflow")).toRealPath();
  var logs=new ArrayList<String>();
  var scheduler=scheduler(rows,journal,logs,collector(p->{}));
  var failure=assertThrows(java.io.IOException.class,()->scheduler.automaticCycle(null));
  assertTrue(failure.getMessage().contains("bound"),failure.getMessage());
 }
}
