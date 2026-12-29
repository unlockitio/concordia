package org.concordia.babycdf;
import org.junit.jupiter.api.Test;import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;import java.time.*;import java.util.*;import java.io.*;
import static org.junit.jupiter.api.Assertions.*;
class SourceOpenerReconciliationTest {
 @TempDir Path root;
 final Instant now=Instant.parse("2026-11-23T00:00:00Z");
 SourceEvidenceCollector.Ready ready()throws Exception {return new SourceOpenerQueueTest().ready(1);}
 SourceOpenerQueue.Binding binding(SourceEvidenceCollector.Ready r){return new SourceOpenerQueueTest().binding(r);}
 static class Ledger implements SourceOpenerQueue.Ledger {
  Map<String,SourceOpenerQueue.Reconciliation> receipts=new HashMap<>();int opens;boolean lose;boolean strictChanged;
  public Optional<SourceOpenerQueue.Proof> proof(SourceOpenerQueue.Binding b)throws IOException {if(strictChanged)throw new IOException("BLOCKED: durable round receipt mismatch");return Optional.ofNullable(receipts.get("opener:"+b.roundId())).map(SourceOpenerQueue.Reconciliation::proof);}
  public Optional<SourceOpenerQueue.Reconciliation> classify(SourceOpenerQueue.Binding b,Optional<Instant> deadline){return Optional.ofNullable(receipts.get("opener:"+b.roundId()));}
  void put(SourceOpenerQueue.Binding b,SourceOpenerQueue.ReceiptKind kind){receipts.put("opener:"+b.roundId(),new SourceOpenerQueue.Reconciliation(kind,new SourceOpenerQueue.Proof(b.roundId(),SourceOpenerQueue.digest(b),false,"proposal", "2026-12-14T00:00:00Z"),kind==SourceOpenerQueue.ReceiptKind.identity_mismatch?"identity_mismatch":"","ours-pin","winner-pin"));}
  public boolean anyActiveRound(){return false;}public void validate(SourceOpenerQueue.Binding b){}public void open(SourceOpenerQueue.Binding b,int seconds){}
  public void openAt(SourceOpenerQueue.Binding b,Instant deadline)throws IOException {opens++;put(b,SourceOpenerQueue.ReceiptKind.exact);if(lose)throw new IOException("lost ack");}
 }
 @Test void presentReceiptNeverSubmitsAndNewStatesRoundTrip()throws Exception {
  for(var kind:SourceOpenerQueue.ReceiptKind.values()){
   Path dir=Files.createDirectory(root.resolve(kind.name()));var r=ready();var b=binding(r);var ledger=new Ledger();ledger.put(b,kind);var logs=new ArrayList<String>();
   SourceOpenerQueue.State expected=switch(kind){case exact->SourceOpenerQueue.State.proven_open;case opened_elsewhere->SourceOpenerQueue.State.opened_elsewhere;case diverged->SourceOpenerQueue.State.opened_elsewhere_diverged;case identity_mismatch->SourceOpenerQueue.State.blocked;};
   try(var queue=new SourceOpenerQueue(dir.toRealPath(),ledger,Duration.ofDays(21),Clock.fixed(now,ZoneOffset.UTC),logs::add)){queue.enqueue(r,b);queue.tick();assertEquals(expected,queue.snapshot().getFirst().state());queue.tick();assertEquals(0,ledger.opens);if(kind==SourceOpenerQueue.ReceiptKind.identity_mismatch){assertEquals("identity_mismatch",queue.snapshot().getFirst().reason());assertEquals(1,queue.identityMismatches().size());assertEquals(1,logs.stream().filter(line->line.contains("IDENTITY MISMATCH")).count());assertTrue(logs.getFirst().contains("fields="));}if(kind==SourceOpenerQueue.ReceiptKind.exact){assertEquals("adopted_existing_receipt",queue.snapshot().getFirst().reason());assertTrue(logs.getFirst().contains("ALREADY OPEN"));assertFalse(logs.getFirst().contains("PROVEN round opened"));}}
   try(var queue=new SourceOpenerQueue(dir.toRealPath(),ledger)){assertEquals(expected,queue.snapshot().getFirst().state());queue.tick();assertEquals(0,ledger.opens);}
   if(kind==SourceOpenerQueue.ReceiptKind.diverged){assertTrue(logs.getFirst().contains("ours-pin"));assertTrue(logs.getFirst().contains("winner-pin"));}
   if(kind==SourceOpenerQueue.ReceiptKind.exact)try(var queue=new SourceOpenerQueue(dir.toRealPath(),ledger)){assertEquals("adopted_existing_receipt",queue.snapshot().getFirst().reason());}
  }
 }
 @Test void lostAckReconcilesExactBeforeRethrowingAndNeverReplays()throws Exception {
  var r=ready();var b=binding(r);var ledger=new Ledger();ledger.lose=true;var logs=new ArrayList<String>();
  try(var queue=new SourceOpenerQueue(root.toRealPath(),ledger,Duration.ofDays(21),Clock.fixed(now,ZoneOffset.UTC),logs::add)){queue.enqueue(r,b);assertThrows(IOException.class,queue::tick);assertEquals(SourceOpenerQueue.State.proven_open,queue.snapshot().getFirst().state());assertEquals("",queue.snapshot().getFirst().reason());assertTrue(logs.getFirst().contains("PROVEN round opened"));queue.tick();assertEquals(1,ledger.opens);}
 }
 @Test void exactLookingReceiptNeverBypassesStrictProof()throws Exception {
  var r=ready();var b=binding(r);var ledger=new Ledger();ledger.put(b,SourceOpenerQueue.ReceiptKind.exact);ledger.strictChanged=true;
  try(var queue=new SourceOpenerQueue(root.toRealPath(),ledger)){queue.enqueue(r,b);assertThrows(IOException.class,queue::tick);assertEquals(SourceOpenerQueue.State.queued,queue.snapshot().getFirst().state());assertEquals(0,ledger.opens);}
 }
 @Test void genericLedgerWrongDigestIsStillRejected()throws Exception {
  var r=ready();var b=binding(r);
  var ledger=new Ledger(){public Optional<SourceOpenerQueue.Proof> proof(SourceOpenerQueue.Binding ignored){return Optional.of(new SourceOpenerQueue.Proof(b.roundId(),"wrong-digest",false));}};
  ledger.put(b,SourceOpenerQueue.ReceiptKind.exact);
  try(var queue=new SourceOpenerQueue(root.toRealPath(),ledger)){queue.enqueue(r,b);assertThrows(IOException.class,queue::tick);assertEquals(SourceOpenerQueue.State.queued,queue.snapshot().getFirst().state());assertEquals(0,ledger.opens);}
 }
 SourceEvidenceCollector.Ready milestone()throws Exception {
  String repo=SourceEvidenceCollector.REPO,sha="a".repeat(40),at=now.minusSeconds(100).toString();
  String comments="[{\"id\":1,\"issue_url\":\"https://api.github.com/repos/"+repo+"/issues/540\",\"html_url\":\"https://github.com/"+repo+"/issues/540#issuecomment-1\",\"body\":\""+sha+"\",\"created_at\":\""+at+"\",\"updated_at\":\""+at+"\"},{\"id\":2,\"issue_url\":\"https://api.github.com/repos/"+repo+"/issues/540\",\"html_url\":\"https://github.com/"+repo+"/issues/540#issuecomment-2\",\"body\":\"/vote\",\"created_at\":\""+now+"\",\"updated_at\":\""+now+"\"}]";
  var collector=new SourceEvidenceCollector(new SourceEvidenceFetch((u,e)->{String body=u.getPath().endsWith("comments")?comments:u.getPath().endsWith("events")?"[]":u.getPath().contains("commits")?"{\"sha\":\""+sha+"\",\"commit\":{\"committer\":{\"date\":\"2026-11-21T00:00:00Z\"}}}":"{\"body\":\"body\",\"updated_at\":\"2026-11-21T00:00:00Z\"}";return new SourceEvidenceFetch.Response(200,body.getBytes(),"","",Map.of());},Clock.fixed(now,ZoneOffset.UTC)));
  return collector.collectMilestones(540,now).ready().getFirst();
 }
 static class RacingLedger extends Ledger {
  String head="";int losses;
  public boolean milestoneAlreadyOpened(SourceOpenerQueue.Binding b){return false;}
  public SourceOpenerQueue.Binding prepare(SourceOpenerQueue.Binding b){return new SourceOpenerQueue.Binding(b.repo(),b.number(),b.kind(),b.credentialCid(),b.version(),b.fingerprint(),b.evidenceDigest(),b.roundId(),b.eventAt(),b.sourceId(),b.pinJson(),head,b.amendmentOriginal());}
  public void openAt(SourceOpenerQueue.Binding b,Instant deadline)throws IOException {opens++;if(losses-->0){head="winner-"+opens;throw new IOException("milestone must link latest round");}assertEquals(head,b.previousRound());put(b,SourceOpenerQueue.ReceiptKind.exact);}
 }
 /** One native milestone, older than the three GitVotes of another subject, over one ledger. */
 static class MixedLedger extends RacingLedger {
  boolean unavailable,corrupt;final List<String> votes=new ArrayList<>();
  public boolean milestoneAlreadyOpened(SourceOpenerQueue.Binding b){if(unavailable)throw new java.io.UncheckedIOException(new IOException("ledger unavailable"));return false;}
  public SourceOpenerQueue.Binding prepare(SourceOpenerQueue.Binding b) {
   if(!b.kind().equals("milestone"))return b;
   if(corrupt)MixedLedger.<RuntimeException>raise(new SourceOpenerQueue.LineageMismatch("milestone predecessor lineage mismatch"));
   return super.prepare(b);
  }
  public void openExternal(SourceOpenerQueue.Binding b,Optional<Instant> close){votes.add(b.roundId());put(b,SourceOpenerQueue.ReceiptKind.exact);}
  @SuppressWarnings("unchecked") static <E extends Throwable> void raise(Throwable failure)throws E {throw (E)failure;}
 }
 /** Reports the milestone receipt query as unavailable with the checked exception production raises. */
 static final class UnavailableLedger extends MixedLedger {
  @Override public boolean milestoneAlreadyOpened(SourceOpenerQueue.Binding b){if(unavailable)MixedLedger.<RuntimeException>raise(new IOException("ledger unavailable"));return false;}
 }
 SourceEvidenceCollector.Ready oldMilestone()throws Exception {
  String repo=SourceEvidenceCollector.REPO,sha="a".repeat(40);Instant vote=Instant.parse("2025-01-10T00:00:00Z");String at=vote.minusSeconds(100).toString();
  String comments="[{\"id\":1,\"issue_url\":\"https://api.github.com/repos/"+repo+"/issues/540\",\"html_url\":\"https://github.com/"+repo+"/issues/540#issuecomment-1\",\"body\":\""+sha+"\",\"created_at\":\""+at+"\",\"updated_at\":\""+at+"\"},{\"id\":2,\"issue_url\":\"https://api.github.com/repos/"+repo+"/issues/540\",\"html_url\":\"https://github.com/"+repo+"/issues/540#issuecomment-2\",\"body\":\"/vote\",\"created_at\":\""+vote+"\",\"updated_at\":\""+vote+"\"}]";
  var collector=new SourceEvidenceCollector(new SourceEvidenceFetch((u,e)->{String body=u.getPath().endsWith("comments")?comments:u.getPath().endsWith("events")?"[]":u.getPath().contains("commits")?"{\"sha\":\""+sha+"\",\"commit\":{\"committer\":{\"date\":\"2025-01-01T00:00:00Z\"}}}":"{\"body\":\"body\",\"updated_at\":\"2025-01-02T00:00:00Z\"}";return new SourceEvidenceFetch.Response(200,body.getBytes(),"","",Map.of());},Clock.fixed(now,ZoneOffset.UTC)));
  return collector.collectMilestones(540,now).ready().getFirst();
 }
 SourceOpenerQueue mixedQueue(MixedLedger ledger,List<String> logs)throws Exception {
  return new SourceOpenerQueue(root.toRealPath(),ledger,Duration.ofDays(21),Clock.fixed(now,ZoneOffset.UTC),logs::add);
 }
 void enqueueMixed(SourceOpenerQueue queue,int votes)throws Exception {
  var r=oldMilestone();
  queue.enqueue(r,new SourceOpenerQueue.Binding(SourceEvidenceCollector.REPO,r.number(),"milestone","credential",1,"a".repeat(64),SourceObservation.hash("body"),r.roundId(),r.eventAt(),r.sourceId(),r.pinJson(),"","184"));
  var other=new SourceOpenerRevoteQueueTest();
  for(var vote:other.otherVotes().subList(0,votes))queue.enqueue(vote,other.binding(vote));
  assertEquals("milestone",queue.snapshot().getFirst().binding().kind(),"the native round is visited first");
 }
 @Test void anUnavailableMilestoneReadKeepsItQueuedFailsTheRunAndRecovers()throws Exception {
  var ledger=new UnavailableLedger();ledger.unavailable=true;
  for(int run=0;run<2;run++)try(var queue=mixedQueue(ledger,new ArrayList<>())) {
   enqueueMixed(queue,3);
   if(run==0){try{assertEquals("blocked",queue.tick());}catch(IOException surfaced){}}
   else assertThrows(IOException.class,()->{if(queue.tick().equals("blocked"))throw new IOException("surfaced");});
   assertEquals(3,ledger.votes.size(),"the votes open once");
   assertEquals(SourceOpenerQueue.State.queued,queue.snapshot().getFirst().state(),queue.snapshot().getFirst().reason());
   assertEquals(0,ledger.opens);
  }
  ledger.unavailable=false;
  try(var queue=mixedQueue(ledger,new ArrayList<>())) {
   enqueueMixed(queue,3);assertEquals("opened",queue.tick());assertEquals(1,ledger.opens);
   assertEquals(SourceOpenerQueue.State.proven_open,queue.snapshot().getFirst().state());
  }
 }
 @Test void aMilestoneLineageMismatchFailsTheRunWhileTheVotesOpen()throws Exception {
  var ledger=new MixedLedger();ledger.corrupt=true;
  try(var queue=mixedQueue(ledger,new ArrayList<>())) {
   enqueueMixed(queue,3);assertEquals("blocked",queue.tick());assertEquals(3,ledger.votes.size());
   assertEquals("milestone_lineage_mismatch",queue.snapshot().getFirst().reason());assertEquals(0,ledger.opens);
  }
 }
 @Test void aHeadRetryIsNotMaskedByVotesOpenedInTheSameTick()throws Exception {
  var ledger=new MixedLedger();ledger.losses=1;
  try(var queue=mixedQueue(ledger,new ArrayList<>())) {
   enqueueMixed(queue,3);assertEquals("head-retry",queue.tick());assertEquals(3,ledger.votes.size(),"later votes open in the same tick");
   assertEquals("opened",queue.tick());assertEquals(2,ledger.opens);
   assertEquals(SourceOpenerQueue.State.proven_open,queue.snapshot().getFirst().state());
  }
 }
 /** Fails one named pre-submission check, either as an unavailable read or as a real mismatch. */
 static final class CheckLedger extends MixedLedger {
  String failing="";boolean outage;
  private void check(String name) {
   if(failing.equals(name))MixedLedger.<RuntimeException>raise(outage?new SourceOpenerQueue.LedgerUnavailable("opener ACS unavailable"):new IOException("real mismatch"));
  }
  @Override public void validate(SourceOpenerQueue.Binding b){if(b.kind().equals("milestone"))check("validate");}
  @Override public void validateWindow(SourceOpenerQueue.Binding b,Instant deadline){if(b.kind().equals("milestone"))check("window");}
 }
 @Test void anOutageDuringNativeChecksNeverBlocksTheRoundButAMismatchDoes()throws Exception {
  for(String check:List.of("validate","window"))for(boolean outage:new boolean[]{true,false}) {
   var base=root;root=java.nio.file.Files.createDirectory(root.resolve(check+outage));String label=check+" outage="+outage;
   var ledger=new CheckLedger();ledger.failing=check;ledger.outage=outage;
   try(var queue=mixedQueue(ledger,new ArrayList<>())) {
    enqueueMixed(queue,3);assertEquals("blocked",queue.tick(),label);assertEquals(3,ledger.votes.size(),label);assertEquals(0,ledger.opens,label);
    assertEquals(outage?SourceOpenerQueue.State.queued:SourceOpenerQueue.State.blocked,queue.snapshot().getFirst().state(),label);
    ledger.failing="";
    if(outage){assertEquals("opened",queue.tick(),label);assertEquals(1,ledger.opens,label);}
   }
   root=base;
  }
 }
 @Test void anOutageBeforeTheNativeSubmissionLeavesItQueuedAndSendsItOnceLater()throws Exception {
  var ledger=new MixedLedger(){@Override public void openAt(SourceOpenerQueue.Binding b,Instant deadline)throws IOException {if(unavailable)throw new SourceOpenerQueue.LedgerUnavailable("opener ACS unavailable");super.openAt(b,deadline);}
   @Override public boolean milestoneAlreadyOpened(SourceOpenerQueue.Binding b){return false;}};
  ledger.unavailable=true;
  try(var queue=mixedQueue(ledger,new ArrayList<>())) {
   enqueueMixed(queue,3);assertEquals("blocked",queue.tick());assertEquals(3,ledger.votes.size());
   assertEquals(SourceOpenerQueue.State.queued,queue.snapshot().getFirst().state());
   ledger.unavailable=false;assertEquals("opened",queue.tick());queue.tick();assertEquals(1,ledger.opens);
  }
 }
 @Test void anUncertainMilestoneIsReportedOnceTheVotesAreOpen()throws Exception {
  var ledger=new MixedLedger(){@Override public void openAt(SourceOpenerQueue.Binding b,Instant deadline)throws IOException {opens++;throw new IOException("lost answer");}};
  try(var queue=mixedQueue(ledger,new ArrayList<>())) {
   enqueueMixed(queue,0);assertThrows(IOException.class,queue::tick);
   enqueueMixed(queue,3);assertEquals("opened",queue.tick());assertEquals("proof-pending",queue.tick());
   assertEquals(3,ledger.votes.size());assertEquals(1,ledger.opens,"never resent");
  }
 }
 @Test void aNativeIdentityMismatchFailsTheTickWhileTheVotesOpen()throws Exception {
  var ledger=new MixedLedger();
  try(var queue=mixedQueue(ledger,new ArrayList<>())) {
   enqueueMixed(queue,3);ledger.put(queue.snapshot().getFirst().binding(),SourceOpenerQueue.ReceiptKind.identity_mismatch);
   assertEquals("blocked",queue.tick());assertEquals("identity_mismatch",queue.snapshot().getFirst().reason());
   assertEquals(3,ledger.votes.size());assertEquals(0,ledger.opens);
  }
 }
 @Test void anExpiredNativeDeadlineFailsTheTickWhileTheVotesOpen()throws Exception {
  var ledger=new MixedLedger();ledger.losses=1;
  try(var queue=mixedQueue(ledger,new ArrayList<>())){enqueueMixed(queue,0);assertEquals("head-retry",queue.tick());}
  try(var queue=new SourceOpenerQueue(root.toRealPath(),ledger,Duration.ofDays(21),Clock.fixed(now.plus(Duration.ofDays(22)),ZoneOffset.UTC),line->{})) {
   enqueueMixed(queue,3);assertEquals("blocked",queue.tick());
   assertEquals("persisted deadline expired; no extension",queue.snapshot().getFirst().reason());
   assertEquals(3,ledger.votes.size());assertEquals(1,ledger.opens);
  }
 }
 @Test void malformedEvidenceForAnUncertainNativeRoundKeepsItUncertainAndFailsTheTick()throws Exception {
  var malformed=new java.util.concurrent.atomic.AtomicBoolean();
  var ledger=new MixedLedger(){
   @Override public void openAt(SourceOpenerQueue.Binding b,Instant deadline)throws IOException {opens++;throw new IOException("lost answer");}
   @Override public Optional<SourceOpenerQueue.Reconciliation> classify(SourceOpenerQueue.Binding b,Optional<Instant> deadline) {
    if(malformed.get()&&b.kind().equals("milestone"))MixedLedger.<RuntimeException>raise(new MalformedLedgerEvidence("malformed receipt"));return super.classify(b,deadline);}
  };
  try(var queue=mixedQueue(ledger,new ArrayList<>())) {
   enqueueMixed(queue,0);assertThrows(IOException.class,queue::tick);malformed.set(true);enqueueMixed(queue,3);
   for(int i=0;i<2;i++)assertEquals("proof-pending",queue.tick());
   assertEquals(SourceOpenerQueue.State.submission_uncertain,queue.snapshot().getFirst().state());
   assertEquals(3,ledger.votes.size());assertEquals(1,ledger.opens,"never resent");
  }
 }
 @Test void contradictoryMilestoneVotesBlockItButAFailedReadDoesNot()throws Exception {
  // The receipt query runs twice per tick: before the opening pass and again just before preparation.
  for(int failingRead:new int[]{1,2})for(boolean conflict:new boolean[]{true,false}) {
   var base=root;root=java.nio.file.Files.createDirectory(root.resolve("receipt-"+failingRead+conflict));String label="read "+failingRead+" conflict="+conflict;
   var reads=new java.util.concurrent.atomic.AtomicInteger();
   var ledger=new MixedLedger(){@Override public boolean milestoneAlreadyOpened(SourceOpenerQueue.Binding b){
    if(reads.incrementAndGet()==failingRead)MixedLedger.<RuntimeException>raise(conflict?new SourceOpenerQueue.MilestoneConflict("multiple votes"):new IOException("ledger unavailable"));return false;}};
   try(var queue=mixedQueue(ledger,new ArrayList<>())) {
    enqueueMixed(queue,3);assertEquals("blocked",queue.tick(),label);
    assertEquals(3,ledger.votes.size(),label);assertEquals(0,ledger.opens,label);
    var row=queue.snapshot().getFirst();
    assertEquals(conflict?SourceOpenerQueue.State.blocked:SourceOpenerQueue.State.queued,row.state(),label);
    if(conflict)assertEquals("milestone receipt reconciliation required",row.reason(),label);
    else{assertEquals("opened",queue.tick(),label);assertEquals(1,ledger.opens,label);}
   }
   root=base;
  }
 }
 @Test void aLineageMismatchOnAnUncertainMilestoneBlocksItWithoutResending()throws Exception {
  var ledger=new MixedLedger(){@Override public void openAt(SourceOpenerQueue.Binding b,Instant deadline)throws IOException {opens++;throw new IOException("lost answer");}};
  try(var queue=mixedQueue(ledger,new ArrayList<>())) {
   enqueueMixed(queue,0);assertThrows(IOException.class,queue::tick);ledger.corrupt=true;enqueueMixed(queue,3);
   assertEquals("blocked",queue.tick());assertEquals("milestone_lineage_mismatch",queue.snapshot().getFirst().reason());
   assertEquals(3,ledger.votes.size());assertEquals(1,ledger.opens);
  }
 }
 @Test void anUncertainMilestoneWhoseOwnRoundBecameTheHeadIsSettledNotResent()throws Exception {
  var landing=new java.util.concurrent.atomic.AtomicBoolean();
  var ledger=new MixedLedger(){
   @Override public void openAt(SourceOpenerQueue.Binding b,Instant deadline)throws IOException {opens++;throw new IOException("lost answer");}
   @Override public SourceOpenerQueue.Binding prepare(SourceOpenerQueue.Binding b) {
    // The earlier submission lands between the receipt query and the head query.
    if(b.kind().equals("milestone")&&landing.getAndSet(false)){put(b,SourceOpenerQueue.ReceiptKind.exact);head=b.roundId();}
    return super.prepare(b);
   }
  };
  try(var queue=mixedQueue(ledger,new ArrayList<>())) {
   enqueueMixed(queue,0);assertThrows(IOException.class,queue::tick);landing.set(true);queue.tick();
   assertEquals(SourceOpenerQueue.State.proven_open,queue.snapshot().getFirst().state());assertEquals(1,ledger.opens);
  }
 }
 @Test void theProductionReaderReportsAnOutageAsUnavailable()throws Exception {
  for(boolean incomplete:new boolean[]{false,true}) {
   var server=io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder.forPort(0).addService(new com.daml.ledger.api.v2.StateServiceGrpc.StateServiceImplBase(){
    @Override public void getLedgerEnd(com.daml.ledger.api.v2.StateServiceOuterClass.GetLedgerEndRequest request,io.grpc.stub.StreamObserver<com.daml.ledger.api.v2.StateServiceOuterClass.GetLedgerEndResponse> response) {
     if(!incomplete){response.onError(io.grpc.Status.UNAVAILABLE.asRuntimeException());return;}
     response.onNext(com.daml.ledger.api.v2.StateServiceOuterClass.GetLedgerEndResponse.newBuilder().setOffset(1).build());response.onCompleted();
    }
    @Override public void getActiveContracts(com.daml.ledger.api.v2.StateServiceOuterClass.GetActiveContractsRequest request,io.grpc.stub.StreamObserver<com.daml.ledger.api.v2.StateServiceOuterClass.GetActiveContractsResponse> response) {
     response.onNext(com.daml.ledger.api.v2.StateServiceOuterClass.GetActiveContractsResponse.newBuilder().setIncompleteAssigned(com.daml.ledger.api.v2.StateServiceOuterClass.IncompleteAssigned.getDefaultInstance()).build());response.onCompleted();
    }
   }).build().start();
   String pkg="a".repeat(64);var b=binding(ready());
   try(var ledger=new SourceOpenerLedger(server.getPort(),"opener",pkg,pkg,"gov","user",root.toRealPath())) {
    assertThrows(SourceOpenerQueue.LedgerUnavailable.class,()->ledger.validate(b));
    assertThrows(SourceOpenerQueue.LedgerUnavailable.class,()->ledger.validateWindow(b,now));
   }finally{server.shutdownNow();server.awaitTermination(5,java.util.concurrent.TimeUnit.SECONDS);}
  }
 }
 @Test void anUncertainMilestoneOverAReplacedHeadIsRequeuedAndOneOverAnUnreadableHeadIsNot()throws Exception {
  for(boolean unreadable:new boolean[]{false,true}) {
   var base=root;root=java.nio.file.Files.createDirectory(root.resolve("head-"+unreadable));
   var down=new java.util.concurrent.atomic.AtomicBoolean();
   var ledger=new MixedLedger(){
    @Override public void openAt(SourceOpenerQueue.Binding b,Instant deadline)throws IOException {if(opens==0){opens++;throw new IOException("lost answer");}super.openAt(b,deadline);}
    @Override public SourceOpenerQueue.Binding prepare(SourceOpenerQueue.Binding b){if(down.get()&&b.kind().equals("milestone"))MixedLedger.<RuntimeException>raise(new IOException("head unavailable"));return super.prepare(b);}
   };
   try(var queue=mixedQueue(ledger,new ArrayList<>())) {
    enqueueMixed(queue,0);assertThrows(IOException.class,queue::tick);
    if(unreadable) {
     down.set(true);enqueueMixed(queue,3);assertThrows(IOException.class,queue::tick);
     assertEquals(3,ledger.votes.size());assertEquals(1,ledger.opens);
     assertEquals(SourceOpenerQueue.State.submission_uncertain,queue.snapshot().getFirst().state());
    } else {
     ledger.head="winner";assertEquals("opened",queue.tick());assertEquals(2,ledger.opens);
     assertEquals("winner",queue.snapshot().getFirst().binding().previousRound());
    }
   }
   root=base;
  }
 }
 @Test void anAcceptedNativeSubmissionCountsAsOpenOnlyWithItsOwnReceipt()throws Exception {
  for(var kind:new SourceOpenerQueue.ReceiptKind[]{null,SourceOpenerQueue.ReceiptKind.identity_mismatch,SourceOpenerQueue.ReceiptKind.diverged}) {
   var base=root;root=java.nio.file.Files.createDirectory(root.resolve("accepted-"+kind));
   var ledger=new MixedLedger(){@Override public void openAt(SourceOpenerQueue.Binding b,Instant deadline){opens++;if(kind!=null)put(b,kind);}};
   try(var queue=mixedQueue(ledger,new ArrayList<>())) {
    enqueueMixed(queue,3);
    if(kind==null)assertThrows(IOException.class,queue::tick);
    else assertEquals(kind==SourceOpenerQueue.ReceiptKind.identity_mismatch?"blocked":"opened",queue.tick());
    assertEquals(3,ledger.votes.size(),"the votes open");assertEquals(1,ledger.opens);
    assertEquals(kind==null?SourceOpenerQueue.State.submission_uncertain:kind==SourceOpenerQueue.ReceiptKind.diverged
      ?SourceOpenerQueue.State.opened_elsewhere_diverged:SourceOpenerQueue.State.blocked,queue.snapshot().getFirst().state());
   }
   root=base;
  }
 }
 @Test void anUnpreparedMilestoneStaysQueuedWhileTheVotesOpen()throws Exception {
  var ledger=new MixedLedger(){int prepared;@Override public SourceOpenerQueue.Binding prepare(SourceOpenerQueue.Binding b){if(b.kind().equals("milestone"))MixedLedger.<RuntimeException>raise(new IOException("milestone predecessor missing/conflicting"));return b;}};
  try(var queue=mixedQueue(ledger,new ArrayList<>())) {
   enqueueMixed(queue,3);assertThrows(IOException.class,queue::tick);assertEquals(3,ledger.votes.size());
   assertEquals(SourceOpenerQueue.State.queued,queue.snapshot().getFirst().state());
  }
 }
 @Test void anOpenMilestoneWithoutLedgerProofFailsTheRunWhileTheVotesOpen()throws Exception {
  var ledger=new MixedLedger();
  try(var queue=mixedQueue(ledger,new ArrayList<>())) {
   enqueueMixed(queue,0);assertEquals("opened",queue.tick());String round=queue.snapshot().getFirst().binding().roundId();
   ledger.receipts.clear();enqueueMixed(queue,3);
   assertThrows(IOException.class,queue::tick);assertEquals(3,ledger.votes.size());assertEquals(1,ledger.opens);
   assertEquals(java.util.Set.of(round),queue.unprovenOpen(java.util.Set.of(round)));
  }
 }
 @Test void anUncertainMilestoneIsNeverResentWhileItsHeadIsUnchanged()throws Exception {
  var ledger=new MixedLedger(){@Override public void openAt(SourceOpenerQueue.Binding b,Instant deadline)throws IOException {opens++;throw new IOException("lost answer");}};
  for(int run=0;run<3;run++)try(var queue=mixedQueue(ledger,new ArrayList<>())) {
   enqueueMixed(queue,3);
   if(run==0)assertThrows(IOException.class,queue::tick);else assertEquals("proof-pending",queue.tick());
   assertEquals(1,ledger.opens);assertEquals(3,ledger.votes.size());
   assertEquals(SourceOpenerQueue.State.submission_uncertain,queue.snapshot().getFirst().state());
  }
 }
 @Test void terminalHeadContentionIsABlockedTickWithAndWithoutVotes()throws Exception {
  for(int votes:new int[]{0,3}) {
   var base=root;root=java.nio.file.Files.createDirectory(root.resolve("contention-"+votes));
   var ledger=new MixedLedger();ledger.losses=10;
   try(var queue=mixedQueue(ledger,new ArrayList<>())) {
    enqueueMixed(queue,votes);
    for(int i=0;i<3;i++)assertEquals("head-retry",queue.tick(),"attempt "+i);
    assertEquals("blocked",queue.tick(),"the cap is terminal, not another retry");
    assertEquals("milestone_head_contention",queue.snapshot().getFirst().reason());
    assertEquals(votes,ledger.votes.size());assertEquals(4,ledger.opens);
   }
   root=base;
  }
 }
 @Test void milestoneHeadRaceRepreparesAndOpens()throws Exception {
  var r=milestone();var b=new SourceOpenerQueue.Binding(SourceEvidenceCollector.REPO,r.number(),"milestone","credential",1,"a".repeat(64),SourceObservation.hash("body"),r.roundId(),r.eventAt(),r.sourceId(),r.pinJson(),"","184");var ledger=new RacingLedger();ledger.losses=1;
  try(var queue=new SourceOpenerQueue(root.toRealPath(),ledger,Duration.ofDays(21),Clock.fixed(now,ZoneOffset.UTC))){queue.enqueue(r,b);assertEquals("head-retry",queue.tick());assertEquals("opened",queue.tick());assertEquals("winner-1",queue.snapshot().getFirst().binding().previousRound());assertEquals(2,ledger.opens);assertEquals(SourceOpenerQueue.State.proven_open,queue.snapshot().getFirst().state());}
 }
 @Test void milestoneRetryCapSurvivesRestart()throws Exception {
  var r=milestone();var b=new SourceOpenerQueue.Binding(SourceEvidenceCollector.REPO,r.number(),"milestone","credential",1,"a".repeat(64),SourceObservation.hash("body"),r.roundId(),r.eventAt(),r.sourceId(),r.pinJson(),"","184");var ledger=new RacingLedger();ledger.losses=10;
  for(int attempt=0;attempt<4;attempt++)try(var queue=new SourceOpenerQueue(root.toRealPath(),ledger,Duration.ofDays(21),Clock.fixed(now,ZoneOffset.UTC))){queue.enqueue(r,b);assertEquals(attempt<3?"head-retry":"blocked",queue.tick());}
  try(var queue=new SourceOpenerQueue(root.toRealPath(),ledger)){assertEquals(SourceOpenerQueue.State.blocked,queue.snapshot().getFirst().state());assertEquals("milestone_head_contention",queue.snapshot().getFirst().reason());queue.tick();assertEquals(4,ledger.opens);}
 }
 @Test void schedulerConflictEmitsTheOutcomeSkipKey()throws Exception {
  var r=ready();var b=binding(r);var ledger=new Ledger();ledger.put(b,SourceOpenerQueue.ReceiptKind.exact);var logs=new ArrayList<String>();
  try(var queue=new SourceOpenerQueue(root.toRealPath(),ledger)){
   queue.enqueue(r,b);
   var changed=new SourceOpenerQueue.Binding(b.repo(),b.number(),b.kind(),"other-credential",b.version(),b.fingerprint(),b.evidenceDigest(),b.roundId(),b.eventAt(),b.sourceId(),b.pinJson(),b.previousRound(),b.amendmentOriginal());
   var scheduler=new SourceOpenerScheduler(null,null,queue,Clock.fixed(now,ZoneOffset.UTC),logs::add);
   var method=SourceOpenerScheduler.class.getDeclaredMethod("enqueueObserved",SourceEvidenceCollector.Ready.class,SourceOpenerQueue.Binding.class);method.setAccessible(true);
   assertEquals("conflict",method.invoke(scheduler,r,changed).toString());
   assertTrue(logs.getFirst().contains("reason="+IntakeBatchOutcome.SkipReason.ROUND_EVIDENCE_CONFLICT.key()+" "));
  }
 }
 @Test void badV4RetrySchemaRejected()throws Exception {
  var r=ready();var b=binding(r);var json=new com.fasterxml.jackson.databind.ObjectMapper();
  for(int mode=0;mode<2;mode++){
   Path dir=Files.createDirectory(root.resolve("bad-v4-"+mode));try(var queue=new SourceOpenerQueue(dir.toRealPath(),new Ledger())){queue.enqueue(r,b);}
   Path path=dir.resolve("source-opener-v1.json");var doc=(com.fasterxml.jackson.databind.node.ArrayNode)json.readTree(Files.readAllBytes(path));doc.set(0,json.getNodeFactory().textNode("babycdf-opener/v4"));if(mode==0)doc.add(json.createObjectNode().put(b.roundId(),4));else doc.add("invalid-schema");Files.write(path,json.writeValueAsBytes(doc));assertThrows(IOException.class,()->new SourceOpenerQueue(dir.toRealPath(),new Ledger()));
  }
 }
 @Test void receiptRaceOnSubmitClassifiesWithoutResubmit()throws Exception {
  var r=ready();var b=binding(r);var ledger=new Ledger(){int reads;public Optional<SourceOpenerQueue.Reconciliation> classify(SourceOpenerQueue.Binding candidate,Optional<Instant> deadline){if(reads++==0)return Optional.empty();return super.classify(candidate,deadline);}public void openAt(SourceOpenerQueue.Binding candidate,Instant deadline)throws IOException {opens++;put(candidate,SourceOpenerQueue.ReceiptKind.opened_elsewhere);throw new IOException("round already opened");}};
  try(var queue=new SourceOpenerQueue(root.toRealPath(),ledger)){queue.enqueue(r,b);assertThrows(IOException.class,queue::tick);assertEquals(SourceOpenerQueue.State.opened_elsewhere,queue.snapshot().getFirst().state());queue.tick();assertEquals(1,ledger.opens);}
 }
 @Test void settledRowsKeepStrictProofFailure()throws Exception {
  var r=ready();var b=binding(r);var ledger=new Ledger();ledger.put(b,SourceOpenerQueue.ReceiptKind.exact);
  try(var queue=new SourceOpenerQueue(root.toRealPath(),ledger)){queue.enqueue(r,b);queue.tick();ledger.strictChanged=true;assertEquals("BLOCKED: durable round receipt mismatch",assertThrows(IOException.class,queue::tick).getMessage());}
 }
}
