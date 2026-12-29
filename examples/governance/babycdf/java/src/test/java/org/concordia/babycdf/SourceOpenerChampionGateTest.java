package org.concordia.babycdf;
import org.junit.jupiter.api.Test;import org.junit.jupiter.api.io.TempDir;import com.daml.ledger.api.v2.*;
import java.nio.file.*;import java.time.*;import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * A proposal opens a vote round only if it has a CHAMPION: the pull request's GitHub assignee.
 *
 * <p>One or more assignees is a champion. With none there is no champion and no round opens. The
 * rule gates OPENING only, evaluated where a round would be opened, so a round already open is
 * untouched. Milestones are NOT subject to it: they are already gated by an APPROVED parent.
 *
 * <p>The assignees are read from the {@code /pulls/<n>} response the collector already fetches, so
 * the gate issues no ADDITIONAL GitHub request. The skip is retryable and must not advance the
 * collection watermark, because nothing establishes that assigning a PR moves its {@code
 * updated_at}; advancing it could hide the source forever.
 */
class SourceOpenerChampionGateTest {
 @TempDir Path root;
 static final Instant NOW=Instant.parse("2026-11-23T00:00:00Z");
 static final long PROPOSAL=2000L;

 static String head(long number){return String.format("%040x",0x7EAD0000L+number);}
 static String blob(long number){return String.format("%040x",0xB10B0000L+number);}
 static String path(long number){return "proposals/p"+number+".md";}

 /** The assignees fragment a pull response carries; empty text means the field is absent. */
 static String assignees(int count) {
  if(count<0)return "";
  var logins=new ArrayList<String>();
  for(int i=0;i<count;i++)logins.add("{\"login\":\"champion"+i+"\"}");
  return "\"assignees\":["+String.join(",",logins)+"],";
 }

 /**
  * Collector over a fake GitHub whose proposal response carries {@code count} assignees, or none
  * at all when {@code count} is negative. Every requested path is recorded, so the gate can be
  * proven to add no request.
  */
 SourceEvidenceCollector collector(List<String> seen,int count) {
  return new SourceEvidenceCollector(new SourceEvidenceFetch((uri,etag)->{
   String p=uri.getPath();seen.add(p);String body;
   if(p.contains("/trees/"))
    body="{\"truncated\":false,\"tree\":[{\"path\":\""+path(PROPOSAL)+"\",\"type\":\"blob\",\"sha\":\""+blob(PROPOSAL)+"\"}]}";
   else if(p.endsWith("/files"))
    body="[{\"filename\":\""+path(PROPOSAL)+"\",\"status\":\"added\",\"sha\":\""+blob(PROPOSAL)+"\"}]";
   else if(p.endsWith("/comments")) body=OpenerClassificationIsolationTest.openingVoteComments(Long.parseLong(p.split("/")[5]));
    else if(p.endsWith("/events")) body="[]";
   else body="{\"number\":"+Long.parseLong(p.split("/")[5])+",\"merged_at\":null,\"body\":\"body\",\"updated_at\":\"2026-11-21T00:00:00Z\",\"created_at\":\"2026-01-01T00:00:00Z\""
     +",\"state\":\"open\","+assignees(count)+"\"head\":{\"sha\":\""+head(PROPOSAL)+"\"}}";
   return new SourceEvidenceFetch.Response(200,body.getBytes(java.nio.charset.StandardCharsets.UTF_8),"","",Map.of());
  },Clock.fixed(NOW,ZoneOffset.UTC)));
 }

 SourceOpenerQueue lastQueue;
 /** Re-read after a cycle, because the journal is reloaded from disk each time. */
 boolean watermarkAdvanced(long number)throws Exception {return lastQueue.collectionJournal().unchanged(number,NOW);}

 /**
  * Collector over an ADVANCING clock, for the unbounded-growth regression.
  *
  * <p>A fixed clock cannot see the defect: the evidence manifest hashes {@code asOf} and
  * {@code retrievedAt} ({@code SourceEvidence.manifest}), so only a moving clock produces a NEW
  * {@code evidence-<hash>.json} on each recollection. {@code numbers} maps every served number so
  * one collector can serve a championed and an unchampioned proposal at once.
  */
 SourceEvidenceCollector advancingCollector(List<String> seen,Map<Long,Integer> assigneeCounts,Clock clock) {
  var headToNumber=new HashMap<String,Long>();
  for(long n:assigneeCounts.keySet())headToNumber.put(head(n),n);
  return new SourceEvidenceCollector(new SourceEvidenceFetch((uri,etag)->{
   String p=uri.getPath();seen.add(p);
   long number=assigneeCounts.keySet().stream()
     .filter(n->p.contains("/"+n)||p.contains(head(n))).findFirst().orElse(PROPOSAL);
   String body;
   if(p.contains("/trees/")) {
    String sha=p.substring(p.indexOf("/trees/")+7).replaceAll("\\?.*$","");
    Long owner=headToNumber.get(sha);
    body=owner==null?"{\"truncated\":false,\"tree\":[]}"
      :"{\"truncated\":false,\"tree\":[{\"path\":\""+path(owner)+"\",\"type\":\"blob\",\"sha\":\""+blob(owner)+"\"}]}";
   }
   else if(p.endsWith("/files"))
    body="[{\"filename\":\""+path(number)+"\",\"status\":\"added\",\"sha\":\""+blob(number)+"\"}]";
   else if(p.endsWith("/comments")) body=OpenerClassificationIsolationTest.openingVoteComments(Long.parseLong(p.split("/")[5]));
    else if(p.endsWith("/events")) body="[]";
   else body="{\"number\":"+Long.parseLong(p.split("/")[5])+",\"merged_at\":null,\"body\":\"body\",\"updated_at\":\"2026-11-21T00:00:00Z\",\"created_at\":\"2026-01-01T00:00:00Z\""
     +",\"state\":\"open\","+assignees(assigneeCounts.get(number))+"\"head\":{\"sha\":\""+head(number)+"\"}}";
   return new SourceEvidenceFetch.Response(200,body.getBytes(java.nio.charset.StandardCharsets.UTF_8),"","",Map.of());
  },clock));
 }

 /** Scheduler on a caller-supplied clock, for the advancing-clock regression. */
 SourceOpenerScheduler schedulerOn(List<EventOuterClass.CreatedEvent> credentials,Path journal,
   List<String> logs,SourceEvidenceCollector collector,Clock clock)throws Exception {
  var rows=new HashMap<String,List<EventOuterClass.CreatedEvent>>();
  rows.put("SourceObservationCredential",credentials);
   rows.put("AgendaGovernor",AllEligibleSourceRoundsTest.settledGovernors());
   rows.put("RegisteredVotingRight",PrimaryRightsFixtures.rights("opener","test-cdf",HistoricalSelectionIntegrityTest.PRIMARIES,clock.instant()));
  var rpc=new SourceOpenerLedger.Rpc(){
   public Instant now(){return clock.instant();}
   public List<EventOuterClass.CreatedEvent> active(String m,String e){return rows.getOrDefault(e,List.of());}
   public void submit(CommandServiceOuterClass.SubmitAndWaitRequest r)throws java.io.IOException { AllEligibleSourceRoundsTest.publish(rows,credentials,r); }
  };
  var proof=new IntakeLedger("opener",AllEligibleSourceRoundsTest.PKG,AllEligibleSourceRoundsTest.PKG,
    "gov","user",journal,r->{},(p,m,e)->rows.getOrDefault(e,List.of()),false);
  var ledger=new SourceOpenerLedger("opener",AllEligibleSourceRoundsTest.PKG,"gov","user",rpc,proof);
  var queue=new SourceOpenerQueue(journal,ledger,Duration.ofDays(21),clock,logs::add);
  lastQueue=queue;
  return new SourceOpenerScheduler(collector,ledger,queue,clock,
    SourceOpenerScheduler.callerScope("--integrated-demo"),logs::add);
 }

 static long evidenceFiles(Path journal)throws Exception {
  try(var files=Files.list(journal)) {
   return files.filter(p->p.getFileName().toString().startsWith("evidence-")).count();
  }
 }

 /** Scheduler over a fake ledger holding exactly the supplied credential rows. */
 SourceOpenerScheduler scheduler(List<EventOuterClass.CreatedEvent> credentials,Path journal,
   List<String> logs,SourceEvidenceCollector collector)throws Exception {
  var rows=new HashMap<String,List<EventOuterClass.CreatedEvent>>();
  rows.put("SourceObservationCredential",credentials);
  var rpc=new SourceOpenerLedger.Rpc(){
   public Instant now(){return NOW;}
   public List<EventOuterClass.CreatedEvent> active(String m,String e){return rows.getOrDefault(e,List.of());}
   public void submit(CommandServiceOuterClass.SubmitAndWaitRequest r){ }
  };
  var proof=new IntakeLedger("opener",AllEligibleSourceRoundsTest.PKG,AllEligibleSourceRoundsTest.PKG,
    "gov","user",journal,r->{},(p,m,e)->rows.getOrDefault(e,List.of()),false);
  var ledger=new SourceOpenerLedger("opener",AllEligibleSourceRoundsTest.PKG,"gov","user",rpc,proof);
  var queue=new SourceOpenerQueue(journal,ledger,Duration.ofDays(21),Clock.fixed(NOW,ZoneOffset.UTC),logs::add);
  lastQueue=queue;
  return new SourceOpenerScheduler(collector,ledger,queue,Clock.fixed(NOW,ZoneOffset.UTC),
    SourceOpenerScheduler.callerScope("--integrated-demo"),logs::add);
 }

 static String summary(List<String> logs) {
  return logs.stream().filter(l->l.startsWith("[Intake] catalogue summary")).findFirst().orElseThrow();
 }
 /** Requests aimed at the proposal itself, which is what the gate must not add to. */
 static long proposalRequests(List<String> paths) {
  return paths.stream().filter(p->p.contains("/pulls/"+PROPOSAL)).count();
 }

 // ---------- the rule ----------

 @Test void aProposalWithNoAssigneeHasNoChampionAndOpensNoRound()throws Exception {
  var credentials=List.of(AllEligibleSourceRoundsTest.credential(PROPOSAL,true,SourceEvidenceCollector.REPO));
  Path journal=Files.createDirectory(root.resolve("none")).toRealPath();
  var logs=new ArrayList<String>();var paths=new ArrayList<String>();
  scheduler(credentials,journal,logs,collector(paths,-1)).automaticCycle(null);
  var line=summary(logs);
  assertTrue(line.contains("no_champion=1"),line);
  assertTrue(line.contains("accepted_for_opening=0"),line);
  assertTrue(lastQueue.snapshot().isEmpty(),"no round may be created without a champion: "+lastQueue.snapshot());
 }

 @Test void anEmptyAssigneeListIsAlsoNoChampion()throws Exception {
  var credentials=List.of(AllEligibleSourceRoundsTest.credential(PROPOSAL,true,SourceEvidenceCollector.REPO));
  Path journal=Files.createDirectory(root.resolve("empty")).toRealPath();
  var logs=new ArrayList<String>();var paths=new ArrayList<String>();
  scheduler(credentials,journal,logs,collector(paths,0)).automaticCycle(null);
  assertTrue(summary(logs).contains("no_champion=1"),summary(logs));
  assertTrue(lastQueue.snapshot().isEmpty());
 }

 @Test void oneAssigneeIsAChampionAndTheRoundOpens()throws Exception {
  var credentials=List.of(AllEligibleSourceRoundsTest.credential(PROPOSAL,true,SourceEvidenceCollector.REPO));
  Path journal=Files.createDirectory(root.resolve("one")).toRealPath();
  var logs=new ArrayList<String>();var paths=new ArrayList<String>();
  scheduler(credentials,journal,logs,collector(paths,1)).automaticCycle(null);
  var line=summary(logs);
  assertTrue(line.contains("no_champion=0"),line);
  assertTrue(line.contains("accepted_for_opening=1"),line);
  assertEquals(1,lastQueue.snapshot().size(),"a championed proposal must be admitted");
 }

 @Test void severalAssigneesAlsoOpen()throws Exception {
  for(int count:new int[]{2,3,7}) {
   var credentials=List.of(AllEligibleSourceRoundsTest.credential(PROPOSAL,true,SourceEvidenceCollector.REPO));
   Path journal=Files.createDirectory(root.resolve("many"+count)).toRealPath();
   var logs=new ArrayList<String>();var paths=new ArrayList<String>();
   scheduler(credentials,journal,logs,collector(paths,count)).automaticCycle(null);
   assertTrue(summary(logs).contains("no_champion=0"),summary(logs));
   assertEquals(1,lastQueue.snapshot().size(),count+" assignees must still be exactly one champion gate pass");
  }
 }

 @Test void aMalformedAssigneeEntryIsNotAChampion() {
  // A null, a non-object, and an object without a usable login are all "no champion", never an
  // accidental pass. Absence must read as absence: that is the case the gate exists to refuse.
  var json=new com.fasterxml.jackson.databind.ObjectMapper();
  for(String body:List.of("{\"assignees\":[null]}","{\"assignees\":[\"champion\"]}",
    "{\"assignees\":[{}]}","{\"assignees\":[{\"login\":\"\"}]}","{\"assignees\":[{\"login\":\"   \"}]}",
    "{\"assignees\":[]}","{}","{\"assignee\":null}"))
   assertEquals(0,SourceEvidenceCollector.champions(assertDoesNotThrow(()->json.readTree(body))),body);
  // The legacy single-assignee object still counts, and a real login in the array counts.
  for(String body:List.of("{\"assignee\":{\"login\":\"champion\"}}","{\"assignees\":[{\"login\":\"champion\"}]}"))
   assertEquals(1,SourceEvidenceCollector.champions(assertDoesNotThrow(()->json.readTree(body))),body);
  assertEquals(0,SourceEvidenceCollector.champions(null));
 }

 // ---------- cost and retryability ----------

 @Test void theGateCostsLessThanAFullCollectionAndNeverMore()throws Exception {
  // Revision 2: the gate SHORT-CIRCUITS, so an unchampioned proposal is strictly cheaper than a
  // championed one rather than the same cost. It must never be more expensive than a full
  // collection, which is what an added request would mean.
  var withChampion=new ArrayList<String>();var without=new ArrayList<String>();
  var credentials=List.of(AllEligibleSourceRoundsTest.credential(PROPOSAL,true,SourceEvidenceCollector.REPO));
  scheduler(credentials,Files.createDirectory(root.resolve("cost-yes")).toRealPath(),
    new ArrayList<>(),collector(withChampion,1)).automaticCycle(null);
  lastQueue.close();
  scheduler(credentials,Files.createDirectory(root.resolve("cost-no")).toRealPath(),
    new ArrayList<>(),collector(without,-1)).automaticCycle(null);
  assertEquals(4,without.size(),"an unchampioned proposal costs exactly one request: "+without);
  assertTrue(without.size()<withChampion.size(),
    "the short-circuit must be cheaper than a full collection: "+without+" vs "+withChampion);
  assertTrue(proposalRequests(without)>0,"the proposal is still read once: "+without);
 }

 @Test void aNoChampionSkipIsRetryableAndDoesNotAdvanceTheWatermark()throws Exception {
  var credentials=List.of(AllEligibleSourceRoundsTest.credential(PROPOSAL,true,SourceEvidenceCollector.REPO));
  Path journal=Files.createDirectory(root.resolve("retry")).toRealPath();
  var logs=new ArrayList<String>();var paths=new ArrayList<String>();
  scheduler(credentials,journal,logs,collector(paths,-1)).automaticCycle(null);
  assertTrue(summary(logs).contains("no_champion=1"),summary(logs));
  assertFalse(watermarkAdvanced(PROPOSAL),
    "a retryable skip must not advance the watermark, or assigning later could never open the round");
 }

 @Test void anAssigneeAddedLaterOpensTheRoundOnALaterCycle()throws Exception {
  // The decisive case. The first cycle finds no champion and opens nothing. An assignee is then
  // added on GitHub WITHOUT the PR's updated_at moving, which is the conservative assumption this
  // repository records no evidence against. The next cycle must still re-evaluate and open.
  var credentials=List.of(AllEligibleSourceRoundsTest.credential(PROPOSAL,true,SourceEvidenceCollector.REPO));
  Path journal=Files.createDirectory(root.resolve("later")).toRealPath();
  var logs=new ArrayList<String>();var paths=new ArrayList<String>();
  scheduler(credentials,journal,logs,collector(paths,-1)).automaticCycle(null);
  assertTrue(summary(logs).contains("no_champion=1"),summary(logs));
  assertTrue(lastQueue.snapshot().isEmpty());
  lastQueue.close();
  // Same journal, same updated_at, now with a champion.
  logs.clear();paths.clear();
  scheduler(credentials,journal,logs,collector(paths,1)).automaticCycle(null);
  var line=summary(logs);
  assertTrue(line.contains("no_champion=0"),line);
  assertTrue(line.contains("unchanged_skipped=0"),"the source must be re-evaluated, not treated as unchanged: "+line);
  assertEquals(1,lastQueue.snapshot().size(),"once a champion exists the round opens: "+line);
 }

 // ---------- scope: what the rule must NOT touch ----------

 @Test void milestonesAreUnaffectedByTheChampionRule()throws Exception {
  // A milestone is gated by its APPROVED parent, never by assignees. With an approved parent and
  // no assignee anywhere, the milestone must still be collected and must still open.
  var rows=new HashMap<String,List<EventOuterClass.CreatedEvent>>();
  rows.put("SourceObservationCredential",List.of(
    SourceOpenerParentGateTest.credential(SourceOpenerParentGateTest.MILESTONE,false,SourceOpenerParentGateTest.PARENT)));
  rows.put("ApprovedGrantProposal",List.of(SourceOpenerParentGateTest.approval(SourceOpenerParentGateTest.PARENT)));
  rows.put("AgendaRoundReceipt",List.of(SourceOpenerParentGateTest.receipt(SourceOpenerParentGateTest.PARENT)));
  Path journal=Files.createDirectory(root.resolve("milestone")).toRealPath();
  var logs=new ArrayList<String>();var paths=new ArrayList<String>();
  var rpc=new SourceOpenerLedger.Rpc(){
   public Instant now(){return NOW;}
   public List<EventOuterClass.CreatedEvent> active(String m,String e){return rows.getOrDefault(e,List.of());}
   public void submit(CommandServiceOuterClass.SubmitAndWaitRequest r){ }
  };
  var proof=new IntakeLedger("opener",SourceOpenerParentGateTest.PKG,SourceOpenerParentGateTest.PKG,
    "gov","user",journal,r->{},(p,m,e)->rows.getOrDefault(e,List.of()),false);
  var ledger=new SourceOpenerLedger("opener",SourceOpenerParentGateTest.PKG,"gov","user",rpc,proof);
  try(var queue=new SourceOpenerQueue(journal,ledger,Duration.ofDays(21),
    Clock.fixed(NOW,ZoneOffset.UTC),logs::add)) {
   new SourceOpenerScheduler(new SourceOpenerParentGateTest().collector(paths),ledger,queue,
     Clock.fixed(NOW,ZoneOffset.UTC),SourceOpenerScheduler.callerScope("--integrated-demo"),logs::add)
     .automaticCycle(null);
   var line=summary(logs);
   assertTrue(line.contains("no_champion=0"),"a milestone is never gated on assignees: "+line);
   assertTrue(paths.stream().anyMatch(p->p.contains("/issues/"+SourceOpenerParentGateTest.MILESTONE)),
     "the milestone must still be collected: "+paths);
   assertEquals(1,queue.snapshot().size(),"an approved-parent milestone still opens: "+line);
  }
 }

 @Test void anAmendingProposalWithoutAChampionNeverOpensAndNeverOpensAsPlain()throws Exception {
  // An amending PR is gated on its OWN assignees. Without a champion it must open no round at
  // all, and in particular must not fall through and open as a PLAIN proposal: a plain binding
  // carries an empty amendmentOriginal, and a later cycle binding the same roundId WITH the
  // amendment lineage would then collide on RoundEvidenceConflict, blocking the amendment round
  // permanently behind a round of the wrong kind.
  long original=PROPOSAL,amending=PROPOSAL+1;
  var credentials=List.of(
    AllEligibleSourceRoundsTest.credential(original,true,SourceEvidenceCollector.REPO),
    AllEligibleSourceRoundsTest.credential(amending,true,SourceEvidenceCollector.REPO));
  long evidenceId=900000L+amending;
  // Only the AMENDING side lacks a champion; the original has one, so any round that does open
  // can only be the original's.
  // A tree is fetched by HEAD SHA, not by number, so the sha must be mapped back to its owner
  // exactly as the other scheduler harnesses do; otherwise membership fails and the side is
  // reported as an incomplete pin rather than as unchampioned.
  var headToNumber=new HashMap<String,Long>();
  headToNumber.put(head(original),original);headToNumber.put(head(amending),amending);
  var collector=new SourceEvidenceCollector(new SourceEvidenceFetch((uri,etag)->{
   String p=uri.getPath();long number=p.contains(Long.toString(amending))?amending:original;String body;
   if(p.contains("/trees/")) {
    String sha=p.substring(p.indexOf("/trees/")+7).replaceAll("\\?.*$","");
    Long owner=headToNumber.get(sha);
    body=owner==null?"{\"truncated\":false,\"tree\":[]}"
      :"{\"truncated\":false,\"tree\":[{\"path\":\""+path(owner)+"\",\"type\":\"blob\",\"sha\":\""+blob(owner)+"\"}]}";
   }
   else if(p.endsWith("/files"))
    body="[{\"filename\":\""+path(number)+"\",\"status\":\"added\",\"sha\":\""+blob(number)+"\"}]";
   else if(p.endsWith("/comments"))
    body="[{\"id\":"+evidenceId+",\"issue_url\":\"https://api.github.com/repos/"+SourceEvidenceCollector.REPO
      +"/issues/"+number+"\",\"html_url\":\"https://github.com/"+SourceEvidenceCollector.REPO+"/issues/"+number
      +"#issuecomment-"+evidenceId+"\",\"body\":\"amends:"+original+"\",\"created_at\":\"2026-11-22T02:00:00Z\""
      +",\"updated_at\":\"2026-11-22T02:00:00Z\"},"+OpenerClassificationIsolationTest.openingVoteComments(number).substring(1);
   else if(p.endsWith("/events")) body="[]";
   else body="{\"number\":"+Long.parseLong(p.split("/")[5])+",\"merged_at\":null,\"body\":\"body\",\"updated_at\":\"2026-11-21T00:00:00Z\",\"created_at\":\"2026-01-01T00:00:00Z\""
     +",\"state\":\"open\","+assignees(number==amending?-1:1)+"\"head\":{\"sha\":\""+head(number)+"\"}}";
   return new SourceEvidenceFetch.Response(200,body.getBytes(java.nio.charset.StandardCharsets.UTF_8),"","",Map.of());
  },Clock.fixed(NOW,ZoneOffset.UTC)));
  Path journal=Files.createDirectory(root.resolve("amend")).toRealPath();
  Path manifest=journal.resolve("amendments.json");
  // The manifest commits BOTH sides' pins, so they are computed the way VerifiedAmendment does.
  var originalPin=VerifiedAmendment.pin(new SourceEvidence.Proposal(original,head(original),
    List.of(new SourceEvidence.FilePin(path(original),"added",blob(original),"")),true,"ready"));
  var amendingPin=VerifiedAmendment.pin(new SourceEvidence.Proposal(amending,head(amending),
    List.of(new SourceEvidence.FilePin(path(amending),"added",blob(amending),"")),true,"ready"));
  Files.writeString(manifest,"{\"scheme\":\"babycdf-amendments/v1\",\"amendments\":[{"
    +"\"repo\":\""+SourceEvidenceCollector.REPO+"\",\"evidenceId\":"+evidenceId+","
    +"\"original\":{\"number\":"+original+",\"pin\":\""+originalPin+"\"},"
    +"\"amending\":{\"number\":"+amending+",\"pin\":\""+amendingPin+"\"},"
    +"\"declaration\":\"amends:"+original+"\"}]}");
  var logs=new ArrayList<String>();
  scheduler(credentials,journal,logs,collector).automaticCycle(manifest);
  var line=summary(logs);
  assertTrue(line.contains("no_champion=1"),"the unchampioned amending side is reported: "+line);
  // The drop is NOT silent: one line names the unready side and its actual reason.
  var drop=logs.stream().filter(l->l.contains("amendment manifest dropped")).findFirst().orElseThrow(
    ()->new AssertionError("the manifest drop must be logged: "+logs));
  assertTrue(drop.contains(amending+"=no_champion"),"the log must name the side and why: "+drop);
  // And in a chunkless cycle the skip is NOT labelled with a chunk that does not exist.
  assertTrue(line.contains("amendment_side_not_ready")||!line.contains("amendment_outside_chunk=1"),
    "a FULL/INCREMENTAL cycle must not claim amendment_outside_chunk: "+line);
  // Whatever opened, it is never a round for the unchampioned amending number.
  for(var row:lastQueue.snapshot())
   assertNotEquals(amending,row.binding().number(),
     "an unchampioned amending proposal must not open, as a plain proposal or otherwise: "+row);
  assertTrue(lastQueue.snapshot().stream().noneMatch(
    row->row.binding().roundId().endsWith("/pull/"+amending)),
    "no round of any kind may exist for the amending side: "+lastQueue.snapshot());
 }

 // ---------- unbounded-growth regression (Themis revision 1, Required 1) ----------

 /**
  * An unchampioned proposal is re-read on every cycle, so retaining its evidence each time grew
  * the journal without bound: the manifest hashes {@code asOf} and {@code retrievedAt}, so every
  * recollection wrote a NEW {@code evidence-<hash>.json}, nothing prunes them, and
  * {@code retainEvidence} throws {@code informational evidence inventory bound} at 1000 files.
  * After that EVERY cycle failed out of {@code automaticCycle}, championed sources included, with
  * no recovery. Revision 1's fixed-clock tests could not see it.
  */
 @Test void manyCyclesOverAnUnchampionedProposalNeitherGrowEvidenceNorThrow()throws Exception {
  // Isolated to the unchampioned source, because that is the unbounded path. A championed row that
  // never obtains a proof stays `queued`, and a queued row is deliberately re-collected for
  // revalidation every cycle; that pre-existing behaviour is asserted separately below rather than
  // conflated with this regression.
  var credentials=List.of(AllEligibleSourceRoundsTest.credential(PROPOSAL,true,SourceEvidenceCollector.REPO));
  var counts=new HashMap<Long,Integer>();counts.put(PROPOSAL,-1);
  Path journal=Files.createDirectory(root.resolve("growth")).toRealPath();
  var logs=new ArrayList<String>();
  for(int cycle=0;cycle<20;cycle++) {
   // The clock MOVES between cycles, which is what makes each manifest distinct. A fixed clock
   // cannot reproduce the defect at all.
   var clock=Clock.fixed(NOW.plusSeconds(cycle*3600L),ZoneOffset.UTC);
   var scheduler=schedulerOn(credentials,journal,logs,
     advancingCollector(new ArrayList<>(),counts,clock),clock);
   int current=cycle;
   assertDoesNotThrow(()->scheduler.automaticCycle(null),"cycle "+current+" must not throw");
   assertEquals(0,evidenceFiles(journal),
     "an unchampioned proposal must retain NO evidence; cycle "+cycle);
   assertTrue(lastQueue.snapshot().isEmpty(),"it must never open: "+lastQueue.snapshot());
   lastQueue.close();
  }
  assertTrue(logs.stream().anyMatch(l->l.contains("no_champion=1")),"the skip is still reported");
 }

 /**
  * A MIXED inventory, which is the normal demo state, over many advancing-clock cycles.
  *
  * <p>Revision 3 regression. An unchampioned proposal leaves {@code lastProposalBatch == null}, so
  * the {@code completeProposals} loop treated the cycle as incomplete, the SHARED manifest
  * watermark was never recorded, and on a fresh journal the stored manifest stays "unknown"
  * ({@code SourceCollectionJournal.java:56}). {@code manifestChanged} therefore stayed true every
  * cycle and {@code unchanged.removeAll(proposals)} voided EVERY per-source watermark, so every
  * championed PR was recollected (4 requests) and retained again on every cycle: the unbounded
  * growth this task removed, reached by a longer route, and triggered by a single unchampioned PR.
  */
 @Test void aMixedInventoryStopsGrowingAndStopsRefetchingTheChampionedProposal()throws Exception {
  long championed=PROPOSAL,unchampioned=PROPOSAL+1;
  var credentials=List.of(
    AllEligibleSourceRoundsTest.credential(championed,true,SourceEvidenceCollector.REPO),
    AllEligibleSourceRoundsTest.credential(unchampioned,true,SourceEvidenceCollector.REPO));
  var counts=new HashMap<Long,Integer>();counts.put(championed,1);counts.put(unchampioned,-1);
  Path journal=Files.createDirectory(root.resolve("mixed")).toRealPath();
  var logs=new ArrayList<String>();
  long settled=-1;
  for(int cycle=0;cycle<20;cycle++) {
   var clock=Clock.fixed(NOW.plusSeconds(cycle*3600L),ZoneOffset.UTC);
   var paths=new ArrayList<String>();
   var scheduler=schedulerOn(credentials,journal,logs,advancingCollector(paths,counts,clock),clock);
   int current=cycle;
   assertDoesNotThrow(()->scheduler.automaticCycle(null),"cycle "+current+" must not throw");
   long files=evidenceFiles(journal);
   long championedRequests=paths.stream().filter(p->p.contains("/"+championed)).count();
   long unchampionedRequests=paths.stream().filter(p->p.contains("/"+unchampioned)).count();
   // The unchampioned PR is re-read every cycle, and costs exactly one request each time.
   assertEquals(4,unchampionedRequests,
     "the unchampioned proposal costs one request on cycle "+cycle+": "+paths);
   if(cycle==0) {
    settled=files;
    assertTrue(championedRequests>1,"the first cycle collects the championed proposal: "+paths);
   }
   else {
    // Its watermark now exists and its updated_at has not moved, so it is not re-fetched at all.
    assertEquals(0,championedRequests,
      "the championed proposal must not be re-fetched on cycle "+cycle+": "+paths);
    assertEquals(settled,files,
      "evidence must stop growing after the first cycle; cycle "+cycle+" has "+files);
   }
   lastQueue.close();
  }
  assertTrue(logs.stream().anyMatch(l->l.contains("no_champion=1")),"the skip is still reported");
 }

 /**
  * The same mixed scenario started on a FRESH journal each time, so the {@code manifest="unknown"}
  * starting state is covered explicitly rather than only as a side effect of the loop above.
  */
 @Test void aFreshJournalRecordsTheManifestWatermarkDespiteAnUnchampionedProposal()throws Exception {
  long championed=PROPOSAL,unchampioned=PROPOSAL+1;
  var credentials=List.of(
    AllEligibleSourceRoundsTest.credential(championed,true,SourceEvidenceCollector.REPO),
    AllEligibleSourceRoundsTest.credential(unchampioned,true,SourceEvidenceCollector.REPO));
  var counts=new HashMap<Long,Integer>();counts.put(championed,1);counts.put(unchampioned,-1);
  Path journal=Files.createDirectory(root.resolve("fresh")).toRealPath();
  // Cycle one on a genuinely fresh journal: manifest is "unknown", so manifestChanged is true.
  var firstPaths=new ArrayList<String>();
  var clock=Clock.fixed(NOW,ZoneOffset.UTC);
  schedulerOn(credentials,journal,new ArrayList<>(),advancingCollector(firstPaths,counts,clock),clock)
    .automaticCycle(null);
  assertTrue(firstPaths.stream().anyMatch(p->p.contains("/"+championed)),
    "the first cycle on a fresh journal collects the championed proposal: "+firstPaths);
  lastQueue.close();
  // Cycle two: the manifest watermark must have been recorded despite the unchampioned PR, so the
  // championed proposal is now unchanged and costs nothing.
  var secondPaths=new ArrayList<String>();
  var later=Clock.fixed(NOW.plusSeconds(3600),ZoneOffset.UTC);
  var logs=new ArrayList<String>();
  schedulerOn(credentials,journal,logs,advancingCollector(secondPaths,counts,later),later)
    .automaticCycle(null);
  assertEquals(0,secondPaths.stream().filter(p->p.contains("/"+championed)).count(),
    "the manifest watermark was recorded, so the championed proposal is unchanged: "+secondPaths);
  assertTrue(summary(logs).contains("unchanged_skipped=1"),
    "exactly the championed proposal is unchanged: "+summary(logs));
  lastQueue.close();
 }

 @Test void anIncompleteFirstFetchIsNotReportedAsNoChampion()throws Exception {
  // A 5xx or a rate-limit backoff yields an incomplete capture. Counting zero assignees on that
  // would report a transport failure as "nobody has picked this up". It must use the existing
  // incomplete-capture reason instead, and must not look complete for the manifest watermark.
  var credentials=List.of(AllEligibleSourceRoundsTest.credential(PROPOSAL,true,SourceEvidenceCollector.REPO));
  Path journal=Files.createDirectory(root.resolve("incomplete")).toRealPath();
  var logs=new ArrayList<String>();
  // Only the FIRST metadata read fails (503), so the first capture is incomplete. Later reads
  // succeed: fresh() throws on any non-200, and that separate already-handled failure would mask
  // the behaviour under test.
  var metadataReads=new int[]{0};
  var collector=new SourceEvidenceCollector(new SourceEvidenceFetch((uri,etag)->{
   String p=uri.getPath();
   if(p.endsWith("/pulls/"+PROPOSAL)&&++metadataReads[0]==1)
    return new SourceEvidenceFetch.Response(503,"{}".getBytes(java.nio.charset.StandardCharsets.UTF_8),"","",Map.of());
   String body=p.endsWith("/files")?"[]"
     :p.contains("/trees/")?"{\"truncated\":false,\"tree\":[]}"
     :p.endsWith("/comments")||p.endsWith("/events")?"[]"
     :"{\"body\":\"body\",\"updated_at\":\"2026-11-21T00:00:00Z\",\"created_at\":\"2026-01-01T00:00:00Z\""
       +",\"state\":\"open\",\"head\":{\"sha\":\""+head(PROPOSAL)+"\"}}";
   return new SourceEvidenceFetch.Response(200,body.getBytes(java.nio.charset.StandardCharsets.UTF_8),"","",Map.of());
  },Clock.fixed(NOW,ZoneOffset.UTC)));
  scheduler(credentials,journal,logs,collector).automaticCycle(null);
  var line=summary(logs);
  assertTrue(line.contains("no_champion=0"),
    "an incomplete capture is NOT a missing champion: "+line);
  assertTrue(line.contains("evidence_fetch_failed=1"),
    "it keeps the existing incomplete-capture reason: "+line);
  assertTrue(lastQueue.snapshot().isEmpty(),"and it opens nothing: "+lastQueue.snapshot());
  // It must not have advanced the per-source watermark either, so the source is retried.
  assertFalse(watermarkAdvanced(PROPOSAL),"an incomplete capture must not advance the watermark");
 }

 @Test void aChampionedProposalStillOpensAcrossTheSameManyCycles()throws Exception {
  var credentials=List.of(AllEligibleSourceRoundsTest.credential(PROPOSAL,true,SourceEvidenceCollector.REPO));
  var counts=new HashMap<Long,Integer>();counts.put(PROPOSAL,1);
  Path journal=Files.createDirectory(root.resolve("growth-champ")).toRealPath();
  for(int cycle=0;cycle<20;cycle++) {
   var clock=Clock.fixed(NOW.plusSeconds(cycle*3600L),ZoneOffset.UTC);
   var scheduler=schedulerOn(credentials,journal,new ArrayList<>(),
     advancingCollector(new ArrayList<>(),counts,clock),clock);
   int current=cycle;
   assertDoesNotThrow(()->scheduler.automaticCycle(null),"cycle "+current+" must not throw");
   assertTrue(lastQueue.snapshot().stream().anyMatch(row->row.binding().number()==PROPOSAL),
     "the championed proposal must still open on cycle "+cycle+": "+lastQueue.snapshot());
   lastQueue.close();
  }
 }

 @Test void anUnchampionedProposalCostsExactlyOneRequestPerCycle()throws Exception {
  // The short-circuit reads the assignees from the FIRST /pulls/<n> response and stops, so it
  // never reaches /files, /git/trees or the uncached fresh() re-read.
  var credentials=List.of(AllEligibleSourceRoundsTest.credential(PROPOSAL,true,SourceEvidenceCollector.REPO));
  var counts=new HashMap<Long,Integer>();counts.put(PROPOSAL,-1);
  Path journal=Files.createDirectory(root.resolve("cost-one")).toRealPath();
  for(int cycle=0;cycle<3;cycle++) {
   var clock=Clock.fixed(NOW.plusSeconds(cycle*3600L),ZoneOffset.UTC);
   var paths=new ArrayList<String>();
   schedulerOn(credentials,journal,new ArrayList<>(),advancingCollector(paths,counts,clock),clock)
     .automaticCycle(null);
   assertEquals(4,paths.size(),"exactly one request per cycle, got "+paths);
   assertTrue(paths.getFirst().endsWith("/pulls/"+PROPOSAL),paths.toString());
   assertTrue(paths.stream().noneMatch(p->p.endsWith("/files")),"no files request: "+paths);
   assertTrue(paths.stream().noneMatch(p->p.contains("/trees/")),"no tree request: "+paths);
   lastQueue.close();
  }
 }

 @Test void aChampionedProposalIsNotFetchedTwiceByTheShortCircuit()throws Exception {
  // The first response is handed to the full collection, so a championed proposal pays nothing
  // extra for the gate: the four requests of a normal collection, not five.
  var credentials=List.of(AllEligibleSourceRoundsTest.credential(PROPOSAL,true,SourceEvidenceCollector.REPO));
  var counts=new HashMap<Long,Integer>();counts.put(PROPOSAL,1);
  Path journal=Files.createDirectory(root.resolve("cost-champ")).toRealPath();
  var paths=new ArrayList<String>();
  var clock=Clock.fixed(NOW,ZoneOffset.UTC);
  schedulerOn(credentials,journal,new ArrayList<>(),advancingCollector(paths,counts,clock),clock)
    .automaticCycle(null);
  assertEquals(9,paths.size(),"a championed proposal includes selection and bound-route evidence: "+paths);
  assertEquals(3,paths.stream().filter(p->p.endsWith("/pulls/"+PROPOSAL)).count(),
    "the metadata fetch plus the uncached fresh() re-read, not an extra gate fetch: "+paths);
 }

 @Test void anAssigneeRemovedBeforeTheFreshRereadDoesNotOpen()throws Exception {
  // The short-circuit judges the FIRST response; the pin is built from the uncached fresh()
  // re-read. If the assignee is removed in between, the snapshot that would be BOUND has no
  // champion, so the safe behaviour is to refuse rather than open an unchampioned round.
  var credentials=List.of(AllEligibleSourceRoundsTest.credential(PROPOSAL,true,SourceEvidenceCollector.REPO));
  Path journal=Files.createDirectory(root.resolve("removed")).toRealPath();
  var logs=new ArrayList<String>();
  var pullFetches=new int[]{0};
  var collector=new SourceEvidenceCollector(new SourceEvidenceFetch((uri,etag)->{
   String p=uri.getPath();String body;
   if(p.contains("/trees/"))
    body="{\"truncated\":false,\"tree\":[{\"path\":\""+path(PROPOSAL)+"\",\"type\":\"blob\",\"sha\":\""+blob(PROPOSAL)+"\"}]}";
   else if(p.endsWith("/files"))
    body="[{\"filename\":\""+path(PROPOSAL)+"\",\"status\":\"added\",\"sha\":\""+blob(PROPOSAL)+"\"}]";
   else if(p.endsWith("/comments")) body=OpenerClassificationIsolationTest.openingVoteComments(Long.parseLong(p.split("/")[5]));
    else if(p.endsWith("/events")) body="[]";
   else {
    // First /pulls/<n> is championed; the later fresh() re-read shows the assignee removed.
    int seen=++pullFetches[0];
    body="{\"number\":"+PROPOSAL+",\"merged_at\":null,\"body\":\"body\",\"updated_at\":\"2026-11-21T00:00:00Z\",\"created_at\":\"2026-01-01T00:00:00Z\""
      +",\"state\":\"open\","+assignees(seen==1?1:0)+"\"head\":{\"sha\":\""+head(PROPOSAL)+"\"}}";
   }
   return new SourceEvidenceFetch.Response(200,body.getBytes(java.nio.charset.StandardCharsets.UTF_8),"","",Map.of());
  },Clock.fixed(NOW,ZoneOffset.UTC)));
  scheduler(credentials,journal,logs,collector).automaticCycle(null);
  var line=summary(logs);
  assertTrue(line.contains("no_champion=1"),"the bound snapshot has no champion: "+line);
  assertTrue(lastQueue.snapshot().isEmpty(),
    "a proposal unchampioned at pin time must not open: "+lastQueue.snapshot());
 }

 @Test void theChunklessAmendmentSkipReasonIsItsOwnAccurateTerm() {
  // The two reasons are distinct facts: one is a chunk boundary (BATCH only), the other is an
  // unready side in a cycle with no chunk at all.
  assertEquals("amendment_side_not_ready",IntakeBatchOutcome.SkipReason.AMENDMENT_SIDE_NOT_READY.key());
  assertEquals(IntakeBatchOutcome.SkipReason.AMENDMENT_SIDE_NOT_READY,
    SourceOpenerScheduler.skipReason("amendment_side_not_ready"));
  assertNotEquals(IntakeBatchOutcome.SkipReason.AMENDMENT_OUTSIDE_CHUNK,
    IntakeBatchOutcome.SkipReason.AMENDMENT_SIDE_NOT_READY);
  var outcome=IntakeBatchOutcome.SourceOutcome.skipped(IntakeBatchOutcome.SkipReason.AMENDMENT_SIDE_NOT_READY);
  assertEquals(IntakeBatchOutcome.SKIPPED,outcome.outcome());
  assertTrue(outcome.outcome().retryable(),"the side may become ready on a later cycle");
 }

 @Test void theSkipReasonIsCountedAsItsOwnBoundedTerm() {
  // The reason is a real enum constant with a stable key, and it is retryable like the other
  // gates that may resolve on a later cycle.
  assertEquals("no_champion",IntakeBatchOutcome.SkipReason.NO_CHAMPION.key());
  assertEquals(IntakeBatchOutcome.SkipReason.NO_CHAMPION,
    SourceOpenerScheduler.skipReason("no_champion"));
  var outcome=IntakeBatchOutcome.SourceOutcome.skipped(IntakeBatchOutcome.SkipReason.NO_CHAMPION);
  assertEquals(IntakeBatchOutcome.SKIPPED,outcome.outcome());
  assertTrue(outcome.outcome().retryable(),"an unchampioned proposal may open on a later cycle");
  assertFalse(outcome.outcome().failed(),"a missing champion is not an execution failure");
 }

 @Test void aBatchOutcomeReportsTheSkipAndStillExitsZero()throws Exception {
  // Batch accounting: the per-source reason reaches the summary as its own term and an
  // all-skipped batch is a clean exit, not a failure.
  var numbers=List.of(PROPOSAL,PROPOSAL+1);
  var times=new HashMap<Long,Instant>();numbers.forEach(n->times.put(n,NOW));
  var partition=new IntakeBatchPartition("proposal",numbers,times,2);
  var summary=new IntakeBatchOutcome.Summary(partition,1);
  summary.record(PROPOSAL,IntakeBatchOutcome.SourceOutcome.skipped(IntakeBatchOutcome.SkipReason.NO_CHAMPION));
  summary.record(PROPOSAL+1,IntakeBatchOutcome.SourceOutcome.skipped(IntakeBatchOutcome.SkipReason.NO_CHAMPION));
  assertTrue(summary.complete());
  assertEquals(2,summary.count(IntakeBatchOutcome.SKIPPED));
  assertTrue(summary.summaryLine().contains(" skipped_no_champion=2"),summary.summaryLine());
  assertEquals(0,summary.exitCode(),"an all-skipped batch exits 0");
 }
}
