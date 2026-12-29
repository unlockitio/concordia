// SPDX-License-Identifier: Apache-2.0
package org.concordia.babycdf;
import org.junit.jupiter.api.Test;
import java.nio.file.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
class RequestBudgetSchedulerTest extends AllEligibleSourceRoundsTest {
 @Test void fullCollectsOnceDrainsCheckpointsThenIncrementalMakesNoRequests()throws Exception {
  var credentials=new ArrayList<com.daml.ledger.api.v2.EventOuterClass.CreatedEvent>();for(long n=2000;n<2004;n++)credentials.add(credential(n,true,SourceEvidenceCollector.REPO));
  var paths=new ArrayList<String>();var logs=new ArrayList<String>();Path journal=Files.createDirectory(root.resolve("combined")).toRealPath();
  var rpc=new SourceOpenerLedger.Rpc(){public java.time.Instant now(){return NOW;}public List<com.daml.ledger.api.v2.EventOuterClass.CreatedEvent> active(String m,String e){return e.equals("SourceObservationCredential")?credentials:List.of();}public void submit(com.daml.ledger.api.v2.CommandServiceOuterClass.SubmitAndWaitRequest request){fail("isolated fake submission");}};
  var proofs=new IntakeLedger("opener",PKG,PKG,"gov","user",journal,r->{},(p,m,e)->List.of(),false);
  try(var opener=new SourceOpenerLedger("opener",PKG,"gov","user",rpc,proofs)) {
   var submissions=new SourceOpenerQueueTest.Ledger();submissions.landed=true;
   var state=new IntakeLifecycleState(journal,"governor",new IntakeLifecycleState.LedgerAnchor(){public String snapshot(){return "anchor";}public void verify(String recorded)throws java.io.IOException {if(!recorded.equals("anchor"))throw new java.io.IOException("anchor mismatch");}});
   try(var queue=new SourceOpenerQueue(journal,submissions,java.time.Duration.ofDays(21),java.time.Clock.fixed(NOW,java.time.ZoneOffset.UTC),logs::add)) {
    var scheduler=new SourceOpenerScheduler(collector(paths::add),opener,queue,java.time.Clock.fixed(NOW,java.time.ZoneOffset.UTC),SourceOpenerScheduler.Scope.GENERIC,logs::add);
    state.beginFull();
    IntakeComposition.runLifecycle(IntakeLifecycle.FULL,state,()->scheduler.fullCycle(null),millis->fail("FULL must not pause"),30000,logs::add);
    for(long n=2000;n<2004;n++){final long number=n;assertEquals(3,paths.stream().filter(path->path.endsWith("/pulls/"+number)).count(),"exactly one collection per source for subject "+number);}
    assertEquals(4,submissions.opens);assertTrue(logs.contains("[Intake] opening 4/4"),logs.toString());
    state.requireCompleted();
    paths.clear();assertEquals("proven-open",scheduler.automaticCycle(null));
    assertTrue(paths.isEmpty(),"settled sources need no INCREMENTAL requests");
    assertTrue(logs.stream().anyMatch(line->line.contains("collected=0 unchanged_skipped=4")),logs.toString());
   }
  }
 }
 @Test void partialCollectionDoesNotAdvanceWatermark()throws Exception {
  var rows=new ArrayList<com.daml.ledger.api.v2.EventOuterClass.CreatedEvent>();rows.add(credential(2000,true,SourceEvidenceCollector.REPO));
  var paths=new ArrayList<String>();var logs=new ArrayList<String>();var fail=new java.util.concurrent.atomic.AtomicBoolean(true);
  Path journal=Files.createDirectory(root.resolve("partial")).toRealPath();
  var collector=new SourceEvidenceCollector(new SourceEvidenceFetch((uri,etag)->{
   paths.add(uri.getPath());
   if(fail.get()&&uri.getPath().endsWith("/files"))return new SourceEvidenceFetch.Response(500,new byte[0],"","",Map.of());
   String body=uri.getPath().endsWith("/comments")?OpenerClassificationIsolationTest.openingVoteComments(2000):uri.getPath().endsWith("/events")?"[]":uri.getPath().endsWith("/files")?"[{\"filename\":\""+path(2000)+"\",\"status\":\"added\",\"sha\":\""+blob(2000)+"\"}]":uri.getPath().contains("/trees/")?"{\"truncated\":false,\"tree\":[{\"path\":\""+path(2000)+"\",\"type\":\"blob\",\"sha\":\""+blob(2000)+"\"}]}":"{\"number\":2000,\"merged_at\":null,\"body\":\"body\",\"updated_at\":\"2026-11-21T00:00:00Z\",\"created_at\":\"2026-01-01T00:00:00Z\",\"state\":\"open\",\"assignees\":[{\"login\":\"champion\"}],\"head\":{\"sha\":\""+head(2000)+"\"}}";
   return new SourceEvidenceFetch.Response(200,body.getBytes(java.nio.charset.StandardCharsets.UTF_8),"","",Map.of());
  },java.time.Clock.fixed(NOW,java.time.ZoneOffset.UTC)));
  var scheduler=scheduler(rows,journal,logs,collector,true);scheduler.automaticCycle(null);
  assertTrue(logs.stream().anyMatch(line->line.contains("unchanged_skipped=0")),logs.toString());
  paths.clear();logs.clear();scheduler.automaticCycle(null);
  assertTrue(paths.stream().anyMatch(path->path.endsWith("/pulls/2000")),"a partial collection must be retried");
  fail.set(false);paths.clear();logs.clear();scheduler.automaticCycle(null);assertFalse(paths.isEmpty());
  paths.clear();logs.clear();scheduler.automaticCycle(null);
  assertTrue(paths.isEmpty(),"a complete collection advances the watermark");lastQueue.close();
 }
 @Test void manifestDigestChangeForcesRecollection()throws Exception {
  var rows=new ArrayList<com.daml.ledger.api.v2.EventOuterClass.CreatedEvent>();rows.add(credential(2000,true,SourceEvidenceCollector.REPO));
  var paths=new ArrayList<String>();var logs=new ArrayList<String>();
  Path journal=Files.createDirectory(root.resolve("manifest-scope")).toRealPath();
  Path manifest=journal.resolve("amendments.json");
  Files.writeString(manifest,"{\"scheme\":\"babycdf-amendments/v1\",\"amendments\":[]}");
  var scheduler=scheduler(rows,journal,logs,collector(paths::add),true);
  scheduler.automaticCycle(manifest);paths.clear();
  scheduler.automaticCycle(manifest);assertTrue(paths.isEmpty(),"unchanged manifest and source stay skipped");
  Files.writeString(manifest,"{\"amendments\":[],\"scheme\":\"babycdf-amendments/v1\"}");
  scheduler.automaticCycle(manifest);
  assertTrue(paths.stream().anyMatch(path->path.endsWith("/pulls/2000")),"a changed manifest digest forces recollection");lastQueue.close();
 }
 @Test void fullDrainsOnceAndRestartOnlyRecollectsQueuedSource()throws Exception {
  var credentials=new ArrayList<com.daml.ledger.api.v2.EventOuterClass.CreatedEvent>();for(long n=2000;n<2005;n++)credentials.add(credential(n,true,SourceEvidenceCollector.REPO));
  var paths=new ArrayList<String>();var logs=new ArrayList<String>();Path journal=Files.createDirectory(root.resolve("drain")).toRealPath();
  var rpc=new SourceOpenerLedger.Rpc(){public java.time.Instant now(){return NOW;}public List<com.daml.ledger.api.v2.EventOuterClass.CreatedEvent> active(String m,String e){return e.equals("SourceObservationCredential")?credentials:List.of();}public void submit(com.daml.ledger.api.v2.CommandServiceOuterClass.SubmitAndWaitRequest request){fail("queue uses isolated fake submission");}};
  var proofs=new IntakeLedger("opener",PKG,PKG,"gov","user",journal,r->{},(p,m,e)->List.of(),false);
  var opener=new SourceOpenerLedger("opener",PKG,"gov","user",rpc,proofs);
  var submissions=new SourceOpenerQueueTest.Ledger();submissions.landed=true;
  var queue=new SourceOpenerQueue(journal,submissions,java.time.Duration.ofDays(21),java.time.Clock.fixed(NOW,java.time.ZoneOffset.UTC),logs::add);
  var scheduler=new SourceOpenerScheduler(collector(paths::add),opener,queue,java.time.Clock.fixed(NOW,java.time.ZoneOffset.UTC),SourceOpenerScheduler.Scope.GENERIC,logs::add);
  assertEquals("proven-open",scheduler.fullCycle(null));assertEquals(5,submissions.opens);
  assertEquals(5,queue.snapshot().stream().filter(row->row.state()==SourceOpenerQueue.State.proven_open).count());
  for(long n=2000;n<2005;n++){final long number=n;assertEquals(3,paths.stream().filter(path->path.endsWith("/pulls/"+number)).count());}
  assertTrue(logs.contains("[Intake] opening 5/5"));assertTrue(logs.stream().anyMatch(line->line.contains("opened=5")));
  paths.clear();scheduler.automaticCycle(null);assertTrue(paths.isEmpty());
  credentials.add(credential(2005,true,SourceEvidenceCollector.REPO));
  var source=collector(p->{});source.requireOpeningMatrix();var ready=source.readyProposal(2005,NOW).orElseThrow().rounds().getFirst();queue.enqueue(ready,opener.bind(ready));queue.close();
  queue=new SourceOpenerQueue(journal,submissions,java.time.Duration.ofDays(21),java.time.Clock.fixed(NOW,java.time.ZoneOffset.UTC),logs::add);
  assertEquals("proven-open",queue.tick());assertEquals(5,submissions.opens);
  assertTrue(logs.stream().anyMatch(line->line.contains("reason=vote_not_confirmed_this_run")),logs.toString());
  scheduler=new SourceOpenerScheduler(collector(paths::add),opener,queue,java.time.Clock.fixed(NOW,java.time.ZoneOffset.UTC),SourceOpenerScheduler.Scope.GENERIC,logs::add);
  assertEquals("opened",scheduler.automaticCycle(null));assertEquals(6,submissions.opens);
  assertTrue(paths.stream().anyMatch(path->path.endsWith("/pulls/2005")));assertFalse(paths.stream().anyMatch(path->path.matches(".*/pulls/200[0-4](?:/files)?")));
  paths.clear();logs.clear();
  var old=credentials.getFirst();var args=old.getCreateArguments();
  var observation=IntakeLedger.field(args,"observation").getRecord();var revised=observation.toBuilder().clearFields();
  for(var field:observation.getFieldsList())revised.addFields(field.getLabel().equals("updatedAt")?field.toBuilder().setValue(com.daml.ledger.api.v2.ValueOuterClass.Value.newBuilder().setTimestamp(NOW.minusSeconds(1).getEpochSecond()*1_000_000L)).build():field);
  var updatedArgs=args.toBuilder().clearFields();for(var field:args.getFieldsList())updatedArgs.addFields(field.getLabel().equals("observation")?field.toBuilder().setValue(com.daml.ledger.api.v2.ValueOuterClass.Value.newBuilder().setRecord(revised)).build():field.getLabel().equals("fingerprint")?field.toBuilder().setValue(com.daml.ledger.api.v2.ValueOuterClass.Value.newBuilder().setText(SourceCatalogueDigest.digest(revised.build()))).build():field);
  credentials.set(0,old.toBuilder().setCreateArguments(updatedArgs).build());
  scheduler.automaticCycle(null);assertTrue(paths.stream().anyMatch(path->path.endsWith("/pulls/2000")));
  // A revised source does not alter or repeat the round its GitVote already opened.
  assertTrue(logs.stream().noneMatch(line->line.contains("round evidence conflict")),logs.toString());assertEquals(6,submissions.opens);
  queue.close();opener.close();
 }

 @Test void queuedSourceIsRecollectedAfterRestartAndGuardStillRequiresReady()throws Exception {
  var rows=new ArrayList<com.daml.ledger.api.v2.EventOuterClass.CreatedEvent>();for(long n=2000;n<2003;n++)rows.add(credential(n,true,SourceEvidenceCollector.REPO));
  var paths=new ArrayList<String>();var logs=new ArrayList<String>();Path journal=Files.createDirectory(root.resolve("queued-restart")).toRealPath();
  var first=scheduler(rows,journal,logs,collector(paths::add));first.automaticCycle(null);lastQueue.close();paths.clear();
  scheduler(rows,journal,logs,collector(paths::add)).automaticCycle(null);
  assertTrue(paths.stream().anyMatch(path->path.endsWith("/pulls/2001")),"queued evidence must be freshly collected after restart");lastQueue.close();
 }

 @Test void skippedSourcesAreNotFetchedAgainUntilCatalogueChanges()throws Exception {
  var rows=new ArrayList<com.daml.ledger.api.v2.EventOuterClass.CreatedEvent>();
  rows.add(credential(2000,true,SourceEvidenceCollector.REPO));
  var requests=new ArrayList<String>();var logs=new ArrayList<String>();
  Path journal=Files.createDirectory(root.resolve("skip")).toRealPath();
  var scheduler=scheduler(rows,journal,logs,collector(requests::add,Set.of(2000L)));
  scheduler.automaticCycle(null);assertFalse(requests.isEmpty());requests.clear();logs.clear();
  scheduler.automaticCycle(null);assertTrue(requests.isEmpty());
  assertTrue(logs.stream().anyMatch(line->line.contains("collected=0 unchanged_skipped=1")),logs.toString());
  lastQueue.close();requests.clear();
  scheduler(rows,journal,logs,collector(requests::add,Set.of(2000L))).automaticCycle(null);
  assertTrue(requests.isEmpty(),"skip survives restart");lastQueue.close();
 }
 @Test void fullCollectsEachProposalOnceDespiteRetryablePreparationFailures()throws Exception {
  var rows=new ArrayList<com.daml.ledger.api.v2.EventOuterClass.CreatedEvent>();
  for(long n=2000;n<2003;n++)rows.add(credential(n,true,SourceEvidenceCollector.REPO));
  var requests=new ArrayList<String>();var logs=new ArrayList<String>();
  Path journal=Files.createDirectory(root.resolve("full")).toRealPath();
  var scheduler=scheduler(rows,journal,logs,collector(requests::add));
  assertEquals("blocked",scheduler.fullCycle(null));
  for(long n=2000;n<2003;n++){
   final long source=n;
   assertEquals(3,requests.stream().filter(path->path.endsWith("/pulls/"+source)).count(),"selection metadata plus collection metadata and fresh reread");
   assertEquals(1,requests.stream().filter(path->path.endsWith("/pulls/"+source+"/files")).count());
  }
  assertEquals(3,lastQueue.snapshot().stream().filter(row->row.state()==SourceOpenerQueue.State.queued).count());
   assertEquals(3,logs.stream().filter(line->line.contains("reason=preparation_failed")).count());
  lastQueue.close();
 }
}
