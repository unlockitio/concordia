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
 @Test void milestoneHeadRaceRepreparesAndOpens()throws Exception {
  var r=milestone();var b=new SourceOpenerQueue.Binding(SourceEvidenceCollector.REPO,r.number(),"milestone","credential",1,"a".repeat(64),SourceObservation.hash("body"),r.roundId(),r.eventAt(),r.sourceId(),r.pinJson(),"","184");var ledger=new RacingLedger();ledger.losses=1;
  try(var queue=new SourceOpenerQueue(root.toRealPath(),ledger,Duration.ofDays(21),Clock.fixed(now,ZoneOffset.UTC))){queue.enqueue(r,b);assertEquals("head-retry",queue.tick());assertEquals("opened",queue.tick());assertEquals("winner-1",queue.snapshot().getFirst().binding().previousRound());assertEquals(2,ledger.opens);assertEquals(SourceOpenerQueue.State.proven_open,queue.snapshot().getFirst().state());}
 }
 @Test void milestoneRetryCapSurvivesRestart()throws Exception {
  var r=milestone();var b=new SourceOpenerQueue.Binding(SourceEvidenceCollector.REPO,r.number(),"milestone","credential",1,"a".repeat(64),SourceObservation.hash("body"),r.roundId(),r.eventAt(),r.sourceId(),r.pinJson(),"","184");var ledger=new RacingLedger();ledger.losses=10;
  for(int attempt=0;attempt<4;attempt++)try(var queue=new SourceOpenerQueue(root.toRealPath(),ledger,Duration.ofDays(21),Clock.fixed(now,ZoneOffset.UTC))){queue.enqueue(r,b);assertEquals("head-retry",queue.tick());}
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
