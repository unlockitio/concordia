package org.concordia.babycdf;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
class SourceReobservationTest {
 @TempDir Path root;
 SourceEvidenceCollector.Ready ready(long number,String body,String head)throws Exception {
  var fetch=new SourceEvidenceFetch((u,e)->{
   String data=u.getPath().endsWith("files")?"[{\"filename\":\"proposals/p.md\",\"status\":\"added\",\"sha\":\""+"b".repeat(40)+"\"}]":u.getPath().contains("trees")?"{\"truncated\":false,\"tree\":[{\"type\":\"blob\",\"path\":\"proposals/p.md\",\"sha\":\""+"b".repeat(40)+"\"}]}":"{\"created_at\":\"2026-01-01T00:00:00Z\",\"body\":\""+body+"\",\"assignees\":[{\"login\":\"champion\"}],\"head\":{\"sha\":\""+head+"\"}}";
   return new SourceEvidenceFetch.Response(200,data.getBytes(),"","",Map.of());
  },Clock.systemUTC());
  return new SourceEvidenceCollector(fetch).readyProposal(number,Instant.now()).orElseThrow();
 }
 SourceOpenerQueue.Binding bind(SourceEvidenceCollector.Ready r,String body){return new SourceOpenerQueue.Binding(SourceEvidenceCollector.REPO,r.number(),"proposal","credential",1,"a".repeat(64),SourceObservation.hash(body),r.roundId(),r.eventAt(),r.number(),r.pinJson(),"","");}
 @Test void directOpenEvidenceConflictLeavesRowUnchangedAndIndependentWorkPossible()throws Exception {
  var original=ready(184,"old","a".repeat(40));var changed=ready(184,"changed","c".repeat(40));var other=ready(185,"other","a".repeat(40));
  var ledger=new SourceOpenerQueueTest.Ledger();ledger.landed=true;var logs=new ArrayList<String>();
  var binding=bind(original,"old");
  try(var queue=new SourceOpenerQueue(root.toRealPath(),ledger,Duration.ofDays(21),Clock.systemUTC(),logs::add)){
   queue.enqueue(original,binding);assertEquals("opened",queue.tick());
   var before=queue.snapshot().getFirst();
   var conflict=assertThrows(SourceOpenerQueue.RoundEvidenceConflict.class,()->queue.enqueue(changed,bind(changed,"changed")));
   assertTrue(conflict.getMessage().contains(original.roundId()));assertTrue(conflict.getMessage().contains("evidenceDigest"));assertTrue(conflict.getMessage().contains("pinJson"));
   assertEquals(before,queue.snapshot().getFirst());
   queue.enqueue(other,bind(other,"other"));assertEquals("opened",queue.tick());assertEquals(2,ledger.opens);
   var votes=new java.util.concurrent.atomic.AtomicInteger();
   var actions=new IntakeActions(queue::tick,()->{votes.incrementAndGet();return new DelegatedVoteScanner.Result(List.of());});
   assertFalse(actions.cycle().catalogueFailed());assertEquals(1,votes.get());
  }
  try(var queue=new SourceOpenerQueue(root.toRealPath(),ledger)){
   assertEquals("",queue.snapshot().stream().filter(r->r.binding().roundId().equals(original.roundId())).findFirst().orElseThrow().reason());
  }
  assertEquals(0,logs.stream().filter(s->s.contains("round evidence conflict")).count());
 }
 @Test void unopenedConflictNamesRoundAndFieldsWithoutReplacingEvidence()throws Exception {
  var original=ready(184,"old","a".repeat(40));var changed=ready(184,"new","a".repeat(40));
  try(var queue=new SourceOpenerQueue(root.toRealPath(),new SourceOpenerQueueTest.Ledger())){
   queue.enqueue(original,bind(original,"old"));
   var error=assertThrows(SourceOpenerQueue.RoundEvidenceConflict.class,()->queue.enqueue(changed,bind(changed,"new")));
   assertEquals("round evidence conflict: round="+original.roundId()+" fields=[evidenceDigest]",error.getMessage());
  }
 }
}
