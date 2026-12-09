// SPDX-License-Identifier: Apache-2.0
package org.concordia.babycdf;
import java.io.IOException;
import java.time.*;
import java.util.*;
import java.net.URI;

/** Bounded resumable evidence fetch; credentials belong only to injected runtime transport. */
public final class SourceEvidenceFetch {
 public record Response(int status,byte[] body,String etag,String next,Map<String,List<String>> headers) {
  public Response {body=body.clone();headers=Map.copyOf(headers);}
 }
 @FunctionalInterface public interface Transport {Response get(URI uri,String etag)throws IOException;}
 public record Page(String source,Instant retrievedAt,byte[] body,String etag) {public Page {body=body.clone();}}
 public record Partial(List<Page> pages,String resume,String status) {public Partial {pages=List.copyOf(pages);}}
 // Insertion-ordered so the eviction above is deterministic and oldest-first.
 private final Transport transport;private final Clock clock;private final Map<String,Page> cache=new LinkedHashMap<>();
 private final Map<String,String> cachedNext=new HashMap<>();
 static final int ENDPOINTS_PER_SOURCE=4;
 static final int MAX_CACHE_ENTRIES=SourceOpenerScheduler.INVENTORY_HARD_BOUND*ENDPOINTS_PER_SOURCE*4;
 /** Bounded read-only view of what the revalidation cache retains; never affects fetching. */
 public record CacheState(int entries,long bytes,int maxEntries,long maxBytes) {}
 public synchronized CacheState cacheState(){return new CacheState(cache.size(),cachedBytes,MAX_CACHE_ENTRIES,MAX_CACHE_BYTES);}
 /** True when this exact URL still has a cached body that an ETag revalidation could reuse. */
 public synchronized boolean cached(String url){return cache.containsKey(url);}
 public synchronized boolean requestsAvailable(){return !suspended&&!clock.instant().isBefore(blockedUntil)&&!clock.instant().isBefore(paceUntil);}
 private long cachedBytes;
 // Retention budget is at most 64 MiB including bodies, conservative UTF-16
 // URL/ETag/continuation storage and 512 bytes fixed per-entry overhead. Metadata
 // is length-bounded too; transient transport responses are outside this cache.
 static final int MAX_METADATA_CHARS=8192;
 static final long ENTRY_OVERHEAD=512;
 private static long weight(Page page,String next){return page.body().length+ENTRY_OVERHEAD+2L*(page.source().length()+page.etag().length()+next.length());}
 private static void metadata(String value)throws IOException{if(value==null||value.length()>MAX_METADATA_CHARS)throw new IOException("evidence metadata bound");}
 static final long MAX_CACHE_BYTES=64L*1024*1024;
 @FunctionalInterface public interface Pause {void until(Instant reset)throws IOException;}
 private static final long RATE_RESERVE=200;
 /**
  * Bounded secondary-limit retries within one call.
  *
  * <p>GitHub answers a secondary rate limit with 403 or 429 plus {@code Retry-After}, meaning "wait
  * exactly this long and the same request will succeed". Previously that only armed {@code
  * blockedUntil} and abandoned the cycle, so a single secondary limit cost a whole collection even
  * though the provider had named a short, authoritative wait. The retry waits for the delay
  * {@link SourceHttpFailure} already validated (bounded, never unbounded or provider-guessed),
  * through the injected {@link Pause}, so tests never really sleep.
  *
  * <p>A suspended policy, meaning missing or invalid retry evidence, is NEVER retried: it keeps
  * failing closed exactly as before.
  */
 static final int SECONDARY_LIMIT_RETRIES=2;
 /**
  * Hard cap on a SINGLE retry wait, independent of what the provider asked for.
  *
  * <p>{@link SourceHttpFailure} exists to decide how long to STAY BACKED OFF, so it accepts delays
  * up to {@link SourceHttpFailure#MAX_DELAY_SECONDS} (24 h) and also derives a delay from the
  * PRIMARY limit's {@code X-RateLimit-Reset}. Those are the right bounds for abandoning a cycle, and
  * the wrong bounds for sleeping inside one: with the retry enabled for every production collector,
  * one call could otherwise block for up to {@link #SECONDARY_LIMIT_RETRIES} × 24 h, stalling
  * cataloguing, votes, batches and FULL alike.
  *
  * <p>A delay above this cap is therefore NOT waited out and NOT retried. Such a response takes the
  * pre-existing path unchanged: {@code blockedUntil} is armed from the provider's full delay and the
  * cycle is abandoned, so a genuine long outage is still respected rather than slept through.
  */
 static final Duration RETRY_WAIT_MAX=Duration.ofMinutes(5);
 private Instant blockedUntil=Instant.EPOCH;private boolean suspended;
 private Instant paceUntil=Instant.EPOCH;private long paceRemaining;
 private final Pause pause;private final java.util.function.Consumer<String> log;
 /**
  * Whether a bounded {@code Retry-After} wait-and-retry is active. Off by default so every existing
  * caller and test keeps the exact one-request-then-backoff behaviour; the production collector
  * turns it on.
  */
 private final boolean retryAfterEnabled;
 public SourceEvidenceFetch(Transport transport,Clock clock){this(transport,clock,reset->{
  while(clock.instant().isBefore(reset))try{Thread.sleep(Math.min(1000,Math.max(1,Duration.between(clock.instant(),reset).toMillis())));}
  catch(InterruptedException interrupted){Thread.currentThread().interrupt();throw new IOException("evidence pacing interrupted",interrupted);}
 },System.out::println);}
 public SourceEvidenceFetch(Transport transport,Clock clock,Pause pause,java.util.function.Consumer<String> log){
  this(transport,clock,pause,log,false);
 }
 /** Same fetch with the bounded secondary-limit {@code Retry-After} retry explicitly selected. */
 public SourceEvidenceFetch(Transport transport,Clock clock,Pause pause,java.util.function.Consumer<String> log,boolean retryAfter){
  this.transport=Objects.requireNonNull(transport);this.clock=Objects.requireNonNull(clock);this.pause=Objects.requireNonNull(pause);this.log=Objects.requireNonNull(log);
  this.retryAfterEnabled=retryAfter;
 }
 /**
  * One bounded secondary-limit retry decision.
  *
  * <p>Returns true when the caller should wait and reissue THE SAME request: the retry is enabled,
  * the response is a 403/429 whose policy produced validated, bounded retry evidence rather than a
  * suspension, and the per-call retry allowance is not yet spent. The wait itself goes through
  * {@link Pause}, so it consumes no request budget: only the reissued request counts, and the
  * caller's own {@code requestBudget} still bounds how many requests may be made.
  */
 private boolean retryAfterRetry(Response response,int[] spent)throws IOException {
  if(!retryAfterEnabled||(response.status()!=403&&response.status()!=429))return false;
  if(spent[0]>=SECONDARY_LIMIT_RETRIES)return false;
  var policy=new SourceHttpFailure(new GitHubDiscovery.Response(response.status(),List.of(),new java.io.ByteArrayInputStream(new byte[0]),response.headers()),clock);
  // A suspended policy means absent or invalid retry evidence: never retried, always fail closed.
  if(policy.suspended||policy.delayNanos<=0)return false;
  // Longer than a retry may block for: leave it to the unchanged backoff-and-abandon path. The
  // policy's own delay still arms blockedUntil at the call site, so the wait is deferred, not lost.
  if(policy.delayNanos>RETRY_WAIT_MAX.toNanos())return false;
  Instant until=clock.instant().plusNanos(policy.delayNanos);
  spent[0]++;
  log.accept("[Intake] secondary rate limit retry "+spent[0]+"/"+SECONDARY_LIMIT_RETRIES+" status="+response.status()+" until="+until);
  pause.until(until);
  if(clock.instant().isBefore(until))throw new IOException("secondary rate limit wait did not reach the retry deadline");
  return true;
 }
 private void rateMetadata(Response response){
  if(response.status()!=200&&response.status()!=304)return;
  String remaining=single(response.headers(),"X-RateLimit-Remaining"),reset=single(response.headers(),"X-RateLimit-Reset");
  if(remaining.isEmpty())return;
  try{
   if(!remaining.matches("[0-9]{1,10}"))throw new IllegalArgumentException();
   long count=Long.parseLong(remaining);if(count>=RATE_RESERVE)return;
   if(!reset.matches("[0-9]{1,12}"))throw new IllegalArgumentException();
   Instant until=Instant.ofEpochSecond(Long.parseLong(reset));
   if(Duration.between(clock.instant(),until).compareTo(Duration.ofSeconds(SourceHttpFailure.MAX_DELAY_SECONDS))>0)throw new IllegalArgumentException();
   if(until.isAfter(clock.instant())){paceRemaining=count;paceUntil=until;}
  }catch(RuntimeException invalid){suspended=true;}
 }
 private Duration awaitRate()throws IOException{
  if(suspended)throw new IOException("evidence backoff");
  Instant start=clock.instant();
  if(paceUntil.isAfter(start)){
   log.accept("[Intake] pacing start remaining="+paceRemaining+" reset="+paceUntil);
   pause.until(paceUntil);
   if(clock.instant().isBefore(paceUntil))throw new IOException("evidence pacing did not reach reset");
   log.accept("[Intake] pacing end remaining="+paceRemaining+" reset="+paceUntil);
   paceUntil=Instant.EPOCH;
  }
  return Duration.between(start,clock.instant());
 }
 private static URI safe(String value)throws IOException {
  metadata(value);URI uri;try{uri=URI.create(value);}catch(RuntimeException e){throw new IOException("unsafe evidence URI");}
  if(!"https".equals(uri.getScheme()) || !"api.github.com".equals(uri.getRawAuthority()) || uri.getUserInfo()!=null || uri.getFragment()!=null
    || !uri.getPath().startsWith("/repos/canton-foundation/canton-dev-fund/"))throw new IOException("unsafe evidence URI");return uri;
 }
 public synchronized Page fresh(String source)throws IOException {
  URI uri=safe(source);if(suspended||clock.instant().isBefore(blockedUntil))throw new IOException("evidence backoff");
  awaitRate();var response=transport.get(uri,"");rateMetadata(response);
  // Bounded secondary-limit retry: wait the provider's own Retry-After and reissue this request.
  // Only the reissued request itself counts; the wait consumes no budget.
  int[] retried={0};
  while(retryAfterRetry(response,retried)){response=transport.get(uri,"");rateMetadata(response);}
  if(response.status()==403||response.status()==429){
   var policy=new SourceHttpFailure(new GitHubDiscovery.Response(response.status(),List.of(),new java.io.ByteArrayInputStream(new byte[0]),response.headers()),clock);
   suspended=policy.suspended;blockedUntil=clock.instant().plusNanos(policy.delayNanos);
   throw GitHubFetchFailure.http(response.status(),java.net.http.HttpHeaders.of(response.headers(),(a,b)->true),new byte[0]);
  }
  if(response.status()!=200||response.body().length>2*1024*1024)throw new IOException("uncached evidence reread failed");
  return new Page(source,clock.instant(),response.body(),response.etag());
 }
 public synchronized Partial pages(String first,int requestBudget,int pageBudget,Duration totalTime)throws IOException {
  if(requestBudget<1||requestBudget>60||pageBudget<1||pageBudget>100||totalTime.isNegative()||totalTime.compareTo(Duration.ofMinutes(5))>0)throw new IllegalArgumentException("invalid evidence bounds");
  if(suspended||clock.instant().isBefore(blockedUntil))return new Partial(List.of(),first,"backoff");
  var pages=new ArrayList<Page>();var seen=new HashSet<String>();String next=first;Instant deadline=clock.instant().plus(totalTime);
  // Secondary-limit retries are bounded PER CALL, not per page, so a pathological sequence of
  // limited pages cannot multiply the waits across one collection.
  int[] retried={0};
  for(int count=0;!next.isEmpty();count++) {
   if(count>=requestBudget||pages.size()>=pageBudget||!clock.instant().isBefore(deadline))return new Partial(pages,next,"partial");
   if(!seen.add(next))throw new IOException("evidence pagination cycle");URI uri=safe(next);var previous=cache.get(next);
   if(suspended)return new Partial(pages,next,"backoff");
   deadline=deadline.plus(awaitRate());
   Response response=transport.get(uri,previous==null?"":previous.etag());rateMetadata(response);
   // The Retry-After wait is deliberately excluded from the page deadline, exactly as pacing is:
   // a provider-mandated wait must not make the cycle report a deadline it did not really miss.
   // The reissued request DOES consume the request budget; the wait itself does not.
   while(true) {
    Instant beforeWait=clock.instant();
    if(!retryAfterRetry(response,retried))break;
    deadline=deadline.plus(Duration.between(beforeWait,clock.instant()));
    if(++count>=requestBudget)return new Partial(pages,next,"partial");
    response=transport.get(uri,previous==null?"":previous.etag());rateMetadata(response);
   }
   if(clock.instant().isAfter(deadline))return new Partial(pages,next,"deadline");
   if(response.status()==403||response.status()==429){
    var policy=new SourceHttpFailure(new GitHubDiscovery.Response(response.status(),List.of(),new java.io.ByteArrayInputStream(new byte[0]),response.headers()),clock);
    suspended=policy.suspended;blockedUntil=clock.instant().plusNanos(policy.delayNanos);
    GitHubFetchFailure categorical=GitHubFetchFailure.http(response.status(),java.net.http.HttpHeaders.of(response.headers(),(a,b)->true),new byte[0]);
    return new Partial(pages,next,categorical.code.name());}
   if(response.status()==304){if(previous==null)throw new IOException("cacheless evidence304");pages.add(previous);}
   else if(response.status()==200){if(response.body().length>2*1024*1024)throw new IOException("evidence response bound");var page=new Page(next,clock.instant(),response.body(),response.etag());
    // The cache is a revalidation optimization, not a scope limit: a larger inventory must not
    // kill the cycle. Entries are evicted in insertion order to stay within the entry and byte
    // bounds; an evicted URL is simply refetched without an ETag next time. A single response
    // larger than the whole byte budget still fails closed above.
    if(page.body().length>MAX_CACHE_BYTES)throw new IOException("evidence cache byte bound");
    metadata(response.etag());metadata(response.next());
    long replacement=cachedBytes-(previous==null?0:weight(previous,cachedNext.getOrDefault(next,"")))+weight(page,response.next());
    final String current=next;
    while((cache.size()>=MAX_CACHE_ENTRIES&&!cache.containsKey(current))||replacement>MAX_CACHE_BYTES){
     var oldest=cache.keySet().stream().filter(key->!key.equals(current)).findFirst();
     if(oldest.isEmpty())break;
     var evicted=cache.remove(oldest.get());String continuation=cachedNext.remove(oldest.get());
     cachedBytes-=weight(evicted,continuation);
     replacement=cachedBytes-(cache.containsKey(current)?weight(cache.get(current),cachedNext.getOrDefault(current,"")):0)+weight(page,response.next());
    }
    if(replacement>MAX_CACHE_BYTES)throw new IOException("evidence cache byte bound");
    cache.put(next,page);cachedBytes=replacement;cachedNext.put(next,response.next());pages.add(page);}
   else return new Partial(pages,next,"http_"+response.status());
   next=response.status()==304?cachedNext.getOrDefault(next,""):response.next();if(!next.isEmpty())safe(next);
  }return new Partial(pages,"","complete");
 }
 private static String single(Map<String,List<String>> h,String key){return h.entrySet().stream().filter(e->e.getKey().equalsIgnoreCase(key)).filter(e->e.getValue().size()==1).map(e->e.getValue().getFirst()).findFirst().orElse("");}
}
