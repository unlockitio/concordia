// SPDX-License-Identifier: Apache-2.0
package org.concordia.babycdf;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import com.daml.ledger.api.v2.*;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.concordia.babycdf.SourceCatalogueCodec.*;

/**
 * The approved-parent admission clause of {@code INTAKE_INCREMENTAL_ADMIT=new}, against the REAL
 * {@link SourceOpenerScheduler} over a fake ledger whose template rows each test controls, with a
 * recording fetch so every cost claim is MEASURED rather than asserted.
 *
 * <p>The gap this closes: a milestone at or below the admission boundary is "old" by number, so the
 * boundary clause withholds it forever. Approval happens on the LEDGER and never moves the
 * milestone's GitHub {@code updated_at}, so no watermark signal ever reconsiders it either. Before
 * this clause the only route was a manual {@code run-demo.sh batch milestones <index>}.
 *
 * <p>The clause is {@code admit=new} ONLY, milestone only, and additive: it never widens what a
 * proposal may do and never narrows what the boundary already admits.
 */
class IncrementalApprovedParentMilestoneTest {
 @TempDir Path root;
 static final Instant NOW=Instant.parse("2026-11-23T00:00:00Z");
 static final String PKG="a".repeat(64);
 /** 2000..2003 are OLD; the milestones under test sit below this on purpose. */
 static final long BOUNDARY=7100L;
 static final long PARENT=184L;

 static String head(long number){return String.format("%040x",0x7EAD0000L+number);}
 static ValueOuterClass.Value party(){return ValueOuterClass.Value.newBuilder().setParty("opener").build();}
 static ValueOuterClass.Value some(ValueOuterClass.Value v){return ValueOuterClass.Value.newBuilder().setOptional(ValueOuterClass.Optional.newBuilder().setValue(v)).build();}
 static EventOuterClass.CreatedEvent event(String id,ValueOuterClass.Value value){
  return EventOuterClass.CreatedEvent.newBuilder().setContractId(id).addSignatories("opener")
    .addWitnessParties("opener").setCreateArguments(value.getRecord()).build();}

 /** A catalogue credential; a milestone carries its parent and its own catalogue updated_at. */
 static EventOuterClass.CreatedEvent credential(long number,boolean proposal,Long parent,Instant updated)throws Exception {
  var o=new SourceObservation(number,proposal?SourceObservation.Kind.PROPOSAL:SourceObservation.Kind.MILESTONE,
    "https://github.com/"+SourceEvidenceCollector.REPO+(proposal?"/pull/":"/issues/")+number,"Subject "+number,
    SourceObservation.hash("body"),"open",updated,updated,parent,"",false,SourceObservation.hash("body"),false);
  var wire=observation(o);
  return EventOuterClass.CreatedEvent.newBuilder().setContractId("credential-"+number)
    .addSignatories("opener").setCreateArguments(record("opener",party(),"repo",text(SourceEvidenceCollector.REPO),
      "observation",wire,"version",integer(1),"fingerprint",text(SourceCatalogueDigest.digest(wire.getRecord())),
      "previousDigest",SourceOpenerLedger.none()).getRecord()).build();
 }
 static EventOuterClass.CreatedEvent milestone(long number)throws Exception {return credential(number,false,PARENT,NOW);}
 static EventOuterClass.CreatedEvent milestone(long number,Instant updated)throws Exception {return credential(number,false,PARENT,updated);}

 static ValueOuterClass.Value snapshot(long proposalNumber)throws Exception {
  var o=new SourceObservation(proposalNumber,SourceObservation.Kind.PROPOSAL,
    "https://github.com/"+SourceEvidenceCollector.REPO+"/pull/"+proposalNumber,"Parent "+proposalNumber,
    SourceObservation.hash("body"),"open",NOW,NOW,null,"",false,SourceObservation.hash("body"),false);
  return record("sourceCid",ValueOuterClass.Value.newBuilder().setContractId("credential-"+proposalNumber).build(),
    "opener",party(),"observation",observation(o),"fingerprint",text("f".repeat(64)),"version",integer(1),
    "previousDigest",SourceOpenerLedger.none(),"evidenceDigest",text(SourceObservation.hash("body")),
    "pin",ValueOuterClass.Value.newBuilder().setVariant(ValueOuterClass.Variant.newBuilder()
      .setConstructor("ProposalPin").setValue(record("headCommit",text(head(proposalNumber)),
        "files",ValueOuterClass.Value.newBuilder().setList(ValueOuterClass.List.getDefaultInstance()).build()))).build(),
    "roundId",text(SourceEvidenceCollector.REPO+"/pull/"+proposalNumber),
    "originalProposal",integer(proposalNumber),"previousRound",SourceOpenerLedger.none());
 }
 static ValueOuterClass.Value grantAgenda(long proposalNumber){
  return ValueOuterClass.Value.newBuilder().setVariant(ValueOuterClass.Variant.newBuilder().setConstructor("Grant")
    .setValue(record("kind",text("proposal"),"url",text("https://github.com/"+SourceEvidenceCollector.REPO+"/pull/"+proposalNumber),
      "contentVersion",text("f".repeat(64))))).build();
 }
 /** An ApprovedGrantProposal, as the Executor creates it: this is what APPROVED means. */
 static EventOuterClass.CreatedEvent approval(long proposalNumber)throws Exception {
  return event("approved-"+proposalNumber,record("opener",party(),"members",
    ValueOuterClass.Value.newBuilder().setList(ValueOuterClass.List.getDefaultInstance()).build(),
    "proposal",record("kind",text("proposal"),"url",text("https://github.com/"+SourceEvidenceCollector.REPO+"/pull/"+proposalNumber),
      "contentVersion",text("f".repeat(64))),"sourceSnapshot",snapshot(proposalNumber)));
 }
 /** An open parent round: PENDING. */
 static EventOuterClass.CreatedEvent openRound(long proposalNumber)throws Exception {
  return event("pending-"+proposalNumber,record("opener",party(),"proposer",party(),"actionCid",
    ValueOuterClass.Value.newBuilder().setContractId("action-"+proposalNumber).build(),
    "roundId",text(SourceEvidenceCollector.REPO+"/pull/"+proposalNumber),"closesAt",RoundAuthorityCodec.optional(timestamp(NOW.plusSeconds(86400))),
    "subject",record("url",text("https://github.com/"+SourceEvidenceCollector.REPO+"/pull/"+proposalNumber),"body",text("f".repeat(64))),
    "sourceSnapshot",some(snapshot(proposalNumber))));
 }
 /** A Grant receipt with nothing after it: REJECTED, which includes the Undecided resolution. */
 static EventOuterClass.CreatedEvent receipt(long proposalNumber)throws Exception {
  return event("receipt-"+proposalNumber,record("opener",party(),"proposer",party(),
    "roundId",text(SourceEvidenceCollector.REPO+"/pull/"+proposalNumber),"baseVersion",integer(0),
    "agenda",grantAgenda(proposalNumber),"actionCid",ValueOuterClass.Value.newBuilder().setContractId("action-"+proposalNumber).build(),
    "sourceSnapshot",some(snapshot(proposalNumber))));
 }
 /** A Milestone-agenda receipt: what an already-opened milestone looks like on the ledger. */
 static EventOuterClass.CreatedEvent milestoneReceipt(long number)throws Exception {
  var agenda=ValueOuterClass.Value.newBuilder().setVariant(ValueOuterClass.Variant.newBuilder().setConstructor("Milestone")
    .setValue(record("kind",text("milestone"),"url",text("https://github.com/"+SourceEvidenceCollector.REPO+"/issues/"+number),
      "contentVersion",text("f".repeat(64))))).build();
  return event("receipt-milestone-"+number,record("opener",party(),"proposer",party(),
    "roundId",text(SourceEvidenceCollector.REPO+"/issues/"+number+"/comments/"+(900000+number)),"baseVersion",integer(0),
    "agenda",agenda,"actionCid",ValueOuterClass.Value.newBuilder().setContractId("action-m-"+number).build(),
    "sourceSnapshot",some(snapshot(PARENT))));
 }

 /** Recording fetch: every requested path is captured, so zero-cost claims are measurable. */
 SourceEvidenceCollector collector(List<String> seen) {
  return new SourceEvidenceCollector(new SourceEvidenceFetch((uri,etag)->{
   String p=uri.getPath();seen.add(p);
   long number=AllEligibleSourceRoundsTest.number(p);
   String body=p.endsWith("/comments")?"[{\"id\":"+(900000+number)+",\"issue_url\":\"https://api.github.com/repos/"
     +SourceEvidenceCollector.REPO+"/issues/"+number+"\",\"html_url\":\"https://github.com/"
     +SourceEvidenceCollector.REPO+"/issues/"+number+"#issuecomment-"+(900000+number)
     +"\",\"body\":\"/vote\",\"created_at\":\"2026-11-22T02:00:00Z\",\"updated_at\":\"2026-11-22T02:00:00Z\"}]"
     :p.endsWith("/events")?"[]"
     :p.contains("/commits")?"{\"sha\":\""+head(number)+"\",\"commit\":{\"committer\":{\"date\":\"2026-11-21T00:00:00Z\"}}}"
     :"{\"body\":\"body\",\"updated_at\":\"2026-11-21T00:00:00Z\"}";
   return new SourceEvidenceFetch.Response(200,body.getBytes(java.nio.charset.StandardCharsets.UTF_8),"","",Map.of());
  },Clock.fixed(NOW,ZoneOffset.UTC)));
 }
 /** A collector serving NO recognized vote comment, for the re-collection watermark case. */
 SourceEvidenceCollector collectorWithoutVote(List<String> seen) {
  return new SourceEvidenceCollector(new SourceEvidenceFetch((uri,etag)->{
   String p=uri.getPath();seen.add(p);
   long number=AllEligibleSourceRoundsTest.number(p);
   String body=p.endsWith("/comments")?"[]"
     :p.endsWith("/events")?"[]"
     :p.contains("/commits")?"{\"sha\":\""+head(number)+"\",\"commit\":{\"committer\":{\"date\":\"2026-11-21T00:00:00Z\"}}}"
     :"{\"body\":\"body\",\"updated_at\":\"2026-11-21T00:00:00Z\"}";
   return new SourceEvidenceFetch.Response(200,body.getBytes(java.nio.charset.StandardCharsets.UTF_8),"","",Map.of());
  },Clock.fixed(NOW,ZoneOffset.UTC)));
 }

 SourceOpenerQueue lastQueue;
 /** Counts ledger reads per template, so "zero added ledger reads" is measurable, not asserted. */
 final Map<String,Integer> reads=new LinkedHashMap<>();

 SourceOpenerScheduler scheduler(Map<String,List<EventOuterClass.CreatedEvent>> rows,Path journal,
   List<String> logs,SourceEvidenceCollector collector)throws Exception {
  var rpc=new SourceOpenerLedger.Rpc(){
   public Instant now(){return NOW;}
   public List<EventOuterClass.CreatedEvent> active(String m,String e){
    reads.merge(e,1,Integer::sum);return rows.getOrDefault(e,List.of());}
   public void submit(CommandServiceOuterClass.SubmitAndWaitRequest r){ }
  };
  var proof=new IntakeLedger("opener",PKG,PKG,"gov","user",journal,r->{},(p,m,e)->rows.getOrDefault(e,List.of()),false);
  var ledger=new SourceOpenerLedger("opener",PKG,"gov","user",rpc,proof);
  var queue=new SourceOpenerQueue(journal,ledger,Duration.ofDays(21),Clock.fixed(NOW,ZoneOffset.UTC),logs::add);
  lastQueue=queue;
  return new SourceOpenerScheduler(collector,ledger,queue,Clock.fixed(NOW,ZoneOffset.UTC),
    SourceOpenerScheduler.callerScope("--integrated-demo"),logs::add);
 }

 /** A catalogue of milestones (all parented on PARENT) plus whatever parent rows are supplied. */
 Map<String,List<EventOuterClass.CreatedEvent>> rows(List<EventOuterClass.CreatedEvent> milestones,
   List<EventOuterClass.CreatedEvent> approvals,List<EventOuterClass.CreatedEvent> openRounds,
   List<EventOuterClass.CreatedEvent> receipts) {
  var rows=new HashMap<String,List<EventOuterClass.CreatedEvent>>();
  rows.put("SourceObservationCredential",milestones);
  rows.put("ApprovedGrantProposal",approvals);
  rows.put("AgendaProposal",openRounds);
  rows.put("AgendaRoundReceipt",receipts);
  return rows;
 }
 static String summary(List<String> logs) {
  return logs.stream().filter(l->l.startsWith("[Intake] catalogue summary")).reduce((a,b)->b).orElseThrow();
 }
 static List<String> milestoneRequests(List<String> paths) {
  return paths.stream().filter(p->p.contains("/issues/")).toList();
 }
 static Set<Long> subjects(List<String> paths) {
  var seen=new TreeSet<Long>();
  for(String p:paths){long n=AllEligibleSourceRoundsTest.number(p);if(n>0)seen.add(n);}
  return seen;
 }
 SourceOpenerScheduler admitNew(SourceOpenerScheduler scheduler) {
  return scheduler.admit(IntakeIncrementalAdmit.NEW).admissionBoundary(BOUNDARY);
 }

 // ----- the headline case -----

 /**
  * The gap, closed. An OLD milestone (number far below the boundary) whose parent is APPROVED is
  * admitted and opened on the next cycle, with no batch and no operator command.
  */
 @Test void anOldMilestoneWhoseParentIsApprovedIsAdmittedAndOpened()throws Exception {
  long subject=7001L;
  var ledgerRows=rows(List.of(milestone(subject)),List.of(approval(PARENT)),List.of(),List.of(receipt(PARENT)));
  Path journal=Files.createDirectory(root.resolve("late-approved")).toRealPath();
  var logs=new ArrayList<String>();var paths=new ArrayList<String>();
  admitNew(scheduler(ledgerRows,journal,logs,collector(paths))).automaticCycle(null);
  assertTrue(subject<BOUNDARY,"the subject must be OLD by number for this test to mean anything");
  assertEquals(1,lastQueue.snapshot().size(),
    "an approved-parent milestone below the boundary must open: "+lastQueue.snapshot());
  assertEquals(subject,lastQueue.snapshot().getFirst().binding().number());
  assertEquals("milestone",lastQueue.snapshot().getFirst().binding().kind());
  var line=summary(logs);
  assertTrue(line.contains(" admit=new"),line);
  assertTrue(line.contains(" accepted_for_opening=1"),line);
  // And it is narrated, once, naming the milestone, the parent and the reason.
  assertTrue(logs.contains("[Intake] admitted milestone=#"+subject+" parent=#"+PARENT+" reason=parent_approved"),
    "the admission must be narrated: "+logs);
 }

 /** The same milestone with a PENDING parent is NOT admitted, so the clause is the cause. */
 @Test void theSameOldMilestoneWithAPendingParentStaysWithheld()throws Exception {
  long subject=7001L;
  var ledgerRows=rows(List.of(milestone(subject)),List.of(),List.of(openRound(PARENT)),List.of(receipt(PARENT)));
  Path journal=Files.createDirectory(root.resolve("still-withheld")).toRealPath();
  var logs=new ArrayList<String>();var paths=new ArrayList<String>();
  admitNew(scheduler(ledgerRows,journal,logs,collector(paths))).automaticCycle(null);
  assertTrue(lastQueue.snapshot().isEmpty(),"a pending parent must not be admitted: "+lastQueue.snapshot());
  assertTrue(milestoneRequests(paths).isEmpty(),"and must cost zero milestone requests: "+paths);
 }

 // ----- detection costs zero GitHub requests -----

 /**
  * Detection is free. A cycle in which NOTHING is approved makes no milestone GitHub request at
  * all, so discovering "is any parent approved?" is paid for in ledger reads only.
  */
 @Test void detectionCostsZeroGithubRequestsWhenNothingIsApproved()throws Exception {
  var milestones=new ArrayList<EventOuterClass.CreatedEvent>();
  for(long n=7001;n<=7050;n++)milestones.add(milestone(n));
  var ledgerRows=rows(milestones,List.of(),List.of(openRound(PARENT)),List.of(receipt(PARENT)));
  Path journal=Files.createDirectory(root.resolve("zero-cost")).toRealPath();
  var logs=new ArrayList<String>();var paths=new ArrayList<String>();
  admitNew(scheduler(ledgerRows,journal,logs,collector(paths))).automaticCycle(null);
  assertTrue(paths.isEmpty(),"detection must cost ZERO GitHub requests: "+paths);
  assertTrue(lastQueue.snapshot().isEmpty());
 }

 /**
  * The REAL ledger cost of {@code admit=new}, compared against an {@code admit=none} baseline and
  * asserted exactly. This test exists to DOCUMENT the cost, not to hide it: an earlier version of
  * this work claimed "zero added ledger reads", which was false, and a loose {@code <=2} assertion
  * let that claim stand.
  *
  * <p>What it establishes: under {@code admit=new} the hoisted {@code parentStates} runs its FOUR
  * bounded scans on any cycle where some milestone records a parent, whereas {@code admit=none}
  * never enters the clause and, with every milestone narrowed out before the gate, asks
  * {@code parentStates} about an empty set, which reads NOTHING. So this is genuinely four new
  * scans per cycle, bounded and independent of inventory size, and the `none` figure is the proof.
  */
 @Test void admitNewCostsFourExtraParentStateScansPerCycleAndAdmitNoneCostsNone()throws Exception {
  var milestones=new ArrayList<EventOuterClass.CreatedEvent>();
  for(long n=7001;n<=7050;n++)milestones.add(milestone(n));
  // Parents PENDING, so neither mode admits anything: only the READ COST differs.
  var ledgerRows=rows(milestones,List.of(),List.of(openRound(PARENT)),List.of(receipt(PARENT)));

  Path noneJournal=Files.createDirectory(root.resolve("cost-none")).toRealPath();
  var logs=new ArrayList<String>();var nonePaths=new ArrayList<String>();
  reads.clear();
  scheduler(ledgerRows,noneJournal,logs,collector(nonePaths)).admit(IntakeIncrementalAdmit.NONE).automaticCycle(null);
  var noneReads=new LinkedHashMap<>(reads);
  lastQueue.close();

  Path newJournal=Files.createDirectory(root.resolve("cost-new")).toRealPath();
  logs.clear();var newPaths=new ArrayList<String>();
  reads.clear();
  admitNew(scheduler(ledgerRows,newJournal,logs,collector(newPaths))).automaticCycle(null);
  var newReads=new LinkedHashMap<>(reads);

  // Neither mode spends a GitHub request: the whole difference is ledger reads.
  assertTrue(nonePaths.isEmpty(),"admit=none must cost no requests: "+nonePaths);
  assertTrue(newPaths.isEmpty(),"detection must cost no requests: "+newPaths);

  // admit=none: parentStates is asked about an EMPTY set and reads nothing at all.
  assertEquals(0,noneReads.getOrDefault("AgendaProposal",0).intValue(),
    "admit=none makes no parentStates scan: "+noneReads);
  assertEquals(0,noneReads.getOrDefault("AgendaExecution",0).intValue(),
    "admit=none makes no parentStates scan: "+noneReads);
  assertEquals(0,noneReads.getOrDefault("ApprovedGrantProposal",0).intValue(),
    "admit=none makes no parentStates scan: "+noneReads);

  // admit=new: EXACTLY one parentStates call, so exactly one scan of each of its four templates.
  // AgendaRoundReceipt is excluded from this equality because the queue reads it too; the lazy
  // already-open scan is covered by its own test.
  assertEquals(1,newReads.getOrDefault("AgendaProposal",0).intValue(),
    "admit=new makes exactly one parentStates call: "+newReads);
  assertEquals(1,newReads.getOrDefault("AgendaExecution",0).intValue(),
    "admit=new makes exactly one parentStates call: "+newReads);
  assertEquals(1,newReads.getOrDefault("ApprovedGrantProposal",0).intValue(),
    "admit=new makes exactly one parentStates call: "+newReads);
  // And the cost does not scale with the fifty milestones: each of the three templates unique to
  // parentStates is read exactly ONCE for the whole cycle, where anything per-milestone would be
  // fifty. The three counts are asserted directly above and summed here without a hard-coded term,
  // so nothing in this assertion is true by construction. parentStates' fourth scan is of
  // AgendaRoundReceipt, which the queue also reads, so it is deliberately NOT part of this sum; the
  // lazy-read test below counts that template through its own call-scoped seam instead.
  int parentStateOwnTemplates=newReads.getOrDefault("AgendaProposal",0)
    +newReads.getOrDefault("AgendaExecution",0)
    +newReads.getOrDefault("ApprovedGrantProposal",0);
  assertEquals(3,parentStateOwnTemplates,
    "one scan of each parentStates-only template per cycle for 50 milestones: "+newReads);
  assertEquals(0,noneReads.getOrDefault("AgendaProposal",0)
    +noneReads.getOrDefault("AgendaExecution",0)
    +noneReads.getOrDefault("ApprovedGrantProposal",0),
    "and admit=none reads none of them at all: "+noneReads);
  assertTrue(newReads.getOrDefault("SourceObservationCredential",0)<10,
    "the catalogue reads are per cycle, not per milestone: "+newReads);
 }

 /**
  * Required 1. A row-less, already-watermarked, approved-parent milestone must NOT be re-admitted
  * every cycle. Such a milestone is the ordinary outcome of a complete capture that produced no
  * round: no recognized vote comment, or a round refused as {@code invalid_pin_schema} or
  * {@code round_evidence_conflict}. Without the watermark term each one is narrated as admitted and
  * consumes a cap slot forever, so eleven of them starve every newer approved milestone and the
  * reported counts describe work that never happened.
  */
 @Test void watermarkedRowlessCandidatesNeitherConsumeSlotsNorAreNarratedAsAdmitted()throws Exception {
  int cap=SourceOpenerScheduler.MAX_APPROVED_PARENT_ADMISSIONS_PER_CYCLE;
  int stale=cap+1;                     // 11: strictly more than the cap, so starvation is visible
  long newcomer=7050L;                 // BELOW the boundary 7100, so only this clause can admit it
  var milestones=new ArrayList<EventOuterClass.CreatedEvent>();
  for(int i=0;i<stale;i++)milestones.add(milestone(7001L+i,NOW.minusSeconds(100-i)));
  var ledgerRows=rows(milestones,List.of(approval(PARENT)),List.of(),List.of(receipt(PARENT)));
  Path journal=Files.createDirectory(root.resolve("stale-slots")).toRealPath();
  var logs=new ArrayList<String>();

  // Cycle 1: collect the eleven. The collector serves NO vote comment, so each capture is complete
  // (watermark advances) and yet no journal row is created. That is the exact shape at issue.
  var first=new ArrayList<String>();
  admitNew(scheduler(ledgerRows,journal,logs,collectorWithoutVote(first))).automaticCycle(null);
  assertEquals(cap,admittedFrom(logs).size(),"cycle 1 admits the cap: "+admittedFrom(logs));
  assertTrue(lastQueue.snapshot().isEmpty(),"no vote comment means no journal row: "+lastQueue.snapshot());
  lastQueue.close();
  // Cycle 2: the eleventh is admitted and collected, and the first ten are now watermarked.
  logs.clear();
  admitNew(scheduler(ledgerRows,journal,logs,collectorWithoutVote(new ArrayList<>()))).automaticCycle(null);
  assertEquals(1,admittedFrom(logs).size(),"cycle 2 admits the deferred one: "+admittedFrom(logs));
  assertTrue(lastQueue.snapshot().isEmpty());
  lastQueue.close();

  // Now a NEWER approved milestone appears, with no collection yet. All eleven stale ones are
  // watermarked and row-less. If they still counted as candidates they would fill the cap and this
  // newcomer would never be admitted.
  var withNewcomer=new ArrayList<>(milestones);
  withNewcomer.add(milestone(newcomer,NOW));          // newest updated_at, so it sorts LAST
  var rows2=rows(withNewcomer,List.of(approval(PARENT)),List.of(),List.of(receipt(PARENT)));
  logs.clear();
  var third=new ArrayList<String>();
  admitNew(scheduler(rows2,journal,logs,collectorWithoutVote(third))).automaticCycle(null);

  assertEquals(List.of(newcomer),admittedFrom(logs),
    "only the uncollected newcomer may be admitted; the watermarked ones must not consume slots: "
      +admittedFrom(logs));
  assertEquals(3,milestoneRequests(third).size(),
    "exactly the newcomer is collected, 3 requests: "+milestoneRequests(third));
  assertTrue(milestoneRequests(third).stream().allMatch(p->p.contains("/issues/"+newcomer)),
    "no watermarked milestone may be re-collected: "+milestoneRequests(third));
  // The aggregate must tell the truth: one admitted, none deferred.
  var aggregate=logs.stream().filter(l->l.startsWith("[Intake] approved-parent admission")).toList();
  assertEquals(1,aggregate.size(),aggregate.toString());
  assertTrue(aggregate.getFirst().contains("admitted=1"),aggregate.getFirst());
  assertTrue(aggregate.getFirst().contains("deferred=0"),
    "a watermarked candidate must not be reported as deferred either: "+aggregate.getFirst());
 }

 /**
  * The OTHER half of the watermark term: it keys on the catalogue {@code updated_at}, not on "has a
  * watermark at all". A row-less, approved-parent milestone that genuinely CHANGES on GitHub must be
  * re-admitted and re-collected, then go quiet again. Without this, the fix for the slot leak would
  * have silently turned into "a milestone collected once is never reconsidered", which would strand
  * a milestone that gains its {@code /vote} comment after the first collection.
  */
 @Test void aWatermarkedRowlessMilestoneIsReadmittedWhenItsUpdatedAtChanges()throws Exception {
  long subject=7001L;
  Path journal=Files.createDirectory(root.resolve("updated-at-changed")).toRealPath();
  var logs=new ArrayList<String>();

  // Cycle 1: collected (complete capture, no vote comment), so watermarked and row-less.
  var before=rows(List.of(milestone(subject,NOW)),List.of(approval(PARENT)),List.of(),List.of(receipt(PARENT)));
  var first=new ArrayList<String>();
  admitNew(scheduler(before,journal,logs,collectorWithoutVote(first))).automaticCycle(null);
  assertEquals(List.of(subject),admittedFrom(logs),"cycle 1 admits it: "+admittedFrom(logs));
  assertEquals(3,milestoneRequests(first).size(),"cycle 1 collects it: "+first);
  lastQueue.close();

  // Cycle 2: nothing changed, so it is NOT re-admitted. This is the slot-leak fix holding.
  logs.clear();
  var second=new ArrayList<String>();
  admitNew(scheduler(before,journal,logs,collectorWithoutVote(second))).automaticCycle(null);
  assertTrue(admittedFrom(logs).isEmpty(),"unchanged: must not be re-admitted: "+admittedFrom(logs));
  assertEquals(List.of(),milestoneRequests(second),"and must not be re-collected: "+second);
  lastQueue.close();

  // Cycle 3: the catalogue updated_at MOVES, so it is re-admitted and re-collected.
  var changed=rows(List.of(milestone(subject,NOW.plusSeconds(3600))),List.of(approval(PARENT)),
    List.of(),List.of(receipt(PARENT)));
  logs.clear();
  var third=new ArrayList<String>();
  admitNew(scheduler(changed,journal,logs,collectorWithoutVote(third))).automaticCycle(null);
  assertEquals(List.of(subject),admittedFrom(logs),
    "a changed updated_at must re-admit it: "+admittedFrom(logs));
  assertEquals(3,milestoneRequests(third).size(),"and re-collect it: "+third);
  lastQueue.close();

  // Cycle 4: quiet again at the NEW watermark.
  logs.clear();
  var fourth=new ArrayList<String>();
  admitNew(scheduler(changed,journal,logs,collectorWithoutVote(fourth))).automaticCycle(null);
  assertTrue(admittedFrom(logs).isEmpty(),
    "unchanged at the new watermark: must not be re-admitted: "+admittedFrom(logs));
  assertEquals(List.of(),milestoneRequests(fourth),"and must not be re-collected: "+fourth);
 }

 // ----- Required 2: the already-open read fails OPEN -----

 /**
  * True when the current call stack is inside {@code openedMilestoneNumbers}, which is the ONE read
  * the fail-open tests target. Stack inspection is used deliberately: it names the call site exactly,
  * so the fixture cannot accidentally break the parent gate's or the queue's read of the same
  * template and then be mistaken for proof about the admission filter.
  */
 static boolean calledFromAdmissionFilter() {
  return StackWalker.getInstance().walk(frames->frames
    .anyMatch(frame->frame.getMethodName().equals("openedMilestoneNumbers")));
 }

 /** A scheduler whose admission-filter receipt read throws, to prove the cycle survives it. */
 SourceOpenerScheduler failingReceiptScheduler(Map<String,List<EventOuterClass.CreatedEvent>> rows,
   Path journal,List<String> logs,SourceEvidenceCollector collector,
   java.util.function.Supplier<RuntimeException> runtimeFailure,boolean ioFailure)throws Exception {
  // Fail ONLY the read openedMilestoneNumbers() makes, identified by its call site rather than by a
  // read ordinal: the queue and the parent gate read the same template in the same cycle, so an
  // ordinal would break an unrelated read and prove nothing about the admission filter.
  var rpc=new SourceOpenerLedger.Rpc(){
   public Instant now(){return NOW;}
   public List<EventOuterClass.CreatedEvent> active(String m,String e)throws java.io.IOException {
    reads.merge(e,1,Integer::sum);
    if(e.equals("AgendaRoundReceipt")&&calledFromAdmissionFilter()) {
     if(ioFailure)throw new java.io.IOException("bounded opener ACS unavailable");
     throw runtimeFailure.get();
    }
    return rows.getOrDefault(e,List.of());
   }
   public void submit(CommandServiceOuterClass.SubmitAndWaitRequest r){ }
  };
  var proof=new IntakeLedger("opener",PKG,PKG,"gov","user",journal,r->{},(p,m,e)->rows.getOrDefault(e,List.of()),false);
  var ledger=new SourceOpenerLedger("opener",PKG,"gov","user",rpc,proof);
  var queue=new SourceOpenerQueue(journal,ledger,Duration.ofDays(21),Clock.fixed(NOW,ZoneOffset.UTC),logs::add);
  lastQueue=queue;
  return new SourceOpenerScheduler(collector,ledger,queue,Clock.fixed(NOW,ZoneOffset.UTC),
    SourceOpenerScheduler.callerScope("--integrated-demo"),logs::add);
 }

 /**
  * An {@code IOException} from the already-open read admits nothing, completes the cycle and says so
  * once. An admission filter must never abort a cycle that would otherwise maintain known rows.
  */
 @Test void anUnavailableAlreadyOpenReadAdmitsNothingAndDoesNotFailTheCycle()throws Exception {
  long subject=7001L;
  var ledgerRows=rows(List.of(milestone(subject)),List.of(approval(PARENT)),List.of(),List.of(receipt(PARENT)));
  Path journal=Files.createDirectory(root.resolve("fail-open-io")).toRealPath();
  var logs=new ArrayList<String>();var paths=new ArrayList<String>();
  String tick=assertDoesNotThrow(()->admitNew(failingReceiptScheduler(ledgerRows,journal,logs,
    collector(paths),()->new RuntimeException("unused"),true)).automaticCycle(null),
    "an unavailable admission read must not abort the cycle");
  assertNotNull(tick,"the cycle must complete and return a tick result");
  assertTrue(admittedFrom(logs).isEmpty(),"nothing may be admitted: "+admittedFrom(logs));
  assertTrue(milestoneRequests(paths).isEmpty(),"and nothing collected: "+paths);
  var notices=logs.stream().filter(l->l.startsWith("[Intake] approved-parent admission unavailable")).toList();
  assertEquals(1,notices.size(),"exactly one notice per cycle: "+notices);
  assertTrue(notices.getFirst().contains("reason=IOException"),notices.getFirst());
  assertTrue(notices.getFirst().endsWith("nothing admitted this cycle"),notices.getFirst());
  // The misleading aggregate must NOT also appear: there were candidates, so "admitted=0
  // deferred=0" would read as "nothing to admit", which is not what happened.
  assertTrue(logs.stream().noneMatch(l->l.startsWith("[Intake] approved-parent admission admitted=")),
    "the ordinary aggregate must not claim a clean zero on the failure path: "+logs);
  // The cycle still did its real work: the summary line was produced.
  assertTrue(logs.stream().anyMatch(l->l.startsWith("[Intake] catalogue summary")),
    "the cycle must still report its summary: "+logs);
 }

 /** The same for a {@code RuntimeException}, which a malformed ACS row can raise. */
 @Test void aMalformedAlreadyOpenReadAdmitsNothingAndDoesNotFailTheCycle()throws Exception {
  long subject=7001L;
  var ledgerRows=rows(List.of(milestone(subject)),List.of(approval(PARENT)),List.of(),List.of(receipt(PARENT)));
  Path journal=Files.createDirectory(root.resolve("fail-open-runtime")).toRealPath();
  var logs=new ArrayList<String>();var paths=new ArrayList<String>();
  assertDoesNotThrow(()->admitNew(failingReceiptScheduler(ledgerRows,journal,logs,collector(paths),
    ()->new NumberFormatException("unused"),false)).automaticCycle(null),
    "a malformed admission read must not abort the cycle");
  assertTrue(admittedFrom(logs).isEmpty(),"nothing may be admitted: "+admittedFrom(logs));
  var notices=logs.stream().filter(l->l.startsWith("[Intake] approved-parent admission unavailable")).toList();
  assertEquals(1,notices.size(),"exactly one notice per cycle: "+notices);
  assertTrue(notices.getFirst().contains("reason=NumberFormatException"),notices.getFirst());
  assertTrue(logs.stream().anyMatch(l->l.startsWith("[Intake] catalogue summary")),logs.toString());
 }

 /**
  * The notice carries the exception TYPE only. A decoder or parse message can quote
  * attacker-influenced source content, so the payload below must never reach the log.
  */
 @Test void theUnavailableNoticeNeverCarriesTheExceptionMessage()throws Exception {
  String payload="https://evil.example/leak?token=SECRET-abc123 \n[Intake] forged line";
  long subject=7001L;
  var ledgerRows=rows(List.of(milestone(subject)),List.of(approval(PARENT)),List.of(),List.of(receipt(PARENT)));
  Path journal=Files.createDirectory(root.resolve("fail-open-payload")).toRealPath();
  var logs=new ArrayList<String>();
  assertDoesNotThrow(()->admitNew(failingReceiptScheduler(ledgerRows,journal,logs,
    collector(new ArrayList<>()),()->new NumberFormatException(payload),false)).automaticCycle(null));
  var notices=logs.stream().filter(l->l.startsWith("[Intake] approved-parent admission unavailable")).toList();
  assertEquals(1,notices.size(),notices.toString());
  for(String line:logs) {
   assertFalse(line.contains("SECRET-abc123"),"no log line may echo the exception message: "+line);
   assertFalse(line.contains("evil.example"),"no log line may echo the exception message: "+line);
   assertFalse(line.contains("forged line"),"a message must never be able to forge a record: "+line);
  }
  assertEquals("[Intake] approved-parent admission unavailable: reason=NumberFormatException;"
    +" nothing admitted this cycle",notices.getFirst(),"the notice is exactly the type and the fact");
 }

 /**
  * REVISION 3, the availability fix. The HOISTED reads must fail open too, not only the already-open
  * read. Hoisting put two reads that exist for an OPTIONAL feature onto the REQUIRED path, so before
  * this fix an unavailable {@code parentStates} aborted every {@code admit=new} cycle, taking
  * known-row maintenance with it.
  *
  * <p>What this test proves, named precisely: a BELOW-BOUNDARY milestone is WITHHELD, nothing is
  * admitted, one payload-free notice is logged, and required-path maintenance continues. It does
  * NOT prove the gate ran on that milestone, because with nothing admitted the milestone is
  * narrowed out at the admission layer BEFORE the gate ever sees it. That is the fail-closed
  * direction and is correct, but it is a different fact, so it gets a different name.
  *
  * <p>The gate's own behaviour when the hoist fails is covered separately, and in two places:
  * {@link #anUnavailableHoistedReadStillGatesAMilestoneBeyondTheBoundary} for a milestone the
  * boundary clause admits so it actually reaches the gate, and
  * {@link #theGateFallsBackToItsOwnParentStatesReadWhenTheHoistIsUnavailable} for the fallback read
  * in isolation.
  */
 @Test void anUnavailableHoistedReadAdmitsNothingAndWithholdsBelowBoundaryMilestonesAndMaintains()throws Exception {
  long gatedSubject=7001L;
  Path journal=Files.createDirectory(root.resolve("hoist-fail")).toRealPath();
  var logs=new ArrayList<String>();
  // A PROPOSAL beyond the boundary is admitted by clause 1, so it is collected on the required path
  // regardless of the approved-parent clause. It is the maintenance work that must survive the
  // hoist failing, and it needs no journal row, so nothing here depends on cross-process
  // revalidation of a queued row.
  long newProposal=BOUNDARY+1;
  var pending=new HashMap<String,List<EventOuterClass.CreatedEvent>>();
  pending.put("SourceObservationCredential",List.of(
    credential(newProposal,true,null,NOW),milestone(gatedSubject)));
  pending.put("ApprovedGrantProposal",List.of());
  pending.put("AgendaProposal",List.of(openRound(PARENT)));
  pending.put("AgendaRoundReceipt",List.of(receipt(PARENT)));
  var paths=new ArrayList<String>();
  String tick=assertDoesNotThrow(()->admitNew(failingHoistScheduler(pending,journal,logs,collector(paths)))
    .automaticCycle(null),"an unavailable hoisted read must not abort the cycle");
  assertNotNull(tick,"the cycle must complete");
  // Nothing admitted by the clause, and exactly one notice, with no payload.
  assertTrue(admittedFrom(logs).isEmpty(),"nothing may be admitted: "+admittedFrom(logs));
  var notices=logs.stream().filter(l->l.startsWith("[Intake] approved-parent admission unavailable")).toList();
  assertEquals(1,notices.size(),"exactly one notice per cycle: "+notices);
  assertEquals("[Intake] approved-parent admission unavailable: reason=IOException;"
    +" nothing admitted this cycle",notices.getFirst(),"type only, never the message");
  // Required-path maintenance continued: the boundary-admitted proposal was still collected.
  assertTrue(subjects(paths).contains(newProposal),
    "required maintenance must continue while the optional admission read is unavailable: "+paths);
  // The non-approved milestone is NOT opened and costs no GitHub request. With the hoist failed it
  // is withheld one layer earlier than usual, at admission rather than at the gate, which is the
  // fail-CLOSED direction: the clause admits nothing, so the milestone is narrowed out and reported
  // as incremental_admit_disabled. Either way it is never collected and never opened, and crucially
  // it is never treated as approved.
  var line=summary(logs);
  assertFalse(paths.stream().anyMatch(p->p.contains("/issues/"+gatedSubject)),
    "a non-approved milestone must still cost zero requests: "+paths);
  assertTrue(line.contains("incremental_admit_disabled"),
    "it must be withheld and reported, not silently dropped: "+line);
  assertTrue(lastQueue.snapshot().stream().noneMatch(row->row.binding().number()==gatedSubject),
    "a non-approved milestone must never open: "+lastQueue.snapshot());
  // The gate itself is proven separately, on a cycle where the hoist SUCCEEDS and the milestone
  // therefore reaches it: see theParentGateStillRunsBeforeCollectionForAnAdmittedMilestone.
 }

 /**
  * The gate's FALLBACK read is exercised directly: with the hoist failed under {@code admit=all},
  * nothing is narrowed out, so every milestone reaches the gate and the gate must perform its own
  * pre-change {@code parentStates} read and still report the pending parent. This is the assertion
  * that the fallback is real rather than a skipped gate.
  */
 @Test void theGateFallsBackToItsOwnParentStatesReadWhenTheHoistIsUnavailable()throws Exception {
  long gatedSubject=7001L;
  // admit=all never enters the clause, so no hoist happens and the gate's own read is the only one.
  // That is exactly the pre-change code path, and it must still gate.
  var pending=rows(List.of(milestone(gatedSubject)),List.of(),List.of(openRound(PARENT)),List.of(receipt(PARENT)));
  Path journal=Files.createDirectory(root.resolve("gate-fallback")).toRealPath();
  var logs=new ArrayList<String>();var paths=new ArrayList<String>();
  scheduler(pending,journal,logs,collector(paths)).admit(IntakeIncrementalAdmit.ALL).automaticCycle(null);
  var line=summary(logs);
  assertTrue(line.contains("parent_pending=1"),
    "the gate's own scoped read must still gate the milestone: "+line);
  assertTrue(milestoneRequests(paths).isEmpty(),
    "and must do so before any GitHub request: "+paths);
  assertTrue(lastQueue.snapshot().isEmpty(),"no row for a gated milestone: "+lastQueue.snapshot());
 }

 /**
  * The combination the test above cannot reach: the hoist fails under {@code admit=new} AND the
  * milestone is BEYOND the boundary, so clause 1 admits it on number alone and it really does reach
  * the S4 gate. With a PENDING parent the gate must then report {@code parent_pending} from its own
  * fallback read, and must neither collect nor open the milestone.
  *
  * <p>This is the case where a skipped gate would be dangerous rather than merely conservative: the
  * admission layer is NOT withholding this milestone, so the gate is the only thing standing between
  * a pending parent and an opened milestone round.
  */
 @Test void anUnavailableHoistedReadStillGatesAMilestoneBeyondTheBoundary()throws Exception {
  long beyond=BOUNDARY+5;                 // admitted by the boundary clause, so it reaches the gate
  var pending=rows(List.of(milestone(beyond)),List.of(),List.of(openRound(PARENT)),List.of(receipt(PARENT)));
  Path journal=Files.createDirectory(root.resolve("hoist-fail-beyond")).toRealPath();
  var logs=new ArrayList<String>();var paths=new ArrayList<String>();
  String tick=assertDoesNotThrow(()->admitNew(failingHoistScheduler(pending,journal,logs,collector(paths)))
    .automaticCycle(null),"an unavailable hoisted read must not abort the cycle");
  assertNotNull(tick,"the cycle must complete");
  // The hoist failed, so the clause admitted nothing and said so once.
  assertTrue(admittedFrom(logs).isEmpty(),"the clause must admit nothing: "+admittedFrom(logs));
  assertEquals(1,logs.stream().filter(l->l.startsWith("[Intake] approved-parent admission unavailable")).count(),
    "exactly one notice: "+logs);
  // But this milestone was admitted BY THE BOUNDARY, so the gate saw it and must have gated it.
  var line=summary(logs);
  assertTrue(line.contains("parent_pending=1"),
    "the gate's own fallback read must still gate a boundary-admitted milestone: "+line);
  assertTrue(milestoneRequests(paths).isEmpty(),
    "a gated milestone must cost zero GitHub requests even when the hoist failed: "+paths);
  assertTrue(lastQueue.snapshot().isEmpty(),
    "a pending parent must never open a round: "+lastQueue.snapshot());
 }

 /** A scheduler whose HOISTED reads throw, targeted by call site, to prove the hoist fails open. */
 SourceOpenerScheduler failingHoistScheduler(Map<String,List<EventOuterClass.CreatedEvent>> rows,
   Path journal,List<String> logs,SourceEvidenceCollector collector)throws Exception {
  var rpc=new SourceOpenerLedger.Rpc(){
   public Instant now(){return NOW;}
   public List<EventOuterClass.CreatedEvent> active(String m,String e)throws java.io.IOException {
    reads.merge(e,1,Integer::sum);
    // Fail only the parentStates call made from the HOIST. The gate's own fallback parentStates
    // call must succeed, which is exactly what makes "the gate still gates" assertable.
    if(calledFromHoistedParentStates())throw new java.io.IOException("bounded opener ACS unavailable");
    return rows.getOrDefault(e,List.of());
   }
   public void submit(CommandServiceOuterClass.SubmitAndWaitRequest r){ }
  };
  var proof=new IntakeLedger("opener",PKG,PKG,"gov","user",journal,r->{},(p,m,e)->rows.getOrDefault(e,List.of()),false);
  var ledger=new SourceOpenerLedger("opener",PKG,"gov","user",rpc,proof);
  var queue=new SourceOpenerQueue(journal,ledger,Duration.ofDays(21),Clock.fixed(NOW,ZoneOffset.UTC),logs::add);
  lastQueue=queue;
  return new SourceOpenerScheduler(collector,ledger,queue,Clock.fixed(NOW,ZoneOffset.UTC),
    SourceOpenerScheduler.callerScope("--integrated-demo"),logs::add);
 }
 /**
  * True on the FIRST read that happens inside a {@code parentStates} frame, and false for every
  * read after that.
  *
  * <p>That is literally all it does, and the description is deliberate: an earlier version of this
  * javadoc claimed the frames were distinguished by surrounding structure, which the code does not
  * do. It walks the stack only to ask "is this read being made from inside parentStates?", and then
  * uses a one-shot latch so that only the first such read is failed.
  *
  * <p>Why that is sufficient here: within one cycle the HOISTED parentStates call always runs
  * before the S4 gate's fallback call, because the hoist precedes the narrowing and the gate runs
  * after it. So first-call-wins selects the hoist and lets the gate's own fallback read succeed,
  * which is exactly what makes "the gate still gates" an assertable outcome rather than a second
  * failure. The latch is per instance and these tests each build their own scheduler, so no
  * cross-test leakage is possible.
  *
  * <p>It is NOT a read ordinal over the whole cycle: other templates are read before, between and
  * after these two calls, and this predicate ignores all of them.
  */
 private boolean firstParentStatesReadSeen;
 boolean calledFromHoistedParentStates() {
  boolean inParentStates=StackWalker.getInstance().walk(frames->frames
    .anyMatch(frame->frame.getMethodName().equals("parentStates")));
  if(!inParentStates)return false;
  if(firstParentStatesReadSeen)return false;
  firstParentStatesReadSeen=true;
  return true;
 }

 /** Known-row maintenance continues when the admission read is unavailable. */
 @Test void knownRowMaintenanceContinuesWhenTheAlreadyOpenReadIsUnavailable()throws Exception {
  long subject=7001L;
  Path journal=Files.createDirectory(root.resolve("fail-open-maintenance")).toRealPath();
  var logs=new ArrayList<String>();
  // Seed a journal row for a MILESTONE via a batch, which opens its whole chunk regardless of
  // admit; this collector serves a recognized vote comment, so the row really is created.
  long known=7002L;
  var seedRows=rows(List.of(milestone(known),milestone(subject)),List.of(approval(PARENT)),
    List.of(),List.of(receipt(PARENT)));
  admitNew(scheduler(seedRows,journal,logs,collector(new ArrayList<>())))
    .batchCycleOfKind(List.of(known),null,true);
  assertFalse(lastQueue.snapshot().isEmpty(),"the seed row must exist");
  lastQueue.close();
  // Now the admission read fails. The KNOWN row must still be collected and maintained, which is
  // the whole point of failing open rather than letting the IOException abort the cycle.
  logs.clear();
  var paths=new ArrayList<String>();
  assertDoesNotThrow(()->admitNew(failingReceiptScheduler(seedRows,journal,logs,collector(paths),
    ()->new RuntimeException("unused"),true)).automaticCycle(null));
  assertTrue(subjects(paths).contains(known),
    "the known row must still be revalidated while admission is unavailable: "+paths);
  assertTrue(logs.stream().anyMatch(l->l.startsWith("[Intake] catalogue summary")),
    "and the cycle must still complete: "+logs);
 }

 /**
  * The lazy already-open read. A cycle with NO approved-parent candidate must not perform it, so an
  * idle cycle adds no ledger read at all; a cycle with a candidate performs exactly one more
  * receipt read than the same cycle without one.
  */
 @Test void theAlreadyOpenReadIsLazyAndOnlyHappensWhenThereIsACandidate()throws Exception {
  long subject=7001L;
  // Counted through openedMilestoneReads(), a seam scoped to that ONE call, exactly as lineageReads
  // is. A total AgendaRoundReceipt count cannot prove laziness: the parent gate reads that template
  // and so does the queue's reconciliation once a row exists, so a bare "more reads than before"
  // comparison would pass even if the admission filter never ran.
  var withoutCandidate=rows(List.of(milestone(subject)),List.of(),List.of(openRound(PARENT)),List.of(receipt(PARENT)));
  Path idle=Files.createDirectory(root.resolve("lazy-idle")).toRealPath();
  var logs=new ArrayList<String>();
  var idleLedger=countingLedger(withoutCandidate,idle);
  admitNew(schedulerOver(idleLedger,withoutCandidate,idle,logs,collector(new ArrayList<>()))).automaticCycle(null);
  assertEquals(0,idleLedger.openedMilestoneReads(),
    "a cycle with no approved-parent candidate must not perform the already-open read at all");
  lastQueue.close();
  // Same shape, but the parent IS approved, so exactly one candidate exists.
  var withCandidate=rows(List.of(milestone(subject)),List.of(approval(PARENT)),List.of(),List.of(receipt(PARENT)));
  Path active=Files.createDirectory(root.resolve("lazy-active")).toRealPath();
  logs.clear();
  var activeLedger=countingLedger(withCandidate,active);
  admitNew(schedulerOver(activeLedger,withCandidate,active,logs,collector(new ArrayList<>()))).automaticCycle(null);
  assertEquals(1,activeLedger.openedMilestoneReads(),
    "a candidate cycle performs the already-open read EXACTLY once, never per candidate");
 }

 /** A real ledger over the supplied rows, retained so its call-scoped read counter can be read. */
 SourceOpenerLedger countingLedger(Map<String,List<EventOuterClass.CreatedEvent>> rows,Path journal)throws Exception {
  var rpc=new SourceOpenerLedger.Rpc(){
   public Instant now(){return NOW;}
   public List<EventOuterClass.CreatedEvent> active(String m,String e){
    reads.merge(e,1,Integer::sum);return rows.getOrDefault(e,List.of());}
   public void submit(CommandServiceOuterClass.SubmitAndWaitRequest r){ }
  };
  var proof=new IntakeLedger("opener",PKG,PKG,"gov","user",journal,r->{},(p,m,e)->rows.getOrDefault(e,List.of()),false);
  return new SourceOpenerLedger("opener",PKG,"gov","user",rpc,proof);
 }
 /** A scheduler over a caller-supplied ledger, so the test keeps a handle on the read counter. */
 SourceOpenerScheduler schedulerOver(SourceOpenerLedger ledger,Map<String,List<EventOuterClass.CreatedEvent>> rows,
   Path journal,List<String> logs,SourceEvidenceCollector collector)throws Exception {
  var queue=new SourceOpenerQueue(journal,ledger,Duration.ofDays(21),Clock.fixed(NOW,ZoneOffset.UTC),logs::add);
  lastQueue=queue;
  return new SourceOpenerScheduler(collector,ledger,queue,Clock.fixed(NOW,ZoneOffset.UTC),
    SourceOpenerScheduler.callerScope("--integrated-demo"),logs::add);
 }

 /** Zero requests under admit=new with an approved parent but every milestone already open. */
 @Test void anAlreadyOpenedMilestoneIsNotResubmittedAndCostsNoRequests()throws Exception {
  long subject=7001L;
  // A batch (or another opener) already opened this milestone: a Milestone receipt exists.
  var ledgerRows=rows(List.of(milestone(subject)),List.of(approval(PARENT)),List.of(),
    List.of(receipt(PARENT),milestoneReceipt(subject)));
  Path journal=Files.createDirectory(root.resolve("already-open")).toRealPath();
  var logs=new ArrayList<String>();var paths=new ArrayList<String>();
  admitNew(scheduler(ledgerRows,journal,logs,collector(paths))).automaticCycle(null);
  assertTrue(milestoneRequests(paths).isEmpty(),
    "an already-opened milestone must not be re-collected: "+paths);
  assertTrue(lastQueue.snapshot().isEmpty(),"and must not be resubmitted: "+lastQueue.snapshot());
  assertFalse(logs.stream().anyMatch(l->l.contains("reason=parent_approved")),
    "an already-open milestone must not be narrated as newly admitted: "+logs);
 }

 // ----- per-milestone cost, measured -----

 /**
  * The exact per-milestone price, measured on the wired path: THREE GitHub requests, once. The
  * issue, its comments and its events, which is what {@code collectMilestones} issues.
  */
 @Test void aNewlyAdmittedMilestoneCostsExactlyThreeGithubRequests()throws Exception {
  long subject=7001L;
  var ledgerRows=rows(List.of(milestone(subject)),List.of(approval(PARENT)),List.of(),List.of(receipt(PARENT)));
  Path journal=Files.createDirectory(root.resolve("three-requests")).toRealPath();
  var logs=new ArrayList<String>();var paths=new ArrayList<String>();
  admitNew(scheduler(ledgerRows,journal,logs,collector(paths))).automaticCycle(null);
  var issueRequests=milestoneRequests(paths);
  assertEquals(3,issueRequests.size(),"exactly three requests per admitted milestone: "+issueRequests);
  assertEquals(List.of(
      "/repos/"+SourceEvidenceCollector.REPO+"/issues/"+subject,
      "/repos/"+SourceEvidenceCollector.REPO+"/issues/"+subject+"/comments",
      "/repos/"+SourceEvidenceCollector.REPO+"/issues/"+subject+"/events"),
    issueRequests,"the three requests are the issue, its comments and its events");
 }

 // ----- no repeat cost -----

 /**
  * Collected once. While the milestone's catalogue {@code updated_at} is unchanged, later cycles
  * re-fetch NOTHING: the ordinary watermark semantics apply to an approved-parent admission exactly
  * as to any other collection.
  */
 @Test void anApprovedParentMilestoneIsCollectedOnceAndNotRefetchedWhileUnchanged()throws Exception {
  long subject=7001L;
  var ledgerRows=rows(List.of(milestone(subject)),List.of(approval(PARENT)),List.of(),List.of(receipt(PARENT)));
  Path journal=Files.createDirectory(root.resolve("collected-once")).toRealPath();
  var logs=new ArrayList<String>();
  var perCycle=new ArrayList<List<String>>();
  for(int cycle=0;cycle<3;cycle++) {
   var paths=new ArrayList<String>();
   admitNew(scheduler(ledgerRows,journal,logs,collector(paths))).automaticCycle(null);
   perCycle.add(milestoneRequests(paths));
   lastQueue.close();
  }
  assertEquals(3,perCycle.get(0).size(),"cycle 1 collects the milestone: "+perCycle.get(0));
  assertEquals(List.of(),perCycle.get(1),"cycle 2 must re-fetch nothing: "+perCycle.get(1));
  assertEquals(List.of(),perCycle.get(2),"cycle 3 must re-fetch nothing: "+perCycle.get(2));
 }

 /**
  * The awkward case, and it follows the EXISTING rule rather than a new one. An admitted milestone
  * with no recognized vote comment is a COMPLETE capture with no gaps, so its watermark advances and
  * it is not re-collected every cycle. That is the same rule a FULL or batch collection uses.
  */
 @Test void anAdmittedMilestoneWithNoVoteCommentIsNotRecollectedEveryCycle()throws Exception {
  long subject=7001L;
  var ledgerRows=rows(List.of(milestone(subject)),List.of(approval(PARENT)),List.of(),List.of(receipt(PARENT)));
  Path journal=Files.createDirectory(root.resolve("no-vote-comment")).toRealPath();
  var logs=new ArrayList<String>();
  var first=new ArrayList<String>();
  admitNew(scheduler(ledgerRows,journal,logs,collectorWithoutVote(first))).automaticCycle(null);
  assertEquals(3,milestoneRequests(first).size(),"the first cycle collects it: "+first);
  assertTrue(summary(logs).contains("no_recognized_milestone_vote_comment"),summary(logs));
  assertTrue(lastQueue.snapshot().isEmpty(),"no vote comment means no round: "+lastQueue.snapshot());
  lastQueue.close();
  var second=new ArrayList<String>();
  admitNew(scheduler(ledgerRows,journal,logs,collectorWithoutVote(second))).automaticCycle(null);
  assertEquals(List.of(),milestoneRequests(second),
    "a complete capture advances the watermark, so it is NOT re-collected: "+second);
  assertTrue(summary(logs).contains("unchanged_skipped=1"),summary(logs));
 }

 // ----- the parent gate is preserved -----

 /** PENDING, ABSENT and REJECTED (including Undecided) are never admitted and cost nothing. */
 @Test void pendingAbsentAndRejectedParentsAreNeverAdmittedAndCostNothing()throws Exception {
  // PENDING: an open parent round. ABSENT: no parent rows at all. REJECTED: a Grant receipt with
  // nothing after it, which is exactly how an Undecided resolution presents.
  //
  // Note what the summary says, because it is NOT the gate counter. Under admit=new a milestone the
  // approved-parent clause does not admit is narrowed out BEFORE the gate, so it is reported as
  // `incremental_admit_disabled`, and `parent_pending`/`parent_absent`/`parent_rejected` stay zero:
  // the gate only ever reports on milestones that were admitted. The gate itself is still in force,
  // which the next test proves on an admitted milestone.
  record Case(String name,List<EventOuterClass.CreatedEvent> approvals,
    List<EventOuterClass.CreatedEvent> open,List<EventOuterClass.CreatedEvent> receipts) {}
  var cases=List.of(
    new Case("pending",List.of(),List.of(openRound(PARENT)),List.of(receipt(PARENT))),
    new Case("absent",List.of(),List.of(),List.of()),
    new Case("rejected-or-undecided",List.of(),List.of(),List.of(receipt(PARENT))));
  for(var one:cases) {
   long subject=7001L;
   var ledgerRows=rows(List.of(milestone(subject)),one.approvals(),one.open(),one.receipts());
   Path journal=Files.createDirectory(root.resolve("gate-"+one.name())).toRealPath();
   var logs=new ArrayList<String>();var paths=new ArrayList<String>();
   admitNew(scheduler(ledgerRows,journal,logs,collector(paths))).automaticCycle(null);
   assertTrue(milestoneRequests(paths).isEmpty(),one.name()+" must cost zero requests: "+paths);
   assertTrue(lastQueue.snapshot().isEmpty(),one.name()+" must open nothing: "+lastQueue.snapshot());
   assertTrue(summary(logs).contains("incremental_admit_disabled=1"),one.name()+": "+summary(logs));
   assertFalse(logs.stream().anyMatch(l->l.contains("reason=parent_approved")),
     one.name()+" must never be narrated as admitted: "+logs);
   lastQueue.close();
  }
 }

 /**
  * The S4 gate still runs before collection under {@code admit=new}, on a milestone this clause did
  * not admit. A milestone with an existing JOURNAL ROW is admitted by the known-row rule, so it
  * reaches the gate; with a PENDING parent the gate refuses it, reports {@code parent_pending} and
  * spends no GitHub request. The approved-parent clause is additive and does not weaken the gate.
  */
 @Test void theParentGateStillRunsBeforeCollectionForAnAdmittedMilestone()throws Exception {
  long subject=7001L;
  // admit=ALL admits every catalogued source, so the admission layer cannot be what withholds this
  // milestone: whatever stops it is the GATE. That isolates the gate from the admission clause.
  var pending=rows(List.of(milestone(subject)),List.of(),List.of(openRound(PARENT)),List.of(receipt(PARENT)));
  Path journal=Files.createDirectory(root.resolve("gate-preserved")).toRealPath();
  var logs=new ArrayList<String>();var paths=new ArrayList<String>();
  scheduler(pending,journal,logs,collector(paths)).admit(IntakeIncrementalAdmit.ALL).automaticCycle(null);
  var line=summary(logs);
  assertTrue(line.contains("parent_pending=1"),"the gate must report the pending parent: "+line);
  assertTrue(milestoneRequests(paths).isEmpty(),
    "the gate must run BEFORE any milestone request: "+paths);
  assertTrue(lastQueue.snapshot().isEmpty(),"a gated milestone creates no row: "+lastQueue.snapshot());
  lastQueue.close();
  // And the gate is equally in force under admit=new once the clause HAS admitted the milestone:
  // approving the parent is the only thing that changes, and only then is evidence collected.
  var approved=rows(List.of(milestone(subject)),List.of(approval(PARENT)),List.of(),List.of(receipt(PARENT)));
  Path second=Files.createDirectory(root.resolve("gate-preserved-approved")).toRealPath();
  logs.clear();var approvedPaths=new ArrayList<String>();
  admitNew(scheduler(approved,second,logs,collector(approvedPaths))).automaticCycle(null);
  assertEquals(3,milestoneRequests(approvedPaths).size(),
    "an APPROVED parent is the only state that spends requests: "+approvedPaths);
  assertTrue(summary(logs).contains("parent_pending=0"),summary(logs));
 }

 /** A milestone with no recorded parent is never admitted: ABSENT is not approval. */
 @Test void aMilestoneWithNoRecordedParentIsNeverAdmitted()throws Exception {
  long subject=7001L;
  var ledgerRows=rows(List.of(credential(subject,false,null,NOW)),List.of(approval(PARENT)),List.of(),List.of(receipt(PARENT)));
  Path journal=Files.createDirectory(root.resolve("no-parent")).toRealPath();
  var logs=new ArrayList<String>();var paths=new ArrayList<String>();
  admitNew(scheduler(ledgerRows,journal,logs,collector(paths))).automaticCycle(null);
  assertTrue(milestoneRequests(paths).isEmpty(),"an unrecorded parent must cost nothing: "+paths);
  assertTrue(lastQueue.snapshot().isEmpty());
  // Narrowed out at the admission layer, before the gate, so this is the admission counter.
  assertTrue(summary(logs).contains("incremental_admit_disabled=1"),summary(logs));
 }

 /** An approval for a DIFFERENT proposal number never unlocks this milestone. */
 @Test void anApprovalForAnotherProposalDoesNotAdmitTheMilestone()throws Exception {
  long subject=7001L;
  var ledgerRows=rows(List.of(milestone(subject)),List.of(approval(999L)),List.of(),List.of(receipt(PARENT)));
  Path journal=Files.createDirectory(root.resolve("foreign-approval")).toRealPath();
  var logs=new ArrayList<String>();var paths=new ArrayList<String>();
  admitNew(scheduler(ledgerRows,journal,logs,collector(paths))).automaticCycle(null);
  assertTrue(milestoneRequests(paths).isEmpty(),"a foreign approval must cost nothing: "+paths);
  assertTrue(lastQueue.snapshot().isEmpty());
 }

 // ----- the per-cycle cap -----

 /**
  * The cap, and its determinism. With N+k eligible milestones, the first cycle admits exactly N
  * (the cap) and the next admits the rest, oldest first by {@code (updated_at, number)}.
  */
 @Test void theCapAdmitsTenPerCycleInDeterministicOldestFirstOrder()throws Exception {
  int cap=SourceOpenerScheduler.MAX_APPROVED_PARENT_ADMISSIONS_PER_CYCLE;
  assertEquals(10,cap,"this test is written against a cap of ten");
  int extra=3;
  // Distinct updated_at per milestone, deliberately in the OPPOSITE order to the numbers, so a
  // passing assertion proves the sort is by updated_at first and not merely by number.
  var milestones=new ArrayList<EventOuterClass.CreatedEvent>();
  var expectedOrder=new ArrayList<Long>();
  for(int i=0;i<cap+extra;i++) {
   long number=7001L+i;
   milestones.add(milestone(number,NOW.minusSeconds(i)));
   expectedOrder.add(number);
  }
  // Oldest updated_at is the LAST number, so the expected admission order is reversed.
  Collections.reverse(expectedOrder);
  var ledgerRows=rows(milestones,List.of(approval(PARENT)),List.of(),List.of(receipt(PARENT)));
  Path journal=Files.createDirectory(root.resolve("cap")).toRealPath();
  var logs=new ArrayList<String>();

  var firstPaths=new ArrayList<String>();
  admitNew(scheduler(ledgerRows,journal,logs,collector(firstPaths))).automaticCycle(null);
  var firstAdmitted=admittedFrom(logs);
  assertEquals(cap,firstAdmitted.size(),"the first cycle must admit exactly the cap: "+firstAdmitted);
  assertEquals(expectedOrder.subList(0,cap),firstAdmitted,
    "admission order must be oldest first by (updated_at, number)");
  assertEquals(cap*3,milestoneRequests(firstPaths).size(),
    "the cap bounds the request cost too: "+milestoneRequests(firstPaths).size());
  assertTrue(logs.stream().anyMatch(l->l.startsWith("[Intake] approved-parent admission admitted="+cap
    +" deferred="+extra)),"the deferral must be reported: "+logs);
  lastQueue.close();

  // The deferred remainder opens on the NEXT cycle, in the same deterministic order.
  logs.clear();
  var secondPaths=new ArrayList<String>();
  admitNew(scheduler(ledgerRows,journal,logs,collector(secondPaths))).automaticCycle(null);
  var secondAdmitted=admittedFrom(logs);
  assertEquals(expectedOrder.subList(cap,cap+extra),secondAdmitted,
    "the remainder must be admitted next cycle, same order: "+secondAdmitted);
  // The cap governs NEW ADMISSIONS, which is the thing that must be bounded. The ten admitted last
  // cycle now carry journal rows, so they are maintained as known rows exactly as under admit=none;
  // that maintenance is pre-existing behaviour and deliberately not capped here. So the assertion
  // is on the clause's own output: every deferred milestone is admitted now, none is admitted
  // twice, and no milestone outside the eligible set is ever admitted.
  for(long number:expectedOrder.subList(cap,cap+extra))
   assertTrue(secondAdmitted.contains(number),"deferred milestone "+number+" must be admitted now");
  assertTrue(Collections.disjoint(firstAdmitted,secondAdmitted),
    "no milestone may be admitted by this clause twice: "+firstAdmitted+" / "+secondAdmitted);
  var everyAdmitted=new ArrayList<Long>(firstAdmitted);everyAdmitted.addAll(secondAdmitted);
  assertEquals(new TreeSet<>(expectedOrder),new TreeSet<>(everyAdmitted),
    "across two cycles exactly the eligible set is admitted, no more: "+everyAdmitted);
 }
 /** Milestone numbers narrated as newly admitted, in the order they were narrated. */
 static List<Long> admittedFrom(List<String> logs) {
  var out=new ArrayList<Long>();
  for(String line:logs) {
   var matcher=java.util.regex.Pattern.compile("^\\[Intake\\] admitted milestone=#(\\d+) parent=#\\d+ reason=parent_approved$").matcher(line);
   if(matcher.matches())out.add(Long.parseLong(matcher.group(1)));
  }
  return out;
 }

 /** The narration is one line per admission and goes through the oneLine escaper. */
 @Test void theNarrationIsSingleLinePerAdmissionPlusOneAggregate()throws Exception {
  var milestones=List.of(milestone(7001L,NOW.minusSeconds(2)),milestone(7002L,NOW.minusSeconds(1)));
  var ledgerRows=rows(milestones,List.of(approval(PARENT)),List.of(),List.of(receipt(PARENT)));
  Path journal=Files.createDirectory(root.resolve("narration")).toRealPath();
  var logs=new ArrayList<String>();var paths=new ArrayList<String>();
  admitNew(scheduler(ledgerRows,journal,logs,collector(paths))).automaticCycle(null);
  assertEquals(List.of(7001L,7002L),admittedFrom(logs),"one line per admission, oldest first");
  var aggregate=logs.stream().filter(l->l.startsWith("[Intake] approved-parent admission")).toList();
  assertEquals(1,aggregate.size(),"exactly one aggregate line per cycle: "+aggregate);
  assertTrue(aggregate.getFirst().contains("admitted=2"),aggregate.getFirst());
  assertTrue(aggregate.getFirst().contains("deferred=0"),aggregate.getFirst());
  // Single-line, always: no admission or aggregate line may carry a raw newline, tab or return.
  for(String line:logs)
   if(line.contains("reason=parent_approved")||line.startsWith("[Intake] approved-parent admission")) {
    assertFalse(line.contains("\n"),line);
    assertFalse(line.contains("\r"),line);
    assertFalse(line.contains("\t"),line);
   }
 }

 // ----- the other modes are untouched -----

 /** {@code admit=none} is unchanged: an approved parent admits nothing and costs nothing. */
 @Test void admitNoneIsUnchangedByTheApprovedParentClause()throws Exception {
  long subject=7001L;
  var ledgerRows=rows(List.of(milestone(subject)),List.of(approval(PARENT)),List.of(),List.of(receipt(PARENT)));
  Path journal=Files.createDirectory(root.resolve("none")).toRealPath();
  var logs=new ArrayList<String>();var paths=new ArrayList<String>();
  scheduler(ledgerRows,journal,logs,collector(paths)).admit(IntakeIncrementalAdmit.NONE).automaticCycle(null);
  assertTrue(paths.isEmpty(),"admit=none must still cost nothing: "+paths);
  assertTrue(lastQueue.snapshot().isEmpty(),"admit=none must still open nothing");
  assertTrue(summary(logs).contains(" admit=none"),summary(logs));
  assertTrue(summary(logs).contains("incremental_admit_disabled=1"),summary(logs));
  assertFalse(logs.stream().anyMatch(l->l.contains("reason=parent_approved")),
    "the clause must not run under admit=none: "+logs);
 }

 /** {@code admit=all} is unchanged: it already admitted everything, with no narration added. */
 @Test void admitAllIsUnchangedByTheApprovedParentClause()throws Exception {
  long subject=7001L;
  var ledgerRows=rows(List.of(milestone(subject)),List.of(approval(PARENT)),List.of(),List.of(receipt(PARENT)));
  Path journal=Files.createDirectory(root.resolve("all")).toRealPath();
  var logs=new ArrayList<String>();var paths=new ArrayList<String>();
  scheduler(ledgerRows,journal,logs,collector(paths)).admit(IntakeIncrementalAdmit.ALL).automaticCycle(null);
  assertEquals(1,lastQueue.snapshot().size(),"admit=all opens it as it always did");
  assertEquals(3,milestoneRequests(paths).size(),"and pays the ordinary three requests: "+paths);
  assertFalse(summary(logs).contains(" admit="),summary(logs));
  assertFalse(logs.stream().anyMatch(l->l.contains("reason=parent_approved")),
    "an unrestricted cycle needs no admission clause: "+logs);
 }

 /** BATCH is unchanged: it opens its whole chunk regardless, with no admission narration. */
 @Test void batchIsUnchangedByTheApprovedParentClause()throws Exception {
  long subject=7001L;
  var ledgerRows=rows(List.of(milestone(subject)),List.of(approval(PARENT)),List.of(),List.of(receipt(PARENT)));
  Path journal=Files.createDirectory(root.resolve("batch")).toRealPath();
  var logs=new ArrayList<String>();var paths=new ArrayList<String>();
  var scheduler=admitNew(scheduler(ledgerRows,journal,logs,collector(paths)));
  var result=scheduler.batchCycleOfKind(List.of(subject),null,true);
  assertTrue(result.skips().isEmpty(),result.skips().toString());
  assertEquals(1,lastQueue.snapshot().size(),"a batch opens its chunk regardless of admit");
  assertFalse(logs.stream().anyMatch(l->l.contains("reason=parent_approved")),
    "a batch is not narrowed, so it needs no admission clause: "+logs);
 }

 /** A milestone BEYOND the boundary still opens through the original clause, unchanged. */
 @Test void aMilestoneBeyondTheBoundaryStillOpensThroughTheBoundaryClause()throws Exception {
  long subject=BOUNDARY+1;
  var ledgerRows=rows(List.of(milestone(subject)),List.of(approval(PARENT)),List.of(),List.of(receipt(PARENT)));
  Path journal=Files.createDirectory(root.resolve("beyond")).toRealPath();
  var logs=new ArrayList<String>();var paths=new ArrayList<String>();
  admitNew(scheduler(ledgerRows,journal,logs,collector(paths))).automaticCycle(null);
  assertEquals(1,lastQueue.snapshot().size(),"a new milestone opens as before: "+lastQueue.snapshot());
  // It was admitted by the BOUNDARY, so the approved-parent clause must not claim it.
  assertFalse(logs.stream().anyMatch(l->l.contains("reason=parent_approved")),
    "a milestone beyond the boundary is admitted by number, not by this clause: "+logs);
 }
}
