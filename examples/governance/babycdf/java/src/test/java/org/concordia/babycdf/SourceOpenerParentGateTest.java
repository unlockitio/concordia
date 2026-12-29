package org.concordia.babycdf;
import org.junit.jupiter.api.Test;import org.junit.jupiter.api.io.TempDir;import com.daml.ledger.api.v2.*;
import java.nio.file.*;import java.time.*;import java.util.*;
import static org.junit.jupiter.api.Assertions.*;import static org.concordia.babycdf.SourceCatalogueCodec.*;

/**
 * A milestone round opens only once its parent proposal is approved ON THE DEMO LEDGER, meaning an
 * {@code ApprovedGrantProposal} created by the Executor. A merged or approved pull request on
 * GitHub is never an approval here and is never consulted. The gate runs before any milestone
 * GitHub request, so a milestone whose parent is not approved costs zero GitHub requests.
 */
class SourceOpenerParentGateTest {
 @TempDir Path root;
 static final Instant NOW=Instant.parse("2026-11-23T00:00:00Z");
 static final String PKG="a".repeat(64);
 static final long MILESTONE=7001L,PARENT=184L;

 static String head(long number){return String.format("%040x",0x7EAD0000L+number);}

 static ValueOuterClass.Value party(){return ValueOuterClass.Value.newBuilder().setParty("opener").build();}
 static ValueOuterClass.Value some(ValueOuterClass.Value v){return ValueOuterClass.Value.newBuilder().setOptional(ValueOuterClass.Optional.newBuilder().setValue(v)).build();}
 static EventOuterClass.CreatedEvent event(String id,ValueOuterClass.Value value){
  return EventOuterClass.CreatedEvent.newBuilder().setContractId(id).addSignatories("opener")
    .addWitnessParties("opener").setCreateArguments(value.getRecord()).build();}

 static EventOuterClass.CreatedEvent credential(long number,boolean proposal,Long parent)throws Exception {
  var o=new SourceObservation(number,proposal?SourceObservation.Kind.PROPOSAL:SourceObservation.Kind.MILESTONE,
    "https://github.com/"+SourceEvidenceCollector.REPO+(proposal?"/pull/":"/issues/")+number,"Subject "+number,
    SourceObservation.hash("body"),"open",NOW,NOW,parent,"",false,SourceObservation.hash("body"),false);
  var wire=observation(o);
  return EventOuterClass.CreatedEvent.newBuilder().setContractId("credential-"+number)
    .addSignatories("opener").setCreateArguments(record("opener",party(),"repo",text(SourceEvidenceCollector.REPO),
      "observation",wire,"version",integer(1),"fingerprint",text(SourceCatalogueDigest.digest(wire.getRecord())),
      "previousDigest",SourceOpenerLedger.none()).getRecord()).build();
 }

 /** A snapshot naming the proposal number the approval or round belongs to. */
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

 /** An ApprovedGrantProposal, as the Executor creates it on execution. */
 static EventOuterClass.CreatedEvent approval(long proposalNumber)throws Exception {
  return event("approved-"+proposalNumber,record("opener",party(),"members",
    ValueOuterClass.Value.newBuilder().setList(ValueOuterClass.List.getDefaultInstance()).build(),
    "proposal",record("kind",text("proposal"),"url",text("https://github.com/"+SourceEvidenceCollector.REPO+"/pull/"+proposalNumber),
      "contentVersion",text("f".repeat(64))),"sourceSnapshot",snapshot(proposalNumber)));
 }
 /** An open parent round with no resolution yet. */
 static EventOuterClass.CreatedEvent openRound(long proposalNumber)throws Exception {
  return event("pending-"+proposalNumber,record("opener",party(),"proposer",party(),"actionCid",
    ValueOuterClass.Value.newBuilder().setContractId("action-"+proposalNumber).build(),
    "roundId",text(SourceEvidenceCollector.REPO+"/pull/"+proposalNumber),"closesAt",RoundAuthorityCodec.optional(timestamp(NOW.plusSeconds(86400))),
    "subject",record("url",text("https://github.com/"+SourceEvidenceCollector.REPO+"/pull/"+proposalNumber),"body",text("f".repeat(64))),
    "sourceSnapshot",some(snapshot(proposalNumber))));
 }
 /** An AgendaExecution for this parent: affirmative or not, Grant or Milestone kind. */
 static EventOuterClass.CreatedEvent execution(long proposalNumber,boolean affirmative,String kind)throws Exception {
  var agenda=kind.equals("Grant")?grantAgenda(proposalNumber)
    :ValueOuterClass.Value.newBuilder().setVariant(ValueOuterClass.Variant.newBuilder().setConstructor("Milestone")
      .setValue(record("kind",text("milestone"),"url",text("https://github.com/"+SourceEvidenceCollector.REPO+"/issues/"+proposalNumber),
        "contentVersion",text("f".repeat(64))))).build();
  var outcome=affirmative
    ? some(ValueOuterClass.Value.newBuilder().setVariant(ValueOuterClass.Variant.newBuilder().setConstructor("AV_Bool")
        .setValue(ValueOuterClass.Value.newBuilder().setBool(true))).build())
    : some(ValueOuterClass.Value.newBuilder().setVariant(ValueOuterClass.Variant.newBuilder().setConstructor("AV_Bool")
        .setValue(ValueOuterClass.Value.newBuilder().setBool(false))).build());
  return event("execution-"+kind+"-"+proposalNumber,record("opener",party(),
    "members",ValueOuterClass.Value.newBuilder().setList(ValueOuterClass.List.getDefaultInstance()).build(),
    "agenda",agenda,"baseVersion",integer(0),"sourceSnapshot",some(snapshot(proposalNumber)),
    "outcome",outcome));
 }
 /** An approval whose subject URL disagrees with the proposal number in its own snapshot. */
 static EventOuterClass.CreatedEvent mismatchedApproval(long proposalNumber)throws Exception {
  return event("approved-bad-"+proposalNumber,record("opener",party(),"members",
    ValueOuterClass.Value.newBuilder().setList(ValueOuterClass.List.getDefaultInstance()).build(),
    "proposal",record("kind",text("proposal"),
      "url",text("https://github.com/"+SourceEvidenceCollector.REPO+"/pull/"+(proposalNumber+5000)),
      "contentVersion",text("f".repeat(64))),"sourceSnapshot",snapshot(proposalNumber)));
 }
 static EventOuterClass.CreatedEvent rejectedLifecycle(long number) {
  return event("lifecycle-"+number,record("opener",party(),"kind",text("proposal"),"number",integer(number),
    "latest",text(SourceEvidenceCollector.REPO+"/pull/"+number),"state",ValueOuterClass.Value.newBuilder()
      .setEnum(ValueOuterClass.Enum.newBuilder().setConstructor("SourceAttemptRejected")).build()));
 }
 /** A receipt proves opening, not a terminal verdict. */
 static EventOuterClass.CreatedEvent receipt(long proposalNumber)throws Exception {
  return event("receipt-"+proposalNumber,record("opener",party(),"proposer",party(),
    "roundId",text(SourceEvidenceCollector.REPO+"/pull/"+proposalNumber),"baseVersion",integer(0),
    "agenda",grantAgenda(proposalNumber),"actionCid",ValueOuterClass.Value.newBuilder().setContractId("action-"+proposalNumber).build(),
    "sourceSnapshot",some(snapshot(proposalNumber))));
 }

 /** Records every GitHub path requested, so a gated milestone can be proven to cost nothing. */
 SourceEvidenceCollector collector(List<String> seen) {
  return new SourceEvidenceCollector(new SourceEvidenceFetch((uri,etag)->{
   String p=uri.getPath();seen.add(p);
   String body=p.endsWith("/comments")?"[{\"id\":"+(900000+MILESTONE)+",\"issue_url\":\"https://api.github.com/repos/"
     +SourceEvidenceCollector.REPO+"/issues/"+MILESTONE+"\",\"html_url\":\"https://github.com/"
     +SourceEvidenceCollector.REPO+"/issues/"+MILESTONE+"#issuecomment-"+(900000+MILESTONE)
     +"\",\"body\":\"/vote\",\"created_at\":\"2026-11-22T02:00:00Z\",\"updated_at\":\"2026-11-22T02:00:00Z\"}]"
     :p.endsWith("/events")?"[]"
     :p.contains("/commits")?"{\"sha\":\""+head(MILESTONE)+"\",\"commit\":{\"committer\":{\"date\":\"2026-11-21T00:00:00Z\"}}}"
     :"{\"body\":\"body\",\"updated_at\":\"2026-11-21T00:00:00Z\"}";
   return new SourceEvidenceFetch.Response(200,body.getBytes(java.nio.charset.StandardCharsets.UTF_8),"","",Map.of());
  },Clock.fixed(NOW,ZoneOffset.UTC)));
 }

 SourceOpenerQueue lastQueue;
 /** Re-read after a cycle, because the journal is reloaded from disk each time. */
 boolean watermarkAdvanced(long number)throws Exception {return lastQueue.collectionJournal().unchanged(number,NOW);}

 /** Scheduler over a fake ledger whose template rows the test controls. */
 SourceOpenerScheduler scheduler(Map<String,List<EventOuterClass.CreatedEvent>> rows,Path journal,
   List<String> logs,SourceEvidenceCollector collector)throws Exception {
  var rpc=new SourceOpenerLedger.Rpc(){
   public Instant now(){return NOW;}
   public List<EventOuterClass.CreatedEvent> active(String m,String e){return rows.getOrDefault(e,List.of());}
   public void submit(CommandServiceOuterClass.SubmitAndWaitRequest r){ }
  };
  var proof=new IntakeLedger("opener",PKG,PKG,"gov","user",journal,r->{},(p,m,e)->rows.getOrDefault(e,List.of()),false);
  var ledger=new SourceOpenerLedger("opener",PKG,"gov","user",rpc,proof);
  var queue=new SourceOpenerQueue(journal,ledger,Duration.ofDays(21),Clock.fixed(NOW,ZoneOffset.UTC),logs::add);
  lastQueue=queue;
  return new SourceOpenerScheduler(collector,ledger,queue,Clock.fixed(NOW,ZoneOffset.UTC),
    SourceOpenerScheduler.callerScope("--integrated-demo"),logs::add);
 }

 /** Catalogue holding one milestone whose parent is PARENT, plus the parent rows supplied. */
 Map<String,List<EventOuterClass.CreatedEvent>> ledgerRows(List<EventOuterClass.CreatedEvent> approvals,
   List<EventOuterClass.CreatedEvent> openRounds,List<EventOuterClass.CreatedEvent> receipts)throws Exception {
  var rows=new HashMap<String,List<EventOuterClass.CreatedEvent>>();
  rows.put("SourceObservationCredential",List.of(credential(MILESTONE,false,PARENT)));
  rows.put("ApprovedGrantProposal",approvals);
  rows.put("AgendaProposal",openRounds);
  rows.put("AgendaRoundReceipt",receipts);
  rows.put("SourceAttemptLifecycle",receipts.stream().map(ignored -> rejectedLifecycle(PARENT)).toList());
  return rows;
 }

 static String summary(List<String> logs) {
  return logs.stream().filter(l->l.startsWith("[Intake] catalogue summary")).findFirst().orElseThrow();
 }
 static boolean requestedMilestone(List<String> paths) {
  return paths.stream().anyMatch(p->p.contains("/issues/"+MILESTONE));
 }

 @Test void approvedParentLetsTheMilestoneOpenAndCollectEvidence()throws Exception {
  var rows=ledgerRows(List.of(approval(PARENT)),List.of(),List.of(receipt(PARENT)));
  Path journal=Files.createDirectory(root.resolve("approved")).toRealPath();
  var logs=new ArrayList<String>();var paths=new ArrayList<String>();
  scheduler(rows,journal,logs,collector(paths)).automaticCycle(null);
  var line=summary(logs);
  assertTrue(line.contains("parent_pending=0"),line);
  assertTrue(line.contains("parent_absent=0"),line);
  assertTrue(line.contains("parent_rejected=0"),line);
  assertTrue(requestedMilestone(paths),"an approved parent must allow evidence collection");
  assertEquals(1,lastQueue.snapshot().size(),"the milestone round must be admitted: "+lastQueue.snapshot());
 }

 @Test void pendingParentIsARetryableSkipCostingNoGithubRequest()throws Exception {
  var rows=ledgerRows(List.of(),List.of(openRound(PARENT)),List.of(receipt(PARENT)));
  Path journal=Files.createDirectory(root.resolve("pending")).toRealPath();
  var logs=new ArrayList<String>();var paths=new ArrayList<String>();
  scheduler(rows,journal,logs,collector(paths)).automaticCycle(null);
  var line=summary(logs);
  assertTrue(line.contains("parent_pending=1"),line);
  assertTrue(line.contains("parent_absent=0"),line);
  assertTrue(line.contains("parent_rejected=0"),line);
  assertTrue(line.contains("parent_pending=1"),line);
  assertFalse(requestedMilestone(paths),"a pending parent must cost zero GitHub requests: "+paths);
  assertTrue(lastQueue.snapshot().isEmpty(),"no row may be created for a gated milestone");
  assertFalse(watermarkAdvanced(MILESTONE),"a retryable skip must not advance the watermark");
 }

 @Test void absentParentIsARetryableSkipCostingNoGithubRequest()throws Exception {
  var rows=ledgerRows(List.of(),List.of(),List.of());
  Path journal=Files.createDirectory(root.resolve("absent")).toRealPath();
  var logs=new ArrayList<String>();var paths=new ArrayList<String>();
  scheduler(rows,journal,logs,collector(paths)).automaticCycle(null);
  var line=summary(logs);
  assertTrue(line.contains("parent_absent=1"),line);
  assertTrue(line.contains("parent_pending=0"),line);
  assertTrue(line.contains("parent_rejected=0"),line);
  assertFalse(requestedMilestone(paths),"an absent parent must cost zero GitHub requests: "+paths);
  assertTrue(lastQueue.snapshot().isEmpty());
  assertFalse(watermarkAdvanced(MILESTONE),"a retryable skip must not advance the watermark");
 }

 @Test void rejectedParentIsSkippedPermanentlyAndNeverRetried()throws Exception {
  var rows=ledgerRows(List.of(),List.of(),List.of(receipt(PARENT)));
  Path journal=Files.createDirectory(root.resolve("rejected")).toRealPath();
  var logs=new ArrayList<String>();var paths=new ArrayList<String>();
  var scheduler=scheduler(rows,journal,logs,collector(paths));
  scheduler.automaticCycle(null);
  var line=summary(logs);
  assertTrue(line.contains("parent_rejected=1"),line);
  assertTrue(line.contains("parent_pending=0"),line);
  assertTrue(line.contains("parent_absent=0"),line);
  assertFalse(requestedMilestone(paths),"a rejected parent must cost zero GitHub requests: "+paths);
  assertTrue(watermarkAdvanced(MILESTONE),"a permanent skip may advance the watermark");
  // A later cycle treats the source as unchanged, so it is never reconsidered and stays free.
  logs.clear();paths.clear();
  scheduler.automaticCycle(null);
  assertFalse(requestedMilestone(paths),"a rejected parent is never retried: "+paths);
  assertTrue(summary(logs).contains("unchanged_skipped=1"),summary(logs));
 }

 @Test void pendingParentApprovedLaterOpensOnlyThenAndOnlyThenCostsRequests()throws Exception {
  var rows=ledgerRows(List.of(),List.of(openRound(PARENT)),List.of(receipt(PARENT)));
  Path journal=Files.createDirectory(root.resolve("later")).toRealPath();
  var logs=new ArrayList<String>();var paths=new ArrayList<String>();
  var scheduler=scheduler(rows,journal,logs,collector(paths));
  scheduler.automaticCycle(null);
  assertTrue(summary(logs).contains("parent_pending=1"),summary(logs));
  assertFalse(requestedMilestone(paths),"the gated cycle must cost nothing: "+paths);
  assertTrue(lastQueue.snapshot().isEmpty());
  // The parent is approved on the LEDGER. GitHub updated_at does not change, so the milestone must
  // still be re-evaluated and must now open.
  rows.put("ApprovedGrantProposal",List.of(approval(PARENT)));
  rows.put("AgendaProposal",List.of());
  logs.clear();paths.clear();
  scheduler.automaticCycle(null);
  var line=summary(logs);
  assertTrue(line.contains("parent_pending=0"),line);
  assertTrue(requestedMilestone(paths),"once approved, evidence is collected: "+paths);
  assertEquals(1,lastQueue.snapshot().size(),"the milestone opens only after approval");
 }

 @Test void approvalForADifferentProposalNumberDoesNotMatch()throws Exception {
  // An approval exists, but for proposal 999, not this milestone's parent 184.
  var rows=ledgerRows(List.of(approval(999L)),List.of(),List.of(receipt(PARENT)));
  Path journal=Files.createDirectory(root.resolve("wrongparent")).toRealPath();
  var logs=new ArrayList<String>();var paths=new ArrayList<String>();
  scheduler(rows,journal,logs,collector(paths)).automaticCycle(null);
  var line=summary(logs);
  assertTrue(line.contains("parent_rejected=1"),line);
  assertFalse(requestedMilestone(paths),"a foreign approval must not unlock the milestone: "+paths);
  assertTrue(lastQueue.snapshot().isEmpty());
 }

 @Test void milestoneWithoutARecordedParentIsAbsentNotApproved()throws Exception {
  var rows=new HashMap<String,List<EventOuterClass.CreatedEvent>>();
  rows.put("SourceObservationCredential",List.of(credential(MILESTONE,false,null)));
  rows.put("ApprovedGrantProposal",List.of(approval(PARENT)));
  Path journal=Files.createDirectory(root.resolve("noparent")).toRealPath();
  var logs=new ArrayList<String>();var paths=new ArrayList<String>();
  scheduler(rows,journal,logs,collector(paths)).automaticCycle(null);
  assertTrue(summary(logs).contains("parent_absent=1"),summary(logs));
  assertFalse(requestedMilestone(paths),"an unrecorded parent must cost nothing: "+paths);
 }

 /**
  * A ledger whose rows change BETWEEN reads, so the four reads in {@code parentStates} never see
  * one consistent snapshot. {@code mutate} runs after the read of the named entity, letting a test
  * advance the parent mid-scan exactly as a concurrent Resolver or Executor would.
  */
 static final class RacingRpc implements SourceOpenerLedger.Rpc {
  final Map<String,List<EventOuterClass.CreatedEvent>> rows=new HashMap<>();
  final List<String> reads=new ArrayList<>();
  String after="";Runnable mutate=()->{};
  public Instant now(){return NOW;}
  public List<EventOuterClass.CreatedEvent> active(String m,String e) {
   reads.add(e);
   var result=rows.getOrDefault(e,List.of());
   if(e.equals(after))mutate.run();
   return result;
  }
  public void submit(CommandServiceOuterClass.SubmitAndWaitRequest r){ }
 }

 SourceOpenerLedger racing(RacingRpc rpc,Path journal)throws Exception {
  var proof=new IntakeLedger("opener",PKG,PKG,"gov","user",journal,r->{},(p,m,e)->rpc.rows.getOrDefault(e,List.of()),false);
  return new SourceOpenerLedger("opener",PKG,"gov","user",rpc,proof);
 }

 @Test void readsAreIssuedInLifecycleOrderOldestStageFirst()throws Exception {
  var rpc=new RacingRpc();
  rpc.rows.put("AgendaRoundReceipt",List.of(receipt(PARENT)));
  Path journal=Files.createDirectory(root.resolve("order")).toRealPath();
  try(var ledger=racing(rpc,journal)) {
   ledger.parentStates(Set.of(PARENT));
  }
  // Receipts before proposals before executions before approvals. Approvals must be read LAST so a
  // concurrently created approval is still observed; receipts FIRST so absence cannot look terminal.
  assertEquals(List.of("AgendaRoundReceipt","AgendaProposal","AgendaExecution","ApprovedGrantProposal","SourceAttemptLifecycle"),rpc.reads,
    "the four reads must run in lifecycle order");
 }

 @Test void parentResolvedAndExecutedBetweenReadsIsNeverRejected()throws Exception {
  // The parent round is open when the scan starts. Between the receipt read and the later reads the
  // Resolver resolves it and the Executor executes it, so the proposal vanishes. Approvals are read
  // last, so the new approval is seen and the parent reads APPROVED, never REJECTED.
  var rpc=new RacingRpc();
  rpc.rows.put("AgendaRoundReceipt",List.of(receipt(PARENT)));
  rpc.rows.put("AgendaProposal",List.of(openRound(PARENT)));
  rpc.after="AgendaRoundReceipt";
  rpc.mutate=()->{
   rpc.rows.put("AgendaProposal",List.of());
   rpc.rows.put("AgendaExecution",List.of());
   try{rpc.rows.put("ApprovedGrantProposal",List.of(approval(PARENT)));}catch(Exception bad){throw new RuntimeException(bad);}
   rpc.mutate=()->{};
  };
  Path journal=Files.createDirectory(root.resolve("race-exec")).toRealPath();
  try(var ledger=racing(rpc,journal)) {
   var state=ledger.parentState(PARENT);
   assertEquals(SourceOpenerLedger.ParentState.APPROVED,state,
     "a parent approved mid-scan must not be reported as rejected");
   assertNotEquals(SourceOpenerLedger.ParentState.REJECTED,state);
  }
 }

 @Test void parentRoundOpeningBetweenReadsIsNeverRejected()throws Exception {
  // Nothing exists when the receipt read happens; the round opens immediately after. The receipt
  // read found nothing, so the parent is ABSENT, which is retryable, never REJECTED.
  var rpc=new RacingRpc();
  rpc.after="AgendaRoundReceipt";
  rpc.mutate=()->{
   try{rpc.rows.put("AgendaRoundReceipt",List.of(receipt(PARENT)));rpc.rows.put("AgendaProposal",List.of(openRound(PARENT)));}
   catch(Exception bad){throw new RuntimeException(bad);}
   rpc.mutate=()->{};
  };
  Path journal=Files.createDirectory(root.resolve("race-open")).toRealPath();
  try(var ledger=racing(rpc,journal)) {
   var state=ledger.parentState(PARENT);
   assertNotEquals(SourceOpenerLedger.ParentState.REJECTED,state,
     "a parent round opening mid-scan must never be permanently rejected");
   assertTrue(state.retryable(),"the state must be retryable, was "+state);
  }
 }

 @Test void receiptAppearingAfterTheReceiptReadIsRetryableNotRejected()throws Exception {
  // The harshest ordering: the receipt only becomes visible after the LAST read. Every read found
  // nothing, so the verdict is ABSENT and the milestone is reconsidered next cycle.
  var rpc=new RacingRpc();
  rpc.after="ApprovedGrantProposal";
  rpc.mutate=()->{try{rpc.rows.put("AgendaRoundReceipt",List.of(receipt(PARENT)));}catch(Exception bad){throw new RuntimeException(bad);}};
  Path journal=Files.createDirectory(root.resolve("race-late")).toRealPath();
  try(var ledger=racing(rpc,journal)) {
   var state=ledger.parentState(PARENT);
   assertEquals(SourceOpenerLedger.ParentState.ABSENT,state);
   assertTrue(state.retryable());
  }
 }

 @Test void rejectedRequiresAReceiptObservedBeforeTheLaterReads()throws Exception {
  // Positive evidence only: a Grant receipt seen FIRST, with no proposal, no affirmative execution
  // and no approval found after it. This is the one shape that may be permanent.
  var rpc=new RacingRpc();
  rpc.rows.put("AgendaRoundReceipt",List.of(receipt(PARENT)));
  Path journal=Files.createDirectory(root.resolve("race-rejected")).toRealPath();
  try(var ledger=racing(rpc,journal)) {
   assertEquals(SourceOpenerLedger.ParentState.ABSENT,ledger.parentState(PARENT));
  }
  // With no receipt at all the same emptiness is ABSENT, never REJECTED.
  var empty=new RacingRpc();
  Path other=Files.createDirectory(root.resolve("race-empty")).toRealPath();
  try(var ledger=racing(empty,other)) {
   assertEquals(SourceOpenerLedger.ParentState.ABSENT,ledger.parentState(PARENT));
  }
 }

 @Test void affirmativeGrantExecutionNotYetExecutedIsPending()throws Exception {
  // Resolved yes, execution created, Executor has not run: the approval does not exist yet, and the
  // proposal is already archived. Without the execution branch this would read REJECTED.
  var rpc=new RacingRpc();
  rpc.rows.put("AgendaRoundReceipt",List.of(receipt(PARENT)));
  rpc.rows.put("AgendaExecution",List.of(execution(PARENT,true,"Grant")));
  Path journal=Files.createDirectory(root.resolve("exec-pending")).toRealPath();
  try(var ledger=racing(rpc,journal)) {
   assertEquals(SourceOpenerLedger.ParentState.PENDING,ledger.parentState(PARENT),
     "an affirmative Grant execution awaiting the Executor is pending, not rejected");
  }
 }

 @Test void nonAffirmativeExecutionIsNotPending()throws Exception {
  var rpc=new RacingRpc();
  rpc.rows.put("AgendaRoundReceipt",List.of(receipt(PARENT)));
  rpc.rows.put("AgendaExecution",List.of(execution(PARENT,false,"Grant")));
  Path journal=Files.createDirectory(root.resolve("exec-no")).toRealPath();
  try(var ledger=racing(rpc,journal)) {
   assertEquals(SourceOpenerLedger.ParentState.ABSENT,ledger.parentState(PARENT),
     "a non-affirmative execution alone is not a durable terminal verdict");
  }
 }

 @Test void milestoneKindExecutionDoesNotMatchAParent()throws Exception {
  // A Milestone execution carrying this number must never satisfy the parent gate: only a Grant
  // execution concerns a parent proposal.
  var rpc=new RacingRpc();
  rpc.rows.put("AgendaRoundReceipt",List.of(receipt(PARENT)));
  rpc.rows.put("AgendaExecution",List.of(execution(PARENT,true,"Milestone")));
  Path journal=Files.createDirectory(root.resolve("exec-milestone")).toRealPath();
  try(var ledger=racing(rpc,journal)) {
   assertEquals(SourceOpenerLedger.ParentState.ABSENT,ledger.parentState(PARENT),
     "a Milestone-kind execution is not evidence about the parent proposal");
  }
 }

 @Test void approvalWhoseSubjectDisagreesWithItsSnapshotIsAbsentNotFatalAndNotApproved()throws Exception {
  // A malformed approval must never count as approval, and must not abort the cycle.
  var rpc=new RacingRpc();
  rpc.rows.put("AgendaRoundReceipt",List.of(receipt(PARENT)));
  rpc.rows.put("ApprovedGrantProposal",List.of(mismatchedApproval(PARENT)));
  Path journal=Files.createDirectory(root.resolve("bad-approval")).toRealPath();
  try(var ledger=racing(rpc,journal)) {
   var state=assertDoesNotThrow(()->ledger.parentState(PARENT),"a malformed approval must not abort the cycle");
   assertEquals(SourceOpenerLedger.ParentState.ABSENT,state,"a malformed approval is held absent, never approved");
   assertTrue(state.retryable());
  }
 }

 @Test void everyParentStateMapsToItsOutcomeAndSkipReason() {
  assertEquals(IntakeBatchOutcome.PARENT_PENDING,SourceOpenerLedger.ParentState.PENDING.outcome());
  assertEquals(IntakeBatchOutcome.PARENT_ABSENT,SourceOpenerLedger.ParentState.ABSENT.outcome());
  assertEquals(IntakeBatchOutcome.PARENT_REJECTED,SourceOpenerLedger.ParentState.REJECTED.outcome());
  assertEquals("parent_pending",SourceOpenerLedger.ParentState.PENDING.skipReason().key());
  assertEquals("parent_absent",SourceOpenerLedger.ParentState.ABSENT.skipReason().key());
  assertEquals("parent_rejected",SourceOpenerLedger.ParentState.REJECTED.skipReason().key());
  assertTrue(SourceOpenerLedger.ParentState.PENDING.retryable());
  assertTrue(SourceOpenerLedger.ParentState.ABSENT.retryable());
  assertFalse(SourceOpenerLedger.ParentState.REJECTED.retryable(),"a rejected parent is permanent");
  assertTrue(SourceOpenerLedger.ParentState.PENDING.outcome().retryable());
  assertTrue(SourceOpenerLedger.ParentState.ABSENT.outcome().retryable());
  assertTrue(SourceOpenerLedger.ParentState.REJECTED.outcome().terminal());
  assertThrows(IllegalStateException.class,SourceOpenerLedger.ParentState.APPROVED::outcome);
  assertThrows(IllegalStateException.class,SourceOpenerLedger.ParentState.APPROVED::skipReason);
 }
}
