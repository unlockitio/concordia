// SPDX-License-Identifier: Apache-2.0
package org.concordia.babycdf;

import org.junit.jupiter.api.Test;
import java.time.*;
import java.util.*;
import java.util.concurrent.atomic.*;
import static org.junit.jupiter.api.Assertions.*;

class RequestBudgetFetchTest {
 @Test void configuredCacheCapacityIsPinned(){assertEquals(16_000,SourceEvidenceFetch.MAX_CACHE_ENTRIES);assertEquals(64L*1024*1024,SourceEvidenceFetch.MAX_CACHE_BYTES);}
 static final String URL="https://api.github.com/repos/canton-foundation/canton-dev-fund/issues/";
 static final Instant NOW=Instant.parse("2026-11-23T00:00:00Z");
 @Test void inventoryWorkingSetRetainsEachUrlsBodyAndPagination()throws Exception {
  AtomicBoolean revalidate=new AtomicBoolean();
  var fetch=new SourceEvidenceFetch((uri,etag)->{
   String url=uri.toString();
   if(revalidate.get()){assertEquals(url,etag);return new SourceEvidenceFetch.Response(304,new byte[0],etag,"",Map.of());}
   return new SourceEvidenceFetch.Response(200,url.getBytes(java.nio.charset.StandardCharsets.UTF_8),url,"",Map.of());
  },Clock.fixed(NOW,ZoneOffset.UTC));
  int count=SourceOpenerScheduler.INVENTORY_HARD_BOUND*SourceEvidenceFetch.ENDPOINTS_PER_SOURCE;
  for(int i=1;i<=count;i++)assertEquals("complete",fetch.pages(URL+i,1,1,Duration.ofSeconds(10)).status());
  assertEquals(count,fetch.cacheState().entries());assertTrue(fetch.cacheState().bytes()<=SourceEvidenceFetch.MAX_CACHE_BYTES);
  revalidate.set(true);
  for(int i=1;i<=count;i++)assertEquals(URL+i,new String(fetch.pages(URL+i,1,1,Duration.ofSeconds(10)).pages().getFirst().body(),java.nio.charset.StandardCharsets.UTF_8));
 }
 @Test void successfulResponsePacesNextRequestWithoutUsingDeadlineBudget()throws Exception {
  AtomicReference<Instant> time=new AtomicReference<>(NOW);AtomicInteger requests=new AtomicInteger();var logs=new ArrayList<String>();
  Clock clock=new Clock(){public ZoneId getZone(){return ZoneOffset.UTC;}public Clock withZone(ZoneId zone){return this;}public Instant instant(){return time.get();}};
  Instant reset=NOW.plusSeconds(60);
  var fetch=new SourceEvidenceFetch((uri,etag)->new SourceEvidenceFetch.Response(200,new byte[0],"","",requests.incrementAndGet()==1?Map.of("X-RateLimit-Remaining",List.of("199"),"X-RateLimit-Reset",List.of(""+reset.getEpochSecond())):Map.of()),clock,time::set,logs::add);
  assertEquals("complete",fetch.pages(URL+1,1,1,Duration.ofSeconds(10)).status());
  assertEquals("complete",fetch.pages(URL+2,1,1,Duration.ofSeconds(10)).status());
  assertEquals(reset,time.get());assertEquals(2,requests.get());
  assertEquals(List.of("[Intake] pacing start remaining=199 reset="+reset,"[Intake] pacing end remaining=199 reset="+reset),logs);
 }
 @Test void notModifiedKeepsEachUrlsPaginationMetadata()throws Exception {
  AtomicBoolean revalidate=new AtomicBoolean();String first=URL+1,second=URL+2;
  var fetch=new SourceEvidenceFetch((uri,etag)->new SourceEvidenceFetch.Response(revalidate.get()?304:200,uri.toString().getBytes(),uri.toString(),uri.toString().equals(first)?second:"",Map.of()),Clock.fixed(NOW,ZoneOffset.UTC));
  assertEquals(2,fetch.pages(first,2,2,Duration.ofSeconds(10)).pages().size());revalidate.set(true);
  var pages=fetch.pages(first,2,2,Duration.ofSeconds(10));assertEquals("complete",pages.status());assertEquals(2,pages.pages().size());
  assertEquals(first,new String(pages.pages().get(0).body()));assertEquals(second,new String(pages.pages().get(1).body()));
 }
 @Test void metadataCountsAgainstByteCeilingAndLongMetadataFailsClosed()throws Exception {
  String etag="x".repeat(SourceEvidenceFetch.MAX_METADATA_CHARS);
  var fetch=new SourceEvidenceFetch((uri,tag)->new SourceEvidenceFetch.Response(200,new byte[0],etag,"",Map.of()),Clock.fixed(NOW,ZoneOffset.UTC));
  String url=URL+1+"?padding="+"y".repeat(7000);
  fetch.pages(url,1,1,Duration.ofSeconds(10));assertEquals(SourceEvidenceFetch.ENTRY_OVERHEAD+2L*(url.length()+etag.length()),fetch.cacheState().bytes());
  long perEntry=SourceEvidenceFetch.ENTRY_OVERHEAD+2L*(url.length()+etag.length());
  for(int i=0;i<SourceEvidenceFetch.MAX_CACHE_BYTES/perEntry+2;i++)fetch.pages(URL+i+"?padding="+"y".repeat(7000),1,1,Duration.ofSeconds(10));
  assertTrue(fetch.cacheState().bytes()<=SourceEvidenceFetch.MAX_CACHE_BYTES);assertFalse(fetch.cached(url));
  assertTrue(fetch.cacheState().entries()<fetch.cacheState().maxEntries(),"the byte ceiling binds before the entry ceiling for large metadata");
  var oversized=new SourceEvidenceFetch((uri,tag)->new SourceEvidenceFetch.Response(200,new byte[0],etag+"x","",Map.of()),Clock.fixed(NOW,ZoneOffset.UTC));
  assertThrows(java.io.IOException.class,()->oversized.pages(URL+1,1,1,Duration.ofSeconds(10)));
 }
 @Test void absurdResetSuspendsWithoutAnotherRequest()throws Exception {
  AtomicInteger requests=new AtomicInteger();
  var fetch=new SourceEvidenceFetch((uri,etag)->{requests.incrementAndGet();return new SourceEvidenceFetch.Response(200,new byte[0],"","",Map.of("X-RateLimit-Remaining",List.of("1"),"X-RateLimit-Reset",List.of(""+NOW.plusSeconds(86401).getEpochSecond())));},Clock.fixed(NOW,ZoneOffset.UTC),reset->fail("must not pause"),line->{});
  assertEquals("complete",fetch.pages(URL+1,1,1,Duration.ofSeconds(10)).status());
  assertEquals("backoff",fetch.pages(URL+2,1,1,Duration.ofSeconds(10)).status());assertEquals(1,requests.get());
 }
}
