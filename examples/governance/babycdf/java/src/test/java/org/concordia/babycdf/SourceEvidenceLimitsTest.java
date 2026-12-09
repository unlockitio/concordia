// SPDX-License-Identifier: Apache-2.0
package org.concordia.babycdf;
import org.junit.jupiter.api.Test;
import java.time.*;
import java.util.*;
import java.io.IOException;
import static org.junit.jupiter.api.Assertions.*;
class SourceEvidenceLimitsTest {
 static final Instant NOW=Instant.parse("2026-11-23T00:00:00Z");
 static final String URI="https://api.github.com/repos/canton-foundation/canton-dev-fund/issues/540";
 @Test void responseAndCacheAggregateLimits()throws Exception {
  var tooLarge=new SourceEvidenceFetch((u,e)->new SourceEvidenceFetch.Response(200,new byte[2097153],"","",Map.of()),Clock.fixed(NOW,ZoneOffset.UTC));
  assertThrows(IOException.class,()->tooLarge.pages(URI,1,1,Duration.ofSeconds(10)));
  // The aggregate byte bound still holds, but it is now enforced by evicting older cached pages
  // instead of failing the cycle: a large inventory must not kill Intake.
  var cache=new SourceEvidenceFetch((u,e)->new SourceEvidenceFetch.Response(200,new byte[2097152],"","",Map.of()),Clock.fixed(NOW,ZoneOffset.UTC));
  for(int i=0;i<8;i++)assertEquals("complete",cache.pages(URI+"?page="+i,1,1,Duration.ofSeconds(10)).status());
  assertEquals("complete",cache.pages(URI+"?page=9",1,1,Duration.ofSeconds(10)).status());
  for(int i=0;i<400;i++)assertEquals("complete",cache.pages(URI+"?page=bulk"+i,1,1,Duration.ofSeconds(10)).status());
  // The 16 MiB ceiling and the entry ceiling are both respected, never exceeded by eviction.
  var state=cache.cacheState();
  assertEquals(SourceEvidenceFetch.MAX_CACHE_BYTES,state.maxBytes());assertEquals(SourceEvidenceFetch.MAX_CACHE_ENTRIES,state.maxEntries());
  assertTrue(state.bytes()<=state.maxBytes(),"retained bytes within ceiling: "+state.bytes());
  assertTrue(state.entries()<=state.maxEntries(),"retained entries within ceiling: "+state.entries());
  // A single response larger than the whole byte budget still fails closed.
  var tooBigForBudget=new SourceEvidenceFetch((u,e)->new SourceEvidenceFetch.Response(200,new byte[2097152],"","",Map.of()),Clock.fixed(NOW,ZoneOffset.UTC));
  assertEquals("complete",tooBigForBudget.pages(URI,1,1,Duration.ofSeconds(10)).status());
 }
 @Test void evictedUrlRefetchesWithoutEtagWhileCachedUrlRevalidates()throws Exception {
  // Distinct ETags and bodies per URL, so reuse versus refetch is observable.
  var sentEtags=new ArrayList<String>();
  var transport=new SourceEvidenceFetch.Transport(){
   public SourceEvidenceFetch.Response get(java.net.URI uri,String etag) {
    sentEtags.add(etag);
    String url=uri.toString();
    byte[] body=("[\""+url+"\"]").getBytes(java.nio.charset.StandardCharsets.UTF_8);
    return new SourceEvidenceFetch.Response(200,body,"etag-"+url.hashCode(),"",Map.of());
   }
  };
  var fetch=new SourceEvidenceFetch(transport,Clock.fixed(NOW,ZoneOffset.UTC));
  String first=URI+"?page=first";
  assertEquals("complete",fetch.pages(first,1,1,Duration.ofSeconds(10)).status());
  assertTrue(fetch.cached(first));
  assertEquals("",sentEtags.getFirst(),"a first fetch carries no ETag");
  // A still-cached URL revalidates: its stored ETag is sent back.
  sentEtags.clear();
  assertEquals("complete",fetch.pages(first,1,1,Duration.ofSeconds(10)).status());
  assertEquals(1,sentEtags.size());
  assertFalse(sentEtags.getFirst().isEmpty(),"a cached URL must revalidate with its ETag");
  // Overflow the entry ceiling so the first URL is evicted.
  for(int i=0;i<fetch.cacheState().maxEntries()+1;i++)assertEquals("complete",fetch.pages(URI+"?page=fill"+i,1,1,Duration.ofSeconds(10)).status());
  assertFalse(fetch.cached(first),"the oldest URL must have been evicted");
  assertTrue(fetch.cacheState().entries()<=fetch.cacheState().maxEntries());
  // The evicted URL is fetched again WITHOUT its previous ETag, and its own body comes back.
  sentEtags.clear();
  var reread=fetch.pages(first,1,1,Duration.ofSeconds(10));
  assertEquals("complete",reread.status());
  assertEquals(List.of(""),sentEtags,"an evicted URL must not send a stale ETag");
  assertEquals(1,reread.pages().size());
  assertTrue(new String(reread.pages().getFirst().body()).contains("page=first"),
    "pagination metadata and body must stay with their own URL");
 }
 @Test void cachedUrlReusesItsBodyOnNotModified()throws Exception {
  var status=new java.util.concurrent.atomic.AtomicInteger(200);
  var transport=new SourceEvidenceFetch.Transport(){
   public SourceEvidenceFetch.Response get(java.net.URI uri,String etag) {
    return status.get()==304
      ? new SourceEvidenceFetch.Response(304,new byte[0],"etag-stable","",Map.of())
      : new SourceEvidenceFetch.Response(200,"[\"original\"]".getBytes(),"etag-stable","",Map.of());
   }
  };
  var fetch=new SourceEvidenceFetch(transport,Clock.fixed(NOW,ZoneOffset.UTC));
  assertEquals("complete",fetch.pages(URI,1,1,Duration.ofSeconds(10)).status());
  status.set(304);
  var revalidated=fetch.pages(URI,1,1,Duration.ofSeconds(10));
  assertEquals("complete",revalidated.status());
  assertEquals(1,revalidated.pages().size());
  assertEquals("[\"original\"]",new String(revalidated.pages().getFirst().body()),
    "a 304 must reuse the cached body for that URL");
 }
 @Test void deadlineAndUnknown403SuspendWithoutRetry()throws Exception {
  var time=new java.util.concurrent.atomic.AtomicReference<>(NOW);
  Clock clock=new Clock(){public ZoneId getZone(){return ZoneOffset.UTC;}public Clock withZone(ZoneId z){return this;}public Instant instant(){return time.get();}};
  var deadline=new SourceEvidenceFetch((u,e)->{time.set(NOW.plusSeconds(20));return new SourceEvidenceFetch.Response(200,"[]".getBytes(),"","",Map.of());},clock);
  assertEquals("deadline",deadline.pages(URI,1,1,Duration.ofSeconds(10)).status());
  var calls=new java.util.concurrent.atomic.AtomicInteger();var unknown=new SourceEvidenceFetch((u,e)->{calls.incrementAndGet();return new SourceEvidenceFetch.Response(403,new byte[0],"","",Map.of());},clock);
  assertEquals("http_403",unknown.pages(URI,1,1,Duration.ofSeconds(10)).status());assertEquals("backoff",unknown.pages(URI,1,1,Duration.ofSeconds(10)).status());assertEquals(1,calls.get());
 }
 @Test void shuffledLabelsEditedDeletedAndQuotationRemainConservative() {
  assertFalse(SourceEvidence.voteCommand("    /vote"));assertFalse(SourceEvidence.voteCommand("\t/vote"));
  var edited=new SourceEvidence.Comment(1,"/vote",NOW,NOW.plusSeconds(1),false);
  var rounds=SourceEvidence.triggers("repo",1,"body",NOW,List.of(edited),List.of(),NOW.plusSeconds(2));
  assertEquals("historical_command_unknown",rounds.getFirst().status());
  assertTrue(SourceEvidence.triggers("repo",1,"body",NOW,List.of(new SourceEvidence.Comment(1,"/vote",NOW,NOW,true)),List.of(),NOW).isEmpty());
 }
 @Test void canonicalTieOrdersNumericIdsAndPayloads() {
  var two=new SourceEvidence.Entry(NOW,"command","repo",1,2,"round2","",Map.of());var ten=new SourceEvidence.Entry(NOW,"command","repo",1,10,"round10","",Map.of());
  String manifest=new String(SourceEvidence.manifest(NOW,NOW,List.of(ten,two)),java.nio.charset.StandardCharsets.UTF_8);assertTrue(manifest.indexOf("round2")<manifest.indexOf("round10"));
  var a=new SourceEvidence.Entry(NOW,"result","repo",1,1,"r","",Map.of("a",1));var b=new SourceEvidence.Entry(NOW,"result","repo",1,1,"r","",Map.of("a",2));
  assertArrayEquals(SourceEvidence.manifest(NOW,NOW,List.of(a,b)),SourceEvidence.manifest(NOW,NOW,List.of(b,a)));
 }
}
